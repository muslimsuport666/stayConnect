package main

import (
	"bytes"
	"crypto/ed25519"
	"crypto/sha256"
	"errors"
	"time"
	"unicode/utf8"
)

const (
	maxRecord     = 16 << 10
	maxGuardians  = 16
	nodeRecMaxAge = 7 * 24 * time.Hour
)

var (
	errBadSig    = errors.New("bad signature")
	errBadFormat = errors.New("bad format")
)

type Guardian struct {
	Sign, Box [32]byte
	Ygg       [16]byte
	Index     byte
}

// WifiRecord — опубликованная запись о сети (SCR1). Пароль зашифрован, публичные поля открыты.
type WifiRecord struct {
	ID        [16]byte
	Version   uint64
	Owner     [32]byte
	Flags     byte
	Security  byte
	SSID      string
	BSSID     []byte
	Lat, Lon  int32
	LocSrc    byte
	TakenAt   uint64
	Price     uint32
	Threshold byte
	Guardians []Guardian
	Nonce     []byte
	Cipher    []byte
	Raw       []byte
	CID       [32]byte
}

func ParseRecord(b []byte) (*WifiRecord, error) {
	if len(b) > maxRecord {
		return nil, errBadFormat
	}
	r := NewR(b)
	r.Magic("SCR1")
	rec := &WifiRecord{}
	copy(rec.ID[:], r.Fixed(16))
	rec.Version = r.U64()
	copy(rec.Owner[:], r.Fixed(32))
	rec.Flags, rec.Security = r.U8(), r.U8()
	rec.SSID = r.Str(32)
	rec.BSSID = r.Bytes(6)
	rec.Lat, rec.Lon = r.I32(), r.I32()
	rec.LocSrc = r.U8()
	rec.TakenAt = r.U64()
	rec.Price = r.U32()
	rec.Threshold = r.U8()
	n := r.UV()
	if n > maxGuardians {
		return nil, errBadFormat
	}
	for i := uint64(0); i < n; i++ {
		var g Guardian
		copy(g.Sign[:], r.Fixed(32))
		copy(g.Box[:], r.Fixed(32))
		copy(g.Ygg[:], r.Fixed(16))
		g.Index = r.U8()
		rec.Guardians = append(rec.Guardians, g)
	}
	rec.Nonce = r.Bytes(12)
	rec.Cipher = r.Bytes(maxRecord)
	signed := r.Pos()
	sig := r.Fixed(64)
	if err := r.Done(); err != nil {
		return nil, err
	}
	if len(rec.Nonce) != 12 || (len(rec.BSSID) != 0 && len(rec.BSSID) != 6) || !utf8.ValidString(rec.SSID) ||
		rec.SSID == "" || rec.Security > 2 || int(rec.Threshold) > len(rec.Guardians) {
		return nil, errBadFormat
	}
	if !ed25519.Verify(rec.Owner[:], b[:signed], sig) {
		return nil, errBadSig
	}
	rec.Raw = b
	rec.CID = sha256.Sum256(b)
	return rec, nil
}

// NodeRec — объявление узла сети (SCN1).
type NodeRec struct {
	Sign, Box [32]byte
	Ygg       [16]byte
	Port      uint16
	Flags     byte
	TS        uint64
	Raw       []byte
}

func EncodeNodeRec(priv ed25519.PrivateKey, box [32]byte, ygg [16]byte, port uint16, flags byte, ts uint64) []byte {
	w := &W{}
	w.Fixed([]byte("SCN1"))
	w.Fixed(priv.Public().(ed25519.PublicKey))
	w.Fixed(box[:])
	w.Fixed(ygg[:])
	w.U16(port)
	w.U8(flags)
	w.U64(ts)
	w.Fixed(ed25519.Sign(priv, w.Out()))
	return w.Out()
}

func ParseNodeRec(b []byte, now time.Time) (*NodeRec, error) {
	r := NewR(b)
	r.Magic("SCN1")
	n := &NodeRec{}
	copy(n.Sign[:], r.Fixed(32))
	copy(n.Box[:], r.Fixed(32))
	copy(n.Ygg[:], r.Fixed(16))
	n.Port, n.Flags, n.TS = r.U16(), r.U8(), r.U64()
	signed := r.Pos()
	sig := r.Fixed(64)
	if err := r.Done(); err != nil {
		return nil, err
	}
	if !ed25519.Verify(n.Sign[:], b[:signed], sig) {
		return nil, errBadSig
	}
	ts := time.UnixMilli(int64(n.TS))
	if now.Sub(ts) > nodeRecMaxAge || ts.Sub(now) > time.Hour || n.Ygg[0]&0xfe != 0x02 || n.Port == 0 {
		return nil, errBadFormat
	}
	n.Raw = b
	return n, nil
}

