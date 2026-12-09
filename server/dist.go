package main

// Распределённая администрация и доступ по ключам. Главного сервера нет:
//   - администраторы держат общий ключ группы (Ed25519 + X25519). Назначение, снятие и начисления
//     подписываются ключом группы — по журналу видно «это сделал администратор», но не кто именно;
//   - базу знаний шифрует ключ библиотеки; его получают администраторы и те, кому они его выдали;
//   - список узлов-нотариусов ведут администраторы через журнал, новый узел получает ключ нотариуса сам;
//   - всё это лежит в журнале, а журнал целиком есть у каждого узла.

import (
	"bytes"
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"os"
	"strings"
	"time"

	bolt "go.etcd.io/bbolt"
)

const (
	TxAdminKeys   byte = 9  // ключ группы администраторов: создание (эпоха 1) или смена состава
	TxLibKeys     byte = 10 // ключ базы знаний: новая эпоха и конверты читателям
	TxNotaryNodes byte = 11 // список узлов, которые ведут журнал
	TxUse         byte = 12 // сеть подключилась по выданному паролю: автору новые баллы
	TxNearby      byte = 13 // бесплатный доступ к сети, которую телефон видит рядом (квитанция для хранителей)
	TxMemberBuy   byte = 14 // купить обычный доступ (полный каталог): цена сгорает
	TxMemberSet   byte = 15 // администратор даёт или забирает обычный доступ
	TxReport      byte = 16 // пароль не подошёл (телефон проверил подключением)
	TxReplace     byte = 17 // другой участник опубликовал рабочий пароль вместо нерабочего
	TxOcrServed   byte = 18 // узел распознал снимок этого участника: узлу баллы
)

// AdminKeysBody: u32 epoch  K32 sign  K32 box  uv n × bytes memberEnv  bytes vault  bytes nonce  bytes proof.
// memberEnv = wrap(seed64, memberBox, "SCADM1"‖epoch), vault = wrap(vaultPayload, box, "SCVLT1"‖epoch).
// proof (только для эпохи 1) = K32 creator ‖ S64 Ed25519(creator, "SCGEN1"‖sign‖box), creator ∈ SC_ADMIN_KEYS.
type AdminKeysBody struct {
	Epoch     uint32
	Sign, Box [32]byte
	Envelopes [][]byte
	Vault     []byte
	Nonce     []byte
	Proof     []byte
	// Состав администрации — скрытыми отпечатками c = SHA-256("SCADMC1"‖ключ‖r), r — секрет участника (лежит в сейфе).
	// По ним узлы проверяют, что убрать можно только себя, но не видят, кто администратор. Отпечаток участника
	// не меняется от эпохи к эпохе.
	Members [][32]byte
	HasList bool
	// Leave = K32 ключ ‖ H32 r ‖ S64 Ed25519(ключ, "SCLEAVE1"‖epoch): администратор уходит сам и раскрывает свой отпечаток.
	Leave []byte
}

func ParseAdminKeysBody(b []byte) (*AdminKeysBody, error) {
	r := NewR(b)
	x := &AdminKeysBody{Epoch: r.U32()}
	copy(x.Sign[:], r.Fixed(32))
	copy(x.Box[:], r.Fixed(32))
	n := r.UV()
	if n > 256 {
		return nil, errBadFormat
	}
	for i := uint64(0); i < n; i++ {
		x.Envelopes = append(x.Envelopes, r.Bytes(256))
	}
	x.Vault = r.Bytes(64 << 10)
	x.Nonce = r.Bytes(64)
	x.Proof = r.Bytes(96)
	if r.Rest() > 0 {
		x.HasList = true
		m := r.UV()
		if m > 256 {
			return nil, errBadFormat
		}
		for i := uint64(0); i < m; i++ {
			var k [32]byte
			copy(k[:], r.Fixed(32))
			x.Members = append(x.Members, k)
		}
		x.Leave = r.Bytes(128)
	}
	return x, r.Done()
}

