package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"crypto/x509"
	"encoding/asn1"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net/http"
	"strings"
	"sync"
	"time"
)

// Отпечатки открытых ключей корневых сертификатов аттестации Google
// (https://android.googleapis.com/attestation/root): RSA-корень и «Key Attestation CA1» (2025).
var googleAttestationRoots = []string{
	"feb2ea7551ee316ed4bb443c8293b884dbfdea40b603ee3e4f4a897e4580fbae",
	"3ee44512a1af2beb39c889490c60ea3f82e43f5d5a5532f5ab9419f676cd07ec",
}

var oidKeyDescription = asn1.ObjectIdentifier{1, 3, 6, 1, 4, 1, 11129, 2, 1, 17}

type keyDescription struct {
	AttestationVersion       int
	AttestationSecurityLevel asn1.Enumerated
	KeymasterVersion         int
	KeymasterSecurityLevel   asn1.Enumerated
	AttestationChallenge     []byte
	UniqueID                 []byte
	SoftwareEnforced         asn1.RawValue
	HardwareEnforced         asn1.RawValue
}

type rootOfTrust struct {
	VerifiedBootKey   []byte
	DeviceLocked      bool
	VerifiedBootState asn1.Enumerated
	VerifiedBootHash  []byte `asn1:"optional"`
}

type packageInfo struct {
	Name    []byte
	Version int64
}

type applicationID struct {
	Packages []packageInfo `asn1:"set"`
	Digests  [][]byte      `asn1:"set"`
}

type Attestor struct {
	Package    string
	CertDigest []byte // SHA-256 сертификата подписи приложения; пусто — не проверять
	// RequireLockedBoot — строгий режим: только заблокированный загрузчик и проверенная прошивка.
	// По умолчанию выключен: телефоны с кастомными прошивками (LineageOS и т. п.) тоже участвуют.
	RequireLockedBoot bool
	AllowSelfSigned   bool // в строгом режиме разрешить заблокированный загрузчик с собственной прошивкой
	pins              map[string]bool

	mu      sync.RWMutex
	revoked map[string]bool
}

func NewAttestor(pkg string, certDigestHex string, allowSelfSigned bool) (*Attestor, error) {
	a := &Attestor{Package: pkg, AllowSelfSigned: allowSelfSigned, pins: map[string]bool{}, revoked: map[string]bool{}}
	for _, p := range googleAttestationRoots {
		a.pins[p] = true
	}
	if certDigestHex != "" {
		d, err := hex.DecodeString(strings.ReplaceAll(certDigestHex, ":", ""))
		if err != nil || len(d) != 32 {
			return nil, errors.New("SC_APP_CERT_SHA256 must be 32 bytes hex")
		}
		a.CertDigest = d
	}
	return a, nil
}

