package main

import (
	"bytes"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strconv"
	"testing"
	"time"
)

type testUser struct {
	pub  ed25519.PublicKey
	priv ed25519.PrivateKey
	key  string
}

func newTestUser() testUser {
	pub, priv, _ := ed25519.GenerateKey(rand.Reader)
	return testUser{pub, priv, b64.EncodeToString(pub)}
}

func (u testUser) do(t *testing.T, h http.Handler, method, uri string, body any) (int, map[string]any) {
	t.Helper()
	var raw []byte
	if body != nil {
		raw, _ = json.Marshal(body)
	}
	ts := time.Now().UnixMilli()
	req := httptest.NewRequest(method, uri, bytes.NewReader(raw))
	req.Header.Set("X-SC-Key", u.key)
	req.Header.Set("X-SC-Time", strconv.FormatInt(ts, 10))
	nonce := b64.EncodeToString(randBytes(16))
	req.Header.Set("X-SC-Nonce", nonce)
	req.Header.Set("X-SC-Sig", b64.EncodeToString(ed25519.Sign(u.priv, requestMessage(method, uri, ts, nonce, raw))))
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	var out map[string]any
	json.Unmarshal(rec.Body.Bytes(), &out)
	return rec.Code, out
}

func TestReplayRejected(t *testing.T) {
	st, _ := openStore(filepath.Join(t.TempDir(), "t.db"))
	defer st.Close()
	h := newServer(st, newExtractor("", "", nil, 1, 1), "").routes()
	u := newTestUser()
	ts := time.Now().UnixMilli()
	raw := []byte(`{"boxKey":"` + b64.EncodeToString(make([]byte, 32)) + `"}`)
	nonce := b64.EncodeToString(randBytes(16))
	sig := b64.EncodeToString(ed25519.Sign(u.priv, requestMessage("POST", "/v1/extract", ts, nonce, raw)))
	send := func() int {
		req := httptest.NewRequest("POST", "/v1/extract", bytes.NewReader(raw))
		req.Header.Set("X-SC-Key", u.key)
		req.Header.Set("X-SC-Time", strconv.FormatInt(ts, 10))
		req.Header.Set("X-SC-Nonce", nonce)
		req.Header.Set("X-SC-Sig", sig)
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		return rec.Code
	}
	if send() != 403 || send() != 401 { // не участник сети; повтор той же подписи — отказ
		t.Fatal("replay was not rejected")
	}
}

func TestParseModelOutput(t *testing.T) {
	res, err := parseModelOutput("```json\n{\"is_router_label\":true,\"networks\":[{\"ssid\":\"TP-Link_1A2B\",\"password\":\"12345678\",\"security\":\"UNKNOWN\",\"bssid\":\"aa-bb-cc-dd-ee-ff\",\"band\":\"2.4\",\"confidence\":0.9},{\"ssid\":\"\",\"password\":null,\"security\":\"OPEN\",\"bssid\":null,\"band\":null,\"confidence\":0}]}\n```", "m")
	if err != nil || len(res.Networks) != 1 {
		t.Fatalf("%v %+v", err, res)
	}
	n := res.Networks[0]
	if n.Security != "WPA" || *n.BSSID != "AA:BB:CC:DD:EE:FF" {
		t.Fatalf("%+v", n)
	}
}

func randBytes(n int) []byte {
	b := make([]byte, n)
	rand.Read(b)
	return b
}

func TestPickModelsOnlyAllowed(t *testing.T) {
	e := newExtractor("k", "", []string{"a/one", "b/two", "c/three"}, 1, 1)
	if got := e.pickModels("b/two"); got[0] != "b/two" || len(got) != 3 {
		t.Fatalf("allowed model not preferred: %v", got)
	}
	if got := e.pickModels("evil/expensive"); got[0] != "a/one" {
		t.Fatalf("unknown model accepted: %v", got)
	}
}
