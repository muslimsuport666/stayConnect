package main

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/asn1"
	"encoding/hex"
	"math/big"
	"strings"
	"testing"
	"time"
)

func explicit(tag int, inner []byte) []byte {
	b, _ := asn1.Marshal(asn1.RawValue{Class: asn1.ClassContextSpecific, Tag: tag, IsCompound: true, Bytes: inner})
	return b
}

func authList(items ...[]byte) asn1.RawValue {
	var all []byte
	for _, i := range items {
		all = append(all, i...)
	}
	return asn1.RawValue{Class: asn1.ClassUniversal, Tag: asn1.TagSequence, IsCompound: true, Bytes: all}
}

type fakeChain struct {
	locked    bool
	bootState int
	pkg       string
	digest    []byte
	challenge []byte
	secLevel  int
}

func (f fakeChain) build(t *testing.T) ([][]byte, string) {
	rot, _ := asn1.Marshal(rootOfTrust{VerifiedBootKey: make([]byte, 32), DeviceLocked: f.locked, VerifiedBootState: asn1.Enumerated(f.bootState), VerifiedBootHash: make([]byte, 32)})
	appDER, _ := asn1.Marshal(applicationID{Packages: []packageInfo{{Name: []byte(f.pkg), Version: 2}}, Digests: [][]byte{f.digest}})
	appOctets, _ := asn1.Marshal(appDER)
	kd := keyDescription{
		AttestationVersion: 300, AttestationSecurityLevel: asn1.Enumerated(f.secLevel),
		KeymasterVersion: 300, KeymasterSecurityLevel: asn1.Enumerated(f.secLevel),
		AttestationChallenge: f.challenge, UniqueID: []byte{},
		SoftwareEnforced: authList(explicit(709, appOctets)),
		HardwareEnforced: authList(explicit(704, rot)),
	}
	ext, err := asn1.Marshal(kd)
	if err != nil {
		t.Fatal(err)
	}
	mk := func(serial int64, cn string, pub, signer any, parent *x509.Certificate, exts []pkix.Extension) *x509.Certificate {
		tpl := &x509.Certificate{SerialNumber: big.NewInt(serial), Subject: pkix.Name{CommonName: cn},
			NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(time.Hour), IsCA: parent == nil || cn == "inter",
			BasicConstraintsValid: true, KeyUsage: x509.KeyUsageCertSign | x509.KeyUsageDigitalSignature, ExtraExtensions: exts}
		if parent == nil {
			parent = tpl
		}
		der, err := x509.CreateCertificate(rand.Reader, tpl, parent, pub, signer)
		if err != nil {
			t.Fatal(err)
		}
		c, _ := x509.ParseCertificate(der)
		return c
	}
	rootKey, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	interKey, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	leafKey, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	root := mk(1, "root", &rootKey.PublicKey, rootKey, nil, nil)
	inter := mk(2, "inter", &interKey.PublicKey, rootKey, root, nil)
	leaf := mk(3, "leaf", &leafKey.PublicKey, interKey, inter, []pkix.Extension{{Id: oidKeyDescription, Value: ext}})
	pin := sha256.Sum256(root.RawSubjectPublicKeyInfo)
	return [][]byte{leaf.Raw, inter.Raw, root.Raw}, hex.EncodeToString(pin[:])
}

func TestAttestation(t *testing.T) {
	digest := sha256.Sum256([]byte("release cert"))
	challenge := []byte("challenge-bytes")
	good := fakeChain{locked: true, bootState: 0, pkg: "com.stayconnect.app", digest: digest[:], challenge: challenge, secLevel: 1}

	strict := true
	check := func(f fakeChain, wantErr string) {
		t.Helper()
		chain, pin := f.build(t)
		a, _ := NewAttestor("com.stayconnect.app", hex.EncodeToString(digest[:]), false)
		a.RequireLockedBoot = strict
		a.pins[pin] = true
		_, err := a.Verify(chain, challenge)
		if wantErr == "" && err != nil {
			t.Fatalf("expected ok, got %v", err)
		}
		if wantErr != "" && (err == nil || !strings.Contains(err.Error(), wantErr)) {
			t.Fatalf("expected %q, got %v", wantErr, err)
		}
	}
	check(good, "")
	bad := good
	bad.locked = false
	check(bad, "unlocked")
	bad = good
	bad.bootState = 2
	check(bad, "verified boot")
	bad = good
	bad.secLevel = 0
	check(bad, "hardware")
	bad = good
	bad.pkg = "com.evil.app"
	check(bad, "wrong application")
	bad = good
	other := sha256.Sum256([]byte("other cert"))
	bad.digest = other[:]
	check(bad, "release key")
	bad = good
	bad.challenge = []byte("other challenge")
	check(bad, "challenge")

	// По умолчанию (не строгий режим) разблокированный загрузчик и кастомная прошивка допускаются,
	// а остальные проверки остаются.
	strict = false
	bad = good
	bad.locked, bad.bootState = false, 2
	check(bad, "")
	bad.pkg = "com.evil.app"
	check(bad, "wrong application")
	bad = good
	bad.secLevel = 0
	check(bad, "hardware")
	strict = true

	// Цепочка не от Google отвергается.
	chain, _ := good.build(t)
	a, _ := NewAttestor("com.stayconnect.app", "", false)
	if _, err := a.Verify(chain, challenge); err == nil || !strings.Contains(err.Error(), "Google") {
		t.Fatalf("foreign root accepted: %v", err)
	}
}