func genesisMessage(sign, box [32]byte) []byte {
	return append(append([]byte("SCGEN1"), sign[:]...), box[:]...)
}

// LibKeysBody: u32 libEpoch  K32 libBox  uv n × bytes readerEnv  bytes vault  bytes nonce.
type LibKeysBody struct {
	Epoch     uint32
	Box       [32]byte
	Envelopes [][]byte
	Vault     []byte
	Nonce     []byte
}

func ParseLibKeys(b []byte) (*LibKeysBody, error) {
	r := NewR(b)
	x := &LibKeysBody{Epoch: r.U32()}
	copy(x.Box[:], r.Fixed(32))
	n := r.UV()
	if n > 4096 {
		return nil, errBadFormat
	}
	for i := uint64(0); i < n; i++ {
		x.Envelopes = append(x.Envelopes, r.Bytes(4096))
	}
	x.Vault = r.Bytes(256 << 10)
	x.Nonce = r.Bytes(64)
	return x, r.Done()
}

// NotaryNode — узел, который ведёт журнал (голосует в Raft).
type NotaryNode struct {
	ID   string `json:"id"`
	HTTP string `json:"http"`
	Raft string `json:"raft"`
	Sign string `json:"sign"` // ключ узла (hex): по нему узел получает ключ нотариуса
}

// NotaryNodesBody: uv n × (str id  str http  str raft  K32 nodeSign)  bytes nonce.
func ParseNotaryNodes(b []byte) ([]NotaryNode, []byte, error) {
	r := NewR(b)
	n := r.UV()
	if n > 15 {
		return nil, nil, errBadFormat
	}
	var out []NotaryNode
	seen := map[string]bool{}
	for i := uint64(0); i < n; i++ {
		nn := NotaryNode{ID: r.Str(64), HTTP: r.Str(256), Raft: r.Str(256)}
		nn.Sign = hex.EncodeToString(r.Fixed(32))
		if nn.ID == "" || seen[nn.ID] {
			return nil, nil, errBadFormat
		}
		seen[nn.ID] = true
		out = append(out, nn)
	}
	nonce := r.Bytes(64)
	return out, nonce, r.Done()
}

// --- Состояние в n_meta ---

type GroupState struct {
	Epoch   uint32   `json:"epoch"`
	Sign    string   `json:"sign"`
	Box     string   `json:"box"`
	Members []string `json:"members,omitempty"` // скрытые отпечатки состава; nil — запись до версии 5.0
}

// AdminCommitment — скрытый отпечаток администратора.
func AdminCommitment(key, r [32]byte) [32]byte {
	return sha256.Sum256(append(append([]byte("SCADMC1"), key[:]...), r[:]...))
}

func leaveMessage(epoch uint32) []byte {
	return binary.BigEndian.AppendUint32([]byte("SCLEAVE1"), epoch)
}

type LibState struct {
	Epoch uint32 `json:"epoch"`
	Box   string `json:"box"`
}

var (
	metaGroup       = []byte("group")
	metaLib         = []byte("lib")
	metaNotaryNodes = []byte("notaryNodes")
)

func (n *Notary) Group() (*GroupState, bool) {
	var g *GroupState
	var ok bool
	n.db.View(func(tx *bolt.Tx) error {
		g, ok = getJ[GroupState](tx.Bucket(bNotaryMeta), metaGroup)
		return nil
	})
	return g, ok
}

func (n *Notary) Lib() (*LibState, bool) {
	var l *LibState
	var ok bool
	n.db.View(func(tx *bolt.Tx) error {
		l, ok = getJ[LibState](tx.Bucket(bNotaryMeta), metaLib)
		return nil
	})
	return l, ok
}

func (n *Notary) NotaryNodes() []NotaryNode {
	var out []NotaryNode
	n.db.View(func(tx *bolt.Tx) error {
		if raw := tx.Bucket(bNotaryMeta).Get(metaNotaryNodes); raw != nil {
			json.Unmarshal(raw, &out)
		}
		return nil
	})
	return out
}

