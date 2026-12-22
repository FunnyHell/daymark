// Package store keeps one encrypted snapshot per account on disk.
//
// The server never sees plain data: the app encrypts the snapshot with a key that stays on the user's devices.
// Layout: <dir>/<accountID>/meta.json (token hash, revision) and <dir>/<accountID>/snapshot.bin.
// Every write goes to a temporary file first and is renamed, so a crash never leaves half a file.
package store

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"sync"
	"time"
)

var (
	ErrNotFound     = errors.New("account not found")
	ErrUnauthorized = errors.New("invalid token")
	ErrConflict     = errors.New("revision mismatch")
	ErrTooMany      = errors.New("account limit reached")
	ErrTooLarge     = errors.New("snapshot too large")
)

var idPattern = regexp.MustCompile(`^[0-9a-f]{32}$`)

type meta struct {
	TokenHash string    `json:"tokenHash"`
	Revision  int64     `json:"revision"`
	CreatedAt time.Time `json:"createdAt"`
	UpdatedAt time.Time `json:"updatedAt"`
}

// Snapshot is what a device downloads. Data is nil until the first upload.
type Snapshot struct {
	Revision  int64
	UpdatedAt time.Time
	Data      []byte
}

type Store struct {
	dir         string
	maxAccounts int
	maxBytes    int
	mu          sync.Mutex // one writer at a time; the data is small and writes are rare
}

func Open(dir string, maxAccounts, maxBytes int) (*Store, error) {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, err
	}
	return &Store{dir: dir, maxAccounts: maxAccounts, maxBytes: maxBytes}, nil
}

func hashToken(token string) string {
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:])
}

func randomString(n int) string {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		panic(err) // no entropy: nothing sensible to do
	}
	return hex.EncodeToString(b)
}

// Create makes a new account and returns its id and secret token (the token is stored only as a hash).
func (s *Store) Create() (id, token string, err error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	entries, err := os.ReadDir(s.dir)
	if err != nil {
		return "", "", err
	}
	count := 0
	for _, e := range entries {
		if e.IsDir() && idPattern.MatchString(e.Name()) {
			count++
		}
	}
	if s.maxAccounts > 0 && count >= s.maxAccounts {
		return "", "", ErrTooMany
	}
	id = randomString(16)
	raw := make([]byte, 32)
	if _, err := rand.Read(raw); err != nil {
		return "", "", err
	}
	token = base64.RawURLEncoding.EncodeToString(raw)
	now := time.Now().UTC()
	if err := os.Mkdir(filepath.Join(s.dir, id), 0o700); err != nil {
		return "", "", err
	}
	if err := s.writeMeta(id, meta{TokenHash: hashToken(token), CreatedAt: now, UpdatedAt: now}); err != nil {
		return "", "", err
	}
	return id, token, nil
}

func (s *Store) readMeta(id string) (meta, error) {
	var m meta
	if !idPattern.MatchString(id) {
		return m, ErrNotFound
	}
	raw, err := os.ReadFile(filepath.Join(s.dir, id, "meta.json"))
	if errors.Is(err, os.ErrNotExist) {
		return m, ErrNotFound
	}
	if err != nil {
		return m, err
	}
	return m, json.Unmarshal(raw, &m)
}

func (s *Store) writeMeta(id string, m meta) error {
	raw, err := json.Marshal(m)
	if err != nil {
		return err
	}
	return writeAtomic(filepath.Join(s.dir, id, "meta.json"), raw)
}

func writeAtomic(path string, data []byte) error {
	tmp, err := os.CreateTemp(filepath.Dir(path), ".tmp-*")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	if _, err := tmp.Write(data); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	return os.Rename(tmp.Name(), path)
}

// authorize checks the token in constant time. Unknown account and wrong token look the same to the caller.
func (s *Store) authorize(id, token string) (meta, error) {
	m, err := s.readMeta(id)
	if errors.Is(err, ErrNotFound) {
		// Spend the same time as for a wrong token.
		subtle.ConstantTimeCompare([]byte(hashToken(token)), []byte(hashToken("x")))
		return m, ErrUnauthorized
	}
	if err != nil {
		return m, err
	}
	if subtle.ConstantTimeCompare([]byte(hashToken(token)), []byte(m.TokenHash)) != 1 {
		return m, ErrUnauthorized
	}
	return m, nil
}

func (s *Store) Get(id, token string) (Snapshot, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	m, err := s.authorize(id, token)
	if err != nil {
		return Snapshot{}, err
	}
	snap := Snapshot{Revision: m.Revision, UpdatedAt: m.UpdatedAt}
	if m.Revision == 0 {
		return snap, nil
	}
	snap.Data, err = os.ReadFile(filepath.Join(s.dir, id, "snapshot.bin"))
	return snap, err
}

// Put stores a new snapshot only if the caller saw the current revision (compare-and-swap).
// On ErrConflict the returned revision is the current one.
func (s *Store) Put(id, token string, ifRevision int64, data []byte) (Snapshot, error) {
	if s.maxBytes > 0 && len(data) > s.maxBytes {
		return Snapshot{}, ErrTooLarge
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	m, err := s.authorize(id, token)
	if err != nil {
		return Snapshot{}, err
	}
	if m.Revision != ifRevision {
		return Snapshot{Revision: m.Revision, UpdatedAt: m.UpdatedAt}, ErrConflict
	}
	if err := writeAtomic(filepath.Join(s.dir, id, "snapshot.bin"), data); err != nil {
		return Snapshot{}, err
	}
	m.Revision++
	m.UpdatedAt = time.Now().UTC()
	if err := s.writeMeta(id, m); err != nil {
		return Snapshot{}, err
	}
	return Snapshot{Revision: m.Revision, UpdatedAt: m.UpdatedAt}, nil
}

func (s *Store) Delete(id, token string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, err := s.authorize(id, token); err != nil {
		return err
	}
	return os.RemoveAll(filepath.Join(s.dir, id))
}

// Stats is shown in the log at start-up.
func (s *Store) Stats() string {
	entries, _ := os.ReadDir(s.dir)
	n := 0
	for _, e := range entries {
		if e.IsDir() && idPattern.MatchString(e.Name()) {
			n++
		}
	}
	return fmt.Sprintf("%d account(s) in %s", n, s.dir)
}
