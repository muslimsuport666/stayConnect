package main

import (
	"crypto/ecdh"
	"crypto/ed25519"
	"crypto/rand"
	"errors"
	"os"
)

// ServerIdentity — ключ нотариуса/узла (Ed25519) и ключ хранителя долей (X25519).
type ServerIdentity struct {
	Sign ed25519.PrivateKey
	Box  *ecdh.PrivateKey
}

func (s *ServerIdentity) SignPub() [32]byte {
	var k [32]byte
	copy(k[:], s.Sign.Public().(ed25519.PublicKey))
	return k
}

func (s *ServerIdentity) BoxPub() [32]byte {
	var k [32]byte
	copy(k[:], s.Box.PublicKey().Bytes())
	return k
}

func loadIdentity(path string) (*ServerIdentity, error) {
	raw, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		raw = make([]byte, 64)
		if _, err := rand.Read(raw); err != nil {
			return nil, err
		}
		if err := os.WriteFile(path, raw, 0o600); err != nil {
			return nil, err
		}
	} else if err != nil {
		return nil, err
	}
	if len(raw) != 64 {
		return nil, errors.New("server key file must be 64 bytes")
	}
	box, err := ecdh.X25519().NewPrivateKey(raw[32:])
	if err != nil {
		return nil, err
	}
	return &ServerIdentity{Sign: ed25519.NewKeyFromSeed(raw[:32]), Box: box}, nil
}
