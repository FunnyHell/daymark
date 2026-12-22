package api

import (
	"bytes"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"testing"

	"github.com/FunnyHell/daymark/server/internal/store"
)

func newServer(t *testing.T, cfg Config, maxAccounts int) *httptest.Server {
	t.Helper()
	st, err := store.Open(t.TempDir(), maxAccounts, 1024)
	if err != nil {
		t.Fatal(err)
	}
	cfg.MaxBytes = 1024
	ts := httptest.NewServer(New(cfg, st, slog.New(slog.NewTextHandler(io.Discard, nil))).Handler())
	t.Cleanup(ts.Close)
	return ts
}

func do(t *testing.T, method, url string, headers map[string]string, body []byte) (*http.Response, []byte) {
	t.Helper()
	req, _ := http.NewRequest(method, url, bytes.NewReader(body))
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer res.Body.Close()
	data, _ := io.ReadAll(res.Body)
	return res, data
}

func register(t *testing.T, ts *httptest.Server) string {
	t.Helper()
	res, body := do(t, "POST", ts.URL+"/v1/accounts", nil, nil)
	if res.StatusCode != 201 {
		t.Fatalf("register: %d %s", res.StatusCode, body)
	}
	var out struct{ AccountId, Token string }
	json.Unmarshal(body, &out)
	return "Bearer " + out.AccountId + "." + out.Token
}

func TestSnapshotRoundTripAndCompareAndSwap(t *testing.T) {
	ts := newServer(t, Config{}, 5)
	auth := map[string]string{"Authorization": register(t, ts)}

	res, _ := do(t, "GET", ts.URL+"/v1/snapshot", auth, nil)
	if res.StatusCode != 204 || res.Header.Get("ETag") != `"0"` {
		t.Fatalf("empty account: %d etag=%s", res.StatusCode, res.Header.Get("ETag"))
	}

	put := func(rev string, data string) *http.Response {
		h := map[string]string{"Authorization": auth["Authorization"], "If-Match": rev}
		r, _ := do(t, "PUT", ts.URL+"/v1/snapshot", h, []byte(data))
		return r
	}
	if r := put(`"0"`, "first"); r.StatusCode != 200 || r.Header.Get("ETag") != `"1"` {
		t.Fatalf("first put: %d", r.StatusCode)
	}
	// A second device that still thinks the revision is 0 must be refused and told the current one.
	if r := put(`"0"`, "stale"); r.StatusCode != 412 || r.Header.Get("ETag") != `"1"` {
		t.Fatalf("stale put: %d etag=%s", r.StatusCode, r.Header.Get("ETag"))
	}
	if r := put(`"1"`, "second"); r.StatusCode != 200 {
		t.Fatalf("second put: %d", r.StatusCode)
	}
	res, body := do(t, "GET", ts.URL+"/v1/snapshot", auth, nil)
	if res.StatusCode != 200 || string(body) != "second" || res.Header.Get("ETag") != `"2"` {
		t.Fatalf("get: %d %q etag=%s", res.StatusCode, body, res.Header.Get("ETag"))
	}
	// A device that has revision 2 gets 304 and no body; one with an older revision gets the data.
	cond := map[string]string{"Authorization": auth["Authorization"], "If-None-Match": `"2"`}
	if res, body := do(t, "GET", ts.URL+"/v1/snapshot", cond, nil); res.StatusCode != 304 || len(body) != 0 || res.Header.Get("ETag") != `"2"` {
		t.Fatalf("not modified: %d %q etag=%s", res.StatusCode, body, res.Header.Get("ETag"))
	}
	cond["If-None-Match"] = `"1"`
	if res, body := do(t, "GET", ts.URL+"/v1/snapshot", cond, nil); res.StatusCode != 200 || string(body) != "second" {
		t.Fatalf("older revision: %d %q", res.StatusCode, body)
	}
}

func TestPutNeedsIfMatchAndRespectsSizeLimit(t *testing.T) {
	ts := newServer(t, Config{}, 5)
	a := register(t, ts)
	if r, _ := do(t, "PUT", ts.URL+"/v1/snapshot", map[string]string{"Authorization": a}, []byte("x")); r.StatusCode != 428 {
		t.Fatalf("no If-Match: %d", r.StatusCode)
	}
	big := []byte(strings.Repeat("a", 2000))
	if r, _ := do(t, "PUT", ts.URL+"/v1/snapshot", map[string]string{"Authorization": a, "If-Match": "0"}, big); r.StatusCode != 413 {
		t.Fatalf("too large: %d", r.StatusCode)
	}
}

