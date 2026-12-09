package main

// Перенос библиотеки знаний прежних версий (lib_meta на сервере) в распределённую базу:
// каждая запись шифруется ключом базы знаний (SCK2) и расходится по всем узлам. После переноса
// у сервера не остаётся ничего, что он мог бы прочитать.

import (
	"crypto/ed25519"
	"encoding/hex"
	"encoding/json"
	"errors"
	"log"
	"time"

	bolt "go.etcd.io/bbolt"
)

var (
	bLibMeta = []byte("lib_meta")
	bLibImg  = []byte("lib_img")
	bLibVec  = []byte("lib_vec")
)

const maxLibInfo = 64 << 10
const maxLibImage = 20 << 20

// LibSubmission — заявка телефона (SCK1), подписанная участником.
//
//	"SCK1" H32 origHash  K32 contributor  u64 takenAt  i32 lat  i32 lon  u8 hasLoc
//	str camera  str llmModel  str infoJson  bytes image  u64 ts  S64 sig
type LibSubmission struct {
	ID          [32]byte // SHA-256 исходного файла — повтор того же снимка не создаёт дубль
	Contributor [32]byte
	TakenAt     uint64
	Lat, Lon    int32
	HasLoc      bool
	Camera      string
	LLM         string
	Info        string
	TS          uint64
}

func ParseLibSubmission(b []byte) (*LibSubmission, error) {
	r := NewR(b)
	r.Magic("SCK1")
	s := &LibSubmission{}
	copy(s.ID[:], r.Fixed(32))
	copy(s.Contributor[:], r.Fixed(32))
	s.TakenAt = r.U64()
	s.Lat, s.Lon = r.I32(), r.I32()
	s.HasLoc = r.U8() == 1
	s.Camera = r.Str(256)
	s.LLM = r.Str(256)
	s.Info = r.Str(maxLibInfo)
	r.Bytes(maxLibImage) // изображение (в новых версиях пустое) не сохраняется
	s.TS = r.U64()
	signed := r.Pos()
	sig := r.Fixed(64)
	if err := r.Done(); err != nil {
		return nil, err
	}
	if !ed25519.Verify(s.Contributor[:], b[:signed], sig) {
		return nil, errors.New("bad signature")
	}
	if !json.Valid([]byte(s.Info)) {
		return nil, errors.New("info is not JSON")
	}
	return s, nil
}

// LibMeta — то, что лежит в lib_meta (SCKM).
type LibMeta struct {
	ID          [32]byte
	Contributor [32]byte
	TakenAt     uint64
	Lat, Lon    int32
	HasLoc      bool
	Camera      string
	LLM         string
	Info        string
	ImgSize     uint32 // всегда 0: поле оставлено для совместимости формата SCKM
	Received    uint64
}

func (m *LibMeta) Encode() []byte {
	w := &W{}
	w.Fixed([]byte("SCKM"))
	w.Fixed(m.ID[:])
	w.Fixed(m.Contributor[:])
	w.U64(m.TakenAt)
	w.I32(m.Lat)
	w.I32(m.Lon)
	if m.HasLoc {
		w.U8(1)
	} else {
		w.U8(0)
	}
	w.Str(m.Camera)
	w.Str(m.LLM)
	w.Str(m.Info)
	w.U32(m.ImgSize)
	w.U64(m.Received)
	return w.Out()
}

func ParseLibMeta(b []byte) (*LibMeta, error) {
	r := NewR(b)
	r.Magic("SCKM")
	m := &LibMeta{}
	copy(m.ID[:], r.Fixed(32))
	copy(m.Contributor[:], r.Fixed(32))
	m.TakenAt = r.U64()
	m.Lat, m.Lon = r.I32(), r.I32()
	m.HasLoc = r.U8() == 1
	m.Camera = r.Str(256)
	m.LLM = r.Str(256)
	m.Info = r.Str(maxLibInfo)
	m.ImgSize = r.U32()
	m.Received = r.U64()
	return m, r.Done()
}

