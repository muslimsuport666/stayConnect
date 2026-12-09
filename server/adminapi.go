package main

// Админский доступ к общей базе: сервер и телефон копят одни и те же объекты сети
// (записи о роутерах, библиотеку знаний, личные записи). Администратор с ключом может
// посмотреть, что накоплено, и выбрать нужное — без доступа к чужим паролям.
//
// Запрос подписан ключом администратора тем же способом, что и остальные запросы (X-SC-*),
// поэтому посторонний ключ ничего не увидит.

import (
	"encoding/hex"
	"net/http"
	"strconv"
)

func (s *server) registerAdmin(mux *http.ServeMux) {
	mux.Handle("GET /p2p/v1/admin/stats", s.auth(false, s.adminStats))
	mux.Handle("GET /p2p/v1/admin/records", s.auth(false, s.adminRecords))
	mux.Handle("GET /p2p/v1/admin/block/{cid}", s.auth(false, s.adminBlock))
}

// isAdmin — подписант запроса в списке администраторов (из настроек сервера или журнала).
func (s *server) isAdmin(w http.ResponseWriter, a authed) bool {
	pub, err := decodeKey(a.caller)
	if err != nil {
		httpError(w, http.StatusUnauthorized, "bad key")
		return false
	}
	var k [32]byte
	copy(k[:], pub)
	if s.notary != nil && s.notary.IsAdmin(k) {
		return true
	}
	httpError(w, http.StatusForbidden, "not an administrator")
	return false
}

// adminStats — что накоплено: объекты сети, соседи, записи журнала.
func (s *server) adminStats(w http.ResponseWriter, _ *http.Request, a authed) {
	if !s.isAdmin(w, a) {
		return
	}
	out := map[string]any{}
	if s.p2p != nil {
		for k, v := range s.p2p.Stats() {
			out[k] = v
		}
	}
	if s.notary != nil {
		out["ledgerSeq"] = s.notary.lastLedgerSeq()
	}
	writeJSON(w, http.StatusOK, out)
}

// adminRecords — записи о роутерах из общей базы (открытые поля; пароль внутри зашифрован).
func (s *server) adminRecords(w http.ResponseWriter, r *http.Request, a authed) {
	if !s.isAdmin(w, a) {
		return
	}
	if s.p2p == nil {
		writeJSON(w, http.StatusOK, []any{})
		return
	}
	limit := 200
	if v, err := strconv.Atoi(r.URL.Query().Get("limit")); err == nil && v > 0 && v <= 5000 {
		limit = v
	}
	writeJSON(w, http.StatusOK, s.p2p.Records(limit))
}

// adminBlock — объект общей базы по его адресу.
func (s *server) adminBlock(w http.ResponseWriter, r *http.Request, a authed) {
	if !s.isAdmin(w, a) {
		return
	}
	cid, err := hex.DecodeString(r.PathValue("cid"))
	if err != nil || len(cid) != 32 {
		httpError(w, http.StatusBadRequest, "bad cid")
		return
	}
	if s.p2p == nil {
		httpError(w, http.StatusNotFound, "no shared storage")
		return
	}
	var k [32]byte
	copy(k[:], cid)
	block := s.p2p.Block(k)
	if len(block) == 0 {
		httpError(w, http.StatusNotFound, "block not found")
		return
	}
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Write(block)
}
