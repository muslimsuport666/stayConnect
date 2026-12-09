package main

import (
	"bytes"
	"crypto/ed25519"
	"crypto/rand"
	"io"
	"net/http"
	"net/url"
	"os"
	"testing"
	"time"
)

// TestE2EOverYggdrasil гоняет сценарий через настоящий узел Yggdrasil:
// SC_E2E_URL=http://[200:…]:8080 SC_E2E_SOCKS=127.0.0.1:17711 (сервер с SC_ATTESTATION=off).
func TestE2EOverYggdrasil(t *testing.T) {
	base, socks := os.Getenv("SC_E2E_URL"), os.Getenv("SC_E2E_SOCKS")
	if base == "" {
		t.Skip("SC_E2E_URL не задан")
	}
	proxy, _ := url.Parse("socks5://" + socks)
	hc := &http.Client{Transport: &http.Transport{Proxy: http.ProxyURL(proxy)}, Timeout: 30 * time.Second}
	call := func(method, path string, body []byte) []byte {
		t.Helper()
		req, _ := http.NewRequest(method, base+path, bytes.NewReader(body))
		resp, err := hc.Do(req)
		if err != nil {
			t.Fatalf("%s %s: %v", method, path, err)
		}
		defer resp.Body.Close()
		b, _ := io.ReadAll(resp.Body)
		if resp.StatusCode >= 300 {
			t.Fatalf("%s %s: %d %s", method, path, resp.StatusCode, b)
		}
		return b
	}
	info := NewR(call("GET", "/n/v1/info", nil))
	notaryPub := ed25519.PublicKey(info.Fixed(32))
	node, err := ParseNodeRec(call("GET", "/p2p/v1/node", nil), time.Now())
	if err != nil {
		t.Fatal(err)
	}
	submit := func(req []byte) *Entry {
		e, err := ParseEntry(call("POST", "/n/v1/tx", req), notaryPub)
		if err != nil {
			t.Fatal(err)
		}
		return e
	}
	pub, buyer := newActor("e2e-pub-"+time.Now().String()), newActor("e2e-buyer-"+time.Now().String())
	for _, a := range []*actor{pub, buyer} {
		w := &W{}
		b := a.boxPub()
		w.Fixed(b[:])
		w.Fixed(a.dev[:])
		w.U8(1)
		w.Bytes(nonce())
		submit(a.tx(TxRegister, w.Out()))
	}
	var rid [16]byte
	rand.Read(rid[:])
	// Блок записи: подписан публикатором, хранитель — сервер (доля 1 из 1).
	rw := &W{}
	rw.Fixed([]byte("SCR1"))
	rw.Fixed(rid[:])
	rw.U64(1)
	rw.Fixed(pub.pub[:])
	rw.U8(0)
	rw.U8(0)
	rw.Str("E2E-Net")
	rw.Bytes(nil)
	rw.I32(0)
	rw.I32(0)
	rw.U8(0)
	rw.U64(0)
	rw.U32(1)
	rw.U8(1)
	rw.UV(1)
	rw.Fixed(node.Sign[:])
	rw.Fixed(node.Box[:])
	rw.Fixed(node.Ygg[:])
	rw.U8(1)
	rw.Bytes(make([]byte, 12))
	rw.Bytes([]byte("ciphertext-placeholder"))
	rw.Fixed(ed25519.Sign(pub.priv, rw.Out()))
	block := rw.Out()
	call("PUT", "/p2p/v1/block", block)
	rec, _ := ParseRecord(block)

	secret := []byte("key-share")
	wrapped, _ := wrapShare(secret, node.Box, shareInfo(rid, 1))
	sw := &W{}
	sw.Fixed([]byte("SCS1"))
	sw.Fixed(rid[:])
	sw.Fixed(pub.pub[:])
	sw.U8(1)
	sw.U8(1)
	sw.Bytes(wrapped)
	sw.Fixed(ed25519.Sign(pub.priv, sw.Out()))
	call("PUT", "/p2p/v1/share", sw.Out())

	pb := &W{}
	pb.Fixed(rid[:])
	pb.Fixed(rec.CID[:])
	pb.U64(1)
	pb.U32(1)
	pb.Bytes(nonce())
	submit(pub.tx(TxPublish, pb.Out()))
	ticket := submit(buyer.tx(TxTicket, accessBody(rid, buyer.boxPub(), pub.pub)))

	ts := uint64(time.Now().UnixMilli())
	rq := &W{}
	rq.Bytes(ticket.Raw)
	rq.U8(1)
	rq.U64(ts)
	rq.Fixed(ed25519.Sign(buyer.priv, releaseMessage(ticket.Raw, 1, ts)))
	got, err := unwrapShare(buyer.box, call("POST", "/p2p/v1/release", rq.Out()), shareInfo(rid, 1))
	if err != nil || string(got) != string(secret) {
		t.Fatalf("release over Yggdrasil: %v %q", err, got)
	}
	idx := NewR(call("GET", "/p2p/v1/index?since=0", nil))
	if idx.UV() == 0 {
		t.Fatal("block is not in the index")
	}
	if len(call("GET", "/n/v1/ledger?from=1", nil)) < 100 {
		t.Fatal("ledger is empty")
	}
	t.Logf("через Yggdrasil: регистрация, блок, доля, публикация, билет и выдача доли — ок")
}
