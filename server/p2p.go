package main

import (
	"crypto/ed25519"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"io"
	"net/http"
	"sort"
	"strconv"
	"time"

	bolt "go.etcd.io/bbolt"
)

var (
	bBlocks = []byte("p_blocks")
	bIndex  = []byte("p_index")
	// bIndexTime — тот же индекс, но упорядоченный по времени: storedAt(8) ‖ id(16) -> cid(32) ‖ version(8).
	// По нему «что нового» ищется диапазоном, без обхода всего p_index.
	bIndexTime = []byte("p_index_time")
	bPeers     = []byte("p_peers")
	// bPeerTs: sign(32) -> ts(8) — время объявления. Подпись проверяется при записи,
	// поэтому список соседей собирается без повторной проверки каждого объявления.
	bPeerTs = []byte("p_peer_ts")
	bShares = []byte("p_shares")
)

// P2PNode — серверный узел распределённого хранилища (тот же протокол, что у телефонов).
type P2PNode struct {
	db        *bolt.DB
	id        *ServerIdentity
	ygg       [16]byte
	port      uint16
	notaryPub ed25519.PublicKey
	maxBlocks int
	now       func() time.Time
	// allow — автор объекта (SCK2/SCV1/SCG1) участник сети; nil — без проверки.
	allow func(signer [32]byte) bool
	// onHeartbeat — пульс соседа: сервер видит, кто жив и какой срок ведёт журнал.
	onHeartbeat func(key [32]byte, term uint64)
}

func NewP2PNode(db *bolt.DB, id *ServerIdentity, ygg [16]byte, port uint16, notaryPub ed25519.PublicKey, maxBlocks int) (*P2PNode, error) {
	err := db.Update(func(tx *bolt.Tx) error {
		for _, b := range [][]byte{bBlocks, bIndex, bIndexTime, bPeers, bPeerTs, bShares} {
			if _, err := tx.CreateBucketIfNotExists(b); err != nil {
				return err
			}
		}
		return nil
	})
	p := &P2PNode{db: db, id: id, ygg: ygg, port: port, notaryPub: notaryPub, maxBlocks: maxBlocks, now: time.Now}
	if err == nil {
		err = p.rebuildTimeIndex()
	}
	if err == nil {
		err = p.rebuildPeerTs()
	}
	return p, err
}

func (p *P2PNode) register(mux *http.ServeMux) {
	mux.HandleFunc("GET /p2p/v1/node", p.handleNode)
	mux.HandleFunc("GET /p2p/v1/peers", p.handlePeers)
	mux.HandleFunc("POST /p2p/v1/announce", p.handleAnnounce)
	mux.HandleFunc("GET /p2p/v1/index", p.handleIndex)
	mux.HandleFunc("GET /p2p/v1/block/{cid}", p.handleGetBlock)
	mux.HandleFunc("PUT /p2p/v1/block", p.handlePutBlock)
	mux.HandleFunc("PUT /p2p/v1/share", p.handlePutShare)
	mux.HandleFunc("POST /p2p/v1/release", p.handleRelease)
	mux.HandleFunc("POST /p2p/v1/hb", p.handleHeartbeat)
}

func readSmall(r *http.Request) ([]byte, error) { return io.ReadAll(io.LimitReader(r.Body, 80<<10)) }

// Флаги объявления узла: 1 — постоянный узел, 2 — сервер-нотариус (есть /n/v1).
const (
	NodeFlagPersistent byte = 1
	NodeFlagNotary     byte = 2
)

func (p *P2PNode) nodeRec() []byte {
	return EncodeNodeRec(p.id.Sign, p.id.BoxPub(), p.ygg, p.port, NodeFlagPersistent|NodeFlagNotary, uint64(p.now().UnixMilli()))
}

func (p *P2PNode) handleNode(w http.ResponseWriter, _ *http.Request) {
	if p.ygg[0] == 0 {
		http.Error(w, "SC_YGG_ADDR is not set", http.StatusServiceUnavailable)
		return
	}
	writeBinary(w, p.nodeRec())
}

