package main

// Проверки равнозначности ПК-сервера и телефона: запись со сроком (SCL2), приём записи
// телефона в журнал сервера, админский доступ к общей базе и обход сети на стороне сервера.

import (
	"bytes"
	"crypto/ecdh"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	bolt "go.etcd.io/bbolt"
)

// scl2Entry — запись журнала со сроком: её пишет Rust-ядро телефона (SCL2).
// Подпись нотариуса — тем же ключом сети, что и у сервера.
func scl2Entry(t *testing.T, n *Notary, a *actor, seq uint64, prev [32]byte, term uint64, txType byte, body []byte) []byte {
	t.Helper()
	w := &W{}
	w.Fixed([]byte("SCL2"))
	w.U64(seq)
	w.Fixed(prev[:])
	w.U64(uint64(time.Now().UnixMilli()))
	w.U64(term)
	w.U8(txType)
	w.Fixed(a.pub[:])
	w.Bytes(body)
	w.Fixed(ed25519.Sign(a.priv, actorMessage(txType, a.pub, body)))
	w.UV(0)
	unsigned := w.Out()
	return append(append([]byte(nil), unsigned...), ed25519.Sign(n.id.Sign, unsigned)...)
}

// lastPrev — хеш последней записи журнала: с ним продолжается цепочка.
func lastPrev(t *testing.T, n *Notary) [32]byte {
	t.Helper()
	var prev [32]byte
	n.db.View(func(tx *bolt.Tx) error {
		c := tx.Bucket(bLedger).Cursor()
		for k, v := c.Last(); k != nil; k, v = c.Prev() {
			prev = sha256.Sum256(v)
			break
		}
		return nil
	})
	return prev
}

// TestParseEntrySCL2: сервер читает запись со сроком так же, как запись без срока.
func TestParseEntrySCL2(t *testing.T) {
	n, _, _ := testNotary(t)
	a := newActor("phone")
	raw := scl2Entry(t, n, a, 5, [32]byte{}, 7, TxGrant, []byte("body"))
	e, err := ParseEntry(raw, n.Pub())
	if err != nil {
		t.Fatalf("разбор SCL2: %v", err)
	}
	if e.Term != 7 || e.Seq != 5 || e.Type != TxGrant {
		t.Fatalf("поля записи: term=%d seq=%d type=%d", e.Term, e.Seq, e.Type)
	}
	// Запись без срока (SCL1) читается как раньше: срок 0.
	rw := &W{}
	box := a.boxPub()
	rw.Fixed(box[:])
	rw.Fixed(a.dev[:])
	rw.U8(1)
	rw.Bytes(nonce())
	e2, err := ParseEntry(mustSubmit(t, n, a.tx(TxRegister, rw.Out())).Raw, n.Pub())
	if err != nil {
		t.Fatalf("разбор SCL1: %v", err)
	}
	if e2.Term != 0 {
		t.Fatalf("срок записи без срока: %d", e2.Term)
	}
}

// TestMergeExternalEntry: запись, подписанная телефоном-нотариусом, встраивается в журнал
// сервера — цепочка цела, состояние применено, запись отдаётся всем.
func TestMergeExternalEntry(t *testing.T) {
	n, _, _ := testNotary(t)
	pub := newActor("phone-a")
	register(t, n, pub)

	phone := newActor("phone-b")
	w := &W{}
	b := phone.boxPub()
	w.Fixed(b[:])
	w.Fixed(phone.dev[:])
	w.U8(1)
	w.Bytes(nonce())
	raw := scl2Entry(t, n, phone, 2, lastPrev(t, n), 3, TxRegister, w.Out())

	rec := httptest.NewRecorder()
	n.handleEntry(rec, httptest.NewRequest("PUT", "/n/v1/entry", bytes.NewReader(raw)))
	if rec.Code != http.StatusOK {
		t.Fatalf("приём записи телефона: %d %s", rec.Code, rec.Body.String())
	}
	// Цепочка цела: balances проверяет связь каждой записи с предыдущей.
	balances(t, n)
	if !n.IsActive(phone.pub) {
		t.Fatal("состояние не применено: телефон не зарегистрирован")
	}
	// Запись отдаётся всем узлам сети.
	lrec := httptest.NewRecorder()
	n.handleLedger(lrec, httptest.NewRequest("GET", "/n/v1/ledger?from=1", nil))
	r := NewR(lrec.Body.Bytes())
	if n := r.UV(); n != 2 {
		t.Fatalf("в журнале записей: %d", n)
	}
}

