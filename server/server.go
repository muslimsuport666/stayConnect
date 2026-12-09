package main

import (
	"context"
	"crypto/ed25519"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	maxBody      = 24 << 20 // фото для библиотеки — полное разрешение в WebP
	maxClockSkew = 5 * time.Minute
)

var idRe = regexp.MustCompile(`^[A-Za-z0-9-]{8,64}$`)

type server struct {
	extra    []func(*http.ServeMux)
	st       *Store
	ex       *Extractor
	regToken string
	notary   *Notary
	p2p      *P2PNode // узел хранения: общая база объектов сети

	mu   sync.Mutex
	seen map[string]time.Time // подписи запросов за последние минуты — защита от повтора
}

func newServer(st *Store, ex *Extractor, regToken string) *server {
	return &server{st: st, ex: ex, regToken: regToken, seen: map[string]time.Time{}}
}

type ctxKey struct{}

type authed struct {
	caller string
	body   []byte
}

type handler func(w http.ResponseWriter, r *http.Request, a authed)

func (s *server) routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { io.WriteString(w, "ok") })
	// Центрального хранилища записей больше нет: всё лежит в подписанных объектах на всех узлах.
	// Остаётся распознавание фото — его может предложить любой узел с ключом OpenRouter.
	mux.Handle("POST /v1/extract", s.auth(false, s.extract))
	for _, reg := range s.extra {
		reg(mux)
	}
	return mux
}

// auth проверяет подпись запроса ключом Ed25519 из X-SC-Key.
// Пароли и сессии не нужны: личность пользователя — это его ключ.
func (s *server) auth(requireUser bool, h handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxBody))
		if err != nil {
			httpError(w, http.StatusRequestEntityTooLarge, "body too large")
			return
		}
		keyStr := r.Header.Get("X-SC-Key")
		pub, err := decodeKey(keyStr)
		if err != nil {
			httpError(w, http.StatusUnauthorized, "bad X-SC-Key")
			return
		}
		ts, err := strconv.ParseInt(r.Header.Get("X-SC-Time"), 10, 64)
		if err != nil || absDur(time.Since(time.UnixMilli(ts))) > maxClockSkew {
			httpError(w, http.StatusUnauthorized, "bad or stale X-SC-Time (check phone clock)")
			return
		}
		nonce := r.Header.Get("X-SC-Nonce")
		if len(nonce) < 16 || len(nonce) > 64 {
			httpError(w, http.StatusUnauthorized, "bad X-SC-Nonce")
			return
		}
		sigStr := r.Header.Get("X-SC-Sig")
		sig, err := decodeExact(sigStr, ed25519.SignatureSize)
		if err != nil || !ed25519.Verify(pub, requestMessage(r.Method, r.URL.RequestURI(), ts, nonce, body), sig) {
			httpError(w, http.StatusUnauthorized, "bad signature")
			return
		}
		if !s.markSeen(sigStr) {
			httpError(w, http.StatusUnauthorized, "replayed request")
			return
		}
		if requireUser {
			if _, err := s.st.GetUser(keyStr); err != nil {
				httpError(w, http.StatusForbidden, "not registered")
				return
			}
		}
		h(w, r.WithContext(context.WithValue(r.Context(), ctxKey{}, keyStr)), authed{caller: keyStr, body: body})
	})
}

func (s *server) markSeen(sig string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now()
	if len(s.seen) > 10000 {
		for k, t := range s.seen {
			if now.Sub(t) > 2*maxClockSkew {
				delete(s.seen, k)
			}
		}
	}
	if _, ok := s.seen[sig]; ok {
		return false
	}
	s.seen[sig] = now
	return true
}

func absDur(d time.Duration) time.Duration {
	if d < 0 {
		return -d
	}
	return d
}

func (s *server) register(w http.ResponseWriter, r *http.Request, a authed) {
	var req struct {
		BoxKey string `json:"boxKey"`
		Name   string `json:"name"`
		Token  string `json:"token"`
	}
	if !decode(w, a.body, &req) {
		return
	}
	if s.regToken != "" && subtle.ConstantTimeCompare([]byte(req.Token), []byte(s.regToken)) != 1 {
		httpError(w, http.StatusForbidden, "bad registration token")
		return
	}
	if _, err := decodeExact(req.BoxKey, 32); err != nil {
		httpError(w, http.StatusBadRequest, "bad boxKey")
		return
	}
	name := strings.TrimSpace(req.Name)
	if len([]rune(name)) > 64 {
		name = string([]rune(name)[:64])
	}
	err := s.st.PutUser(User{SignKey: a.caller, BoxKey: req.BoxKey, Name: name, CreatedAt: time.Now().UnixMilli()})
	if errors.Is(err, errForbidden) {
		httpError(w, http.StatusConflict, "boxKey cannot be changed")
		return
	}
	writeResult(w, map[string]any{"ok": true}, err)
}

func (s *server) getUser(w http.ResponseWriter, r *http.Request, _ authed) {
	u, err := s.st.GetUser(r.PathValue("key"))
	writeResult(w, u, err)
}

