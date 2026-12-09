package main

import (
	"bytes"
	"crypto/ecdh"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/json"
	"net/http/httptest"
	"testing"
	"time"

	bolt "go.etcd.io/bbolt"
)

// group — ключ группы администраторов в тестах.
type group struct {
	seed []byte // 64: Ed25519 seed ‖ X25519
	a    *actor
}

func newGroup() *group {
	seed := make([]byte, 64)
	rand.Read(seed)
	priv := ed25519.NewKeyFromSeed(seed[:32])
	box, _ := ecdh.X25519().NewPrivateKey(seed[32:])
	a := &actor{priv: priv, box: box}
	copy(a.pub[:], priv.Public().(ed25519.PublicKey))
	return &group{seed, a}
}

func adminKeysBody(t *testing.T, epoch uint32, g *group, members []*actor, creator *actor) []byte {
	w := &W{}
	w.U32(epoch)
	w.Fixed(g.a.pub[:])
	box := g.a.boxPub()
	w.Fixed(box[:])
	w.UV(uint64(len(members)))
	for _, m := range members {
		info := append([]byte("SCADM1"), byte(epoch>>24), byte(epoch>>16), byte(epoch>>8), byte(epoch))
		env, err := wrapShare(g.seed, m.boxPub(), info)
		if err != nil {
			t.Fatal(err)
		}
		w.Bytes(env)
	}
	w.Bytes([]byte("vault"))
	w.Bytes(nonce())
	if creator != nil {
		p := append(append([]byte(nil), creator.pub[:]...), ed25519.Sign(creator.priv, genesisMessage(g.a.pub, box))...)
		w.Bytes(p)
	} else {
		w.Bytes(nil)
	}
	return w.Out()
}

func libKeysBody(epoch uint32, libBox [32]byte) []byte {
	w := &W{}
	w.U32(epoch)
	w.Fixed(libBox[:])
	w.UV(0)
	w.Bytes([]byte("vault"))
	w.Bytes(nonce())
	return w.Out()
}

func TestAdminGroupHidesWhoDidIt(t *testing.T) {
	n, _, _ := testNotary(t)
	root, helper, user, outsider := newActor("r"), newActor("h"), newActor("u"), newActor("o")
	n.admins = map[[32]byte]bool{root.pub: true}
	for _, a := range []*actor{root, helper, user, outsider} {
		register(t, n, a)
	}
	g := newGroup()
	// Создать группу может только ключ из SC_ADMIN_KEYS и только подписав её собственным ключом.
	if _, err := n.Submit(g.a.tx(TxAdminKeys, adminKeysBody(t, 1, g, []*actor{root}, outsider))); err == nil {
		t.Fatal("outsider created the admin group")
	}
	if _, err := n.Submit(root.tx(TxAdminKeys, adminKeysBody(t, 1, g, []*actor{root}, root))); err == nil {
		t.Fatal("group not signed by its own key")
	}
	mustSubmit(t, n, g.a.tx(TxAdminKeys, adminKeysBody(t, 1, g, []*actor{root, helper}, root)))

	// Начисление — только ключом группы; в журнале автор — группа, а не конкретный администратор.
	if _, err := n.Submit(root.tx(TxGrant, grantBody(user.pub, 5, ""))); err == nil {
		t.Fatal("individual admin granted after the group was created")
	}
	e := mustSubmit(t, n, g.a.tx(TxGrant, grantBody(user.pub, 5, "")))
	if e.Actor != g.a.pub {
		t.Fatal("grant actor is not the group")
	}
	if _, err := n.Submit(root.tx(TxAdmin, adminBody(user.pub, true))); err == nil {
		t.Fatal("legacy admin appointment accepted")
	}
	// Смена состава: новая эпоха подписана старым ключом группы; старый ключ после этого недействителен.
	g2 := newGroup()
	mustSubmit(t, n, g.a.tx(TxAdminKeys, adminKeysBody(t, 2, g2, []*actor{root, user}, nil)))
	if _, err := n.Submit(g.a.tx(TxGrant, grantBody(user.pub, 5, ""))); err == nil {
		t.Fatal("old group key still works")
	}
	if _, err := n.Submit(g2.a.tx(TxAdminKeys, adminKeysBody(t, 2, newGroup(), []*actor{root}, nil))); err == nil {
		t.Fatal("epoch did not increase")
	}
	mustSubmit(t, n, g2.a.tx(TxGrant, grantBody(user.pub, 1, "")))
	// Состав администрации не публикуется.
	rec := httptest.NewRecorder()
	n.handleInfo(rec, httptest.NewRequest("GET", "/n/v1/info", nil))
	r := NewR(rec.Body.Bytes())
	r.Fixed(32 + 6*4 + 1)
	for i := r.UV(); i > 0; i-- {
		r.Str(256)
	}
	if r.UV() != 0 {
		t.Fatal("info lists admins after the group was created")
	}
	// Ключ базы знаний и список нотариусов — только ключом группы, эпохи по порядку.
	lib := newActor("lib").boxPub()
	if _, err := n.Submit(root.tx(TxLibKeys, libKeysBody(1, lib))); err == nil {
		t.Fatal("library keys from a non-group key")
	}
	if _, err := n.Submit(g2.a.tx(TxLibKeys, libKeysBody(2, lib))); err == nil {
		t.Fatal("library epoch skipped")
	}
	mustSubmit(t, n, g2.a.tx(TxLibKeys, libKeysBody(1, lib)))
	if l, ok := n.Lib(); !ok || l.Epoch != 1 || l.Box != hexKey(lib) {
		t.Fatalf("lib state: %+v", l)
	}
}

