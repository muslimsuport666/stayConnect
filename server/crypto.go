package main

import (
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"strconv"
)

var b64 = base64.RawURLEncoding

// requestMessage — то, что клиент подписывает в каждом запросе.
func requestMessage(method, requestURI string, timeMs int64, nonce string, body []byte) []byte {
	sum := sha256.Sum256(body)
	return []byte("SC1\n" + method + "\n" + requestURI + "\n" + strconv.FormatInt(timeMs, 10) + "\n" + nonce + "\n" + hex.EncodeToString(sum[:]))
}

// recordMessage — подпись владельца над зашифрованной записью.
func recordMessage(id, owner string, nonce, ciphertext []byte) []byte {
	msg := []byte("SCREC1\n" + id + "\n" + owner + "\n")
	msg = append(msg, nonce...)
	return append(msg, ciphertext...)
}

func decodeKey(s string) (ed25519.PublicKey, error) {
	raw, err := b64.DecodeString(s)
	if err != nil || len(raw) != ed25519.PublicKeySize {
		return nil, errors.New("bad key")
	}
	return ed25519.PublicKey(raw), nil
}

func decodeExact(s string, size int) ([]byte, error) {
	raw, err := b64.DecodeString(s)
	if err != nil || len(raw) != size {
		return nil, errors.New("bad length")
	}
	return raw, nil
}
