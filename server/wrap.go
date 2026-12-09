package main

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdh"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"errors"
)

const shareWrapInfo = "stayconnect share v1"

func hkdfSHA256(ikm, salt, info []byte, n int) []byte {
	ext := hmac.New(sha256.New, salt)
	ext.Write(ikm)
	prk := ext.Sum(nil)
	var out, t []byte
	for c := byte(1); len(out) < n; c++ {
		h := hmac.New(sha256.New, prk)
		h.Write(t)
		h.Write(info)
		h.Write([]byte{c})
		t = h.Sum(nil)
		out = append(out, t...)
	}
	return out[:n]
}

func gcm(key []byte) cipher.AEAD {
	block, _ := aes.NewCipher(key)
	g, _ := cipher.NewGCM(block)
	return g
}

// wrapShare шифрует m для владельца X25519-ключа pub (формат в docs/PROTOCOL.md).
func wrapShare(m []byte, pub [32]byte, info []byte) ([]byte, error) {
	recipient, err := ecdh.X25519().NewPublicKey(pub[:])
	if err != nil {
		return nil, err
	}
	eph, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		return nil, err
	}
	shared, err := eph.ECDH(recipient)
	if err != nil {
		return nil, err
	}
	ephPub := eph.PublicKey().Bytes()
	k := hkdfSHA256(shared, append(append([]byte(nil), ephPub...), pub[:]...), append([]byte(shareWrapInfo), info...), 32)
	nonce := make([]byte, 12)
	rand.Read(nonce)
	out := append(append([]byte(nil), ephPub...), nonce...)
	return gcm(k).Seal(out, nonce, m, info), nil
}

func unwrapShare(priv *ecdh.PrivateKey, wrapped, info []byte) ([]byte, error) {
	if len(wrapped) < 32+12+16 {
		return nil, errors.New("wrapped share too short")
	}
	ephPub, err := ecdh.X25519().NewPublicKey(wrapped[:32])
	if err != nil {
		return nil, err
	}
	shared, err := priv.ECDH(ephPub)
	if err != nil {
		return nil, err
	}
	pub := priv.PublicKey().Bytes()
	k := hkdfSHA256(shared, append(append([]byte(nil), wrapped[:32]...), pub...), append([]byte(shareWrapInfo), info...), 32)
	return gcm(k).Open(nil, wrapped[32:44], wrapped[44:], info)
}
