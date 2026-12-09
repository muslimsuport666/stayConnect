package main

import (
	"bytes"
	"crypto/ed25519"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"sort"
	"strconv"
	"sync"
	"time"

	bolt "go.etcd.io/bbolt"
)

var (
	bLedger      = []byte("n_ledger")
	bAccounts    = []byte("n_accounts")
	bDevices     = []byte("n_devices")
	bMarket      = []byte("n_market")
	bPurchases   = []byte("n_purchases")
	bPurchaseIdx = []byte("n_purchase_idx")
	bNonces      = []byte("n_nonces")
	bNotaryMeta  = []byte("n_meta")
	bAdmins      = []byte("n_admins") // администраторы, назначенные через журнал (ключ → кто назначил)
)

const (
	StateUnverified = 0
	StateTicketed   = 1
	StateConfirmed  = 2
	StateFailed     = 3
	StateStale      = 4
	StateReplaced   = 5 // пароль не работал, другой участник опубликовал рабочий
)

type NotaryConfig struct {
	Starter, PublishReward, ConfirmReward, MaxPrice uint32
	TicketTTL, RefundWindow                         time.Duration
	RefundLimit                                     int
	TicketsPerDay                                   int
	AccessPerDay                                    int    // бесплатных доступов к сетям рядом в сутки на участника
	UseReward                                       uint32 // новых баллов автору за подтверждённое использование
	UseRewardsPerDay                                int    // предел таких начислений одному автору в сутки
	MemberPrice                                     uint32 // цена «обычного доступа» (полный каталог), баллы сгорают
	ReportsToStale                                  int    // жалоб «не подходит» с разных устройств, чтобы снять запись
	FixedPrice                                      uint32 // цена записи фиксирована (0 — задаёт публикатор)
	OcrReward                                       uint32 // баллов узлу за распознанный для другого участника снимок
	OcrRewardsPerDay                                int    // предел таких начислений по заявкам одного участника в сутки
	OpenPasswords                                   bool   // пароли без обычного доступа (только для разработки и тестов)
	Attestation                                     bool   // false — режим разработки без проверки устройства
}

type Account struct {
	Balance    int64  `json:"balance"`
	Device     string `json:"device"`
	Box        string `json:"box"`
	SecLevel   byte   `json:"secLevel"`
	Disabled   bool   `json:"disabled"`
	Registered int64  `json:"registered"`
	TicketDay  string `json:"ticketDay"`
	Tickets    int    `json:"tickets"`
	AccessDay  string `json:"accessDay,omitempty"`
	Accesses   int    `json:"accesses,omitempty"`
	RewardDay  string `json:"rewardDay,omitempty"`
	Member     bool   `json:"member,omitempty"` // обычный доступ: полный каталог с паролями
	Bought     bool   `json:"bought,omitempty"` // доступ куплен за баллы — админ не может его отобрать
	OcrDay     string `json:"ocrDay,omitempty"`
	Ocrs       int    `json:"ocrs,omitempty"`
	Rewards    int    `json:"rewards,omitempty"`
}

type MarketRecord struct {
	Publisher     string   `json:"publisher"`
	CID           string   `json:"cid"`
	Version       uint64   `json:"version"`
	Price         uint32   `json:"price"`
	State         int      `json:"state"`
	TicketSeq     uint64   `json:"ticketSeq"`
	TicketHolder  string   `json:"ticketHolder"`
	TicketExp     int64    `json:"ticketExp"`
	RefundDevices []string `json:"refundDevices"`
	Reports       []string `json:"reports,omitempty"`    // устройства, у которых пароль не подошёл
	ReplacedBy    string   `json:"replacedBy,omitempty"` // новая запись с рабочим паролем (от другого участника)
	Replaces      string   `json:"replaces,omitempty"`   // эта запись заменяет старую
	UsedBy        []string `json:"usedBy,omitempty"`     // устройства, за чьё подключение автору уже заплачено
}

type Purchase struct {
	Buyer     string `json:"buyer"`
	Publisher string `json:"publisher"`
	RecordID  string `json:"recordId"`
	Price     uint32 `json:"price"`
	TS        int64  `json:"ts"`
	Refunded  bool   `json:"refunded"`
	Access    bool   `json:"access,omitempty"` // бесплатный доступ к сети рядом (TxNearby)
	Used      bool   `json:"used,omitempty"`   // за этот доступ автору уже начислено
}

type txError struct {
	code int
	msg  string
}

func (e *txError) Error() string { return e.msg }

