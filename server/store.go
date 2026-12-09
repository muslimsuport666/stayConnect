package main

import (
	"encoding/json"
	"errors"
	"time"

	bolt "go.etcd.io/bbolt"
)

var (
	bUsers          = []byte("users")
	bRecords        = []byte("records")
	bGrants         = []byte("grants")           // recipient\x00recordID -> Grant
	bGrantsByRecord = []byte("grants_by_record") // recordID\x00recipient -> ""
	bMeta           = []byte("meta")

	errNotFound  = errors.New("not found")
	errForbidden = errors.New("forbidden")
	errGone      = errors.New("record deleted")
)

type User struct {
	SignKey   string `json:"signKey"`
	BoxKey    string `json:"boxKey"`
	Name      string `json:"name"`
	CreatedAt int64  `json:"createdAt"`
}

type Record struct {
	ID         string `json:"id"`
	Owner      string `json:"owner"`
	Nonce      []byte `json:"nonce,omitempty"`
	Ciphertext []byte `json:"ciphertext,omitempty"`
	Signature  []byte `json:"signature,omitempty"`
	Seq        uint64 `json:"seq"`
	Deleted    bool   `json:"deleted"`
	UpdatedAt  int64  `json:"updatedAt"`
}

type Grant struct {
	RecordID   string `json:"recordId"`
	Recipient  string `json:"recipient"`
	WrappedKey []byte `json:"wrappedKey"`
	Seq        uint64 `json:"seq"`
	GrantedAt  int64  `json:"grantedAt"`
}

type Store struct{ db *bolt.DB }

func openStore(path string) (*Store, error) {
	db, err := bolt.Open(path, 0o600, &bolt.Options{Timeout: 2 * time.Second})
	if err != nil {
		return nil, err
	}
	err = db.Update(func(tx *bolt.Tx) error {
		for _, b := range [][]byte{bUsers, bRecords, bGrants, bGrantsByRecord, bMeta} {
			if _, err := tx.CreateBucketIfNotExists(b); err != nil {
				return err
			}
		}
		return nil
	})
	return &Store{db}, err
}

func (s *Store) Close() error { return s.db.Close() }

func pair(a, b string) []byte { return []byte(a + "\x00" + b) }

func getJSON[T any](b *bolt.Bucket, key []byte) (*T, error) {
	raw := b.Get(key)
	if raw == nil {
		return nil, errNotFound
	}
	var v T
	if err := json.Unmarshal(raw, &v); err != nil {
		return nil, err
	}
	return &v, nil
}

func putJSON(b *bolt.Bucket, key []byte, v any) error {
	raw, err := json.Marshal(v)
	if err != nil {
		return err
	}
	return b.Put(key, raw)
}

func nextSeq(tx *bolt.Tx) (uint64, error) { return tx.Bucket(bMeta).NextSequence() }

func (s *Store) GetUser(key string) (*User, error) {
	var u *User
	err := s.db.View(func(tx *bolt.Tx) (err error) {
		u, err = getJSON[User](tx.Bucket(bUsers), []byte(key))
		return
	})
	return u, err
}

// PutUser регистрирует пользователя. Ключ шифрования менять нельзя:
// иначе все выданные ему доступы перестанут расшифровываться.
func (s *Store) PutUser(u User) error {
	return s.db.Update(func(tx *bolt.Tx) error {
		b := tx.Bucket(bUsers)
		if old, err := getJSON[User](b, []byte(u.SignKey)); err == nil {
			if old.BoxKey != u.BoxKey {
				return errForbidden
			}
			u.CreatedAt = old.CreatedAt
		}
		return putJSON(b, []byte(u.SignKey), u)
	})
}

func (s *Store) PutRecord(rec Record, ownerWrappedKey []byte) (uint64, error) {
	var seq uint64
	err := s.db.Update(func(tx *bolt.Tx) error {
		rb := tx.Bucket(bRecords)
		if old, err := getJSON[Record](rb, []byte(rec.ID)); err == nil {
			if old.Owner != rec.Owner {
				return errForbidden
			}
			if old.Deleted {
				return errGone
			}
		}
		var err error
		if seq, err = nextSeq(tx); err != nil {
			return err
		}
		rec.Seq, rec.UpdatedAt = seq, time.Now().UnixMilli()
		if err := putJSON(rb, []byte(rec.ID), rec); err != nil {
			return err
		}
		return putGrantTx(tx, Grant{RecordID: rec.ID, Recipient: rec.Owner, WrappedKey: ownerWrappedKey, Seq: seq})
	})
	return seq, err
}

func putGrantTx(tx *bolt.Tx, g Grant) error {
	g.GrantedAt = time.Now().UnixMilli()
	if err := putJSON(tx.Bucket(bGrants), pair(g.Recipient, g.RecordID), g); err != nil {
		return err
	}
	return tx.Bucket(bGrantsByRecord).Put(pair(g.RecordID, g.Recipient), nil)
}

func ownedRecord(tx *bolt.Tx, id, caller string) (*Record, error) {
	rec, err := getJSON[Record](tx.Bucket(bRecords), []byte(id))
	if err != nil {
		return nil, err
	}
	if rec.Owner != caller {
		return nil, errForbidden
	}
	return rec, nil
}

