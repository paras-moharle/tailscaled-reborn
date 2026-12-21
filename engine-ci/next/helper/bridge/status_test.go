package bridge

import (
	"encoding/json"
	"net"
	"net/http"
	"path/filepath"
	"testing"
)

func TestPreferencesProjection(t *testing.T) {
	for _, tc := range []struct{ body, want string }{
		{`{"CorpDNS":true,"RouteAll":false,"RunSSH":false,"Private":"sensitive"}`, `{"dns":true,"routes":false,"shields":null,"ssh":false}`},
		{`{"NoSNAT":true,"AdvertiseRoutes":["::/0","10.0.0.0/8","0.0.0.0/0"]}`, `{"dns":null,"routes":null,"shields":null,"ssh":null,"snat":false,"offerexit":true}`},
		{`{"NoSNAT":false,"AdvertiseRoutes":null}`, `{"dns":null,"routes":null,"shields":null,"ssh":null,"snat":true,"offerexit":false}`},
		{`{"AdvertiseRoutes":["::/0"]}`, ""}, {`{"AdvertiseRoutes":["bad"]}`, ""},
		{`{"CorpDNS":"true"}`, ""}, {`{"RunSSH":true}{}`, ""}, {`{}`, ""}, {`null`, ""},
	} {
		path := filepath.Join(t.TempDir(), "prefs.sock")
		l, e := net.Listen("unix", path)
		if e != nil {
			t.Fatal(e)
		}
		srv := http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.Method != "GET" || r.URL.Path != "/localapi/v0/prefs" {
				t.Error("unexpected request")
			}
			w.Write([]byte(tc.body))
		})}
		go srv.Serve(l)
		out, e := preferences(path)
		srv.Close()
		if tc.want == "" {
			if e == nil {
				t.Fatal("malformed response accepted")
			}
			continue
		}
		b, _ := json.Marshal(out)
		if e != nil || string(b) != tc.want {
			t.Fatal("projection mismatch")
		}
	}
}

func TestModuleOwnerIndependentOfTUN(t *testing.T) {
	for _, mode := range []string{"true", "false", "null"} {
		t.Run(mode, func(t *testing.T) {
			path := filepath.Join(t.TempDir(), "status.sock")
			listener, err := net.Listen("unix", path)
			if err != nil {
				t.Fatal(err)
			}
			server := http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				w.Write([]byte(`{"BackendState":"Running","Owner":"other","TUN":` + mode + `}`))
			})}
			go server.Serve(listener)
			defer server.Close()
			s, err := readModuleSnapshot(path)
			if err != nil {
				t.Fatal(err)
			}
			b, err := json.Marshal(s)
			var wire map[string]json.RawMessage
			if err != nil || json.Unmarshal(b, &wire) != nil || string(wire["Contract"]) != "1" ||
				string(wire["Owner"]) != `"root-module"` || string(wire["TUN"]) != mode {
				t.Fatalf("unexpected module status %s", b)
			}
		})
	}
}
