// Package api is the HTTP side of the Daymark sync server.
//
//	GET    /healthz          liveness
//	GET    /v1/info          server name, version, whether a registration key is needed
//	POST   /v1/accounts      create an account -> {accountId, token}
//	GET    /v1/snapshot      download the encrypted snapshot (204 before the first upload)
//	PUT    /v1/snapshot      upload; If-Match: "<revision>" is required (compare-and-swap)
//	DELETE /v1/account       delete the account and its data
//
// Authorization: "Authorization: Bearer <accountId>.<token>".
package api

import (
	"crypto/subtle"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/FunnyHell/daymark/server/internal/store"
)

type Config struct {
	Version         string
	RegistrationKey string // empty = anyone who can reach the server may register (limited by MaxAccounts)
	MaxBytes        int
	TrustProxy      bool // take the client address from X-Forwarded-For (only behind your own reverse proxy)
}

type Server struct {
	cfg     Config
	store   *store.Store
	log     *slog.Logger
	limiter *limiter
}

func New(cfg Config, st *store.Store, log *slog.Logger) *Server {
	return &Server{cfg: cfg, store: st, log: log, limiter: newLimiter()}
}

func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, r *http.Request) { w.Write([]byte("ok")) })
	mux.HandleFunc("GET /v1/info", s.info)
	mux.HandleFunc("POST /v1/accounts", s.createAccount)
	mux.HandleFunc("GET /v1/snapshot", s.getSnapshot)
	mux.HandleFunc("PUT /v1/snapshot", s.putSnapshot)
	mux.HandleFunc("DELETE /v1/account", s.deleteAccount)
	return s.logging(mux)
}

type statusWriter struct {
	http.ResponseWriter
	status int
}

func (w *statusWriter) WriteHeader(code int) {
	w.status = code
	w.ResponseWriter.WriteHeader(code)
}

func (s *Server) logging(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		sw := &statusWriter{ResponseWriter: w, status: 200}
		start := time.Now()
		next.ServeHTTP(sw, r)
		if r.URL.Path != "/healthz" {
			s.log.Info("request", "method", r.Method, "path", r.URL.Path, "status", sw.status, "ip", s.clientIP(r), "ms", time.Since(start).Milliseconds())
		}
	})
}

func (s *Server) clientIP(r *http.Request) string {
	if s.cfg.TrustProxy {
		if fwd := r.Header.Get("X-Forwarded-For"); fwd != "" {
			return strings.TrimSpace(strings.Split(fwd, ",")[0])
		}
	}
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return r.RemoteAddr
	}
	return host
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	json.NewEncoder(w).Encode(v)
}

func fail(w http.ResponseWriter, status int, code string) {
	writeJSON(w, status, map[string]string{"error": code})
}

func (s *Server) info(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, 200, map[string]any{
		"name":                    "daymark-server",
		"version":                 s.cfg.Version,
		"apiVersion":              1,
		"registrationKeyRequired": s.cfg.RegistrationKey != "",
		"maxSnapshotBytes":        s.cfg.MaxBytes,
	})
}

func (s *Server) createAccount(w http.ResponseWriter, r *http.Request) {
	ip := s.clientIP(r)
	if !s.limiter.allow("register:"+ip, 5, time.Hour) {
		fail(w, http.StatusTooManyRequests, "rate_limited")
		return
	}
	if s.cfg.RegistrationKey != "" {
		given := r.Header.Get("X-Registration-Key")
		if subtle.ConstantTimeCompare([]byte(given), []byte(s.cfg.RegistrationKey)) != 1 {
			fail(w, http.StatusForbidden, "registration_key_required")
			return
		}
	}
	id, token, err := s.store.Create()
	if errors.Is(err, store.ErrTooMany) {
		fail(w, http.StatusForbidden, "account_limit")
		return
	}
	if err != nil {
		s.log.Error("create account", "err", err)
		fail(w, http.StatusInternalServerError, "internal")
		return
	}
	s.log.Info("account created", "id", id)
	writeJSON(w, http.StatusCreated, map[string]string{"accountId": id, "token": token})
}

// auth returns the account id and token from the Authorization header; on failure it has already answered.
func (s *Server) auth(w http.ResponseWriter, r *http.Request) (id, token string, ok bool) {
	ip := s.clientIP(r)
	if s.limiter.blocked("auth-fail:"+ip, maxAuthFailures, authWindow) {
		fail(w, http.StatusTooManyRequests, "rate_limited")
		return "", "", false
	}
	header := strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer ")
	id, token, found := strings.Cut(header, ".")
	if !found || id == "" || token == "" {
		s.limiter.hit("auth-fail:"+ip, authWindow)
		fail(w, http.StatusUnauthorized, "unauthorized")
		return "", "", false
	}
	return id, token, true
}