// groupActor — заявка подписана текущим ключом группы администраторов.
func (n *Notary) groupActor(actor [32]byte) bool {
	g, ok := n.Group()
	return ok && g.Sign == hex.EncodeToString(actor[:])
}

// prepareDist — проверки, которые зависят от настроек этого сервера (выполняются только на лидере).
func (n *Notary) prepareDist(txType byte, actor [32]byte, body []byte) error {
	_, hasGroup := n.Group()
	switch txType {
	case TxAdminKeys:
		ak, err := ParseAdminKeysBody(body)
		if err != nil {
			return reject(400, "bad admin keys body")
		}
		if hasGroup {
			return nil // смена состава: подпись старого ключа группы проверит Apply
		}
		// Первая эпоха: создать администрацию может только ключ из SC_ADMIN_KEYS.
		if ak.Epoch != 1 || actor != ak.Sign || len(ak.Proof) != 96 {
			return reject(403, "the first admin group must be self-signed and carry a creator proof")
		}
		var creator [32]byte
		copy(creator[:], ak.Proof[:32])
		if !n.admins[creator] || !ed25519.Verify(creator[:], genesisMessage(ak.Sign, ak.Box), ak.Proof[32:]) {
			return reject(403, "only a key from SC_ADMIN_KEYS can create the admin group")
		}
	case TxGrant:
		if hasGroup {
			if !n.groupActor(actor) {
				return reject(403, "only the admin group key can grant points")
			}
		} else if !n.IsAdmin(actor) {
			return reject(403, "only an administrator can grant points")
		}
	case TxAdmin:
		if hasGroup {
			return reject(410, "administrators are now managed by the admin group key")
		}
	}
	return nil
}