func reject(code int, msg string) error { return &txError{code, msg} }

type Notary struct {
	db       *bolt.DB
	id       *ServerIdentity // общий ключ нотариуса: одинаковый на всех серверах кластера
	cfg      NotaryConfig
	att      *Attestor
	now      func() time.Time
	macKey   []byte
	cluster  *Cluster
	localMu  sync.Mutex
	applyKey []byte            // счётчик применённых команд: «lastApplied» без кластера, «raftApplied» в кластере
	urls     func() []string   // адреса всех серверов кластера для /info
	admins   map[[32]byte]bool // из SC_ADMIN_KEYS: могут создать группу администраторов (до её создания)
	self     NodeSelf          // как добавить этот узел в список нотариусов
}

// MaxGrant — предел одного начисления администратором.
const MaxGrant = 1_000_000

// IsAdmin — администратор из настройки сервера или назначенный через журнал.
func (n *Notary) IsAdmin(key [32]byte) bool {
	if n.admins[key] {
		return true
	}
	found := false
	n.db.View(func(tx *bolt.Tx) error {
		if b := tx.Bucket(bAdmins); b != nil {
			found = b.Get(key[:]) != nil
		}
		return nil
	})
	return found
}

func (n *Notary) adminList() [][32]byte {
	set := map[[32]byte]bool{}
	for k := range n.admins {
		set[k] = true
	}
	n.db.View(func(tx *bolt.Tx) error {
		if b := tx.Bucket(bAdmins); b != nil {
			b.ForEach(func(k, _ []byte) error {
				var key [32]byte
				copy(key[:], k)
				set[key] = true
				return nil
			})
		}
		return nil
	})
	out := make([][32]byte, 0, len(set))
	for k := range set {
		out = append(out, k)
	}
	sort.Slice(out, func(i, j int) bool { return bytes.Compare(out[i][:], out[j][:]) < 0 })
	return out
}

func NewNotary(db *bolt.DB, id *ServerIdentity, cfg NotaryConfig, att *Attestor) (*Notary, error) {
	err := db.Update(func(tx *bolt.Tx) error {
		for _, b := range notaryBuckets {
			if _, err := tx.CreateBucketIfNotExists(b); err != nil {
				return err
			}
		}
		return nil
	})
	mk := sha256.Sum256(append([]byte("stayconnect challenge key"), id.Sign.Seed()...))
	return &Notary{db: db, id: id, cfg: cfg, att: att, now: time.Now, macKey: mk[:], urls: func() []string { return nil },
		applyKey: []byte("lastApplied")}, err
}

func (n *Notary) Pub() ed25519.PublicKey { return n.id.Sign.Public().(ed25519.PublicKey) }

func (n *Notary) register(mux *http.ServeMux) {
	mux.HandleFunc("GET /n/v1/info", n.handleInfo)
	mux.HandleFunc("POST /n/v1/challenge", n.handleChallenge)
	mux.HandleFunc("POST /n/v1/tx", n.handleTx)
	mux.HandleFunc("GET /n/v1/ledger", n.handleLedger)
	mux.HandleFunc("POST /n/v1/notary-key", n.handleNotaryKey)
	mux.HandleFunc("PUT /n/v1/entry", n.handleEntry)
	mux.HandleFunc("GET /n/v1/self", func(w http.ResponseWriter, _ *http.Request) { writeJSON(w, http.StatusOK, n.self) })
}

func (n *Notary) handleInfo(w http.ResponseWriter, _ *http.Request) {
	out := &W{}
	out.Fixed(n.Pub())
	out.U32(n.cfg.Starter)
	out.U32(n.cfg.PublishReward)
	out.U32(n.cfg.ConfirmReward)
	out.U32(n.cfg.MaxPrice)
	out.U32(uint32(n.cfg.TicketTTL / time.Second))
	out.U32(uint32(n.cfg.RefundWindow / time.Second))
	out.U8(byte(n.cfg.RefundLimit))
	urls := n.urls()
	out.UV(uint64(len(urls)))
	for _, u := range urls {
		out.Str(u)
	}
	// Ключи из SC_ADMIN_KEYS публикуются, только пока группы администраторов нет: они могут её создать.
	// Потом состав администрации скрыт — его знают лишь держатели ключа группы.
	var admins [][32]byte
	if _, has := n.Group(); !has {
		admins = n.adminList()
	}
	out.UV(uint64(len(admins)))
	for _, k := range admins {
		out.Fixed(k[:])
	}
	writeBinary(w, out.Out())
}

