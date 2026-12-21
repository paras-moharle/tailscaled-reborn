package bridge

import (
	"context"
	"crypto/sha256"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
)

func TestDriveCreation(t *testing.T) {
	q := createQuery{"s", "id", "/net/device/share", "upload", "one.txt", "unique", -1}
	for _, bad := range []string{"..", "a/../b", "%2f", "a\\b", "x:", " name", "?", "x\n", ""} {
		if safeLeaf(bad) {
			t.Fatal(bad)
		}
	}
	for _, mode := range []string{"verified", "second", "folder", "conflict", "denied", "changed", "truncated", "revoked", "cancel", "uncertain", "redirect", "quota"} {
		t.Run(mode, func(t *testing.T) {
			var mu sync.Mutex
			var payload, path string
			var calls atomic.Int32
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				mu.Lock()
				defer mu.Unlock()
				switch r.Method {
				case "PROPFIND":
					w.WriteHeader(207)
					fmt.Fprintf(w, `<multistatus xmlns="DAV:"><response><href>%s/</href><propstat><prop><resourcetype><collection/></resourcetype></prop><status>HTTP/1.1 200 OK</status></propstat></response></multistatus>`, r.URL.Path)
				case "MKCOL":
					if code := map[string]int{"denied": 403, "conflict": 405, "redirect": 302}[mode]; code != 0 {
						w.WriteHeader(code)
						return
					}
					w.WriteHeader(201)
				case "PUT":
					calls.Add(1)
					path = r.URL.Path
					if !strings.HasPrefix(path, q.Path+"/unique/") || len(path) < len(q.Path)+58 || r.Header.Get("If-None-Match") != "*" {
						t.Error(path)
					}
					data, _ := io.ReadAll(r.Body)
					payload = string(data)
					if mode == "quota" {
						w.WriteHeader(507)
						return
					}
					w.WriteHeader(201)
				case "GET":
					if path != r.URL.Path {
						t.Error(path)
					}
					if mode == "changed" {
						payload = "xxx"
					}
					if mode == "uncertain" {
						w.WriteHeader(404)
						return
					}
					io.WriteString(w, payload)
				default:
					t.Error(r.Method)
				}
			}))
			defer srv.Close()
			c := driveClient()
			c.Transport.(*http.Transport).DialContext = func(ctx context.Context, _, _ string) (net.Conn, error) {
				return net.Dial("tcp", srv.Listener.Addr().String())
			}
			query := q
			if mode == "folder" {
				query.Action = "folder"
				query.Name = ""
			}
			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()
			if mode == "cancel" {
				cancel()
			}
			data := "\x00\x00\x00\x03abc\x00\x00\x00\x00"
			if mode == "truncated" {
				data = data[:7]
			}
			checks := 0
			result := createDriveItem(ctx, c, query, driveQuery{Contract: 2, Action: "stat", peers: map[string]drivePeer{"device": {"id", true}}}, &driveFrames{r: strings.NewReader(data)}, func() bool { checks++; return mode != "revoked" || checks < 3 }, func() bool { return true })
			want := map[string]string{"verified": "verified", "second": "verified", "folder": "created", "denied": "denied", "conflict": "conflict", "cancel": "unavailable"}[mode]
			if want == "" {
				want = "uncertain"
			}
			if result.State != want || want == "verified" && result.Bytes != 3 || calls.Load() > 1 || mode == "revoked" && calls.Load() != 0 {
				t.Fatal(result)
			}
		})
	}
}

func TestDriveFramesRequireFinish(t *testing.T) {
	for _, s := range []string{"", "\x00\x00\x00\x01", "\x00\x00\x00\x01x", "\x00\x01\x00\x01"} {
		if _, e := io.Copy(io.Discard, &driveFrames{r: strings.NewReader(s)}); e == nil {
			t.Fatal("accepted broken pipe")
		}
	}
}

func BenchmarkDriveUpload(b *testing.B) {
	chunk := "\x00\x01\x00\x00" + strings.Repeat("a", 65536)
	frames := strings.Repeat(chunk, 128) + "\x00\x00\x00\x00"
	buffer := make([]byte, 32768)
	b.SetBytes(8 << 20)
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		h := sha256.New()
		n, e := io.CopyBuffer(h, &driveFrames{r: strings.NewReader(frames)}, buffer)
		if e != nil || n != 8<<20 {
			b.Fatal(e)
		}
	}
}