// TestMergeRejectsFork: запись, не продолжающая журнал, не принимается.
func TestMergeRejectsFork(t *testing.T) {
	n, _, _ := testNotary(t)
	register(t, n, newActor("phone-a"))
	phone := newActor("phone-b")
	raw := scl2Entry(t, n, phone, 2, [32]byte{1, 2, 3}, 1, TxRegister, []byte("x"))
	rec := httptest.NewRecorder()
	n.handleEntry(rec, httptest.NewRequest("PUT", "/n/v1/entry", bytes.NewReader(raw)))
	if rec.Code != http.StatusConflict {
		t.Fatalf("запись не продолжает журнал: %d %s", rec.Code, rec.Body.String())
	}
}

// TestAdminAPI: администратор видит общую базу, посторонний — нет.
func TestAdminAPI(t *testing.T) {
	n, p, _ := testNotary(t)
	pub, priv, _ := ed25519.GenerateKey(rand.Reader)
	var k [32]byte
	copy(k[:], pub)
	n.admins = map[[32]byte]bool{k: true}
	s := &server{notary: n, p2p: p, seen: map[string]time.Time{}}
	mux := http.NewServeMux()
	s.registerAdmin(mux)
	h := mux

	admin := testUser{pub: pub, priv: priv, key: b64.EncodeToString(pub)}
	code, _ := admin.do(t, h, "GET", "/p2p/v1/admin/stats", nil)
	if code != http.StatusOK {
		t.Fatalf("статистика администратора: %d", code)
	}
	stranger := newTestUser()
	if code, _ := stranger.do(t, h, "GET", "/p2p/v1/admin/stats", nil); code != http.StatusForbidden {
		t.Fatalf("посторонний ключ: %d", code)
	}
	if code, _ := stranger.do(t, h, "GET", "/p2p/v1/admin/records", nil); code != http.StatusForbidden {
		t.Fatalf("посторонний клюк к записям: %d", code)
	}
}

// TestCrawlerTakesBlocksFromPeer: сервер сам обходит узлы и забирает у них объекты.
func TestCrawlerTakesBlocksFromPeer(t *testing.T) {
	_, p, _ := testNotary(t)
	p.allow = func([32]byte) bool { return true }
	a := newActor("peer")
	signer := &ServerIdentity{Sign: a.priv, Box: a.box}
	libPriv, _ := ecdh.X25519().GenerateKey(rand.Reader)
	var libBox [32]byte
	copy(libBox[:], libPriv.PublicKey().Bytes())
	var id [16]byte
	id[0] = 9
	obj, err := BuildLibObject(signer, id, 1, 1, libBox, []byte("{}"))
	if err != nil {
		t.Fatal(err)
	}
	cid := sha256.Sum256(obj)
	blockAvailable := false
	peer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == "/p2p/v1/index":
			out := &W{}
			out.UV(1)
			out.Fixed(id[:])
			out.Fixed(cid[:])
			out.U64(1)
			w.Write(out.Out())
		case strings.HasPrefix(r.URL.Path, "/p2p/v1/block/"):
			if !blockAvailable {
				w.WriteHeader(http.StatusNotFound)
				return
			}
			_, _ = w.Write(obj)
		case r.URL.Path == "/p2p/v1/announce":
			w.WriteHeader(http.StatusNoContent)
		case r.URL.Path == "/p2p/v1/block" && r.Method == http.MethodPut:
			w.WriteHeader(http.StatusNoContent)
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer peer.Close()

	c := NewCrawler(p, "", time.Minute)
	if err := c.crawlPeer(peer.URL); err != nil {
		t.Fatalf("обход узла: %v", err)
	}
	if c.cursor(c.pull, peer.URL) != 0 {
		t.Fatal("курсор pull сдвинулся, хотя блок не был получен")
	}
	blockAvailable = true
	if err := c.crawlPeer(peer.URL); err != nil {
		t.Fatalf("повторный обход узла: %v", err)
	}
	if !p.HasVersion(id, 1) {
		t.Fatal("объект соседа не сохранён")
	}
	if c.cursor(c.pull, peer.URL) == 0 {
		t.Fatal("курсор pull не сдвинулся после успешной загрузки")
	}
}