func notaryNodesBody(nodes ...NodeSelf) []byte {
	w := &W{}
	w.UV(uint64(len(nodes)))
	for _, nn := range nodes {
		w.Str(nn.ID)
		w.Str(nn.HTTP)
		w.Str(nn.Raft)
		k, _ := libIDHex(nn.Sign)
		w.Fixed(k[:])
	}
	w.Bytes(nonce())
	return w.Out()
}

func libIDHex(h string) ([32]byte, bool) {
	var k [32]byte
	b := make([]byte, 0, 32)
	for i := 0; i+1 < len(h); i += 2 {
		var x byte
		for _, c := range h[i : i+2] {
			x <<= 4
			switch {
			case c >= '0' && c <= '9':
				x |= byte(c - '0')
			case c >= 'a' && c <= 'f':
				x |= byte(c-'a') + 10
			}
		}
		b = append(b, x)
	}
	copy(k[:], b)
	return k, len(b) == 32
}

func TestNotaryKeyHandoff(t *testing.T) {
	n, _, _ := testNotary(t)
	root := newActor("r")
	n.admins = map[[32]byte]bool{root.pub: true}
	register(t, n, root)
	g := newGroup()
	mustSubmit(t, n, g.a.tx(TxAdminKeys, adminKeysBody(t, 1, g, []*actor{root}, root)))

	nodeKey, _ := loadIdentity(t.TempDir() + "/node.key")
	other, _ := loadIdentity(t.TempDir() + "/other.key")
	ask := func(id *ServerIdentity) *httptest.ResponseRecorder {
		w := &W{}
		s, b := id.SignPub(), id.BoxPub()
		ts := uint64(time.Now().UnixMilli())
		w.Fixed(s[:])
		w.Fixed(b[:])
		w.U64(ts)
		w.Fixed(ed25519.Sign(id.Sign, notaryKeyMessage(b, ts)))
		rec := httptest.NewRecorder()
		n.handleNotaryKey(rec, httptest.NewRequest("POST", "/n/v1/notary-key", bytes.NewReader(w.Out())))
		return rec
	}
	if ask(nodeKey).Code != 403 {
		t.Fatal("key handed to a node outside the list")
	}
	if _, err := n.Submit(root.tx(TxNotaryNodes, notaryNodesBody(NodeSelf{ID: "srv2", HTTP: "http://x", Raft: "x:1", Sign: hexKey(nodeKey.SignPub())}))); err == nil {
		t.Fatal("notary list changed by a non-group key")
	}
	mustSubmit(t, n, g.a.tx(TxNotaryNodes, notaryNodesBody(NodeSelf{ID: "srv2", HTTP: "http://x", Raft: "x:1", Sign: hexKey(nodeKey.SignPub())})))
	if got := n.NotaryNodes(); len(got) != 1 || got[0].ID != "srv2" {
		t.Fatalf("notary nodes: %+v", got)
	}
	rec := ask(nodeKey)
	seed, err := unwrapShare(nodeKey.Box, rec.Body.Bytes(), []byte("SCNK1"))
	if rec.Code != 200 || err != nil || !bytes.Equal(seed[:32], n.id.Sign.Seed()) {
		t.Fatalf("handoff: %d %v", rec.Code, err)
	}
	if ask(other).Code != 403 {
		t.Fatal("key handed to another node")
	}
	if !n.isNotaryNode(nodeKey.SignPub()) {
		t.Fatal("isNotaryNode")
	}
}