// applyDist исполняет новые типы заявок; handled=false — не наш тип.
func (t *notaryTx) applyDist(txType byte, body []byte) (handled bool, err error) {
	meta := t.tx.Bucket(bNotaryMeta)
	group, hasGroup := getJ[GroupState](meta, metaGroup)
	isGroup := hasGroup && group.Sign == hex.EncodeToString(t.actor[:])
	switch txType {
	case TxNearby, TxUse:
		return true, t.applyNearby(txType, body)

	case TxReport, TxReplace:
		return true, t.applyReport(txType, body)

	case TxOcrServed:
		return true, t.applyOcr(body)

	case TxMemberBuy:
		// Тело: bytes nonce [K32 получатель]. Без получателя — доступ себе, с ним — в подарок другому участнику.
		r := NewR(body)
		nonce := r.Bytes(64)
		target := t.actor
		if r.Rest() > 0 {
			copy(target[:], r.Fixed(32))
		}
		if r.Done() != nil {
			return true, reject(400, "bad member body")
		}
		if err := t.useNonce(nonce); err != nil {
			return true, err
		}
		acc, err := t.activeActor()
		if err != nil {
			return true, err
		}
		dst := acc
		if target != t.actor {
			d, ok := t.account(target)
			if !ok || d.Disabled {
				return true, reject(404, "recipient is not an active participant")
			}
			dst = d
		}
		if dst.Member {
			return true, reject(409, "already has full access")
		}
		price := t.n.cfg.MemberPrice
		if price == 0 {
			price = 100
		}
		if acc.Balance < int64(price) {
			return true, reject(402, "not enough points")
		}
		// Баллы сгорают: перевод на нулевой ключ, у которого нет счёта.
		acc.Balance -= int64(price)
		t.transfers = append(t.transfers, Transfer{From: t.actor, To: [32]byte{}, Amount: price})
		if target == t.actor {
			acc.Member = true
			acc.Bought = true
			return true, t.saveAccount(t.actor, acc)
		}
		if err := t.saveAccount(t.actor, acc); err != nil {
			return true, err
		}
		dst.Member = true
		dst.Bought = true
		return true, t.saveAccount(target, dst)

	case TxMemberSet:
		if !isGroup {
			return true, reject(403, "must be signed by the admin group key")
		}
		r := NewR(body)
		var target [32]byte
		copy(target[:], r.Fixed(32))
		on := r.U8() == 1
		nonce := r.Bytes(64)
		if r.Done() != nil {
			return true, reject(400, "bad member body")
		}
		if err := t.useNonce(nonce); err != nil {
			return true, err
		}
		acc, ok := t.account(target)
		if !ok || acc.Disabled {
			return true, reject(404, "participant not found")
		}
		if !on && acc.Bought {
			return true, reject(403, "purchased access cannot be taken away")
		}
		acc.Member = on
		return true, t.saveAccount(target, acc)

	case TxAdminKeys:
		ak, err := ParseAdminKeysBody(body)
		if err != nil {
			return true, reject(400, "bad admin keys body")
		}
		if err := t.useNonce(ak.Nonce); err != nil {
			return true, err
		}
		want := uint32(1)
		if hasGroup {
			if !isGroup {
				return true, reject(403, "must be signed by the current admin group key")
			}
			want = group.Epoch + 1
		} else if t.actor != ak.Sign {
			return true, reject(403, "the first admin group must be self-signed")
		}
		if ak.Epoch != want || len(ak.Envelopes) == 0 {
			return true, reject(409, "wrong admin group epoch")
		}
		gs := &GroupState{Epoch: ak.Epoch, Sign: hex.EncodeToString(ak.Sign[:]), Box: hex.EncodeToString(ak.Box[:])}
		if ak.HasList {
			if len(ak.Members) != len(ak.Envelopes) {
				return true, reject(400, "member list does not match envelopes")
			}
			next := map[string]bool{}
			for _, k := range ak.Members {
				h := hex.EncodeToString(k[:])
				if next[h] {
					return true, reject(400, "duplicate admin")
				}
				next[h] = true
				gs.Members = append(gs.Members, h)
			}
			// Снять администратора может только он сам: убрать из состава можно не больше одного —
			// того, кто подписал уход.
			if hasGroup && group.Members != nil {
				var removed []string
				for _, h := range group.Members {
					if !next[h] {
						removed = append(removed, h)
					}
				}
				if len(removed) > 1 {
					return true, reject(403, "an administrator can remove only themselves")
				}
				if len(removed) == 1 {
					var key, r [32]byte
					ok := len(ak.Leave) == 128
					if ok {
						copy(key[:], ak.Leave[:32])
						copy(r[:], ak.Leave[32:64])
						c := AdminCommitment(key, r)
						ok = hex.EncodeToString(c[:]) == removed[0] && ed25519.Verify(key[:], leaveMessage(ak.Epoch), ak.Leave[64:])
					}
					if !ok {
						return true, reject(403, "an administrator can remove only themselves")
					}
				}
			}
		} else if hasGroup && group.Members != nil {
			return true, reject(400, "the admin list is required")
		}
		return true, putJ(meta, metaGroup, gs)

	case TxLibKeys, TxNotaryNodes:
		if !isGroup {
			return true, reject(403, "must be signed by the admin group key")
		}
		if txType == TxNotaryNodes {
			nodes, nonce, err := ParseNotaryNodes(body)
			if err != nil {
				return true, reject(400, "bad notary nodes body")
			}
			if err := t.useNonce(nonce); err != nil {
				return true, err
			}
			if len(nodes) == 0 {
				return true, reject(400, "at least one notary node is required")
			}
			return true, putJ(meta, metaNotaryNodes, nodes)
		}
		lk, err := ParseLibKeys(body)
		if err != nil {
			return true, reject(400, "bad library keys body")
		}
		if err := t.useNonce(lk.Nonce); err != nil {
			return true, err
		}
		cur, _ := getJ[LibState](meta, metaLib)
		if (cur == nil && lk.Epoch != 1) || (cur != nil && lk.Epoch != cur.Epoch+1) {
			return true, reject(409, "wrong library epoch")
		}
		return true, putJ(meta, metaLib, &LibState{Epoch: lk.Epoch, Box: hex.EncodeToString(lk.Box[:])})
	}
	return false, nil
}

