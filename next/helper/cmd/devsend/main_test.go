package main

import (
	"net"
	"net/http"
	"path/filepath"
	"testing"
)

func TestProbe(t *testing.T) {
	path := filepath.Join(t.TempDir(), "api")
	if probe(path) {
		t.Fatal("missing socket")
	}
	for _, code := range []int{200, 403, 302} {
		l, e := net.Listen("unix", path)
		if e != nil {
			t.Fatal(e)
		}
		server := http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.Method != "GET" || r.RequestURI != "/localapi/v0/status?peers=false" {
				t.Error("unexpected request")
			}
			w.WriteHeader(code)
		})}
		go server.Serve(l)
		ok := probe(path)
		server.Close()
		if ok != (code == 200) {
			t.Fatal(code)
		}
	}
}