func (n *Notary) handleChallenge(w http.ResponseWriter, _ *http.Request) {
	out := &W{}
	out.Bytes(n.newChallenge(n.now()))
	writeBinary(w, out.Out())
}

// Challenge без состояния: random(16) ‖ ts(8) ‖ HMAC(...)[:16]. Его проверит любой сервер кластера,
// а повторное использование отсекает журнал одноразовых nonce.
func (n *Notary) newChallenge(now time.Time) []byte {
	b := make([]byte, 16)
	rand.Read(b)
	b = append(b, u64key(uint64(now.UnixMilli()))...)
	return append(b, n.challengeMAC(b)...)
}

func (n *Notary) challengeMAC(b []byte) []byte {
	m := hmac.New(sha256.New, n.macKey)
	m.Write([]byte("SCCHAL1"))
	m.Write(b)
	return m.Sum(nil)[:16]
}

func (n *Notary) checkChallenge(nonce []byte, now time.Time) bool {
	if len(nonce) != 40 || !hmac.Equal(nonce[24:], n.challengeMAC(nonce[:24])) {
		return false
	}
	age := now.Sub(time.UnixMilli(int64(binary.BigEndian.Uint64(nonce[16:24]))))
	return age >= -time.Minute && age <= 10*time.Minute
}

func attestationChallenge(nonce []byte, actor [32]byte) []byte {
	h := sha256.New()
	h.Write([]byte("SCATT1"))
	h.Write(nonce)
	h.Write(actor[:])
	return h.Sum(nil)
}

func (n *Notary) handleTx(w http.ResponseWriter, r *http.Request) {
	body, err := io.ReadAll(io.LimitReader(r.Body, MaxTxBody+(64<<10)))
	if err != nil {
		http.Error(w, "read error", http.StatusBadRequest)
		return
	}
	var entry []byte
	if n.cluster != nil {
		entry, err = n.cluster.submit(body, r.Header.Get("X-SC-Forwarded") != "")
	} else {
		entry, err = n.Submit(body)
	}
	if err != nil {
		var te *txError
		if errors.As(err, &te) {
			http.Error(w, te.msg, te.code)
			return
		}
		http.Error(w, err.Error(), http.StatusServiceUnavailable)
		return
	}
	writeBinary(w, entry)
}

// handleEntry принимает запись журнала, подписанную нотариусом срока (например, телефоном,
// избранным нотариусом сети). Запись должна продолжать журнал: сервер проверяет связь с головой
// и номер, применяет тело заявки к состоянию и сохраняет подпись как есть.
// Так у сервера и телефона одна и та же база, а не две параллельные.
func (n *Notary) handleEntry(w http.ResponseWriter, r *http.Request) {
	raw, err := io.ReadAll(io.LimitReader(r.Body, MaxTxBody+(64<<10)))
	if err != nil {
		http.Error(w, "read error", http.StatusBadRequest)
		return
	}
	e, err := ParseEntry(raw, n.Pub())
	if err != nil {
		http.Error(w, "entry is not signed by the notary", http.StatusForbidden)
		return
	}
	out, err := n.mergeEntry(e)
	if err != nil {
		var te *txError
		if errors.As(err, &te) {
			http.Error(w, te.msg, te.code)
			return
		}
		http.Error(w, err.Error(), http.StatusServiceUnavailable)
		return
	}
	writeBinary(w, out)
}

// mergeEntry встраивает внешне подписанную запись в журнал.
func (n *Notary) mergeEntry(e *Entry) ([]byte, error) {
	n.localMu.Lock()
	defer n.localMu.Unlock()
	var out []byte
	err := n.db.Update(func(tx *bolt.Tx) error {
		meta := tx.Bucket(bNotaryMeta)
		lb := tx.Bucket(bLedger)
		if head := meta.Get([]byte("head")); len(head) == 32 && !bytes.Equal(head, e.Prev[:]) {
			return reject(409, "the entry does not continue the journal")
		}
		seq, err := lb.NextSequence()
		if err != nil {
			return err
		}
		if e.Seq != seq {
			return reject(409, "unexpected entry number")
		}
		secLevel := byte(1)
		if e.Type == TxRegister {
			if reg, err := ParseRegister(e.Body); err == nil {
				secLevel = reg.SecLevel
			}
		}
		t := &notaryTx{n: n, tx: tx, actor: e.Actor, now: time.UnixMilli(int64(e.TS))}
		existing, done, err := t.apply(e.Type, e.Body, secLevel)
		if err != nil {
			return err
		}
		if done {
			out = existing
			return nil
		}
		if err := t.finish(e.Seq); err != nil {
			return err
		}
		head := sha256.Sum256(e.Raw)
		if err := meta.Put([]byte("head"), head[:]); err != nil {
			return err
		}
		out = e.Raw
		return lb.Put(u64key(e.Seq), e.Raw)
	})
	return out, err
}

