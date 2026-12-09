package main

import (
	"crypto/ecdh"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
	"time"

	bolt "go.etcd.io/bbolt"
)

// TestP2PInteropWithAndroid читает векторы приложения (P2pTest.interopWithGo) и пишет свои для него.
func TestP2PInteropWithAndroid(t *testing.T) {
	raw, err := os.ReadFile("../app/build/p2p-vector.json")
	if err != nil {
		t.Skip("нет вектора: запустите ./gradlew testDebugUnitTest")
	}
	var v map[string]string
	if err := json.Unmarshal(raw, &v); err != nil {
		t.Fatal(err)
	}
	hx := func(k string) []byte {
		b, err := hex.DecodeString(v[k])
		if err != nil {
			t.Fatalf("%s: %v", k, err)
		}
		return b
	}
	rec, err := ParseRecord(hx("record"))
	if err != nil {
		t.Fatalf("record from Android: %v", err)
	}
	if rec.SSID != "HomeNet" || rec.Version != 42 || rec.Lat != 1 || rec.Lon != -2 || len(rec.Guardians) != 1 {
		t.Fatalf("record fields: %+v", rec)
	}
	share, err := ParseShare(hx("share"))
	if err != nil {
		t.Fatalf("share from Android: %v", err)
	}
	gpriv, _ := ecdh.X25519().NewPrivateKey(hx("guardianBoxPriv"))
	plain, err := unwrapShare(gpriv, share.Wrapped, shareInfo(share.RecordID, share.Index))
	if err != nil || hex.EncodeToString(plain) != "090807" {
		t.Fatalf("unwrap share from Android: %v %x", err, plain)
	}
	if _, err := ParseNodeRec(hx("node"), time.Now()); err != nil {
		t.Fatalf("node record from Android: %v", err)
	}

	// Заявка из приложения исполняется нотариусом (в режиме без аттестации).
	n, _, _ := testNotary(t)
	n.cfg.Attestation = false
	treq := NewR(hx("tx"))
	treq.U8()
	var actorKey [32]byte
	copy(actorKey[:], treq.Fixed(32))
	// регистрируем этого участника напрямую, чтобы проверить подпись PUBLISH
	n.db.Update(func(tx *bolt.Tx) error {
		return putJ(tx.Bucket(bAccounts), actorKey[:], &Account{Device: "x"})
	})
	if _, err := n.Submit(hx("tx")); err != nil {
		t.Fatalf("publish tx from Android: %v", err)
	}

	// Обратное направление: запись журнала и доля, завёрнутая для ключа из приложения.
	recipient, _ := ecdh.X25519().GenerateKey(rand.Reader)
	var box [32]byte
	copy(box[:], recipient.PublicKey().Bytes())
	alice := newActor("go-device")
	w := &W{}
	b := alice.boxPub()
	w.Fixed(b[:])
	w.Fixed(alice.dev[:])
	w.U8(1)
	w.Bytes(nonce())
	entry, err := n.Submit(alice.tx(TxRegister, w.Out()))
	if err != nil {
		t.Fatal(err)
	}
	var rid [16]byte
	rand.Read(rid[:])
	wrapped, _ := wrapShare([]byte("from go"), box, shareInfo(rid, 2))
	out, _ := json.Marshal(map[string]string{
		"entry": hex.EncodeToString(entry), "notary": hex.EncodeToString(n.Pub()),
		"recipientBoxPriv": hex.EncodeToString(recipient.Bytes()), "wrapped": hex.EncodeToString(wrapped),
		"recordId": hex.EncodeToString(rid[:]),
	})
	if err := os.WriteFile(filepath.Join("..", "app", "build", "go-vector.json"), out, 0o644); err != nil {
		t.Fatal(err)
	}
}

// TestWriteLedgerVector пишет журнал рыночного сценария: приложение должно пересчитать те же балансы.
func TestWriteLedgerVector(t *testing.T) {
	if _, err := os.Stat("../app/build"); err != nil {
		t.Skip("нет каталога app/build")
	}
	n, _, _ := testNotary(t)
	pub, verifier, buyer := newActor("a"), newActor("b"), newActor("c")
	for _, a := range []*actor{pub, verifier, buyer} {
		register(t, n, a)
	}
	var rid [16]byte
	rand.Read(rid[:])
	pb := &W{}
	pb.Fixed(rid[:])
	pb.Fixed(make([]byte, 32))
	pb.U64(1)
	pb.U32(4)
	pb.Bytes(nonce())
	mustSubmit(t, n, pub.tx(TxPublish, pb.Out()))
	ticket := mustSubmit(t, n, verifier.tx(TxTicket, accessBody(rid, verifier.boxPub(), pub.pub)))
	cb := &W{}
	cb.Fixed(rid[:])
	cb.U64(ticket.Seq)
	cb.U8(1)
	cb.Bytes(nonce())
	mustSubmit(t, n, verifier.tx(TxConfirm, cb.Out()))
	p := mustSubmit(t, n, buyer.tx(TxPurchase, accessBody(rid, buyer.boxPub(), pub.pub)))
	rb := &W{}
	rb.U64(p.Seq)
	rb.Bytes(nonce())
	mustSubmit(t, n, buyer.tx(TxRefund, rb.Out()))

	var entries []string
	n.db.View(func(tx *bolt.Tx) error {
		return tx.Bucket(bLedger).ForEach(func(_, v []byte) error {
			entries = append(entries, hex.EncodeToString(v))
			return nil
		})
	})
	bal := balances(t, n)
	out, _ := json.Marshal(map[string]any{
		"notary": hex.EncodeToString(n.Pub()), "entries": entries, "record": hex.EncodeToString(rid[:]),
		"pub": hex.EncodeToString(pub.pub[:]), "verifier": hex.EncodeToString(verifier.pub[:]), "buyer": hex.EncodeToString(buyer.pub[:]),
		"balPub": bal[pub.pub], "balVerifier": bal[verifier.pub], "balBuyer": bal[buyer.pub],
	})
	if err := os.WriteFile(filepath.Join("..", "app", "build", "go-ledger.json"), out, 0o644); err != nil {
		t.Fatal(err)
	}
}
