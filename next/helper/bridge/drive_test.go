package bridge

import (
	"context"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestDriveListing(t *testing.T) {
	const head = `<multistatus xmlns="DAV:"><response><href>/folder/</href><propstat><prop><resourcetype><collection/></resourcetype></prop><status>HTTP/1.1 200 OK</status></propstat></response><response><href>`
	const tail = `</href><propstat><prop><getcontentlength>19</getcontentlength></prop><status>HTTP/1.1 200 OK</status></propstat></response></multistatus>`
	rows, e := driveListing([]byte(head+"/folder/test%20one"+tail), "/folder", false)
	if e != nil || len(rows) != 1 || rows[0].Path != "/folder/test one" || rows[0].Size != 19 {
		t.Fatal(rows, e)
	}
	for _, bad := range []string{"/elsewhere", "/folder/../escape", "/folder/a%2fb", "https://other/", "/folder/%252e%252e"} {
		if _, e := driveListing([]byte(head+bad+tail), "/folder", false); e == nil {
			t.Fatal(bad)
		}
	}
}

type driveTransport func(*http.Request) (*http.Response, error)

func (f driveTransport) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }
func TestDriveRanges(t *testing.T) {
	q := driveQuery{Path: "/a b", Action: "read", Revision: `"revision-1"`, Offset: 2, Length: 3, Size: 7}
	for _, header := range []string{"bytes 2-4/7", "bytes 0-2/7", "bytes 2-4/8", ""} {
		c := &http.Client{Transport: driveTransport(func(r *http.Request) (*http.Response, error) {
			if r.Header.Get("Range") != "bytes=2-4" || r.URL.EscapedPath() != "/a%20b" {
				t.Fatal(r)
			}
			w := httptest.NewRecorder()
			w.Header().Set("Content-Range", header)
			w.Header().Set("ETag", q.Revision)
			w.WriteHeader(206)
			io.WriteString(w, "abc")
			return w.Result(), nil
		})}
		b, e := driveFetch(c, q)
		if (e == nil) != (header == "bytes 2-4/7") || e == nil && string(b) != "abc" {
			t.Fatal(header)
		}
	}
	for _, n := range []int64{-1, 0, 6, 999999} {
		q.Length = n
		if _, e := driveFetch(nil, q); e == nil {
			t.Fatal(n)
		}
	}
	for _, s := range []string{"{}", "{\"Contract\":2}"} {
		if drive("", strings.NewReader(s), io.Discard) == nil {
			t.Fatal(s)
		}
	}
}

func TestDriveAccountScope(t *testing.T) {
	socketPath := filepath.Join(t.TempDir(), "drive.sock")
	listener, e := net.Listen("unix", socketPath)
	if e != nil {
		t.Fatal(e)
	}
	var status atomic.Value
	status.Store("{}")
	server := http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/localapi/v0/status" {
			http.NotFound(w, r)
			return
		}
		io.WriteString(w, status.Load().(string))
	})}
	go server.Serve(listener)
	defer server.Close()
	const fixture = `{"BackendState":"Running","TUN":%t,"Self":{"ID":"n1","UserID":%d,"CapMap":{"%s":null}},"CurrentTailnet":{"StableID":"tailnet"}}`
	for _, raw := range []string{"{}", fmt.Sprintf(fixture, false, 1, "drive:access"), fmt.Sprintf(fixture, true, 1, "drive:share"), fmt.Sprintf(fixture, true, 0, "drive:access")} {
		status.Store(raw)
		if _, e := driveAccount(socketPath); e == nil {
			t.Fatal("unexpected drive grant")
		}
	}
	status.Store(fmt.Sprintf(fixture, true, 1, "drive:access"))
	one, e := driveAccount(socketPath)
	if e != nil || len(one) != 64 {
		t.Fatal(e)
	}
	status.Store(fmt.Sprintf(fixture, true, 2, "drive:access"))
	two, e := driveAccount(socketPath)
	if e != nil || one == two {
		t.Fatal("scope collision")
	}
	request := fmt.Sprintf(`{"Contract":1,"Scope":"%s","Path":"/","Action":"list"}`, one)
	if drive(socketPath, strings.NewReader(request), io.Discard) == nil {
		t.Fatal("old account accepted")
	}
}