// Verify проверяет цепочку аттестации ключа и возвращает уровень защиты (1 TEE, 2 StrongBox).
func (a *Attestor) Verify(chainDER [][]byte, challenge []byte) (byte, error) {
	if len(chainDER) < 2 || len(chainDER) > 10 {
		return 0, errors.New("attestation: bad chain length")
	}
	certs := make([]*x509.Certificate, len(chainDER))
	for i, der := range chainDER {
		c, err := x509.ParseCertificate(der)
		if err != nil {
			return 0, fmt.Errorf("attestation: cert %d: %w", i, err)
		}
		certs[i] = c
	}
	for i := 0; i+1 < len(certs); i++ {
		if err := certs[i].CheckSignatureFrom(certs[i+1]); err != nil {
			return 0, fmt.Errorf("attestation: chain broken at %d: %w", i, err)
		}
	}
	root := certs[len(certs)-1]
	pin := sha256.Sum256(root.RawSubjectPublicKeyInfo)
	if !a.pins[hex.EncodeToString(pin[:])] {
		return 0, errors.New("attestation: chain is not rooted in Google")
	}
	a.mu.RLock()
	for _, c := range certs {
		if a.revoked[strings.ToLower(c.SerialNumber.Text(16))] {
			a.mu.RUnlock()
			return 0, errors.New("attestation: certificate revoked")
		}
	}
	a.mu.RUnlock()

	var ext []byte
	for _, e := range certs[0].Extensions {
		if e.Id.Equal(oidKeyDescription) {
			ext = e.Value
		}
	}
	if ext == nil {
		return 0, errors.New("attestation: no key description")
	}
	var kd keyDescription
	if _, err := asn1.Unmarshal(ext, &kd); err != nil {
		return 0, fmt.Errorf("attestation: key description: %w", err)
	}
	if kd.AttestationSecurityLevel < 1 {
		return 0, errors.New("attestation: key is not hardware-backed")
	}
	if !bytes.Equal(kd.AttestationChallenge, challenge) {
		return 0, errors.New("attestation: challenge mismatch")
	}

	var rot *rootOfTrust
	var app *applicationID
	for _, list := range []asn1.RawValue{kd.HardwareEnforced, kd.SoftwareEnforced} {
		rest := list.Bytes
		for len(rest) > 0 {
			var v asn1.RawValue
			var err error
			if rest, err = asn1.Unmarshal(rest, &v); err != nil {
				return 0, fmt.Errorf("attestation: authorization list: %w", err)
			}
			if v.Class != asn1.ClassContextSpecific {
				continue
			}
			switch v.Tag {
			case 704:
				if rot == nil {
					var r rootOfTrust
					if _, err := asn1.Unmarshal(v.Bytes, &r); err == nil {
						rot = &r
					}
				}
			case 709:
				var octets []byte
				if _, err := asn1.Unmarshal(v.Bytes, &octets); err == nil {
					var id applicationID
					if _, err := asn1.Unmarshal(octets, &id); err == nil {
						app = &id
					}
				}
			}
		}
	}
	if a.RequireLockedBoot {
		if rot == nil {
			return 0, errors.New("attestation: no root of trust")
		}
		if !rot.DeviceLocked {
			return 0, errors.New("attestation: bootloader is unlocked")
		}
		if rot.VerifiedBootState != 0 && !(a.AllowSelfSigned && rot.VerifiedBootState == 1) {
			return 0, errors.New("attestation: verified boot failed")
		}
	}
	if app == nil {
		return 0, errors.New("attestation: no application id")
	}
	okPkg := false
	for _, p := range app.Packages {
		okPkg = okPkg || string(p.Name) == a.Package
	}
	if !okPkg {
		return 0, errors.New("attestation: wrong application")
	}
	if a.CertDigest != nil {
		okCert := false
		for _, d := range app.Digests {
			okCert = okCert || bytes.Equal(d, a.CertDigest)
		}
		if !okCert {
			return 0, errors.New("attestation: application is not signed with the release key")
		}
	}
	return byte(kd.AttestationSecurityLevel), nil
}

// RefreshRevocations раз в час обновляет список отозванных сертификатов Google.
func (a *Attestor) RefreshRevocations(ctx context.Context) {
	load := func() {
		req, _ := http.NewRequestWithContext(ctx, http.MethodGet, "https://android.googleapis.com/attestation/status", nil)
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			log.Printf("attestation status list: %v", err)
			return
		}
		defer resp.Body.Close()
		var st struct {
			Entries map[string]json.RawMessage `json:"entries"`
		}
		if err := json.NewDecoder(resp.Body).Decode(&st); err != nil {
			log.Printf("attestation status list: %v", err)
			return
		}
		m := make(map[string]bool, len(st.Entries))
		for k := range st.Entries {
			m[strings.TrimLeft(strings.ToLower(k), "0")] = true
		}
		a.mu.Lock()
		a.revoked = m
		a.mu.Unlock()
	}
	load()
	t := time.NewTicker(time.Hour)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
			load()
		}
	}
}
