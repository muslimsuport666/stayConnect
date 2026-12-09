package main

import (
	"crypto/ed25519"
	"encoding/json"
	"os"
	"testing"
)

// TestInteropWithAndroid проверяет подписи, сделанные кодом приложения (CryptoTest.writeInteropVector).
func TestInteropWithAndroid(t *testing.T) {
	raw, err := os.ReadFile("../app/build/interop-vector.json")
	if err != nil {
		t.Skip("нет вектора: запустите ./gradlew testDebugUnitTest")
	}
	var v struct {
		Key, Nonce, Body, ReqSig, RecID, RecNonce, RecCt, RecSig string
		Ts                                                       int64
	}
	if err := json.Unmarshal(raw, &v); err != nil {
		t.Fatal(err)
	}
	pub, err := decodeKey(v.Key)
	if err != nil {
		t.Fatal(err)
	}
	body, _ := b64.DecodeString(v.Body)
	sig, _ := b64.DecodeString(v.ReqSig)
	if !ed25519.Verify(pub, requestMessage("PUT", "/v1/records/abc-12345?x=1", v.Ts, v.Nonce, body), sig) {
		t.Fatal("request signature from Android is not accepted")
	}
	n, _ := b64.DecodeString(v.RecNonce)
	ct, _ := b64.DecodeString(v.RecCt)
	rs, _ := b64.DecodeString(v.RecSig)
	if !ed25519.Verify(pub, recordMessage(v.RecID, v.Key, n, ct), rs) {
		t.Fatal("record signature from Android is not accepted")
	}
}