func TestDriveRevisionAndRangeFailures(t *testing.T) {
	q := driveQuery{Action: "read", Path: "/tail/pc/share/file", Revision: `"generation-a"`, Size: 6, Length: 3}
	for _, bad := range []string{"", `W/"weak"`, `"123abc6"`, "invalid", "\"x\r\n\""} {
		if seekTag(bad, 6) {
			t.Fatal("not a revision", bad)
		}
	}
	for _, mode := range []string{"ok", "same-size", "short", "over", "denied", "missing", "wrongRange", "multiple", "ignored"} {
		calls := 0
		c := &http.Client{Transport: driveTransport(func(r *http.Request) (*http.Response, error) {
			calls++
			if r.Header.Get("If-Match") != q.Revision {
				t.Fatal("missing condition")
			}
			w := httptest.NewRecorder()
			w.Header().Set("Content-Range", fmt.Sprintf("bytes %d-%d/6", q.Offset, q.Offset+2))
			w.Header().Set("ETag", q.Revision)
			body, status := "abc", 206
			if calls == 2 {
				switch mode {
				case "same-size":
					w.Header().Set("ETag", `"generation-b"`)
				case "short":
					body = "ab"
				case "over":
					body = "abcd"
				case "denied":
					status = 403
				case "missing":
					w.Header().Del("ETag")
				case "wrongRange":
					w.Header().Set("Content-Range", "bytes 0-2/6")
				case "multiple":
					w.Header().Add("ETag", q.Revision)
				case "ignored":
					status = 200
				}
			}
			w.WriteHeader(status)
			io.WriteString(w, body)
			return w.Result(), nil
		})}
		q.Offset = 0
		if _, err := driveFetch(c, q); err != nil {
			t.Fatal(err)
		}
		q.Offset = 3
		if _, err := driveFetch(c, q); (err == nil) != (mode == "ok") {
			t.Fatal(mode, err)
		}
	}
}

func TestDriveBoundOwner(t *testing.T) {
	q := driveQuery{Contract: 2, Path: "/tail/pc/share/file", Peer: "n1"}
	for _, p := range []drivePeer{{"n2", true}, {"n1", false}, {}} {
		if q.authorized(map[string]drivePeer{"pc": p}) {
			t.Fatal("stale owner")
		}
	}
	if !q.authorized(map[string]drivePeer{"pc": {"n1", true}}) {
		t.Fatal("fresh owner rejected")
	}
	if _, err := driveListing([]byte(`<multistatus xmlns="DAV:"><response><href>/tail/pc/share</href><propstat><status>HTTP/1.1 403 Forbidden</status></propstat></response></multistatus>`), "/tail/pc/share", true); err == nil {
		t.Fatal("unauthorized")
	}
}

func TestDriveSingleResponse(t *testing.T) {
	q := driveQuery{Action: "stream", Size: 4, Path: "/tail/pc/share/f", Revision: `"ver"`}
	c := &http.Client{Transport: driveTransport(func(r *http.Request) (*http.Response, error) {
		if r.Header.Get("Range") != "" || r.Header.Get("If-Match") != q.Revision {
			return nil, errDrive
		}
		w := httptest.NewRecorder()
		w.Header().Set("ETag", `"ver"`)
		io.WriteString(w, "data")
		return w.Result(), nil
	})}
	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			var out strings.Builder
			if driveStream(context.Background(), c, q, &out, func() bool { return true }) != nil || out.String() != "data" {
				t.Error("bad stream")
			}
		}()
	}
	wg.Wait()
	if driveStream(context.Background(), c, q, io.Discard, func() bool { return false }) == nil {
		t.Fatal("revoked")
	}
	short := q
	short.Size = 5
	if driveStream(context.Background(), c, short, io.Discard, func() bool { return true }) == nil {
		t.Fatal("truncated")
	}
	c.Transport = driveTransport(func(r *http.Request) (*http.Response, error) { <-r.Context().Done(); return nil, r.Context().Err() })
	for _, timeout := range []time.Duration{0, time.Millisecond * 10} {
		ctx, cancel := context.WithTimeout(context.Background(), timeout)
		if driveStream(ctx, c, q, io.Discard, func() bool { return true }) == nil {
			t.Fatal("no cancellation")
		}
		cancel()
	}
}
