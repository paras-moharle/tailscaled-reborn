package bridge

import (
	"io"
	"net"
	"net/http"
	"path/filepath"
	"testing"
)

func TestServiceHealth(t *testing.T) {
	path := filepath.Join(t.TempDir(), "s")
	if serviceHealth(path) {
		t.Fatal("missing socket")
	}
	l, e := net.Listen("unix", path)
	if e != nil {
		t.Fatal(e)
	}
	srv := http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.RequestURI() != "/localapi/v0/status?peers=false" {
			t.Error("peer fetch")
		}
		io.WriteString(w, `{"BackendState":"NeedsLogin"}`)
	})}
	go srv.Serve(l)
	defer srv.Close()
	if !serviceHealth(path) {
		t.Fatal("login state is responsive")
	}
}