func (n *Notary) handleLedger(w http.ResponseWriter, r *http.Request) {
	from, _ := strconv.ParseUint(r.URL.Query().Get("from"), 10, 64)
	if from == 0 {
		from = 1
	}
	var entries [][]byte
	n.db.View(func(tx *bolt.Tx) error {
		c := tx.Bucket(bLedger).Cursor()
		for k, v := c.Seek(u64key(from)); k != nil && len(entries) < 500; k, v = c.Next() {
			entries = append(entries, append([]byte(nil), v...))
		}
		return nil
	})
	out := &W{}
	out.UV(uint64(len(entries)))
	for _, e := range entries {
		out.Bytes(e)
	}
	writeBinary(w, out.Out())
}

func u64key(v uint64) []byte { return binary.BigEndian.AppendUint64(nil, v) }

func writeBinary(w http.ResponseWriter, b []byte) {
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Write(b)
}

// Submit принимает заявку. В кластере она уходит в журнал Raft (или лидеру),
// без кластера применяется сразу. Возвращает подписанную запись журнала (квитанцию).
func (n *Notary) Submit(req []byte) ([]byte, error) {
	if n.cluster != nil {
		return n.cluster.Submit(req)
	}
	cmd, err := n.Prepare(req, n.now())
	if err != nil {
		return nil, err
	}
	n.localMu.Lock()
	defer n.localMu.Unlock()
	return n.Apply(n.lastApplied()+1, cmd)
}

// Prepare — всё недетерминированное: подписи, аттестация (сеть, список отзыва), время.
// Результат — команда, которую каждый сервер кластера применит одинаково.
func (n *Notary) Prepare(req []byte, now time.Time) ([]byte, error) {
	r := NewR(req)
	txType := r.U8()
	var actor [32]byte
	copy(actor[:], r.Fixed(32))
	body := r.Bytes(MaxTxBody)
	var sig [64]byte
	copy(sig[:], r.Fixed(64))
	attachment := r.Bytes(48 << 10)
	if err := r.Done(); err != nil {
		return nil, reject(400, "malformed transaction")
	}
	if !ed25519.Verify(actor[:], actorMessage(txType, actor, body), sig[:]) {
		return nil, reject(401, "bad actor signature")
	}
	// Права администратора проверяются только здесь (на лидере): в Apply попадают уже одобренные команды,
	// поэтому разные SC_ADMIN_KEYS на серверах кластера не разводят их журналы.
	if err := n.prepareDist(txType, actor, body); err != nil {
		return nil, err
	}
	if txType == TxAdmin {
		if !n.IsAdmin(actor) {
			return nil, reject(403, "only an administrator can manage administrators")
		}
		ab, err := ParseAdmin(body)
		if err != nil {
			return nil, reject(400, "bad admin body")
		}
		if n.admins[ab.Target] {
			return nil, reject(409, "this administrator is set in SC_ADMIN_KEYS on the server and can be changed only there")
		}
	}
	var secLevel byte
	if txType == TxRegister {
		reg, err := ParseRegister(body)
		if err != nil {
			return nil, reject(400, "bad register body")
		}
		if n.cfg.Attestation {
			if !n.checkChallenge(reg.Nonce, now) {
				return nil, reject(401, "unknown or expired attestation challenge")
			}
			chain, err := parseChain(attachment)
			if err != nil {
				return nil, reject(400, "bad attestation chain")
			}
			if secLevel, err = n.att.Verify(chain, attestationChallenge(reg.Nonce, actor)); err != nil {
				return nil, reject(403, err.Error())
			}
		} else {
			secLevel = reg.SecLevel
		}
	}
	cmd := &W{}
	cmd.U8(1)
	cmd.U64(uint64(now.UnixMilli()))
	cmd.U8(secLevel)
	cmd.U8(txType)
	cmd.Fixed(actor[:])
	cmd.Bytes(body)
	cmd.Fixed(sig[:])
	return cmd.Out(), nil
}

func (n *Notary) lastApplied() uint64 {
	var v uint64
	n.db.View(func(tx *bolt.Tx) error {
		if b := tx.Bucket(bNotaryMeta).Get(n.applyKey); len(b) == 8 {
			v = binary.BigEndian.Uint64(b)
		}
		return nil
	})
	return v
}