// --- Подписанные объекты сети (полная репликация на все узлы) ---
//
//	"SCK2" I16 id  K32 signer  u64 version  u32 libEpoch  bytes sealed  S64 sig   — запись базы знаний
//	"SCV1" I16 id  K32 signer  u64 version  bytes sealed  S64 sig                — личная запись владельца
//	"SCG1" I16 id  K32 signer  u64 version  bytes sealed  S64 sig                — доступ к личной записи
//
// sealed читает только тот, у кого есть ключ; узлы проверяют подпись и что автор — участник сети.
type Object struct {
	Magic   string
	ID      [16]byte
	Signer  [32]byte
	Version uint64
	CID     [32]byte
}

// SCM1 — замеры сигнала Wi-Fi (открытые, подписаны одноразовым ключом: автор не виден).
var objectLimits = map[string]int{"SCK2": 64 << 10, "SCV1": 16 << 10, "SCG1": 2 << 10, "SCM1": 8 << 10}

func ParseObject(b []byte) (*Object, error) {
	if len(b) < 4+16+32+8+64 {
		return nil, errBadFormat
	}
	magic := string(b[:4])
	limit, ok := objectLimits[magic]
	if !ok {
		return nil, errBadFormat
	}
	if len(b) > limit+256 {
		return nil, errors.New("object too large")
	}
	r := NewR(b)
	r.Fixed(4)
	o := &Object{Magic: magic}
	copy(o.ID[:], r.Fixed(16))
	copy(o.Signer[:], r.Fixed(32))
	o.Version = r.U64()
	if magic == "SCK2" {
		r.U32()
	}
	r.Bytes(limit)
	signed := r.Pos()
	sig := r.Fixed(64)
	if err := r.Done(); err != nil {
		return nil, err
	}
	if !ed25519.Verify(o.Signer[:], b[:signed], sig) {
		return nil, errors.New("bad object signature")
	}
	o.CID = sha256.Sum256(b)
	return o, nil
}

// --- Передача ключа нотариуса новому узлу из списка ---

func notaryKeyMessage(box [32]byte, ts uint64) []byte {
	return binary.BigEndian.AppendUint64(append([]byte("SCNK1"), box[:]...), ts)
}

// handleNotaryKey: K32 nodeSign  K32 nodeBox  u64 ts  S64 sig → wrap(ключ нотариуса, nodeBox).
func (n *Notary) handleNotaryKey(w http.ResponseWriter, r *http.Request) {
	raw, _ := io.ReadAll(io.LimitReader(r.Body, 1024))
	rd := NewR(raw)
	var sign, box [32]byte
	copy(sign[:], rd.Fixed(32))
	copy(box[:], rd.Fixed(32))
	ts := rd.U64()
	sig := rd.Fixed(64)
	if rd.Done() != nil || !ed25519.Verify(sign[:], notaryKeyMessage(box, ts), sig) {
		http.Error(w, "bad request", http.StatusBadRequest)
		return
	}
	if d := time.Since(time.UnixMilli(int64(ts))); d > 5*time.Minute || d < -5*time.Minute {
		http.Error(w, "stale request", http.StatusBadRequest)
		return
	}
	allowed := false
	for _, nn := range n.NotaryNodes() {
		allowed = allowed || nn.Sign == hex.EncodeToString(sign[:])
	}
	if !allowed {
		http.Error(w, "this node is not in the notary list", http.StatusForbidden)
		return
	}
	seed := append(append([]byte(nil), n.id.Sign.Seed()...), n.id.Box.Bytes()...)
	out, err := wrapShare(seed, box, []byte("SCNK1"))
	if err != nil {
		http.Error(w, err.Error(), http.StatusInternalServerError)
		return
	}
	writeBinary(w, out)
}

// NodeSelf — как добавить этот узел в список нотариусов (для приложения администратора).
type NodeSelf struct {
	ID   string `json:"id"`
	HTTP string `json:"http"`
	Raft string `json:"raft"`
	Sign string `json:"sign"`
	Box  string `json:"box"`
}