func (s *Store) DeleteRecord(id, caller string) error {
	return s.db.Update(func(tx *bolt.Tx) error {
		rec, err := ownedRecord(tx, id, caller)
		if err != nil {
			return err
		}
		if rec.Deleted {
			return nil
		}
		seq, err := nextSeq(tx)
		if err != nil {
			return err
		}
		*rec = Record{ID: rec.ID, Owner: rec.Owner, Seq: seq, Deleted: true, UpdatedAt: time.Now().UnixMilli()}
		return putJSON(tx.Bucket(bRecords), []byte(id), rec)
	})
}

func (s *Store) PutGrant(id, caller, recipient string, wrapped []byte) error {
	return s.db.Update(func(tx *bolt.Tx) error {
		rec, err := ownedRecord(tx, id, caller)
		if err != nil {
			return err
		}
		if rec.Deleted {
			return errGone
		}
		if tx.Bucket(bUsers).Get([]byte(recipient)) == nil {
			return errNotFound
		}
		seq, err := nextSeq(tx)
		if err != nil {
			return err
		}
		return putGrantTx(tx, Grant{RecordID: id, Recipient: recipient, WrappedKey: wrapped, Seq: seq})
	})
}

func (s *Store) DeleteGrant(id, caller, recipient string) error {
	if recipient == caller {
		return errForbidden
	}
	return s.db.Update(func(tx *bolt.Tx) error {
		if _, err := ownedRecord(tx, id, caller); err != nil {
			return err
		}
		if err := tx.Bucket(bGrants).Delete(pair(recipient, id)); err != nil {
			return err
		}
		return tx.Bucket(bGrantsByRecord).Delete(pair(id, recipient))
	})
}

type GrantInfo struct {
	Recipient string `json:"recipient"`
	Name      string `json:"name"`
	GrantedAt int64  `json:"grantedAt"`
}

func (s *Store) ListGrants(id, caller string) ([]GrantInfo, error) {
	out := []GrantInfo{}
	err := s.db.View(func(tx *bolt.Tx) error {
		if _, err := ownedRecord(tx, id, caller); err != nil {
			return err
		}
		prefix := []byte(id + "\x00")
		c := tx.Bucket(bGrantsByRecord).Cursor()
		for k, _ := c.Seek(prefix); k != nil && hasPrefix(k, prefix); k, _ = c.Next() {
			recipient := string(k[len(prefix):])
			if recipient == caller {
				continue
			}
			info := GrantInfo{Recipient: recipient}
			if g, err := getJSON[Grant](tx.Bucket(bGrants), pair(recipient, id)); err == nil {
				info.GrantedAt = g.GrantedAt
			}
			if u, err := getJSON[User](tx.Bucket(bUsers), []byte(recipient)); err == nil {
				info.Name = u.Name
			}
			out = append(out, info)
		}
		return nil
	})
	return out, err
}

type SyncRecord struct {
	ID         string `json:"id"`
	Owner      string `json:"owner"`
	Nonce      string `json:"nonce,omitempty"`
	Ciphertext string `json:"ciphertext,omitempty"`
	Signature  string `json:"signature,omitempty"`
	WrappedKey string `json:"wrappedKey,omitempty"`
	Deleted    bool   `json:"deleted"`
	Seq        uint64 `json:"seq"`
	UpdatedAt  int64  `json:"updatedAt"`
}

type SyncResponse struct {
	Seq        uint64       `json:"seq"`
	Records    []SyncRecord `json:"records"`
	Accessible []string     `json:"accessible"`
}

// Sync возвращает записи, доступные пользователю и изменившиеся после since,
// и полный список доступных id — по нему клиент удаляет отозванные записи.
func (s *Store) Sync(user string, since uint64) (*SyncResponse, error) {
	resp := &SyncResponse{Records: []SyncRecord{}, Accessible: []string{}}
	err := s.db.View(func(tx *bolt.Tx) error {
		resp.Seq = tx.Bucket(bMeta).Sequence()
		prefix := []byte(user + "\x00")
		c := tx.Bucket(bGrants).Cursor()
		for k, v := c.Seek(prefix); k != nil && hasPrefix(k, prefix); k, v = c.Next() {
			var g Grant
			if err := json.Unmarshal(v, &g); err != nil {
				return err
			}
			rec, err := getJSON[Record](tx.Bucket(bRecords), []byte(g.RecordID))
			if err != nil {
				continue
			}
			if !rec.Deleted {
				resp.Accessible = append(resp.Accessible, rec.ID)
			}
			if rec.Seq <= since && g.Seq <= since {
				continue
			}
			sr := SyncRecord{ID: rec.ID, Owner: rec.Owner, Deleted: rec.Deleted, Seq: max(rec.Seq, g.Seq), UpdatedAt: rec.UpdatedAt}
			if !rec.Deleted {
				sr.Nonce, sr.Ciphertext = b64.EncodeToString(rec.Nonce), b64.EncodeToString(rec.Ciphertext)
				sr.Signature, sr.WrappedKey = b64.EncodeToString(rec.Signature), b64.EncodeToString(g.WrappedKey)
			}
			resp.Records = append(resp.Records, sr)
		}
		return nil
	})
	return resp, err
}

func hasPrefix(b, prefix []byte) bool {
	return len(b) >= len(prefix) && string(b[:len(prefix)]) == string(prefix)
}