// Apply детерминированно исполняет команду с номером index. Повтор того же номера
// (после перезапуска Raft переигрывает журнал) ничего не меняет.
func (n *Notary) Apply(index uint64, cmd []byte) ([]byte, error) {
	r := NewR(cmd)
	if r.U8() != 1 {
		return nil, reject(400, "unknown command version")
	}
	now := time.UnixMilli(int64(r.U64()))
	secLevel := r.U8()
	txType := r.U8()
	var actor [32]byte
	copy(actor[:], r.Fixed(32))
	body := r.Bytes(MaxTxBody)
	var sig [64]byte
	copy(sig[:], r.Fixed(64))
	if err := r.Done(); err != nil {
		return nil, reject(400, "malformed command")
	}

	var out []byte
	var skipped bool
	err := n.db.Update(func(tx *bolt.Tx) error {
		meta := tx.Bucket(bNotaryMeta)
		if b := meta.Get(n.applyKey); len(b) == 8 && binary.BigEndian.Uint64(b) >= index {
			skipped = true
			return nil
		}
		if err := meta.Put(n.applyKey, u64key(index)); err != nil {
			return err
		}
		t := &notaryTx{n: n, tx: tx, actor: actor, now: now}
		if existing, done, err := t.apply(txType, body, secLevel); err != nil {
			return err
		} else if done {
			out = existing
			return nil
		}
		seq, err := tx.Bucket(bLedger).NextSequence()
		if err != nil {
			return err
		}
		e := &Entry{Seq: seq, TS: uint64(now.UnixMilli()), Type: txType, Actor: actor, Body: body, ActorSig: sig, Transfers: t.transfers}
		copy(e.Prev[:], meta.Get([]byte("head")))
		raw := e.Encode(n.id.Sign)
		head := sha256.Sum256(raw)
		if err := meta.Put([]byte("head"), head[:]); err != nil {
			return err
		}
		if err := t.finish(seq); err != nil {
			return err
		}
		out = raw
		return tx.Bucket(bLedger).Put(u64key(seq), raw)
	})
	if skipped {
		return nil, reject(409, "command already applied")
	}
	var te *txError
	if errors.As(err, &te) {
		// Отказ по правилам тоже «применён»: номер фиксируется, состояние не меняется.
		if uerr := n.db.Update(func(tx *bolt.Tx) error { return tx.Bucket(bNotaryMeta).Put(n.applyKey, u64key(index)) }); uerr != nil {
			return nil, uerr
		}
	}
	return out, err
}

func parseChain(b []byte) ([][]byte, error) {
	r := NewR(b)
	cnt := r.UV()
	if cnt > 10 {
		return nil, errBadFormat
	}
	var chain [][]byte
	for i := uint64(0); i < cnt; i++ {
		chain = append(chain, r.Bytes(16<<10))
	}
	return chain, r.Done()
}

type notaryTx struct {
	n         *Notary
	tx        *bolt.Tx
	actor     [32]byte
	now       time.Time
	transfers []Transfer
	after     []func(seq uint64) error // действия, которым нужен номер записи
}

func (t *notaryTx) finish(seq uint64) error {
	for _, f := range t.after {
		if err := f(seq); err != nil {
			return err
		}
	}
	return nil
}

func getJ[T any](b *bolt.Bucket, key []byte) (*T, bool) {
	raw := b.Get(key)
	if raw == nil {
		return nil, false
	}
	var v T
	if json.Unmarshal(raw, &v) != nil {
		return nil, false
	}
	return &v, true
}

func putJ(b *bolt.Bucket, key []byte, v any) error {
	raw, _ := json.Marshal(v)
	return b.Put(key, raw)
}

func (t *notaryTx) account(key [32]byte) (*Account, bool) {
	return getJ[Account](t.tx.Bucket(bAccounts), key[:])
}

func (t *notaryTx) saveAccount(key [32]byte, a *Account) error {
	return putJ(t.tx.Bucket(bAccounts), key[:], a)
}

// move переводит баллы (from = нули — выпуск новых) и записывает перевод в журнал.
func (t *notaryTx) move(from, to [32]byte, amount uint32) error {
	if amount == 0 {
		return nil
	}
	if !isZero(from[:]) {
		a, ok := t.account(from)
		if !ok {
			return reject(400, "unknown account")
		}
		a.Balance -= int64(amount)
		if err := t.saveAccount(from, a); err != nil {
			return err
		}
	}
	b, ok := t.account(to)
	if !ok {
		return reject(400, "unknown account")
	}
	b.Balance += int64(amount)
	if err := t.saveAccount(to, b); err != nil {
		return err
	}
	t.transfers = append(t.transfers, Transfer{From: from, To: to, Amount: amount})
	return nil
}

