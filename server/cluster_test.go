package main

import (
	"bytes"
	"crypto/rand"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/hashicorp/raft"
	bolt "go.etcd.io/bbolt"
)

type testNode struct {
	id      string
	notary  *Notary
	cluster *Cluster
	http    *httptest.Server
	db      *bolt.DB
}

func ledgerBytes(t *testing.T, n *Notary) [][]byte {
	var out [][]byte
	n.db.View(func(tx *bolt.Tx) error {
		return tx.Bucket(bLedger).ForEach(func(_, v []byte) error {
			out = append(out, append([]byte(nil), v...))
			return nil
		})
	})
	return out
}

func waitFor(t *testing.T, what string, cond func() bool) {
	t.Helper()
	for i := 0; i < 200; i++ {
		if cond() {
			return
		}
		time.Sleep(50 * time.Millisecond)
	}
	t.Fatalf("timeout waiting for %s", what)
}

func postTx(t *testing.T, url string, req []byte) *Entry {
	t.Helper()
	resp, err := http.Post(url+"/n/v1/tx", "application/octet-stream", bytes.NewReader(req))
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(resp.Body)
	if resp.StatusCode != 200 {
		t.Fatalf("tx via %s: %d %s", url, resp.StatusCode, b)
	}
	return &Entry{Raw: b}
}