func (n *Notary) isNotaryNode(k [32]byte) bool {
	h := hex.EncodeToString(k[:])
	for _, nn := range n.NotaryNodes() {
		if nn.Sign == h {
			return true
		}
	}
	return false
}

// fetchNotaryKey запрашивает ключ журнала у работающего нотариуса (join — его http-адрес) и сохраняет в path.
// Нотариус выдаёт ключ, только если администраторы внесли этот узел в список (TxNotaryNodes).
func fetchNotaryKey(join string, node *ServerIdentity, path, socks string) error {
	if _, err := os.Stat(path); err == nil {
		return nil
	}
	ts := uint64(time.Now().UnixMilli())
	w := &W{}
	sign, box := node.SignPub(), node.BoxPub()
	w.Fixed(sign[:])
	w.Fixed(box[:])
	w.U64(ts)
	w.Fixed(ed25519.Sign(node.Sign, notaryKeyMessage(box, ts)))
	client := &http.Client{Timeout: 60 * time.Second}
	if socks != "" {
		client.Transport = &http.Transport{Proxy: func(*http.Request) (*url.URL, error) { return &url.URL{Scheme: "socks5", Host: socks}, nil }}
	}
	for attempt := 0; ; attempt++ {
		resp, err := client.Post(strings.TrimRight(join, "/")+"/n/v1/notary-key", "application/octet-stream", bytes.NewReader(w.Out()))
		if err == nil {
			raw, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
			resp.Body.Close()
			if resp.StatusCode == http.StatusOK {
				seed, err := unwrapShare(node.Box, raw, []byte("SCNK1"))
				if err != nil || len(seed) != 64 {
					return errors.New("cannot open the notary key")
				}
				log.Print("ключ нотариуса получен от ", join)
				return os.WriteFile(path, seed, 0o600)
			}
			err = fmt.Errorf("HTTP %d: %s", resp.StatusCode, strings.TrimSpace(string(raw)))
		}
		if attempt%10 == 0 {
			log.Printf("жду, пока администратор внесёт узел %x в список нотариусов: %v", sign[:6], err)
		}
		time.Sleep(30 * time.Second)
	}
}
func hexKey(k [32]byte) string { return hex.EncodeToString(k[:]) }

// MaxTxBody — предел тела заявки: конверты ключей администраторам и читателям базы знаний.
const MaxTxBody = 128 << 10

// UseBody: u64 accessSeq  bytes nonce.
func ParseUse(b []byte) (uint64, []byte, error) {
	r := NewR(b)
	seq := r.U64()
	nonce := r.Bytes(64)
	return seq, nonce, r.Done()
}

