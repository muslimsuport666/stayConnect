package main

import (
	"crypto/ecdh"
	"crypto/rand"
	"encoding/hex"
	"net/http/httptest"
	"strconv"
	"testing"
	"time"

	bolt "go.etcd.io/bbolt"
)

// indexSince — что сервер отдаёт по запросу «что нового после since».
func indexSince(t *testing.T, p *P2PNode, since int64) []string {
	t.Helper()
	req := httptest.NewRequest("GET", "/p2p/v1/index?since="+strconv.FormatInt(since, 10), nil)
	rec := httptest.NewRecorder()
	p.handleIndex(rec, req)
	r := NewR(rec.Body.Bytes())
	n := r.UV()
	out := make([]string, 0, n)
	for i := uint64(0); i < n; i++ {
		item := r.Fixed(56) // id(16) ‖ cid(32) ‖ version(8)
		out = append(out, hex.EncodeToString(item[:16]))
	}
	return out
}

// storeLib кладёт объект базы знаний с заданным временем сохранения.
func storeLib(t *testing.T, p *P2PNode, signer *ServerIdentity, box [32]byte, id [16]byte, version uint64, at int64) {
	t.Helper()
	prev := p.now
	p.now = func() time.Time { return time.UnixMilli(at) }
	defer func() { p.now = prev }()
	obj, err := BuildLibObject(signer, id, version, 1, box, []byte("{}"))
	if err != nil {
		t.Fatal(err)
	}
	if err := p.StoreBlock(obj); err != nil {
		t.Fatal(err)
	}
}

// TestIndexByTime: выборка «что нового» отдаёт ровно записи, сохранённые позже since.
func TestIndexByTime(t *testing.T) {
	_, p, _ := testNotary(t)
	p.allow = func([32]byte) bool { return true }
	a := newActor("m")
	signer := &ServerIdentity{Sign: a.priv, Box: a.box}
	libPriv, _ := ecdh.X25519().GenerateKey(rand.Reader)
	var libBox [32]byte
	copy(libBox[:], libPriv.PublicKey().Bytes())

	base := time.Now().UnixMilli() - 10000
	var ids [3][16]byte
	for i := 0; i < 3; i++ {
		ids[i][0] = byte(i + 1)
		storeLib(t, p, signer, libBox, ids[i], 1, base+int64(i)*1000)
	}

	// Отдаются записи строго новее since — так же, как раньше (storedAt > since).
	if got := indexSince(t, p, base+2000); len(got) != 0 {
		t.Fatalf("после всех записей: %v", got)
	}
	got := indexSince(t, p, base)
	if len(got) != 2 {
		t.Fatalf("после %d: %d записей %v", base, len(got), got)
	}
	got = indexSince(t, p, base+1000)
	if len(got) != 1 {
		t.Fatalf("после %d: %d записей %v", base+1000, len(got), got)
	}
	if got[0] != hex.EncodeToString(ids[2][:]) {
		t.Fatalf("после %d: %v", base+1000, got)
	}
	// Запись, сохранённая ровно в since, не попадает в выборку.
	got = indexSince(t, p, base-1)
	if len(got) != 3 {
		t.Fatalf("после %d: %d записей %v", base-1, len(got), got)
	}

	// Новая версия той же записи заменяет старую и в индексе по времени.
	storeLib(t, p, signer, libBox, ids[0], 2, base+5000)
	got = indexSince(t, p, base-1)
	count := 0
	for _, id := range got {
		if id == hex.EncodeToString(ids[0][:]) {
			count++
		}
	}
	if count != 1 {
		t.Fatalf("новая версия не заменила старую: %v", got)
	}
}

// TestIndexRebuildForOldDB: база, созданная до появления индекса по времени, пересобирается при старте.
func TestIndexRebuildForOldDB(t *testing.T) {
	n, p, db := testNotary(t)
	p.allow = func([32]byte) bool { return true }
	a := newActor("m")
	signer := &ServerIdentity{Sign: a.priv, Box: a.box}
	libPriv, _ := ecdh.X25519().GenerateKey(rand.Reader)
	var libBox [32]byte
	copy(libBox[:], libPriv.PublicKey().Bytes())

	var id [16]byte
	id[0] = 9
	storeLib(t, p, signer, libBox, id, 1, time.Now().UnixMilli()-1000)

	// Убираем индекс по времени — как в базе, созданной раньше.
	if err := db.Update(func(tx *bolt.Tx) error { return tx.DeleteBucket(bIndexTime) }); err != nil {
		t.Fatal(err)
	}
	p2, err := NewP2PNode(db, p.id, p.ygg, p.port, n.Pub(), 1000)
	if err != nil {
		t.Fatal(err)
	}
	got := indexSince(t, p2, 0)
	if len(got) != 1 || got[0] != hex.EncodeToString(id[:]) {
		t.Fatalf("после пересборки индекса: %v", got)
	}
}

// TestPeersWithoutResign: список соседей собирается по времени, объявления не перепроверяются.
func TestPeersWithoutResign(t *testing.T) {
	_, p, _ := testNotary(t)
	for i := 0; i < 3; i++ {
		other, _ := loadIdentity(t.TempDir() + "/o.key")
		var ygg [16]byte
		ygg[0] = 2
		ygg[15] = byte(i + 1)
		rec := EncodeNodeRec(other.Sign, other.BoxPub(), ygg, uint16(9000+i), NodeFlagPersistent, uint64(time.Now().UnixMilli()+int64(i)))
		if err := p.StorePeer(rec); err != nil {
			t.Fatal(err)
		}
	}
	req := httptest.NewRequest("GET", "/p2p/v1/peers", nil)
	rec := httptest.NewRecorder()
	p.handlePeers(rec, req)
	r := NewR(rec.Body.Bytes())
	n := r.UV()
	if n != 4 { // три соседа и сам узел
		t.Fatalf("соседей: %d", n)
	}
}