func TestNotaryCluster(t *testing.T) {
	dir := t.TempDir()
	notaryKey, _ := loadIdentity(filepath.Join(dir, "notary.key")) // общий ключ кластера
	cfg := NotaryConfig{Starter: 10, PublishReward: 5, ConfirmReward: 2, MaxPrice: 20,
		TicketTTL: time.Hour, RefundWindow: 24 * time.Hour, RefundLimit: 3, TicketsPerDay: 5, OpenPasswords: true}

	ids := []string{"n1", "n2", "n3"}
	addrs := make([]raft.ServerAddress, 3)
	trans := make([]*raft.InmemTransport, 3)
	for i := range ids {
		addrs[i], trans[i] = raft.NewInmemTransport("")
	}
	for i := range trans {
		for j := range trans {
			if i != j {
				trans[i].Connect(addrs[j], trans[j])
			}
		}
	}
	nodes := make([]*testNode, 3)
	for i, id := range ids {
		db, err := bolt.Open(filepath.Join(dir, id+".db"), 0o600, nil)
		if err != nil {
			t.Fatal(err)
		}
		n, _ := NewNotary(db, notaryKey, cfg, nil)
		mux := http.NewServeMux()
		n.register(mux)
		nodes[i] = &testNode{id: id, notary: n, http: httptest.NewServer(mux), db: db}
	}
	clusterFile := filepath.Join(dir, "cluster.txt")
	var lines string
	for i, nd := range nodes {
		lines += fmt.Sprintf("%s %s %s\n", nd.id, nd.http.URL, addrs[i])
	}
	os.WriteFile(clusterFile, []byte(lines), 0o600)
	for i, nd := range nodes {
		c, err := StartCluster(nd.notary, nil, ClusterConfig{NodeID: nd.id, File: clusterFile, DataDir: filepath.Join(dir, nd.id+"-raft"), Transport: trans[i], Fast: true})
		if err != nil {
			t.Fatal(err)
		}
		nd.cluster = c
	}
	t.Cleanup(func() {
		for _, nd := range nodes {
			if nd.cluster != nil {
				nd.cluster.raft.Shutdown()
			}
			nd.http.Close()
			nd.db.Close()
		}
	})

	waitFor(t, "first leader", func() bool { return nodes[0].cluster.raft.State() == raft.Leader })
	nodes[0].cluster.Reconcile()
	waitFor(t, "3 voters", func() bool {
		f := nodes[0].cluster.raft.GetConfiguration()
		return f.Error() == nil && len(f.Configuration().Servers) == 3
	})

	// Заявки отправляем ведомым: они пересылают лидеру.
	pub, verifier, buyer := newActor("pa"), newActor("pb"), newActor("pc")
	reg := func(url string, a *actor) {
		w := &W{}
		b := a.boxPub()
		w.Fixed(b[:])
		w.Fixed(a.dev[:])
		w.U8(1)
		w.Bytes(nonce())
		postTx(t, url, a.tx(TxRegister, w.Out()))
	}
	reg(nodes[1].http.URL, pub)
	reg(nodes[2].http.URL, verifier)
	reg(nodes[0].http.URL, buyer)

	var rid [16]byte
	rand.Read(rid[:])
	pb := &W{}
	pb.Fixed(rid[:])
	pb.Fixed(make([]byte, 32))
	pb.U64(1)
	pb.U32(2)
	pb.Bytes(nonce())
	postTx(t, nodes[2].http.URL, pub.tx(TxPublish, pb.Out()))
	ticket, err := ParseEntry(postTx(t, nodes[1].http.URL, verifier.tx(TxTicket, accessBody(rid, verifier.boxPub(), pub.pub))).Raw, nodes[0].notary.Pub())
	if err != nil {
		t.Fatal(err)
	}
	cb := &W{}
	cb.Fixed(rid[:])
	cb.U64(ticket.Seq)
	cb.U8(1)
	cb.Bytes(nonce())
	postTx(t, nodes[2].http.URL, verifier.tx(TxConfirm, cb.Out()))

	sameLedgers := func(ns ...*testNode) func() bool {
		return func() bool {
			ref := ledgerBytes(t, ns[0].notary)
			for _, nd := range ns[1:] {
				l := ledgerBytes(t, nd.notary)
				if len(l) != len(ref) {
					return false
				}
				for i := range l {
					if !bytes.Equal(l[i], ref[i]) {
						t.Fatalf("ledger diverged at %d between %s and %s", i+1, ns[0].id, nd.id)
					}
				}
			}
			return len(ref) == 6
		}
	}
	waitFor(t, "identical ledgers on 3 nodes", sameLedgers(nodes...))

	// Лидер падает — двое оставшихся выбирают нового и продолжают журнал.
	nodes[0].cluster.raft.Shutdown().Error()
	nodes[0].cluster = nil
	waitFor(t, "new leader", func() bool {
		return nodes[1].cluster.raft.State() == raft.Leader || nodes[2].cluster.raft.State() == raft.Leader
	})
	postTx(t, nodes[1].http.URL, buyer.tx(TxPurchase, accessBody(rid, buyer.boxPub(), pub.pub)))
	waitFor(t, "purchase replicated", func() bool {
		return len(ledgerBytes(t, nodes[1].notary)) == 7 && len(ledgerBytes(t, nodes[2].notary)) == 7
	})
	if !bytes.Equal(ledgerBytes(t, nodes[1].notary)[6], ledgerBytes(t, nodes[2].notary)[6]) {
		t.Fatal("ledgers diverged after failover")
	}
	bal := balances(t, nodes[2].notary)
	if bal[pub.pub] != 10+5+2 || bal[buyer.pub] != 8 {
		t.Fatalf("balances after failover: pub %d buyer %d", bal[pub.pub], bal[buyer.pub])
	}

	// Снимок восстанавливается в пустой базе байт в байт.
	snap, err := nodes[2].notary.dumpState()
	if err != nil {
		t.Fatal(err)
	}
	fresh, _ := bolt.Open(filepath.Join(dir, "fresh.db"), 0o600, nil)
	defer fresh.Close()
	fn, _ := NewNotary(fresh, notaryKey, cfg, nil)
	if err := fn.loadState(snap); err != nil {
		t.Fatal(err)
	}
	if len(ledgerBytes(t, fn)) != 7 || !bytes.Equal(ledgerBytes(t, fn)[6], ledgerBytes(t, nodes[2].notary)[6]) {
		t.Fatal("snapshot restore mismatch")
	}
}

func TestApplyIsIdempotent(t *testing.T) {
	n, _, _ := testNotary(t)
	a := newActor("x")
	w := &W{}
	b := a.boxPub()
	w.Fixed(b[:])
	w.Fixed(a.dev[:])
	w.U8(1)
	w.Bytes(nonce())
	cmd, err := n.Prepare(a.tx(TxRegister, w.Out()), time.Now())
	if err != nil {
		t.Fatal(err)
	}
	if _, err := n.Apply(7, cmd); err != nil {
		t.Fatal(err)
	}
	if _, err := n.Apply(7, cmd); err == nil {
		t.Fatal("same raft index applied twice")
	}
	if len(ledgerBytes(t, n)) != 1 {
		t.Fatal("duplicate ledger entry")
	}
}

func TestStatelessChallenge(t *testing.T) {
	n, _, _ := testNotary(t)
	now := time.Now()
	c := n.newChallenge(now)
	if !n.checkChallenge(c, now.Add(time.Minute)) {
		t.Fatal("fresh challenge rejected")
	}
	if n.checkChallenge(c, now.Add(11*time.Minute)) {
		t.Fatal("stale challenge accepted")
	}
	c[0] ^= 1
	if n.checkChallenge(c, now) {
		t.Fatal("forged challenge accepted")
	}
}
