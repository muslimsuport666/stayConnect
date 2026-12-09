package main

// Администраторы (SC_ADMIN_KEYS): библиотека знаний о роутерах и статистика.
// Начисление баллов — обычная заявка нотариусу (TxGrant), права проверяет Notary.Prepare.

import (
	"encoding/hex"
	"errors"
	"strings"

	bolt "go.etcd.io/bbolt"
)

// ParseAdminKeys: «hex,hex» или «hex hex» — ключи подписи телефонов.
func ParseAdminKeys(s string) (map[[32]byte]bool, error) {
	out := map[[32]byte]bool{}
	for _, f := range strings.FieldsFunc(s, func(r rune) bool { return r == ',' || r == ' ' || r == '\n' }) {
		b, err := hex.DecodeString(strings.TrimSpace(f))
		if err != nil || len(b) != 32 {
			return nil, errors.New("SC_ADMIN_KEYS: ожидаются ключи по 64 hex-символа")
		}
		var k [32]byte
		copy(k[:], b)
		out[k] = true
	}
	return out, nil
}

// IsActive — ключ зарегистрирован у нотариуса и не заменён новым.
func (n *Notary) IsActive(k [32]byte) bool {
	ok := false
	n.db.View(func(tx *bolt.Tx) error {
		if a, found := getJ[Account](tx.Bucket(bAccounts), k[:]); found {
			ok = !a.Disabled
		}
		return nil
	})
	return ok
}