// RouterInfo — известные поля сведений об устройстве (остальное остаётся в JSON).
type RouterInfo struct {
	IsNetworkDevice bool     `json:"is_network_device"`
	DeviceType      *string  `json:"device_type"`
	Manufacturer    *string  `json:"manufacturer"`
	Model           *string  `json:"model"`
	HardwareVersion *string  `json:"hardware_version"`
	ISP             *string  `json:"isp"`
	WifiStandards   []string `json:"wifi_standards"`
	Bands           []string `json:"bands"`
	Description     string   `json:"description"`
}

// routerOnly оставляет из сведений только объект router.
func routerOnly(info string) string {
	var doc struct {
		Router json.RawMessage `json:"router"`
	}
	if json.Unmarshal([]byte(info), &doc) != nil || len(doc.Router) == 0 || doc.Router[0] != '{' {
		return `{"router":{}}`
	}
	out, _ := json.Marshal(map[string]json.RawMessage{"router": doc.Router})
	return string(out)
}

// BuildLibObject — запись базы знаний SCK2, зашифрованная ключом базы (libBox) эпохи libEpoch.
func BuildLibObject(signer *ServerIdentity, id [16]byte, version uint64, libEpoch uint32, libBox [32]byte, payload []byte) ([]byte, error) {
	info := append([]byte("SCK2"), id[:]...)
	sealed, err := wrapShare(payload, libBox, info)
	if err != nil {
		return nil, err
	}
	w := &W{}
	w.Fixed([]byte("SCK2"))
	w.Fixed(id[:])
	sp := signer.SignPub()
	w.Fixed(sp[:])
	w.U64(version)
	w.U32(libEpoch)
	w.Bytes(sealed)
	w.Fixed(ed25519.Sign(signer.Sign, w.Out()))
	return w.Out(), nil
}

// migrateLibrary ждёт, пока администраторы создадут ключ базы знаний, переносит старые записи и удаляет их.
func migrateLibrary(db *bolt.DB, n *Notary, node *P2PNode, signer *ServerIdentity) {
	for {
		has := false
		db.View(func(tx *bolt.Tx) error {
			b := tx.Bucket(bLibMeta)
			has = b != nil && b.Stats().KeyN > 0 || tx.Bucket(bLibImg) != nil || tx.Bucket(bLibVec) != nil
			return nil
		})
		if !has {
			return
		}
		if lib, ok := n.Lib(); ok {
			if err := migrateOnce(db, lib, node, signer); err != nil {
				log.Printf("библиотека: перенос: %v", err)
			} else {
				return
			}
		}
		time.Sleep(time.Minute)
	}
}

func migrateOnce(db *bolt.DB, lib *LibState, node *P2PNode, signer *ServerIdentity) error {
	var box [32]byte
	b, err := hex.DecodeString(lib.Box)
	if err != nil || len(b) != 32 {
		return errors.New("bad library key")
	}
	copy(box[:], b)
	var metas []*LibMeta
	db.View(func(tx *bolt.Tx) error {
		if bk := tx.Bucket(bLibMeta); bk != nil {
			bk.ForEach(func(_, v []byte) error {
				if m, err := ParseLibMeta(v); err == nil {
					metas = append(metas, m)
				}
				return nil
			})
		}
		return nil
	})
	for _, m := range metas {
		var router json.RawMessage
		var doc struct {
			Router json.RawMessage `json:"router"`
		}
		json.Unmarshal([]byte(routerOnly(m.Info)), &doc)
		router = doc.Router
		payload, _ := json.Marshal(map[string]any{"router": router, "received": m.Received, "llm": m.LLM})
		var id [16]byte
		copy(id[:], m.ID[:16])
		obj, err := BuildLibObject(signer, id, m.Received, lib.Epoch, box, payload)
		if err != nil {
			return err
		}
		if err := node.StoreBlock(obj); err != nil {
			return err
		}
	}
	err = db.Update(func(tx *bolt.Tx) error {
		for _, name := range [][]byte{bLibMeta, bLibImg, bLibVec} {
			if tx.Bucket(name) != nil {
				if err := tx.DeleteBucket(name); err != nil {
					return err
				}
			}
		}
		return nil
	})
	if err == nil {
		log.Printf("библиотека: %d записей зашифрованы ключом базы знаний и переданы в сеть; открытые копии удалены", len(metas))
	}
	return err
}
