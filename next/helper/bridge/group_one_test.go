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

func TestScopedLoginAndCheck(t *testing.T) {
	path := filepath.Join(t.TempDir(), "s")
	listener, e := net.Listen("unix", path)
	if e != nil {
		t.Fatal(e)
	}
	var running, switched, expired, changeOrigin, offline atomic.Bool
	var posts atomic.Int32
	server := http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/localapi/v0/status":
			if offline.Load() {
				w.WriteHeader(503)
				return
			}
			if switched.Load() {
				io.WriteString(w, `{"BackendState":"Stopped"}`)
				return
			}
			if running.Load() {
				io.WriteString(w, `{"BackendState":"Running","Self":{"ID":"s","UserID":7},"CurrentTailnet":{"StableID":"n"},"Peer":{"private":{"ID":"p","Online":true,"TailscaleIPs":["100.100.1.1"]}}}`)
				return
			}
			if expired.Load() {
				io.WriteString(w, `{"BackendState":"NeedsLogin"}`)
				return
			}
			if posts.Load() == 2 {
				changeOrigin.Store(true)
			}
			io.WriteString(w, `{"BackendState":"NeedsLogin","AuthURL":"https://head.example/login"}`)
		case "/localapi/v0/prefs":
			if changeOrigin.Load() {
				io.WriteString(w, `{"ControlURL":"https://other.example"}`)
				return
			}
			io.WriteString(w, `{"ControlURL":"https://head.example"}`)
		case "/localapi/v0/profiles/current":
			io.WriteString(w, "{}")
		case "/localapi/v0/profiles/":
			io.WriteString(w, "[]")
		case "/localapi/v0/login-interactive":
			posts.Add(1)
			w.WriteHeader(204)
		case "/localapi/v0/ping":
			if r.FormValue("ip") != "100.100.1.1" || r.FormValue("type") != "disco" {
				t.Error("wrong request")
			}
			io.WriteString(w, `{"IP":"100.100.1.1","Endpoint":"private","LatencySeconds":0.015}`)
			if expired.Load() {
				switched.Store(true)
			}
		default:
			t.Error(r.URL.Path)
			w.WriteHeader(404)
		}
	})}
	go server.Serve(listener)
	defer server.Close()
	a, e := adminRead(path)
	if e != nil {
		t.Fatal(e)
	}
	var buf bytes.Buffer
	if session(path, "begin", strings.NewReader(strings.Repeat("0", 64)), &buf) == nil || posts.Load() != 0 {
		t.Fatal("stale login")
	}
	if session(path, "resume", strings.NewReader(a.Revision), &buf) != nil || posts.Load() != 0 || !strings.Contains(buf.String(), "head.example") {
		t.Fatal("recovery")
	}
	expired.Store(true)
	if session(path, "resume", strings.NewReader(a.Revision), &buf) == nil || posts.Load() != 0 {
		t.Fatal("expired recovery")
	}
	expired.Store(false)
	if session(path, "begin", strings.NewReader(a.Revision), &buf) != nil || posts.Load() != 1 {
		t.Fatal("begin")
	}
	buf.Reset()
	offline.Store(true)
	if session(path, "resume", strings.NewReader(a.Revision), &buf) == nil || posts.Load() != 1 {
		t.Fatal("interruption")
	}
	offline.Store(false)
	if session(path, "begin", strings.NewReader(a.Revision), &buf) == nil || buf.Len() != 0 {
		t.Fatal("changed origin")
	}
	changeOrigin.Store(false)
	running.Store(true)
	probe := func() error {
		buf.Reset()
		return checkPeer(path, strings.NewReader(`{"Self":"s","User":7,"Tailnet":"n","Peer":"p"}`), &buf)
	}
	if probe() != nil || strings.Contains(buf.String(), "private") || !strings.Contains(buf.String(), "15000") {
		t.Fatal("ping")
	}
	expired.Store(true)
	if probe() == nil || buf.Len() != 0 {
		t.Fatal("stale ping")
	}
}
func TestCustomControlBoundary(t *testing.T) {
	for _, v := range []string{"https://bad:0", "https://bad:99999", "https://user@example.org", "https://example.org/%2f", "https://example.org?", "https://foo..org"} {
		if validOrigin(v) {
			t.Fatal(v)
		}
	}
	if !validOrigin("https://[::1]:443") || permittedHandoff("https://login.tailscale.com/path", "https://custom.example") {
		t.Fatal("origin")
	}
}