func (p *P2PNode) handlePeers(w http.ResponseWriter, _ *http.Request) {
	type item struct {
		ts  uint64
		raw []byte
	}
	var items []item
	now := p.now()
	p.db.View(func(tx *bolt.Tx) error {
		pb, tb := tx.Bucket(bPeers), tx.Bucket(bPeerTs)
		if tb.Stats().KeyN == pb.Stats().KeyN {
			// Время известно отдельно: подпись объявления проверялась при записи,
			// повторно проверять её на каждый запрос — лишняя работа на всех узлах сети.
			ts := make(map[string]uint64, pb.Stats().KeyN)
			tb.ForEach(func(k, v []byte) error {
				ts[string(k)] = binary.BigEndian.Uint64(v)
				return nil
			})
			c := pb.Cursor()
			for k, v := c.First(); k != nil; k, v = c.Next() {
				t, ok := ts[string(k)]
				if !ok {
					continue
				}
				// Протухшее объявление не отдаём — как и раньше, только без проверки подписи.
				if now.Sub(time.UnixMilli(int64(t))) > nodeRecMaxAge {
					continue
				}
				items = append(items, item{t, append([]byte(nil), v...)})
			}
			return nil
		}
		// Старая база без индекса времени — разбираем объявления как есть.
		return pb.ForEach(func(_, v []byte) error {
			if n, err := ParseNodeRec(v, now); err == nil {
				items = append(items, item{n.TS, append([]byte(nil), v...)})
			}
			return nil
		})
	})
	sort.Slice(items, func(i, j int) bool { return items[i].ts > items[j].ts })
	if len(items) > 300 {
		items = items[:300]
	}
	out := &W{}
	self := p.ygg[0] != 0
	out.UV(uint64(len(items) + map[bool]int{true: 1, false: 0}[self]))
	if self {
		out.Bytes(p.nodeRec())
	}
	for _, it := range items {
		out.Bytes(it.raw)
	}
	writeBinary(w, out.Out())
}