// Share — доля ключа записи у хранителя (SCS1).
type Share struct {
	RecordID  [16]byte
	Owner     [32]byte
	Index     byte
	Threshold byte
	Wrapped   []byte
	Raw       []byte
}

func ParseShare(b []byte) (*Share, error) {
	r := NewR(b)
	r.Magic("SCS1")
	s := &Share{}
	copy(s.RecordID[:], r.Fixed(16))
	copy(s.Owner[:], r.Fixed(32))
	s.Index, s.Threshold = r.U8(), r.U8()
	s.Wrapped = r.Bytes(256)
	signed := r.Pos()
	sig := r.Fixed(64)
	if err := r.Done(); err != nil {
		return nil, err
	}
	if s.Index == 0 || s.Threshold == 0 {
		return nil, errBadFormat
	}
	if !ed25519.Verify(s.Owner[:], b[:signed], sig) {
		return nil, errBadSig
	}
	s.Raw = b
	return s, nil
}

func shareInfo(recordID [16]byte, index byte) []byte {
	return append(append([]byte(nil), recordID[:]...), index)
}

// --- Журнал нотариуса ---

const (
	TxRegister byte = 1
	TxPublish  byte = 2
	TxTicket   byte = 3
	TxConfirm  byte = 4
	TxPurchase byte = 5
	TxRefund   byte = 6
	TxGrant    byte = 7 // начисление администратором
	TxAdmin    byte = 8 // назначение или снятие администратора
)

type Transfer struct {
	From, To [32]byte
	Amount   uint32
}

type Entry struct {
	Seq  uint64
	Prev [32]byte
	TS   uint64
	// Term — срок полномочий нотариуса, подписавшего запись (SCL2). У SCL1 срок всегда 0:
	// один нотариус на всю сеть. SCL2 пишет нотариус срока (например, телефон, избранный нотариусом).
	Term      uint64
	Type      byte
	Actor     [32]byte
	Body      []byte
	ActorSig  [64]byte
	Transfers []Transfer
	Raw       []byte
}

func actorMessage(t byte, actor [32]byte, body []byte) []byte {
	w := &W{}
	w.Fixed([]byte("SCQ1"))
	w.U8(t)
	w.Fixed(actor[:])
	w.Bytes(body)
	return w.Out()
}

func (e *Entry) Encode(notary ed25519.PrivateKey) []byte {
	w := &W{}
	// Запись со сроком — формат SCL2, без срока — SCL1. Читают оба.
	if e.Term > 0 {
		w.Fixed([]byte("SCL2"))
	} else {
		w.Fixed([]byte("SCL1"))
	}
	w.U64(e.Seq)
	w.Fixed(e.Prev[:])
	w.U64(e.TS)
	if e.Term > 0 {
		w.U64(e.Term)
	}
	w.U8(e.Type)
	w.Fixed(e.Actor[:])
	w.Bytes(e.Body)
	w.Fixed(e.ActorSig[:])
	w.UV(uint64(len(e.Transfers)))
	for _, t := range e.Transfers {
		w.Fixed(t.From[:])
		w.Fixed(t.To[:])
		w.U32(t.Amount)
	}
	w.Fixed(ed25519.Sign(notary, w.Out()))
	e.Raw = w.Out()
	return e.Raw
}

// ParseEntry разбирает запись журнала: SCL1 (один нотариус, срок 0) или SCL2 (нотариус срока).
// Подпись нотариуса проверяется тем же ключом сети — запись телефона и запись сервера равнозначны.
func ParseEntry(b []byte, notary ed25519.PublicKey) (*Entry, error) {
	r := NewR(b)
	e := &Entry{}
	magic := string(r.Fixed(4))
	if magic != "SCL1" && magic != "SCL2" {
		return nil, errBadFormat
	}
	e.Seq = r.U64()
	copy(e.Prev[:], r.Fixed(32))
	e.TS = r.U64()
	if magic == "SCL2" {
		e.Term = r.U64()
	}
	e.Type = r.U8()
	copy(e.Actor[:], r.Fixed(32))
	e.Body = r.Bytes(MaxTxBody)
	copy(e.ActorSig[:], r.Fixed(64))
	n := r.UV()
	if n > 16 {
		return nil, errBadFormat
	}
	for i := uint64(0); i < n; i++ {
		var t Transfer
		copy(t.From[:], r.Fixed(32))
		copy(t.To[:], r.Fixed(32))
		t.Amount = r.U32()
		e.Transfers = append(e.Transfers, t)
	}
	signed := r.Pos()
	sig := r.Fixed(64)
	if err := r.Done(); err != nil {
		return nil, err
	}
	if !ed25519.Verify(notary, b[:signed], sig) {
		return nil, errBadSig
	}
	if !ed25519.Verify(e.Actor[:], actorMessage(e.Type, e.Actor, e.Body), e.ActorSig[:]) {
		return nil, errBadSig
	}
	e.Raw = b
	return e, nil
}

