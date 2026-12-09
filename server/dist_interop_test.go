package main

import (
	"crypto/ecdh"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"os"
	"testing"
)

// TestDistInteropWithAndroid читает векторы DistTest.interopWithGo и пишет свои для него.
func TestDistInteropWithAndroid(t *testing.T) {
	raw, err := os.ReadFile("../app/build/dist-vector.json")
	if err != nil {
		t.Skip("нет вектора: запустите ./gradlew testDebugUnitTest")
	}
	var v map[string]string
	json.Unmarshal(raw, &v)
	hx := func(k string) []byte {
		b, err := hex.DecodeString(v[k])
		if err != nil {
			t.Fatalf("%s: %v", k, err)
		}
		return b
	}
	ak, err := ParseAdminKeysBody(hx("adminKeys"))
	if err != nil || ak.Epoch != 1 || len(ak.Envelopes) != 1 || len(ak.Proof) != 96 {
		t.Fatalf("admin keys: %v %+v", err, ak)
	}
	userBox, _ := ecdh.X25519().NewPrivateKey(hx("userBoxSecret"))
	seed, err := unwrapShare(userBox, ak.Envelopes[0], append([]byte("SCADM1"), 0, 0, 0, 1))
	if err != nil || hex.EncodeToString(seed) != v["groupSeed"] {
		t.Fatalf("envelope: %v", err)
	}
	if !ak.HasList || len(ak.Members) != 1 || len(ak.Leave) != 128 {
		t.Fatalf("member list / leave: %+v", ak)
	}
	var lk, lr [32]byte
	copy(lk[:], ak.Leave[:32])
	copy(lr[:], ak.Leave[32:64])
	if c := AdminCommitment(lk, lr); c != ak.Members[0] || hex.EncodeToString(lk[:]) != v["userSign"] {
		t.Fatal("commitment from Android does not match")
	}
	if !ed25519.Verify(lk[:], leaveMessage(1), ak.Leave[64:]) {
		t.Fatal("leave signature from Android")
	}
	var creator [32]byte
	copy(creator[:], ak.Proof[:32])
	if hex.EncodeToString(creator[:]) != v["userSign"] {
		t.Fatal("creator")
	}
	o, err := ParseObject(hx("sck2"))
	if err != nil || o.Magic != "SCK2" || o.Version != 99 {
		t.Fatalf("object: %v", err)
	}
	libPriv, _ := ecdh.X25519().NewPrivateKey(hx("libSecret"))
	r := NewR(hx("sck2")[4+16+32+8+4:])
	plain, err := unwrapShare(libPriv, r.Bytes(64<<10), append([]byte("SCK2"), o.ID[:]...))
	if err != nil || string(plain) != `{"router":{"model":"KT"}}` {
		t.Fatalf("decrypt: %v %s", err, plain)
	}
	nodes, _, err := ParseNotaryNodes(hx("nodes"))
	if err != nil || len(nodes) != 1 || nodes[0].ID != "srv1" || nodes[0].Raft != "[200::1]:8081" {
		t.Fatalf("nodes: %v %+v", err, nodes)
	}

	// Обратно: объект, собранный здесь, должен открыться в приложении.
	signer, _ := loadIdentity(t.TempDir() + "/k")
	lp, _ := ecdh.X25519().GenerateKey(rand.Reader)
	var box [32]byte
	copy(box[:], lp.PublicKey().Bytes())
	var id [16]byte
	id[0] = 5
	obj, _ := BuildLibObject(signer, id, 1, 1, box, []byte(`{"router":{"model":"GO"}}`))
	g := newGroup()
	body := adminKeysBody(t, 2, g, nil, nil)
	out, _ := json.Marshal(map[string]string{"sck2": hex.EncodeToString(obj), "libSecret": hex.EncodeToString(lp.Bytes()), "adminKeys": hex.EncodeToString(body)})
	os.WriteFile("../app/build/go-dist-vector.json", out, 0o644)
}