func (p *P2PNode) handleAnnounce(w http.ResponseWriter, r *http.Request) {
	b, err := readSmall(r)
	if err != nil {
		http.Error(w, "read", http.StatusBadRequest)
		return
	}
	if err := p.StorePeer(b); err != nil {
		code := http.StatusBadRequest
		if !errors.Is(err, errBadSig) && !errors.Is(err, errBadFormat) && !errors.Is(err, errShort) {
			code = http.StatusInternalServerError
		}
		http.Error(w, err.Error(), code)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

// HasVersion — есть ли уже запись id этой или более новой версии.
func (p *P2PNode) HasVersion(id [16]byte, version uint64) bool {
	ok := false
	p.db.View(func(tx *bolt.Tx) error {
		v := tx.Bucket(bIndex).Get(id[:])
		ok = len(v) == 48 && binary.BigEndian.Uint64(v[32:40]) >= version
		return nil
	})
	return ok
}

// StorePeer сохраняет объявление узла, если оно подписано и новее известного.
func (p *P2PNode) StorePeer(b []byte) error {
	n, err := ParseNodeRec(b, p.now())
	if err != nil {
		return err
	}
	if n.Sign == p.id.SignPub() {
		return nil
	}
	return p.db.Update(func(tx *bolt.Tx) error {
		pb, tb := tx.Bucket(bPeers), tx.Bucket(bPeerTs)
		if old := pb.Get(n.Sign[:]); old != nil {
			if o, err := ParseNodeRec(old, p.now()); err == nil && o.TS >= n.TS {
				return nil
			}
		}
		if pb.Stats().KeyN > 100000 {
			return nil
		}
		if err := pb.Put(n.Sign[:], b); err != nil {
			return err
		}
		return tb.Put(n.Sign[:], u64key(n.TS))
	})
}

// timeKey — ключ индекса по времени: storedAt(8) ‖ id(16).
func timeKey(storedAt uint64, id []byte) []byte {
	k := make([]byte, 0, 24)
	k = binary.BigEndian.AppendUint64(k, storedAt)
	return append(k, id...)
}

// rebuildPeerTs заполняет p_peer_ts по p_peers — для баз, созданных до его появления.
func (p *P2PNode) rebuildPeerTs() error {
	return p.db.Update(func(tx *bolt.Tx) error {
		pb, tb := tx.Bucket(bPeers), tx.Bucket(bPeerTs)
		if tb.Stats().KeyN > 0 || pb.Stats().KeyN == 0 {
			return nil
		}
		return pb.ForEach(func(k, v []byte) error {
			n, err := ParseNodeRec(v, p.now())
			if err != nil {
				return nil
			}
			return tb.Put(n.Sign[:], u64key(n.TS))
		})
	})
}

// rebuildTimeIndex заполняет p_index_time по p_index — для баз, созданных до его появления.
// Без него выборка «что нового» была бы пустой и телефон не получал бы новые записи.
func (p *P2PNode) rebuildTimeIndex() error {
	return p.db.Update(func(tx *bolt.Tx) error {
		ib, tb := tx.Bucket(bIndex), tx.Bucket(bIndexTime)
		if tb.Stats().KeyN > 0 || ib.Stats().KeyN == 0 {
			return nil
		}
		return ib.ForEach(func(k, v []byte) error {
			if len(v) != 48 || len(k) != 16 {
				return nil
			}
			return tb.Put(timeKey(binary.BigEndian.Uint64(v[40:48]), k), v[:40])
		})
	})
}

// p_index: id(16) -> cid(32) ‖ version(8) ‖ storedAt(8)
func (p *P2PNode) handleIndex(w http.ResponseWriter, r *http.Request) {
	since, _ := strconv.ParseUint(r.URL.Query().Get("since"), 10, 64)
	if since < ^uint64(0) {
		since++ // ищем записи строго новее since
	}
	offset, _ := strconv.Atoi(r.URL.Query().Get("offset"))
	if offset < 0 {
		offset = 0
	}
	if offset > 2_000_000 {
		http.Error(w, "offset too large", http.StatusBadRequest)
		return
	}
	out := &W{}
	var items [][]byte
	p.db.View(func(tx *bolt.Tx) error {
		// Идём по индексу по времени: только новое, без обхода всего индекса.
		// Раньше здесь просматривался весь p_index — обход сети дёргает эту выборку сотни раз.
		c := tx.Bucket(bIndexTime).Cursor()
		skipped := 0
		for k, v := c.Seek(u64key(since)); k != nil; k, v = c.Next() {
			if len(v) != 40 || len(k) != 24 {
				continue
			}
			if skipped < offset {
				skipped++
				continue
			}
			if len(items) == 20000 {
				break
			}
			items = append(items, append(append([]byte(nil), k[8:24]...), v[:40]...))
		}
		return nil
	})
	out.UV(uint64(len(items)))
	for _, it := range items {
		out.Fixed(it)
	}
	writeBinary(w, out.Out())
}

// Peers — объявления узлов сети, которые мы знаем (своё объявление не возвращаем).
func (p *P2PNode) Peers() []NodeRec {
	var out []NodeRec
	now := p.now()
	p.db.View(func(tx *bolt.Tx) error {
		return tx.Bucket(bPeers).ForEach(func(_, v []byte) error {
			if n, err := ParseNodeRec(v, now); err == nil {
				out = append(out, *n)
			}
			return nil
		})
	})
	return out
}

// BlockRef — объект сети: его адрес (cid) и версия.
type BlockRef struct {
	ID       [16]byte
	CID      [32]byte
	Version  uint64
	StoredAt uint64
}

// BlocksSince — страница объектов, сохранённых после отметки: их сервер раздаёт соседям.
func (p *P2PNode) BlocksSince(since uint64, afterID [16]byte, hasAfter bool, limit int) []BlockRef {
	var out []BlockRef
	if limit <= 0 {
		return out
	}
	p.db.View(func(tx *bolt.Tx) error {
		c := tx.Bucket(bIndexTime).Cursor()
		seek := u64key(since)
		if hasAfter {
			seek = timeKey(since, afterID[:])
		}
		k, v := c.Seek(seek)
		if hasAfter && string(k) == string(seek) {
			k, v = c.Next()
		}
		for ; k != nil && len(out) < limit; k, v = c.Next() {
			if len(k) != 24 || len(v) != 40 {
				continue
			}
			var ref BlockRef
			copy(ref.ID[:], k[8:24])
			copy(ref.CID[:], v[:32])
			ref.Version = binary.BigEndian.Uint64(v[32:40])
			ref.StoredAt = binary.BigEndian.Uint64(k[:8])
			out = append(out, ref)
		}
		return nil
	})
	return out
}

// Block — содержимое объекта по его адресу.
func (p *P2PNode) Block(cid [32]byte) []byte {
	var out []byte
	p.db.View(func(tx *bolt.Tx) error {
		out = append([]byte(nil), tx.Bucket(bBlocks).Get(cid[:])...)
		return nil
	})
	return out
}

// RecordView — запись о роутере из общей базы: открытые поля (пароль внутри остаётся зашифрованным).
type RecordView struct {
	ID       string `json:"id"`
	CID      string `json:"cid"`
	Version  uint64 `json:"version"`
	SSID     string `json:"ssid"`
	Security string `json:"security"`
	BSSID    string `json:"bssid"`
	Price    uint32 `json:"price"`
	Owner    string `json:"owner"`
	Stored   uint64 `json:"stored"`
}

func securityName(v byte) string {
	switch v {
	case 0:
		return "WPA"
	case 1:
		return "WEP"
	case 2:
		return "OPEN"
	}
	return "UNKNOWN"
}

// Records — записи о роутерах, которые накопила общая база сети.
func (p *P2PNode) Records(limit int) []RecordView {
	out := []RecordView{}
	p.db.View(func(tx *bolt.Tx) error {
		ib, bb := tx.Bucket(bIndex), tx.Bucket(bBlocks)
		c := ib.Cursor()
		for k, v := c.First(); k != nil && len(out) < limit; k, v = c.Next() {
			if len(k) != 16 || len(v) != 48 {
				continue
			}
			raw := bb.Get(v[:32])
			if len(raw) < 4 || string(raw[:4]) != "SCR1" {
				continue
			}
			rec, err := ParseRecord(raw)
			if err != nil {
				continue
			}
			out = append(out, RecordView{
				ID:       hex.EncodeToString(k),
				CID:      hex.EncodeToString(v[:32]),
				Version:  binary.BigEndian.Uint64(v[32:40]),
				SSID:     rec.SSID,
				Security: securityName(rec.Security),
				BSSID:    hex.EncodeToString(rec.BSSID),
				Price:    rec.Price,
				Owner:    hex.EncodeToString(rec.Owner[:]),
				Stored:   binary.BigEndian.Uint64(v[40:48]),
			})
		}
		return nil
	})
	return out
}

// Stats — счётчики общей базы: сколько объектов, соседей и записей журнала.
func (p *P2PNode) Stats() map[string]any {
	out := map[string]any{}
	p.db.View(func(tx *bolt.Tx) error {
		out["blocks"] = tx.Bucket(bBlocks).Stats().KeyN
		out["index"] = tx.Bucket(bIndex).Stats().KeyN
		out["peers"] = tx.Bucket(bPeers).Stats().KeyN
		out["shares"] = tx.Bucket(bShares).Stats().KeyN
		return nil
	})
	return out
}

// handleHeartbeat — пульс узла сети: подписанный ключом узла, со сроком полномочий.
func (p *P2PNode) handleHeartbeat(w http.ResponseWriter, r *http.Request) {
	b, err := readSmall(r)
	if err != nil {
		http.Error(w, "read", http.StatusBadRequest)
		return
	}
	key, term, ok := parseHeartbeat(b, p.now())
	if !ok {
		http.Error(w, "bad heartbeat", http.StatusBadRequest)
		return
	}
	if p.onHeartbeat != nil {
		p.onHeartbeat(key, term)
	}
	w.WriteHeader(http.StatusNoContent)
}

func (p *P2PNode) handleGetBlock(w http.ResponseWriter, r *http.Request) {
	cid, err := hex.DecodeString(r.PathValue("cid"))
	if err != nil || len(cid) != 32 {
		http.Error(w, "bad cid", http.StatusBadRequest)
		return
	}
	var raw []byte
	p.db.View(func(tx *bolt.Tx) error {
		raw = append([]byte(nil), tx.Bucket(bBlocks).Get(cid)...)
		return nil
	})
	if len(raw) == 0 {
		http.NotFound(w, r)
		return
	}
	writeBinary(w, raw)
}

// StoreBlock принимает любой подписанный объект сети: запись каталога (SCR1), запись базы знаний (SCK2),
// личную запись (SCV1) или доступ к ней (SCG1). Хранится последняя версия каждого id.
func (p *P2PNode) StoreBlock(b []byte) error {
	var id [16]byte
	var version uint64
	var cid [32]byte
	if len(b) >= 4 && string(b[:4]) == "SCR1" {
		rec, err := ParseRecord(b)
		if err != nil {
			return err
		}
		id, version, cid = rec.ID, rec.Version, rec.CID
	} else {
		o, err := ParseObject(b)
		if err != nil {
			return err
		}
		if p.allow != nil && o.Magic != "SCM1" && !p.allow(o.Signer) {
			return errors.New("author is not a network participant")
		}
		id, version, cid = o.ID, o.Version, o.CID
	}
	rec := struct {
		ID      [16]byte
		Version uint64
		CID     [32]byte
	}{id, version, cid}
	return p.db.Update(func(tx *bolt.Tx) error {
		ib, bb, tb := tx.Bucket(bIndex), tx.Bucket(bBlocks), tx.Bucket(bIndexTime)
		if old := ib.Get(rec.ID[:]); len(old) == 48 {
			if binary.BigEndian.Uint64(old[32:40]) >= rec.Version {
				return nil
			}
			if err := bb.Delete(old[:32]); err != nil {
				return err
			}
			// Старая версия в индексе по времени больше не актуальна.
			if err := tb.Delete(timeKey(binary.BigEndian.Uint64(old[40:48]), rec.ID[:])); err != nil {
				return err
			}
		} else if bb.Stats().KeyN >= p.maxBlocks {
			return nil
		}
		storedAt := uint64(p.now().UnixMilli())
		v := append(append([]byte(nil), rec.CID[:]...), u64key(rec.Version)...)
		v = append(v, u64key(storedAt)...)
		if err := ib.Put(rec.ID[:], v); err != nil {
			return err
		}
		if err := tb.Put(timeKey(storedAt, rec.ID[:]), v[:40]); err != nil {
			return err
		}
		return bb.Put(rec.CID[:], b)
	})
}

func (p *P2PNode) handlePutBlock(w http.ResponseWriter, r *http.Request) {
	b, err := readSmall(r)
	if err != nil {
		http.Error(w, "read", http.StatusBadRequest)
		return
	}
	if err := p.StoreBlock(b); err != nil {
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func shareKey(id [16]byte, owner [32]byte, idx byte) []byte {
	return append(append(append([]byte(nil), id[:]...), owner[:]...), idx)
}

func (p *P2PNode) handlePutShare(w http.ResponseWriter, r *http.Request) {
	b, err := readSmall(r)
	if err != nil {
		http.Error(w, "read", http.StatusBadRequest)
		return
	}
	s, err := ParseShare(b)
	if err != nil {
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	// Хранитель должен суметь открыть долю своим ключом — иначе она бесполезна.
	if _, err := unwrapShare(p.id.Box, s.Wrapped, shareInfo(s.RecordID, s.Index)); err != nil {
		http.Error(w, "share is not encrypted for this guardian", http.StatusBadRequest)
		return
	}
	err = p.db.Update(func(tx *bolt.Tx) error { return tx.Bucket(bShares).Put(shareKey(s.RecordID, s.Owner, s.Index), b) })
	if err != nil {
		http.Error(w, "store", http.StatusInternalServerError)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func releaseMessage(receipt []byte, idx byte, ts uint64) []byte {
	w := &W{}
	w.Fixed([]byte("SCREL1"))
	w.Bytes(receipt)
	w.U8(idx)
	w.U64(ts)
	return w.Out()
}

// handleRelease выдаёт долю ключа покупателю или проверяющему по квитанции нотариуса.
func (p *P2PNode) handleRelease(w http.ResponseWriter, r *http.Request) {
	b, err := readSmall(r)
	if err != nil {
		http.Error(w, "read", http.StatusBadRequest)
		return
	}
	in := NewR(b)
	receipt := in.Bytes(8192)
	idx := in.U8()
	ts := in.U64()
	sig := in.Fixed(64)
	if in.Done() != nil {
		http.Error(w, "malformed", http.StatusBadRequest)
		return
	}
	e, err := ParseEntry(receipt, p.notaryPub)
	if err != nil {
		http.Error(w, "receipt is not signed by the notary", http.StatusForbidden)
		return
	}
	now := p.now()
	if d := now.Sub(time.UnixMilli(int64(ts))); d > 10*time.Minute || d < -10*time.Minute {
		http.Error(w, "stale request", http.StatusForbidden)
		return
	}
	if !ed25519.Verify(e.Actor[:], releaseMessage(receipt, idx, ts), sig) {
		http.Error(w, "request is not signed by the receipt holder", http.StatusForbidden)
		return
	}
	if e.Type != TxTicket && e.Type != TxPurchase && e.Type != TxNearby {
		http.Error(w, "receipt does not grant access", http.StatusForbidden)
		return
	}
	if (e.Type == TxTicket || e.Type == TxNearby) && now.Sub(time.UnixMilli(int64(e.TS))) > 90*time.Minute {
		http.Error(w, "verification ticket expired", http.StatusForbidden)
		return
	}
	acc, err := ParseAccess(e.Body)
	if err != nil {
		http.Error(w, "bad receipt body", http.StatusBadRequest)
		return
	}
	var raw []byte
	p.db.View(func(tx *bolt.Tx) error {
		raw = append([]byte(nil), tx.Bucket(bShares).Get(shareKey(acc.RecordID, acc.Publisher, idx))...)
		return nil
	})
	if len(raw) == 0 {
		http.NotFound(w, r)
		return
	}
	s, err := ParseShare(raw)
	if err != nil {
		http.Error(w, "corrupt share", http.StatusInternalServerError)
		return
	}
	info := shareInfo(s.RecordID, s.Index)
	plain, err := unwrapShare(p.id.Box, s.Wrapped, info)
	if err != nil {
		http.Error(w, "cannot open share", http.StatusInternalServerError)
		return
	}
	out, err := wrapShare(plain, acc.BuyerBox, info)
	if err != nil {
		http.Error(w, "bad buyer key", http.StatusBadRequest)
		return
	}
	writeBinary(w, out)
}
