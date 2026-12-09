package main

import (
	"bytes"
	"crypto/ecdh"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"
	"time"

	bolt "go.etcd.io/bbolt"
)

type actor struct {
	pub  [32]byte
	priv ed25519.PrivateKey
	box  *ecdh.PrivateKey
	dev  [32]byte
}

func newActor(dev string) *actor {
	pub, priv, _ := ed25519.GenerateKey(rand.Reader)
	box, _ := ecdh.X25519().GenerateKey(rand.Reader)
	a := &actor{priv: priv, box: box, dev: sha256.Sum256([]byte(dev))}
	copy(a.pub[:], pub)
	return a
}

func (a *actor) boxPub() [32]byte {
	var k [32]byte
	copy(k[:], a.box.PublicKey().Bytes())
	return k
}

func nonce() []byte { b := make([]byte, 16); rand.Read(b); return b }

func (a *actor) tx(t byte, body []byte) []byte {
	w := &W{}
	w.U8(t)
	w.Fixed(a.pub[:])
	w.Bytes(body)
	w.Fixed(ed25519.Sign(a.priv, actorMessage(t, a.pub, body)))
	w.Bytes(nil)
	return w.Out()
}

func testNotary(t *testing.T) (*Notary, *P2PNode, *bolt.DB) {
	db, err := bolt.Open(filepath.Join(t.TempDir(), "n.db"), 0o600, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	id, _ := loadIdentity(filepath.Join(t.TempDir(), "k"))
	n, err := NewNotary(db, id, NotaryConfig{Starter: 10, PublishReward: 5, ConfirmReward: 2, MaxPrice: 20,
		TicketTTL: time.Hour, RefundWindow: 24 * time.Hour, RefundLimit: 2, TicketsPerDay: 5, OpenPasswords: true}, nil)
	if err != nil {
		t.Fatal(err)
	}
	var ygg [16]byte
	ygg[0] = 2
	p, err := NewP2PNode(db, id, ygg, 8080, n.Pub(), 1000)
	if err != nil {
		t.Fatal(err)
	}
	return n, p, db
}

func mustSubmit(t *testing.T, n *Notary, req []byte) *Entry {
	t.Helper()
	raw, err := n.Submit(req)
	if err != nil {
		t.Fatalf("submit: %v", err)
	}
	e, err := ParseEntry(raw, n.Pub())
	if err != nil {
		t.Fatalf("parse entry: %v", err)
	}
	return e
}

func register(t *testing.T, n *Notary, a *actor) {
	w := &W{}
	b := a.boxPub()
	w.Fixed(b[:])
	w.Fixed(a.dev[:])
	w.U8(1)
	w.Bytes(nonce())
	mustSubmit(t, n, a.tx(TxRegister, w.Out()))
}

func accessBody(id [16]byte, buyerBox, publisher [32]byte) []byte {
	w := &W{}
	w.Fixed(id[:])
	w.Fixed(buyerBox[:])
	w.Fixed(publisher[:])
	w.Bytes(nonce())
	return w.Out()
}

// balances пересчитывает балансы только по журналу — как это делает любой узел.
func balances(t *testing.T, n *Notary) map[[32]byte]int64 {
	out := map[[32]byte]int64{}
	var prev [32]byte
	n.db.View(func(tx *bolt.Tx) error {
		return tx.Bucket(bLedger).ForEach(func(_, v []byte) error {
			e, err := ParseEntry(v, n.Pub())
			if err != nil {
				t.Fatalf("ledger entry: %v", err)
			}
			if e.Prev != prev {
				t.Fatalf("hash chain broken at %d", e.Seq)
			}
			prev = sha256.Sum256(v)
			for _, tr := range e.Transfers {
				if !isZero(tr.From[:]) {
					out[tr.From] -= int64(tr.Amount)
				}
				out[tr.To] += int64(tr.Amount)
			}
			return nil
		})
	})
	return out
}

func TestMarketFlow(t *testing.T) {
	n, _, _ := testNotary(t)
	pub, verifier, buyer, buyer2 := newActor("phone-a"), newActor("phone-b"), newActor("phone-c"), newActor("phone-d")
	for _, a := range []*actor{pub, verifier, buyer, buyer2} {
		register(t, n, a)
	}
	var rid [16]byte
	rand.Read(rid[:])

	pb := &W{}
	pb.Fixed(rid[:])
	pb.Fixed(make([]byte, 32))
	pb.U64(1)
	pb.U32(3)
	pb.Bytes(nonce())
	mustSubmit(t, n, pub.tx(TxPublish, pb.Out()))

	// До подтверждения купить нельзя.
	if _, err := n.Submit(buyer.tx(TxPurchase, accessBody(rid, buyer.boxPub(), pub.pub))); err == nil {
		t.Fatal("purchase before confirmation accepted")
	}
	// Публикатор не может проверить сам себя.
	if _, err := n.Submit(pub.tx(TxTicket, accessBody(rid, pub.boxPub(), pub.pub))); err == nil {
		t.Fatal("self verification accepted")
	}
	ticket := mustSubmit(t, n, verifier.tx(TxTicket, accessBody(rid, verifier.boxPub(), pub.pub)))
	// Второй билет на ту же запись не выдаётся.
	if _, err := n.Submit(buyer.tx(TxTicket, accessBody(rid, buyer.boxPub(), pub.pub))); err == nil {
		t.Fatal("second ticket issued")
	}
	cb := &W{}
	cb.Fixed(rid[:])
	cb.U64(ticket.Seq)
	cb.U8(1)
	cb.Bytes(nonce())
	mustSubmit(t, n, verifier.tx(TxConfirm, cb.Out()))
	// Подтверждение только один раз.
	cb2 := &W{}
	cb2.Fixed(rid[:])
	cb2.U64(ticket.Seq)
	cb2.U8(1)
	cb2.Bytes(nonce())
	if _, err := n.Submit(verifier.tx(TxConfirm, cb2.Out())); err == nil {
		t.Fatal("second confirmation accepted")
	}

	purchase := mustSubmit(t, n, buyer.tx(TxPurchase, accessBody(rid, buyer.boxPub(), pub.pub)))
	// Повторная покупка возвращает ту же квитанцию и не списывает баллы.
	again := mustSubmit(t, n, buyer.tx(TxPurchase, accessBody(rid, buyer.boxPub(), pub.pub)))
	if again.Seq != purchase.Seq {
		t.Fatal("double charge")
	}
	mustSubmit(t, n, buyer2.tx(TxPurchase, accessBody(rid, buyer2.boxPub(), pub.pub)))

	rb := &W{}
	rb.U64(purchase.Seq)
	rb.Bytes(nonce())
	mustSubmit(t, n, buyer.tx(TxRefund, rb.Out()))

	bal := balances(t, n)
	// публикатор: 10 старт + 5 награда + 3 + 3 продажи − 3 возврат
	if bal[pub.pub] != 18 || bal[verifier.pub] != 12 || bal[buyer.pub] != 10 || bal[buyer2.pub] != 7 {
		t.Fatalf("balances: pub %d verifier %d buyer %d buyer2 %d", bal[pub.pub], bal[verifier.pub], bal[buyer.pub], bal[buyer2.pub])
	}
}

func TestSameDeviceCannotFarm(t *testing.T) {
	n, _, _ := testNotary(t)
	pub := newActor("phone-a")
	register(t, n, pub)
	// Новый ключ на том же телефоне: стартовых баллов нет, баланс переходит, старый ключ отключён.
	twin := newActor("phone-a")
	register(t, n, twin)
	bal := balances(t, n)
	if bal[pub.pub] != 0 || bal[twin.pub] != 10 {
		t.Fatalf("balances: old %d new %d", bal[pub.pub], bal[twin.pub])
	}
	var rid [16]byte
	rand.Read(rid[:])
	pb := &W{}
	pb.Fixed(rid[:])
	pb.Fixed(make([]byte, 32))
	pb.U64(1)
	pb.U32(1)
	pb.Bytes(nonce())
	mustSubmit(t, n, twin.tx(TxPublish, pb.Out()))
	// Старый ключ того же устройства не может ни проверить, ни что-либо делать.
	if _, err := n.Submit(pub.tx(TxTicket, accessBody(rid, pub.boxPub(), twin.pub))); err == nil {
		t.Fatal("disabled key accepted")
	}
}

func TestShareRelease(t *testing.T) {
	n, p, _ := testNotary(t)
	pub, buyer := newActor("a"), newActor("b")
	register(t, n, pub)
	register(t, n, buyer)
	var rid [16]byte
	rand.Read(rid[:])

	secret := []byte("share-bytes-123")
	wrapped, _ := wrapShare(secret, p.id.BoxPub(), shareInfo(rid, 3))
	sw := &W{}
	sw.Fixed([]byte("SCS1"))
	sw.Fixed(rid[:])
	sw.Fixed(pub.pub[:])
	sw.U8(3)
	sw.U8(2)
	sw.Bytes(wrapped)
	sw.Fixed(ed25519.Sign(pub.priv, sw.Out()))
	share := sw.Out()
	if _, err := ParseShare(share); err != nil {
		t.Fatal(err)
	}
	p.db.Update(func(tx *bolt.Tx) error { return tx.Bucket(bShares).Put(shareKey(rid, pub.pub, 3), share) })

	pb := &W{}
	pb.Fixed(rid[:])
	pb.Fixed(make([]byte, 32))
	pb.U64(1)
	pb.U32(1)
	pb.Bytes(nonce())
	mustSubmit(t, n, pub.tx(TxPublish, pb.Out()))
	ticket := mustSubmit(t, n, buyer.tx(TxTicket, accessBody(rid, buyer.boxPub(), pub.pub)))

	ts := uint64(time.Now().UnixMilli())
	rq := &W{}
	rq.Bytes(ticket.Raw)
	rq.U8(3)
	rq.U64(ts)
	rq.Fixed(ed25519.Sign(buyer.priv, releaseMessage(ticket.Raw, 3, ts)))
	resp := doRaw(t, p, "POST", "/p2p/v1/release", rq.Out())
	got, err := unwrapShare(buyer.box, resp, shareInfo(rid, 3))
	if err != nil || string(got) != string(secret) {
		t.Fatalf("release: %v %q", err, got)
	}
}

func doRaw(t *testing.T, p *P2PNode, method, path string, body []byte) []byte {
	t.Helper()
	mux := http.NewServeMux()
	p.register(mux)
	req := httptest.NewRequest(method, path, bytes.NewReader(body))
	rec := httptest.NewRecorder()
	mux.ServeHTTP(rec, req)
	if rec.Code != 200 {
		t.Fatalf("%s %s: %d %s", method, path, rec.Code, rec.Body.String())
	}
	return rec.Body.Bytes()
}