func (s *Server) storeError(w http.ResponseWriter, r *http.Request, err error) {
	switch {
	case errors.Is(err, store.ErrUnauthorized):
		s.limiter.hit("auth-fail:"+s.clientIP(r), authWindow)
		fail(w, http.StatusUnauthorized, "unauthorized")
	case errors.Is(err, store.ErrTooLarge):
		fail(w, http.StatusRequestEntityTooLarge, "too_large")
	default:
		s.log.Error("store", "err", err)
		fail(w, http.StatusInternalServerError, "internal")
	}
}

func etag(rev int64) string { return `"` + strconv.FormatInt(rev, 10) + `"` }

func (s *Server) getSnapshot(w http.ResponseWriter, r *http.Request) {
	id, token, ok := s.auth(w, r)
	if !ok {
		return
	}
	snap, err := s.store.Get(id, token)
	if err != nil {
		s.storeError(w, r, err)
		return
	}
	w.Header().Set("ETag", etag(snap.Revision))
	w.Header().Set("X-Daymark-Updated", snap.UpdatedAt.Format(time.RFC3339))
	if snap.Data == nil {
		w.WriteHeader(http.StatusNoContent)
		return
	}
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Content-Length", strconv.Itoa(len(snap.Data)))
	w.Write(snap.Data)
}

func (s *Server) putSnapshot(w http.ResponseWriter, r *http.Request) {
	id, token, ok := s.auth(w, r)
	if !ok {
		return
	}
	ifMatch := strings.Trim(r.Header.Get("If-Match"), `"`)
	rev, err := strconv.ParseInt(ifMatch, 10, 64)
	if err != nil || rev < 0 {
		fail(w, http.StatusPreconditionRequired, "if_match_required")
		return
	}
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, int64(s.cfg.MaxBytes)+1))
	if err != nil {
		fail(w, http.StatusRequestEntityTooLarge, "too_large")
		return
	}
	if len(body) == 0 {
		fail(w, http.StatusBadRequest, "empty")
		return
	}
	snap, err := s.store.Put(id, token, rev, body)
	if errors.Is(err, store.ErrConflict) {
		w.Header().Set("ETag", etag(snap.Revision))
		fail(w, http.StatusPreconditionFailed, "revision_mismatch")
		return
	}
	if err != nil {
		s.storeError(w, r, err)
		return
	}
	w.Header().Set("ETag", etag(snap.Revision))
	writeJSON(w, http.StatusOK, map[string]any{"revision": snap.Revision})
}

func (s *Server) deleteAccount(w http.ResponseWriter, r *http.Request) {
	id, token, ok := s.auth(w, r)
	if !ok {
		return
	}
	if err := s.store.Delete(id, token); err != nil {
		s.storeError(w, r, err)
		return
	}
	s.log.Info("account deleted", "id", id)
	w.WriteHeader(http.StatusNoContent)
}

// limiter counts events per key in a sliding window.
type limiter struct {
	mu     sync.Mutex
	events map[string][]time.Time
}

func newLimiter() *limiter { return &limiter{events: map[string][]time.Time{}} }

// recent drops events older than window and returns the rest. The caller holds the lock.
func (l *limiter) recent(key string, window time.Duration, now time.Time) []time.Time {
	kept := l.events[key][:0]
	for _, t := range l.events[key] {
		if now.Sub(t) < window {
			kept = append(kept, t)
		}
	}
	if len(kept) == 0 {
		delete(l.events, key)
		return nil
	}
	l.events[key] = kept
	return kept
}

// allow counts one event and reports whether fewer than max happened within window before it.
func (l *limiter) allow(key string, max int, window time.Duration) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	now := time.Now()
	events := l.recent(key, window, now)
	if len(events) >= max {
		return false
	}
	l.events[key] = append(events, now)
	return true
}

// blocked reports whether max or more events happened within window (without counting a new one).
func (l *limiter) blocked(key string, max int, window time.Duration) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	return len(l.recent(key, window, time.Now())) >= max
}

// hit counts one event unconditionally.
func (l *limiter) hit(key string, window time.Duration) {
	l.mu.Lock()
	defer l.mu.Unlock()
	now := time.Now()
	l.events[key] = append(l.recent(key, window, now), now)
}

const (
	maxAuthFailures = 20
	authWindow      = 15 * time.Minute
)