func (t *notaryTx) useNonce(nonce []byte) error {
	if len(nonce) < 8 {
		return reject(400, "nonce too short")
	}
	key := append(append([]byte(nil), t.actor[:]...), nonce...)
	b := t.tx.Bucket(bNonces)
	if b.Get(key) != nil {
		return reject(409, "duplicate transaction")
	}
	return b.Put(key, u64key(uint64(t.now.UnixMilli())))
}

func (t *notaryTx) activeActor() (*Account, error) {
	a, ok := t.account(t.actor)
	if !ok {
		return nil, reject(403, "not registered")
	}
	if a.Disabled {
		return nil, reject(403, "this key was replaced by a newer one on the same device")
	}
	return a, nil
}

func (t *notaryTx) market(id [16]byte) (*MarketRecord, bool) {
	return getJ[MarketRecord](t.tx.Bucket(bMarket), id[:])
}

func (t *notaryTx) saveMarket(id [16]byte, m *MarketRecord) error {
	return putJ(t.tx.Bucket(bMarket), id[:], m)
}

func keyFromHex(s string) [32]byte {
	var k [32]byte
	b, _ := hex.DecodeString(s)
	copy(k[:], b)
	return k
}

// apply исполняет правила; done=true — повторный запрос, возвращается уже выданная квитанция.
func (t *notaryTx) apply(txType byte, body []byte, secLevel byte) ([]byte, bool, error) {
	cfg := t.n.cfg
	actorHex := hex.EncodeToString(t.actor[:])
	if handled, err := t.applyDist(txType, body); handled {
		return nil, false, err
	}
	switch txType {
	case TxRegister:
		reg, _ := ParseRegister(body)
		if err := t.useNonce(reg.Nonce); err != nil {
			return nil, false, err
		}
		if _, ok := t.account(t.actor); ok {
			return nil, false, reject(409, "already registered")
		}
		devHex := hex.EncodeToString(reg.DeviceHash[:])
		acc := &Account{Device: devHex, Box: hex.EncodeToString(reg.Box[:]), SecLevel: secLevel, Registered: t.now.UnixMilli()}
		if err := t.saveAccount(t.actor, acc); err != nil {
			return nil, false, err
		}
		devices := t.tx.Bucket(bDevices)
		if old := devices.Get(reg.DeviceHash[:]); old != nil {
			// Тот же телефон с новым ключом (переустановка): баланс переходит, старый ключ отключается.
			var oldKey [32]byte
			copy(oldKey[:], old)
			if oa, ok := t.account(oldKey); ok {
				if oa.Balance > 0 {
					if err := t.move(oldKey, t.actor, uint32(min(oa.Balance, int64(^uint32(0))))); err != nil {
						return nil, false, err
					}
					oa, _ = t.account(oldKey)
				}
				oa.Disabled = true
				if err := t.saveAccount(oldKey, oa); err != nil {
					return nil, false, err
				}
			}
		} else if err := t.move([32]byte{}, t.actor, cfg.Starter); err != nil {
			return nil, false, err
		}
		return nil, false, devices.Put(reg.DeviceHash[:], t.actor[:])

	case TxPublish:
		p, err := ParsePublish(body)
		if err != nil {
			return nil, false, reject(400, "bad publish body")
		}
		if err := t.useNonce(p.Nonce); err != nil {
			return nil, false, err
		}
		if _, err := t.activeActor(); err != nil {
			return nil, false, err
		}
		if p.Price == 0 || p.Price > cfg.MaxPrice {
			return nil, false, reject(400, "price out of range")
		}
		if cfg.FixedPrice > 0 && p.Price != cfg.FixedPrice {
			return nil, false, reject(400, "the price is fixed")
		}
		m, ok := t.market(p.RecordID)
		if ok {
			if m.Publisher != actorHex {
				return nil, false, reject(403, "record belongs to another publisher")
			}
			if p.Version <= m.Version {
				return nil, false, reject(409, "version must increase")
			}
			if m.State == StateFailed || m.State == StateStale || m.State == StateReplaced {
				m.State, m.RefundDevices, m.TicketHolder, m.TicketExp = StateUnverified, nil, "", 0
				m.ReplacedBy = ""
			}
			m.Reports = nil // новая версия — жалобы на старый пароль не в счёт
		} else {
			m = &MarketRecord{Publisher: actorHex, State: StateUnverified}
		}
		m.CID, m.Version, m.Price = hex.EncodeToString(p.CID[:]), p.Version, p.Price
		return nil, false, t.saveMarket(p.RecordID, m)

	case TxTicket, TxPurchase:
		a, err := ParseAccess(body)
		if err != nil {
			return nil, false, reject(400, "bad access body")
		}
		if err := t.useNonce(a.Nonce); err != nil {
			return nil, false, err
		}
		acc, err := t.activeActor()
		if err != nil {
			return nil, false, err
		}
		if !acc.Member && !cfg.OpenPasswords {
			return nil, false, reject(403, "password is available only with full access")
		}
		m, ok := t.market(a.RecordID)
		if !ok {
			return nil, false, reject(404, "record is not published")
		}
		if m.Publisher != hex.EncodeToString(a.Publisher[:]) {
			return nil, false, reject(400, "wrong publisher in request")
		}
		if m.Publisher == actorHex {
			return nil, false, reject(403, "this is your own record")
		}
		pub, _ := t.account(a.Publisher)
		if pub != nil && pub.Device == acc.Device {
			return nil, false, reject(403, "publisher and buyer are the same device")
		}
		if txType == TxTicket {
			if !(m.State == StateUnverified || (m.State == StateTicketed && t.now.UnixMilli() > m.TicketExp)) {
				return nil, false, reject(409, "record is not waiting for verification")
			}
			day := t.now.UTC().Format("2006-01-02")
			if acc.TicketDay != day {
				acc.TicketDay, acc.Tickets = day, 0
			}
			if acc.Tickets >= cfg.TicketsPerDay {
				return nil, false, reject(429, "daily verification limit reached")
			}
			acc.Tickets++
			if err := t.saveAccount(t.actor, acc); err != nil {
				return nil, false, err
			}
			m.State, m.TicketHolder = StateTicketed, actorHex
			m.TicketExp = t.now.Add(cfg.TicketTTL).UnixMilli()
			t.after = append(t.after, func(seq uint64) error {
				m.TicketSeq = seq
				return t.saveMarket(a.RecordID, m)
			})
			return nil, false, nil
		}
		// PURCHASE
		if m.State != StateConfirmed {
			return nil, false, reject(409, "record is not confirmed yet")
		}
		idx := append(append([]byte(nil), a.RecordID[:]...), t.actor[:]...)
		if seqRaw := t.tx.Bucket(bPurchaseIdx).Get(idx); seqRaw != nil {
			return append([]byte(nil), t.tx.Bucket(bLedger).Get(seqRaw)...), true, nil
		}
		if acc.Balance < int64(m.Price) {
			return nil, false, reject(402, "not enough points")
		}
		if err := t.move(t.actor, a.Publisher, m.Price); err != nil {
			return nil, false, err
		}
		t.after = append(t.after, func(seq uint64) error {
			p := &Purchase{Buyer: actorHex, Publisher: m.Publisher, RecordID: hex.EncodeToString(a.RecordID[:]), Price: m.Price, TS: t.now.UnixMilli()}
			if err := putJ(t.tx.Bucket(bPurchases), u64key(seq), p); err != nil {
				return err
			}
			return t.tx.Bucket(bPurchaseIdx).Put(idx, u64key(seq))
		})
		return nil, false, nil

	case TxConfirm:
		c, err := ParseConfirm(body)
		if err != nil {
			return nil, false, reject(400, "bad confirm body")
		}
		if err := t.useNonce(c.Nonce); err != nil {
			return nil, false, err
		}
		if _, err := t.activeActor(); err != nil {
			return nil, false, err
		}
		m, ok := t.market(c.RecordID)
		if !ok || m.State != StateTicketed || m.TicketHolder != actorHex || m.TicketSeq != c.TicketSeq {
			return nil, false, reject(409, "no active verification ticket")
		}
		if t.now.UnixMilli() > m.TicketExp+int64(30*time.Minute/time.Millisecond) {
			return nil, false, reject(410, "verification ticket expired")
		}
		if c.OK == 1 {
			m.State = StateConfirmed
			// Подтвердили пароль, которым другой участник заменил нерабочий: старая запись снимается.
			if m.Replaces != "" {
				var oid [16]byte
				ob, _ := hex.DecodeString(m.Replaces)
				copy(oid[:], ob)
				if old, ok := t.market(oid); ok && old.ReplacedBy == hex.EncodeToString(c.RecordID[:]) && old.State != StateReplaced {
					old.State = StateReplaced
					if err := t.saveMarket(oid, old); err != nil {
						return nil, false, err
					}
				}
			}
			if err := t.move([32]byte{}, keyFromHex(m.Publisher), cfg.PublishReward); err != nil {
				return nil, false, err
			}
			if err := t.move([32]byte{}, t.actor, cfg.ConfirmReward); err != nil {
				return nil, false, err
			}
		} else {
			m.State = StateFailed
		}
		return nil, false, t.saveMarket(c.RecordID, m)

	case TxGrant:
		g, err := ParseGrant(body)
		if err != nil {
			return nil, false, reject(400, "bad grant body")
		}
		if err := t.useNonce(g.Nonce); err != nil {
			return nil, false, err
		}
		if g2, ok := getJ[GroupState](t.tx.Bucket(bNotaryMeta), metaGroup); ok {
			if g2.Sign != actorHex {
				return nil, false, reject(403, "must be signed by the admin group key")
			}
		} else if _, err := t.activeActor(); err != nil {
			return nil, false, err
		}
		if g.Amount == 0 || g.Amount > MaxGrant {
			return nil, false, reject(400, "amount out of range")
		}
		to, ok := t.account(g.To)
		if !ok {
			return nil, false, reject(404, "recipient is not registered")
		}
		if to.Disabled {
			return nil, false, reject(409, "recipient key was replaced by a newer one on the same device")
		}
		return nil, false, t.move([32]byte{}, g.To, g.Amount)

	case TxAdmin:
		ab, err := ParseAdmin(body)
		if err != nil {
			return nil, false, reject(400, "bad admin body")
		}
		if err := t.useNonce(ab.Nonce); err != nil {
			return nil, false, err
		}
		if _, err := t.activeActor(); err != nil {
			return nil, false, err
		}
		b := t.tx.Bucket(bAdmins)
		if !ab.Add {
			// Снять из админов можно только самого себя.
			if ab.Target != t.actor {
				return nil, false, reject(403, "you can remove only yourself from administrators")
			}
			if b.Get(ab.Target[:]) == nil {
				return nil, false, reject(404, "not an administrator")
			}
			return nil, false, b.Delete(ab.Target[:])
		}
		if b.Get(ab.Target[:]) != nil {
			return nil, false, reject(409, "already an administrator")
		}
		to, ok := t.account(ab.Target)
		if !ok {
			return nil, false, reject(404, "only a registered participant can become an administrator")
		}
		if to.Disabled {
			return nil, false, reject(409, "this key was replaced by a newer one on the same device")
		}
		return nil, false, b.Put(ab.Target[:], t.actor[:])

	case TxRefund:
		rf, err := ParseRefund(body)
		if err != nil {
			return nil, false, reject(400, "bad refund body")
		}
		if err := t.useNonce(rf.Nonce); err != nil {
			return nil, false, err
		}
		acc, err := t.activeActor()
		if err != nil {
			return nil, false, err
		}
		pb := t.tx.Bucket(bPurchases)
		p, ok := getJ[Purchase](pb, u64key(rf.PurchaseSeq))
		if !ok || p.Buyer != actorHex {
			return nil, false, reject(404, "purchase not found")
		}
		if p.Refunded {
			return nil, false, reject(409, "already refunded")
		}
		if p.Access {
			return nil, false, reject(400, "free access has nothing to refund")
		}
		if t.now.UnixMilli()-p.TS > cfg.RefundWindow.Milliseconds() {
			return nil, false, reject(410, "refund window is over")
		}
		if err := t.move(keyFromHex(p.Publisher), t.actor, p.Price); err != nil {
			return nil, false, err
		}
		p.Refunded = true
		if err := putJ(pb, u64key(rf.PurchaseSeq), p); err != nil {
			return nil, false, err
		}
		var rid [16]byte
		b, _ := hex.DecodeString(p.RecordID)
		copy(rid[:], b)
		if m, ok := t.market(rid); ok {
			seen := false
			for _, d := range m.RefundDevices {
				seen = seen || d == acc.Device
			}
			if !seen {
				m.RefundDevices = append(m.RefundDevices, acc.Device)
			}
			if len(m.RefundDevices) >= cfg.RefundLimit {
				m.State = StateStale
			}
			return nil, false, t.saveMarket(rid, m)
		}
		return nil, false, nil
	}
	return nil, false, reject(400, "unknown transaction type")
}