// Тела транзакций.

type RegisterBody struct {
	Box        [32]byte
	DeviceHash [32]byte
	SecLevel   byte
	Nonce      []byte
}

func ParseRegister(b []byte) (*RegisterBody, error) {
	r := NewR(b)
	x := &RegisterBody{}
	copy(x.Box[:], r.Fixed(32))
	copy(x.DeviceHash[:], r.Fixed(32))
	x.SecLevel = r.U8()
	x.Nonce = r.Bytes(64)
	return x, r.Done()
}

type PublishBody struct {
	RecordID [16]byte
	CID      [32]byte
	Version  uint64
	Price    uint32
	Nonce    []byte
}

func ParsePublish(b []byte) (*PublishBody, error) {
	r := NewR(b)
	x := &PublishBody{}
	copy(x.RecordID[:], r.Fixed(16))
	copy(x.CID[:], r.Fixed(32))
	x.Version, x.Price = r.U64(), r.U32()
	x.Nonce = r.Bytes(64)
	return x, r.Done()
}

// AccessBody — тело TICKET и PURCHASE: квитанция для хранителей.
type AccessBody struct {
	RecordID  [16]byte
	BuyerBox  [32]byte
	Publisher [32]byte
	Nonce     []byte
}

func ParseAccess(b []byte) (*AccessBody, error) {
	r := NewR(b)
	x := &AccessBody{}
	copy(x.RecordID[:], r.Fixed(16))
	copy(x.BuyerBox[:], r.Fixed(32))
	copy(x.Publisher[:], r.Fixed(32))
	x.Nonce = r.Bytes(64)
	return x, r.Done()
}

type ConfirmBody struct {
	RecordID  [16]byte
	TicketSeq uint64
	OK        byte
	Nonce     []byte
}

func ParseConfirm(b []byte) (*ConfirmBody, error) {
	r := NewR(b)
	x := &ConfirmBody{}
	copy(x.RecordID[:], r.Fixed(16))
	x.TicketSeq, x.OK = r.U64(), r.U8()
	x.Nonce = r.Bytes(64)
	return x, r.Done()
}

type RefundBody struct {
	PurchaseSeq uint64
	Nonce       []byte
}

func ParseRefund(b []byte) (*RefundBody, error) {
	r := NewR(b)
	x := &RefundBody{PurchaseSeq: r.U64(), Nonce: r.Bytes(64)}
	return x, r.Done()
}

func isZero(b []byte) bool { return bytes.Equal(b, make([]byte, len(b))) }

// GrantBody — начисление баллов администратором: K32 to  u32 amount  str memo  bytes nonce.
type GrantBody struct {
	To     [32]byte
	Amount uint32
	Memo   string
	Nonce  []byte
}

func ParseGrant(b []byte) (*GrantBody, error) {
	r := NewR(b)
	x := &GrantBody{}
	copy(x.To[:], r.Fixed(32))
	x.Amount = r.U32()
	x.Memo = r.Str(200)
	x.Nonce = r.Bytes(64)
	return x, r.Done()
}

// AdminBody — назначение (op=1) или снятие (op=0) администратора: K32 target  u8 op  str note  bytes nonce.
type AdminBody struct {
	Target [32]byte
	Add    bool
	Note   string
	Nonce  []byte
}

func ParseAdmin(b []byte) (*AdminBody, error) {
	r := NewR(b)
	x := &AdminBody{}
	copy(x.Target[:], r.Fixed(32))
	op := r.U8()
	x.Add = op == 1
	x.Note = r.Str(200)
	x.Nonce = r.Bytes(64)
	if op > 1 {
		return nil, errBadFormat
	}
	return x, r.Done()
}
