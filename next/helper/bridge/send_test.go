package bridge

import (
	"bufio"
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
)

const status = `{"BackendState":"Running","CurrentTailnet":{"Name":"lab","StableID":"t"},"Self":{"ID":"s","UserID":1},"Peer":{"k":{"ID":"one","HostName":"same","Online":true},"b":{"ID":"two","HostName":"same","Online":true}}}`

func sample() selection { return selection{"s", "lab", "t", "one", "a $ ü.txt", 1, 5} }
func framed(q selection, end bool) *bytes.Buffer {
	var b bytes.Buffer
	json.NewEncoder(&b).Encode(q)
	binary.Write(&b, binary.BigEndian, uint32(5))
	b.WriteString("hello")
	if end {
		binary.Write(&b, binary.BigEndian, uint32(0))
	}
	return &b
}
func TestAcceptance(t *testing.T) {
	for _, tc := range []struct {
		state        string
		code         int
		end, ok, put bool
	}{
		{strings.Replace(status, `"Online":true`, `"Online":true,"TaildropTarget":9`, 1), 200, true, false, false},
		{strings.Replace(status, `"Online":true`, `"Online":true,"TaildropTarget":1`, 1), 200, true, true, true},
		{status, 200, true, true, true}, {status, 403, true, false, true}, {status, 307, true, false, true},
		{status, 200, false, false, false},
		{strings.Replace(status, "one", "other", 1), 200, true, false, false},
		{strings.Replace(status, "two", "one", 1), 200, true, false, false},
		{strings.Replace(status, "lab", "changed", 1), 200, true, false, false},
		{strings.Replace(status, "Running", "Stopped", 1), 200, true, false, false},
	} {
		path := filepath.Join(t.TempDir(), "sock")
		listener, e := net.Listen("unix", path)
		if e != nil {
			t.Fatal(e)
		}
		var puts atomic.Int32
		srv := http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.Method == "GET" && r.URL.Path == "/localapi/v0/status" {
				io.WriteString(w, tc.state)
				return
			}
			if r.Method != "PUT" || r.URL.Path != "/localapi/v0/file-put/one/a $ ü.txt" {
				t.Error("wrong recipient")
			}
			b, e := io.ReadAll(r.Body)
			if e == nil && string(b) == "hello" {
				puts.Add(1)
				// While the real PUT awaits acceptance, both entry points must reject.
				if release, err := nativeGuard(path, []string{"logout"}); err != errBusy {
					if release != nil {
						release()
					}
					t.Error("native logout admitted during PUT")
				}
				if reason := adminApply(path, administration{}, adminEdit{Action: "switch"}); reason != "busy" {
					t.Error("profile change not blocked during PUT")
				}
			}
			w.WriteHeader(tc.code)
		})}
		go srv.Serve(listener)
		e = send(context.Background(), path, framed(sample(), tc.end))
		srv.Close()
		release, err := nativeGuard(path, []string{"logout"})
		if err != nil {
			t.Fatal("transfer leaked lock", err)
		}
		release()
		if (e == nil) != tc.ok || (puts.Load() == 1) != tc.put {
			t.Errorf("unexpected acceptance %v %d", e, puts.Load())
		}
	}
}
func TestDeclaredLength(t *testing.T) {
	for _, size := range []int64{-1, 0, 4, 5, 6, 1 << 33} {
		q := sample()
		q.Size = size
		b := framed(q, true)
		b.ReadBytes('\n')
		s := stream{r: bufio.NewReader(b), size: size}
		_, err := io.Copy(io.Discard, &s)
		if (err == nil) != (size == 5 || size == -1) {
			t.Fatal(size)
		}
	}
}
