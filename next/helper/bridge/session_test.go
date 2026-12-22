package bridge

import (
	"bytes"
	"io"
	"net"
	"net/http"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
)

func TestSession(t *testing.T) {
	for _, tc := range []struct {
		action, identity string
		code             int
		success, post    bool
	}{
		{"login", "", 204, true, true}, {"login", "", 403, false, true}, {"login", "", 307, false, true},
		{"logout", `{"ID":"a","UserID":5}`, 204, true, true},
		{"logout", `{"ID":"a","UserID":6}`, 204, false, false},
		{"logout", `{"ID":"b","UserID":5}`, 204, false, false},
		{"logout", "", 204, false, false}, {"other", "", 204, false, false},
	} {
		path := filepath.Join(t.TempDir(), "s")
		l, e := net.Listen("unix", path)
		if e != nil {
			t.Fatal(e)
		}
		var posts atomic.Int32
		srv := http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			switch r.URL.Path {
			case "/localapi/v0/status":
				if tc.action == "logout" && posts.Load() == 0 {
					io.WriteString(w, `{"BackendState":"Running","Self":{"ID":"a","UserID":5}}`)
				} else {
					io.WriteString(w, `{"BackendState":"NeedsLogin","AuthURL":"https://example.invalid/login"}`)
				}
			case "/localapi/v0/prefs":
				io.WriteString(w, `{"ControlURL":"https://example.invalid"}`)
			default:
				expected := "/localapi/v0/login-interactive"
				if tc.action == "logout" {
					expected = "/localapi/v0/logout"
				}
				if r.URL.Path != expected || r.Method != "POST" {
					t.Error("unexpected mutation")
				}
				posts.Add(1)
				w.WriteHeader(tc.code)
			}
		})}
		go srv.Serve(l)
		var out bytes.Buffer
		e = session(path, tc.action, strings.NewReader(tc.identity), &out)
		srv.Close()
		if (e == nil) != tc.success || (posts.Load() == 1) != tc.post || (out.Len() > 0) != tc.success {
			t.Fatal(tc.action, "outcome")
		}
		if tc.action != "login" && strings.Contains(out.String(), "https") {
			t.Fatal("unexpected handoff")
		}
	}
}
func TestOrigin(t *testing.T) {
	for _, bad := range []string{"http://example.invalid/login", "https://example.invalid@other.invalid/login", "https://other.invalid/a", "https://example.invalid:111/a", "javascript:bad"} {
		if permittedHandoff(bad, "https://example.invalid") {
			t.Fatal("unexpected origin")
		}
	}
	if !permittedHandoff("https://login.tailscale.com/a", "") {
		t.Fatal("official login rejected")
	}
}
