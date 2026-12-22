package main

import (
	"bytes"
	"encoding/json"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"testing"
)

func TestReadStatus(t *testing.T) {
	for _, tc := range []struct {
		data  string
		valid bool
	}{
		{`{"BackendState":"Running","Peer":{"a":{"ID":"1","HostName":"same"},"b":{"ID":"2","HostName":"same"}}}`, true},
		{`{"BackendState":"Running","Peer":{"a":{"ID":"1"},"b":{"ID":"1"}}}`, false},
		{`{"BackendState":"Running","Peer":{"a":{}}}`, false},
		{`{"BackendState":"Running","Self":{"ID":"1"},"Peer":{"key":{"ID":"1"}}}`, false},
		{`{"BackendState":"Running","Health":["private"],"Peer":{"private":{"ID":"1","CurAddr":"private","Relay":"private","PeerRelay":"private"},"other":{"ID":"2"}}}`, true},
		{"{}", false}, {"bad", false},
	} {
		path := filepath.Join(t.TempDir(), "sock")
		l, err := net.Listen("unix", path)
		if err != nil {
			t.Fatal(err)
		}
		server := http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.Method != "GET" || r.URL.Path != "/localapi/v0/status" {
				t.Error("unexpected operation")
			}
			ioData := []byte(tc.data)
			w.Write(ioData)
		})}
		go server.Serve(l)
		status, err := readStatus(path)
		server.Close()
		if tc.valid {
			raw, e := json.Marshal(status)
			if e != nil || status.Contract != 1 || bytes.Contains(raw, []byte("private")) {
				t.Fatal("projection")
			}
		}
		if (err == nil) != tc.valid || (tc.valid && len(status.Peer) != 2) {
			t.Fatal("status validation")
		}
	}
}

// Test-only socket injection keeps the shipped executable fixed to the module.
func TestLive(t *testing.T) {
	path := os.Getenv("ISOLATED_SOCKET")
	if path == "" {
		t.Skip("isolated daemon required")
	}
	s, err := readStatus(path)
	if err != nil || s.BackendState != "NeedsLogin" {
		t.Fatalf("unexpected isolated status: %v", err)
	}
	data, _ := json.Marshal(s)
	if err := os.WriteFile(filepath.Join(filepath.Dir(path), "snapshot.json"), data, 0600); err != nil {
		t.Fatal(err)
	}
}