func (s *server) putRecord(w http.ResponseWriter, r *http.Request, a authed) {
	id := r.PathValue("id")
	var req struct {
		Nonce      string `json:"nonce"`
		Ciphertext string `json:"ciphertext"`
		Signature  string `json:"signature"`
		WrappedKey string `json:"wrappedKey"`
	}
	if !idRe.MatchString(id) || !decode(w, a.body, &req) {
		if !idRe.MatchString(id) {
			httpError(w, http.StatusBadRequest, "bad id")
		}
		return
	}
	nonce, err1 := decodeExact(req.Nonce, 12)
	ct, err2 := b64.DecodeString(req.Ciphertext)
	sig, err3 := decodeExact(req.Signature, ed25519.SignatureSize)
	wrapped, err4 := b64.DecodeString(req.WrappedKey)
	if err := errors.Join(err1, err2, err3, err4); err != nil || len(ct) > 64<<10 || len(wrapped) > 256 {
		httpError(w, http.StatusBadRequest, "bad record fields")
		return
	}
	pub, _ := decodeKey(a.caller)
	if !ed25519.Verify(pub, recordMessage(id, a.caller, nonce, ct), sig) {
		httpError(w, http.StatusBadRequest, "record signature does not match owner key")
		return
	}
	seq, err := s.st.PutRecord(Record{ID: id, Owner: a.caller, Nonce: nonce, Ciphertext: ct, Signature: sig}, wrapped)
	writeResult(w, map[string]any{"seq": seq}, err)
}

func (s *server) deleteRecord(w http.ResponseWriter, r *http.Request, a authed) {
	writeResult(w, map[string]any{"ok": true}, s.st.DeleteRecord(r.PathValue("id"), a.caller))
}

func (s *server) listGrants(w http.ResponseWriter, r *http.Request, a authed) {
	grants, err := s.st.ListGrants(r.PathValue("id"), a.caller)
	writeResult(w, grants, err)
}

func (s *server) putGrant(w http.ResponseWriter, r *http.Request, a authed) {
	var req struct {
		WrappedKey string `json:"wrappedKey"`
	}
	if !decode(w, a.body, &req) {
		return
	}
	wrapped, err := b64.DecodeString(req.WrappedKey)
	if err != nil || len(wrapped) == 0 || len(wrapped) > 256 {
		httpError(w, http.StatusBadRequest, "bad wrappedKey")
		return
	}
	writeResult(w, map[string]any{"ok": true}, s.st.PutGrant(r.PathValue("id"), a.caller, r.PathValue("recipient"), wrapped))
}

func (s *server) deleteGrant(w http.ResponseWriter, r *http.Request, a authed) {
	writeResult(w, map[string]any{"ok": true}, s.st.DeleteGrant(r.PathValue("id"), a.caller, r.PathValue("recipient")))
}

func (s *server) sync(w http.ResponseWriter, r *http.Request, a authed) {
	since, _ := strconv.ParseUint(r.URL.Query().Get("since"), 10, 64)
	resp, err := s.st.Sync(a.caller, since)
	writeResult(w, resp, err)
}

func (s *server) extract(w http.ResponseWriter, r *http.Request, a authed) {
	if pub, err := decodeKey(a.caller); err != nil || s.notary == nil || !s.notary.IsActive([32]byte(pub)) {
		httpError(w, http.StatusForbidden, "device is not registered with the notary")
		return
	}
	res, err := s.ex.Extract(r.Context(), a.caller, a.body, r.Header.Get("X-SC-Model"))
	if err != nil {
		var qe *quotaError
		switch {
		case errors.As(err, &qe):
			httpError(w, http.StatusTooManyRequests, qe.Error())
		case errors.Is(err, errExtractDisabled):
			httpError(w, http.StatusServiceUnavailable, err.Error())
		case errors.Is(err, errBadImage):
			httpError(w, http.StatusBadRequest, err.Error())
		default:
			log.Printf("extract: %v", err)
			httpError(w, http.StatusBadGateway, "OCR failed: "+err.Error())
		}
		return
	}
	writeJSON(w, http.StatusOK, res)
}

func decode(w http.ResponseWriter, body []byte, v any) bool {
	if err := json.Unmarshal(body, v); err != nil {
		httpError(w, http.StatusBadRequest, "bad json")
		return false
	}
	return true
}

func writeResult(w http.ResponseWriter, v any, err error) {
	switch {
	case err == nil:
		writeJSON(w, http.StatusOK, v)
	case errors.Is(err, errNotFound):
		httpError(w, http.StatusNotFound, "not found")
	case errors.Is(err, errForbidden):
		httpError(w, http.StatusForbidden, "only the owner can do this")
	case errors.Is(err, errGone):
		httpError(w, http.StatusGone, "record deleted")
	default:
		log.Printf("internal: %v", err)
		httpError(w, http.StatusInternalServerError, "internal error")
	}
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	json.NewEncoder(w).Encode(v)
}

func httpError(w http.ResponseWriter, code int, msg string) {
	writeJSON(w, code, map[string]string{"error": msg})
}