func TestAccountsAreIsolatedAndTokenIsChecked(t *testing.T) {
	ts := newServer(t, Config{}, 5)
	a, b := register(t, ts), register(t, ts)
	do(t, "PUT", ts.URL+"/v1/snapshot", map[string]string{"Authorization": a, "If-Match": "0"}, []byte("secret-a"))

	_, body := do(t, "GET", ts.URL+"/v1/snapshot", map[string]string{"Authorization": b}, nil)
	if strings.Contains(string(body), "secret-a") {
		t.Fatal("account B read account A's data")
	}
	id := strings.Split(strings.TrimPrefix(a, "Bearer "), ".")[0]
	if r, _ := do(t, "GET", ts.URL+"/v1/snapshot", map[string]string{"Authorization": "Bearer " + id + ".wrong"}, nil); r.StatusCode != 401 {
		t.Fatalf("wrong token: %d", r.StatusCode)
	}
	if r, _ := do(t, "GET", ts.URL+"/v1/snapshot", nil, nil); r.StatusCode != 401 {
		t.Fatalf("no auth: %d", r.StatusCode)
	}
	if r, _ := do(t, "GET", ts.URL+"/v1/snapshot", map[string]string{"Authorization": "Bearer ../../etc.passwd"}, nil); r.StatusCode != 401 {
		t.Fatalf("path-like id: %d", r.StatusCode)
	}
}

func TestAccountLimit(t *testing.T) {
	ts := newServer(t, Config{}, 1)
	if r, _ := do(t, "POST", ts.URL+"/v1/accounts", nil, nil); r.StatusCode != 201 {
		t.Fatalf("first account: %d", r.StatusCode)
	}
	if r, _ := do(t, "POST", ts.URL+"/v1/accounts", nil, nil); r.StatusCode != 403 {
		t.Fatalf("over the limit: %d", r.StatusCode)
	}
}

func TestRegistrationIgnoresKeyHeaderAndForwardedFor(t *testing.T) {
	ts := newServer(t, Config{}, 50)
	// The old registration key header means nothing now; X-Forwarded-For must not let one client dodge the rate limit.
	h := map[string]string{"X-Registration-Key": "anything"}
	for i := 0; i < 5; i++ {
		h["X-Forwarded-For"] = "10.0.0." + strconv.Itoa(i)
		if r, _ := do(t, "POST", ts.URL+"/v1/accounts", h, nil); r.StatusCode != 201 {
			t.Fatalf("registration %d: %d", i, r.StatusCode)
		}
	}
	h["X-Forwarded-For"] = "10.0.0.99"
	if r, _ := do(t, "POST", ts.URL+"/v1/accounts", h, nil); r.StatusCode != 429 {
		t.Fatalf("sixth registration from one address: %d", r.StatusCode)
	}
}

func TestRepeatedWrongTokensAreBlocked(t *testing.T) {
	ts := newServer(t, Config{}, 5)
	bad := map[string]string{"Authorization": "Bearer 00000000000000000000000000000000.nope"}
	for i := 0; i < maxAuthFailures; i++ {
		do(t, "GET", ts.URL+"/v1/snapshot", bad, nil)
	}
	if r, _ := do(t, "GET", ts.URL+"/v1/snapshot", bad, nil); r.StatusCode != 429 {
		t.Fatalf("after many failures: %d", r.StatusCode)
	}
}

func TestDeleteAccount(t *testing.T) {
	ts := newServer(t, Config{}, 5)
	a := map[string]string{"Authorization": register(t, ts)}
	if r, _ := do(t, "DELETE", ts.URL+"/v1/account", a, nil); r.StatusCode != 204 {
		t.Fatalf("delete: %d", r.StatusCode)
	}
	if r, _ := do(t, "GET", ts.URL+"/v1/snapshot", a, nil); r.StatusCode != 401 {
		t.Fatalf("after delete: %d", r.StatusCode)
	}
}

func TestInfoAndHealth(t *testing.T) {
	ts := newServer(t, Config{Version: "1.2.3"}, 5)
	_, body := do(t, "GET", ts.URL+"/v1/info", nil, nil)
	var info map[string]any
	json.Unmarshal(body, &info)
	if info["version"] != "1.2.3" || info["apiVersion"] != float64(1) {
		t.Fatalf("info: %s", body)
	}
	if r, _ := do(t, "GET", ts.URL+"/healthz", nil, nil); r.StatusCode != 200 {
		t.Fatal("healthz")
	}
}
