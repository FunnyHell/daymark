package store

import (
	"errors"
	"testing"
)

func TestDataSurvivesRestart(t *testing.T) {
	dir := t.TempDir()
	s, _ := Open(dir, 5, 100)
	id, token, err := s.Create()
	if err != nil {
		t.Fatal(err)
	}
	if _, err := s.Put(id, token, 0, []byte("hello")); err != nil {
		t.Fatal(err)
	}
	reopened, _ := Open(dir, 5, 100)
	snap, err := reopened.Get(id, token)
	if err != nil || string(snap.Data) != "hello" || snap.Revision != 1 {
		t.Fatalf("after restart: %+v %v", snap, err)
	}
}

func TestTokenIsNotStoredInPlain(t *testing.T) {
	dir := t.TempDir()
	s, _ := Open(dir, 5, 100)
	id, token, _ := s.Create()
	m, _ := s.readMeta(id)
	if m.TokenHash == token || m.TokenHash == "" {
		t.Fatal("token must be stored only as a hash")
	}
}

func TestConflictAndTooLarge(t *testing.T) {
	s, _ := Open(t.TempDir(), 5, 4)
	id, token, _ := s.Create()
	if _, err := s.Put(id, token, 0, []byte("12345")); !errors.Is(err, ErrTooLarge) {
		t.Fatalf("too large: %v", err)
	}
	s.Put(id, token, 0, []byte("ok"))
	if _, err := s.Put(id, token, 0, []byte("ok")); !errors.Is(err, ErrConflict) {
		t.Fatalf("conflict: %v", err)
	}
}

func TestAccountIdCannotEscapeTheDataDir(t *testing.T) {
	s, _ := Open(t.TempDir(), 5, 100)
	if _, err := s.Get("../..", "x"); !errors.Is(err, ErrUnauthorized) {
		t.Fatalf("got %v", err)
	}
}