// applyNearby: доступ к сетям рядом бесплатный (не чаще AccessPerDay в сутки), автор получает новые баллы,
// когда по его паролю действительно подключились (один раз на доступ, не больше UseRewardsPerDay в сутки).
func (t *notaryTx) applyNearby(txType byte, body []byte) error {
	cfg := t.n.cfg
	actorHex := hex.EncodeToString(t.actor[:])
	day := t.now.UTC().Format("2006-01-02")
	acc, err := t.activeActor()
	if txType == TxNearby {
		a, perr := ParseAccess(body)
		if perr != nil {
			return reject(400, "bad access body")
		}
		if err := t.useNonce(a.Nonce); err != nil {
			return err
		}
		if err != nil {
			return err
		}
		if !acc.Member && !cfg.OpenPasswords {
			return reject(403, "password is available only with full access")
		}
		m, ok := t.market(a.RecordID)
		if !ok {
			return reject(404, "record is not published")
		}
		if m.Publisher != hex.EncodeToString(a.Publisher[:]) {
			return reject(400, "wrong publisher in request")
		}
		if m.State == StateFailed || m.State == StateStale || m.State == StateReplaced {
			return reject(409, "record does not work")
		}
		if m.Publisher == actorHex {
			return reject(403, "this is your own record")
		}
		if pub, _ := t.account(a.Publisher); pub != nil && pub.Device == acc.Device {
			return reject(403, "publisher and user are the same device")
		}
		if acc.AccessDay != day {
			acc.AccessDay, acc.Accesses = day, 0
		}
		limit := cfg.AccessPerDay
		if limit <= 0 {
			limit = 100
		}
		if acc.Member {
			limit *= 5 // с обычным доступом — весь каталог, а не только сети рядом
		}
		if acc.Accesses >= limit {
			return reject(429, "daily limit of nearby networks reached")
		}
		acc.Accesses++
		if err := t.saveAccount(t.actor, acc); err != nil {
			return err
		}
		t.after = append(t.after, func(seq uint64) error {
			p := &Purchase{Buyer: actorHex, Publisher: m.Publisher, RecordID: hex.EncodeToString(a.RecordID[:]), TS: t.now.UnixMilli(), Access: true}
			return putJ(t.tx.Bucket(bPurchases), u64key(seq), p)
		})
		return nil
	}
	// TxUse
	seq, nonce, perr := ParseUse(body)
	if perr != nil {
		return reject(400, "bad use body")
	}
	if err := t.useNonce(nonce); err != nil {
		return err
	}
	if err != nil {
		return err
	}
	pb := t.tx.Bucket(bPurchases)
	p, ok := getJ[Purchase](pb, u64key(seq))
	if !ok || !p.Access || p.Buyer != actorHex {
		return reject(404, "access not found")
	}
	if p.Used {
		return reject(409, "already rewarded")
	}
	if t.now.UnixMilli()-p.TS > 24*time.Hour.Milliseconds() {
		return reject(410, "access is too old")
	}
	p.Used = true
	if err := putJ(pb, u64key(seq), p); err != nil {
		return err
	}
	// Автору платят за каждого нового пользователя записи: повторные подключения того же устройства — без баллов.
	var rid [16]byte
	rb, _ := hex.DecodeString(p.RecordID)
	copy(rid[:], rb)
	if m, ok := t.market(rid); ok {
		for _, d := range m.UsedBy {
			if d == acc.Device {
				return nil
			}
		}
		m.UsedBy = append(m.UsedBy, acc.Device)
		if err := t.saveMarket(rid, m); err != nil {
			return err
		}
	}
	pubKey := keyFromHex(p.Publisher)
	pub, ok := t.account(pubKey)
	if !ok {
		return nil
	}
	if pub.Disabled {
		// Автор сменил ключ на том же телефоне (переустановка): баллы — его текущему ключу, как и баланс.
		dev, _ := hex.DecodeString(pub.Device)
		cur := t.tx.Bucket(bDevices).Get(dev)
		if len(cur) != 32 {
			return nil
		}
		copy(pubKey[:], cur)
		if pub, ok = t.account(pubKey); !ok || pub.Disabled {
			return nil
		}
	}
	if pub.RewardDay != day {
		pub.RewardDay, pub.Rewards = day, 0
	}
	limit := cfg.UseRewardsPerDay
	if limit <= 0 {
		limit = 100
	}
	reward := cfg.UseReward
	if reward == 0 {
		reward = 1
	}
	if pub.Rewards >= limit {
		return nil
	}
	pub.Rewards++
	if err := t.saveAccount(pubKey, pub); err != nil {
		return err
	}
	return t.move([32]byte{}, pubKey, reward)
}