func TestObjectsReplicateOnlyFromParticipants(t *testing.T) {
	n, p, _ := testNotary(t)
	member := newActor("m")
	register(t, n, member)
	p.allow = n.IsActive
	signer := &ServerIdentity{Sign: member.priv, Box: member.box}
	stranger, _ := loadIdentity(t.TempDir() + "/s.key")
	libPriv, _ := ecdh.X25519().GenerateKey(rand.Reader)
	var libBox [32]byte
	copy(libBox[:], libPriv.PublicKey().Bytes())
	var id [16]byte
	id[0] = 1
	obj, err := BuildLibObject(signer, id, 100, 1, libBox, []byte(`{"router":{"model":"X"}}`))
	if err != nil {
		t.Fatal(err)
	}
	if err := p.StoreBlock(obj); err != nil {
		t.Fatalf("store: %v", err)
	}
	if !p.HasVersion(id, 100) {
		t.Fatal("not indexed")
	}
	// Прочитать может только держатель ключа базы знаний.
	o, _ := ParseObject(obj)
	r := NewR(obj[4+16+32+8+4:])
	sealed := r.Bytes(64 << 10)
	plain, err := unwrapShare(libPriv, sealed, append([]byte("SCK2"), o.ID[:]...))
	if err != nil || string(plain) != `{"router":{"model":"X"}}` {
		t.Fatalf("decrypt: %v %s", err, plain)
	}
	if err := p.StoreBlock(mustLib(t, stranger, libBox)); err == nil {
		t.Fatal("object from a non-participant accepted")
	}
	bad := append([]byte(nil), obj...)
	bad[len(bad)-1] ^= 1
	if err := p.StoreBlock(bad); err == nil {
		t.Fatal("bad signature accepted")
	}
}

func mustLib(t *testing.T, signer *ServerIdentity, box [32]byte) []byte {
	var id [16]byte
	id[0] = 2
	obj, err := BuildLibObject(signer, id, 1, 1, box, []byte("{}"))
	if err != nil {
		t.Fatal(err)
	}
	return obj
}

func TestLibraryMigrationEncryptsAndDeletes(t *testing.T) {
	n, p, db := testNotary(t)
	root := newActor("r")
	n.admins = map[[32]byte]bool{root.pub: true}
	register(t, n, root)
	var mid [32]byte
	mid[0] = 7
	db.Update(func(tx *bolt.Tx) error {
		b, _ := tx.CreateBucketIfNotExists(bLibMeta)
		tx.CreateBucketIfNotExists(bLibImg)
		return b.Put(mid[:], (&LibMeta{ID: mid, Info: `{"router":{"model":"HG8245"},"networks":[{"ssid":"Home"}]}`, Received: 42, LLM: "m"}).Encode())
	})
	g := newGroup()
	mustSubmit(t, n, g.a.tx(TxAdminKeys, adminKeysBody(t, 1, g, []*actor{root}, root)))
	libPriv, _ := ecdh.X25519().GenerateKey(rand.Reader)
	var libBox [32]byte
	copy(libBox[:], libPriv.PublicKey().Bytes())
	mustSubmit(t, n, g.a.tx(TxLibKeys, libKeysBody(1, libBox)))

	done := make(chan struct{})
	go func() { migrateLibrary(db, n, p, n.id); close(done) }()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("migration did not finish")
	}
	db.View(func(tx *bolt.Tx) error {
		if tx.Bucket(bLibMeta) != nil || tx.Bucket(bLibImg) != nil {
			t.Error("plain library kept")
		}
		return nil
	})
	var id [16]byte
	copy(id[:], mid[:16])
	var raw []byte
	db.View(func(tx *bolt.Tx) error {
		v := tx.Bucket(bIndex).Get(id[:])
		raw = append([]byte(nil), tx.Bucket(bBlocks).Get(v[:32])...)
		return nil
	})
	r := NewR(raw[4+16+32+8+4:])
	plain, err := unwrapShare(libPriv, r.Bytes(64<<10), append([]byte("SCK2"), id[:]...))
	var doc map[string]any
	json.Unmarshal(plain, &doc)
	if err != nil || bytes.Contains(plain, []byte("Home")) || doc["router"].(map[string]any)["model"] != "HG8245" {
		t.Fatalf("migrated: %v %s", err, plain)
	}
}
