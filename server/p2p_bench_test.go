package main

import (
	"encoding/binary"
	"net/http/httptest"
	"strconv"
	"testing"
	"time"

	bolt "go.etcd.io/bbolt"
)

// benchNode готовит узел с заполненным индексом на count записей.
func benchNode(b *testing.B, count int) (*P2PNode, uint64) {
	b.Helper()
	db, err := bolt.Open(b.TempDir()+"/b.db", 0o600, nil)
	if err != nil {
		b.Fatal(err)
	}
	b.Cleanup(func() { db.Close() })
	id, _ := loadIdentity(b.TempDir() + "/k")
	var ygg [16]byte
	ygg[0] = 2
	p, err := NewP2PNode(db, id, ygg, 8080, make([]byte, 32), count*2)
	if err != nil {
		b.Fatal(err)
	}
	base := uint64(time.Now().UnixMilli())
	if err := db.Update(func(tx *bolt.Tx) error {
		ib, tb := tx.Bucket(bIndex), tx.Bucket(bIndexTime)
		for i := 0; i < count; i++ {
			idb := make([]byte, 16)
			binary.BigEndian.PutUint64(idb, uint64(i))
			cid := make([]byte, 32)
			binary.BigEndian.PutUint64(cid, uint64(i))
			storedAt := base + uint64(i)
			v := append(append([]byte(nil), cid...), u64key(1)...)
			v = append(v, u64key(storedAt)...)
			if err := ib.Put(idb, v); err != nil {
				return err
			}
			if err := tb.Put(timeKey(storedAt, idb), v[:40]); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		b.Fatal(err)
	}
	return p, base
}

// BenchmarkIndexByTime — выборка «что нового» по индексу времени (как сейчас).
func BenchmarkIndexByTime(b *testing.B) {
	p, base := benchNode(b, 50000)
	// Обход спрашивает, что нового после прошлого визита: нового обычно нет.
	req := httptest.NewRequest("GET", "/p2p/v1/index?since="+u64str(base+50000), nil)
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		rec := httptest.NewRecorder()
		p.handleIndex(rec, req)
	}
}

// BenchmarkIndexFullScan — прежнее поведение: обход всего индекса на каждый запрос.
func BenchmarkIndexFullScan(b *testing.B) {
	p, base := benchNode(b, 50000)
	since := base + 50000
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		var items [][]byte
		p.db.View(func(tx *bolt.Tx) error {
			return tx.Bucket(bIndex).ForEach(func(k, v []byte) error {
				if len(v) == 48 && binary.BigEndian.Uint64(v[40:]) > since && len(items) < 20000 {
					items = append(items, append(append([]byte(nil), k...), v[:40]...))
				}
				return nil
			})
		})
	}
}

func u64str(v uint64) string {
	return strconv.FormatUint(v, 10)
}