// applyReport: «пароль не подошёл» и замена пароля другим участником.
//
//	REPORT  — I16 recordId  bytes nonce: одна жалоба с устройства на версию записи; ReportsToStale жалоб — запись снята.
//	REPLACE — I16 old  I16 new  bytes nonce: new — своя запись участника с рабочим паролем. Старая снимается сразу,
//	          если уже снята или не прошла проверку; иначе — когда кто-то другой подтвердит новый пароль.
func (t *notaryTx) applyReport(txType byte, body []byte) error {
	r := NewR(body)
	var oldID, newID [16]byte
	copy(oldID[:], r.Fixed(16))
	if txType == TxReplace {
		copy(newID[:], r.Fixed(16))
	}
	nonce := r.Bytes(64)
	if r.Done() != nil {
		return reject(400, "bad report body")
	}
	if err := t.useNonce(nonce); err != nil {
		return err
	}
	acc, err := t.activeActor()
	if err != nil {
		return err
	}
	actorHex := hex.EncodeToString(t.actor[:])
	old, ok := t.market(oldID)
	if !ok {
		return reject(404, "record is not published")
	}
	if old.State == StateReplaced {
		return reject(409, "record is already replaced")
	}
	if old.Publisher == actorHex {
		return reject(403, "this is your own record: update it instead")
	}
	reported := false
	for _, d := range old.Reports {
		reported = reported || d == acc.Device
	}
	if txType == TxReport {
		if !acc.Member && !t.n.cfg.OpenPasswords {
			return reject(403, "password is available only with full access")
		}
		if pub, _ := t.account(keyFromHex(old.Publisher)); pub != nil && pub.Device == acc.Device {
			return reject(403, "publisher and reporter are the same device")
		}
		if reported {
			return reject(409, "already reported from this device")
		}
		old.Reports = append(old.Reports, acc.Device)
		limit := t.n.cfg.ReportsToStale
		if limit <= 0 {
			limit = 2
		}
		if len(old.Reports) >= limit && old.State != StateFailed {
			old.State = StateStale
		}
		return t.saveMarket(oldID, old)
	}
	// REPLACE
	nm, ok := t.market(newID)
	if !ok || nm.Publisher != actorHex {
		return reject(403, "the new record must be published by you")
	}
	if !(old.State == StateFailed || old.State == StateStale || reported) {
		return reject(403, "report that the old password does not work first")
	}
	nm.Replaces = hex.EncodeToString(oldID[:])
	old.ReplacedBy = hex.EncodeToString(newID[:])
	if old.State == StateFailed || old.State == StateStale {
		old.State = StateReplaced
	}
	if err := t.saveMarket(newID, nm); err != nil {
		return err
	}
	return t.saveMarket(oldID, old)
}

// applyOcr: участник подтверждает, что узел распознал его снимок (K32 node  H32 imageHash  bytes nonce).
// Узлу — OcrReward новых баллов; один снимок оплачивается один раз; по заявкам одного участника — не больше
// OcrRewardsPerDay в сутки; узел и участник — разные подтверждённые устройства.
func (t *notaryTx) applyOcr(body []byte) error {
	r := NewR(body)
	var node, img [32]byte
	copy(node[:], r.Fixed(32))
	copy(img[:], r.Fixed(32))
	nonce := r.Bytes(64)
	if r.Done() != nil {
		return reject(400, "bad ocr body")
	}
	if err := t.useNonce(nonce); err != nil {
		return err
	}
	acc, err := t.activeActor()
	if err != nil {
		return err
	}
	n, ok := t.account(node)
	if !ok || n.Disabled || node == t.actor || n.Device == acc.Device {
		return reject(403, "the node must be another confirmed participant")
	}
	// Один снимок — одна оплата (ключ в корзине nonce: от участника и хеша снимка).
	t2 := *t
	t2.actor = node
	if err := t2.useNonce(append([]byte("ocr"), append(t.actor[:], img[:]...)...)); err != nil {
		return reject(409, "this photo is already paid")
	}
	day := t.now.UTC().Format("2006-01-02")
	if acc.OcrDay != day {
		acc.OcrDay, acc.Ocrs = day, 0
	}
	limit := t.n.cfg.OcrRewardsPerDay
	if limit <= 0 {
		limit = 50
	}
	if acc.Ocrs >= limit {
		return reject(429, "daily limit of paid recognitions reached")
	}
	acc.Ocrs++
	if err := t.saveAccount(t.actor, acc); err != nil {
		return err
	}
	reward := t.n.cfg.OcrReward
	if reward == 0 {
		reward = 1
	}
	return t.move([32]byte{}, node, reward)
}
