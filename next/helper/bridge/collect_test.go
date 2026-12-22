package bridge

import (
	"bytes"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func inboxServer(t *testing.T, handle http.HandlerFunc) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "api")
	l, e := net.Listen("unix", path)
	if e != nil {
		t.Fatal(e)
	}
	srv := http.Server{Handler: handle}
	go srv.Serve(l)
	t.Cleanup(func() { srv.Close() })
	return path
}

func TestVerifiedReceipt(t *testing.T) {
	for _, mode := range []string{"short", "wrong-length", "ack-lost", "switch", "reserved", "ok"} {
		t.Run(mode, func(t *testing.T) {
			var deletes, reads, states atomic.Int32
			dst := t.TempDir()
			file(t, dst, "ok", "prior")
			path := inboxServer(t, func(w http.ResponseWriter, r *http.Request) {
				switch r.URL.Path {
				case "/localapi/v0/status":
					id := states.Add(1)
					if mode != "switch" {
						id = 1
					}
					fmt.Fprintf(w, `{"BackendState":"Running","Self":{"ID":"n%d","UserID":1}}`, id)
				case "/localapi/v0/files/":
					if mode == "reserved" {
						io.WriteString(w, `[{"Name":"x.partial","Size":4},{"Name":"x.deleted","Size":4}]`)
						return
					}
					io.WriteString(w, `[{"Name":"ok","Size":4},{"Name":"second","Size":4}]`)
				case "/localapi/v0/files/ok", "/localapi/v0/files/second":
					if r.Method == "DELETE" {
						deletes.Add(1)
						if mode == "ack-lost" {
							w.WriteHeader(500)
						} else {
							w.WriteHeader(204)
						}
						return
					}
					reads.Add(1)
					if strings.HasSuffix(r.URL.Path, "second") {
						if mode == "short" {
							w.Header().Set("Content-Length", "4")
							io.WriteString(w, "ab")
							return
						}
						if mode == "wrong-length" {
							io.WriteString(w, "ab")
							return
						}
					}
					io.WriteString(w, "data")
				default:
					t.Error(r.URL.Path)
					w.WriteHeader(404)
				}
			})
			var out bytes.Buffer
			err := collectWaiting(path, dst, "0", &out)
			rows, historyErr := readArrivals(filepath.Dir(path))
			if historyErr != nil || len(rows) != bytes.Count(out.Bytes(), []byte("\n")) {
				t.Fatal("unexpected history", rows, historyErr)
			}
			if len(rows) > 0 {
				r := rows[len(rows)-1]
				if r.Published != "ok-1" || r.Original != "ok" || r.Bytes != 4 || r.Folder != dst || len(r.Hash) != 43 || r.Account == "" {
					t.Fatal(r)
				}
			}
			verify(t, dst, "ok", "prior")
			if (err == nil) != (mode == "ok") {
				t.Fatal(mode, err)
			}
			switch mode {
			case "ok":
				if out.String() != "ok-1\nsecond\n" || deletes.Load() != 2 {
					t.Fatal(out.String(), deletes.Load())
				}
				verify(t, dst, "second", "data")
			case "short", "wrong-length":
				if out.String() != "ok-1\n" || deletes.Load() != 1 {
					t.Fatal(out.String())
				}
				verify(t, dst, "ok-1", "data")
				if _, e := os.Stat(dst + "/second"); !os.IsNotExist(e) {
					t.Fatal("published truncated source")
				}
			case "ack-lost":
				if collectWaiting(path, dst, "0", &out) == nil || out.Len() != 0 || reads.Load() != 2 || deletes.Load() != 2 {
					t.Fatal("replayed uncertain delivery")
				}
				verify(t, dst, "ok-1", "data")
			default:
				entries, _ := os.ReadDir(dst)
				if len(entries) != 1 || out.Len() != 0 || deletes.Load() != 0 {
					t.Fatal("unsafe publication")
				}
			}
		})
	}
}

func TestKillIncoming(t *testing.T) {
	if path := os.Getenv("REBORN_RECEIVE_FIXTURE"); path != "" {
		defer func() { os.Exit(1) }()
		done, e := nativeGuard(path, []string{"file", "get"})
		if e != nil {
			return
		}
		defer done()
		collectWaiting(path, os.Getenv("REBORN_TEST_DEST"), "0", io.Discard)
		return
	}
	var attempts, deleted atomic.Int32
	blocked := make(chan struct{})
	path := inboxServer(t, func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/localapi/v0/files/":
			io.WriteString(w, `[{"Name":"item","Size":4}]`)
		case "/localapi/v0/status":
			io.WriteString(w, `{"BackendState":"Running","Self":{"ID":"n","UserID":1}}`)
		default:
			if r.Method == "DELETE" {
				deleted.Add(1)
				w.WriteHeader(204)
				return
			}
			w.Header().Set("Content-Length", "4")
			if attempts.Add(1) == 1 {
				io.WriteString(w, "ab")
				w.(http.Flusher).Flush()
				close(blocked)
				<-r.Context().Done()
			} else {
				io.WriteString(w, "done")
			}
		}
	})
	dst := t.TempDir()
	cmd := exec.Command(os.Args[0], "-test.run=^TestKillIncoming$")
	cmd.Env = append(os.Environ(), "REBORN_RECEIVE_FIXTURE="+path, "REBORN_TEST_DEST="+dst)
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	defer cmd.Process.Kill()
	select {
	case <-blocked:
	case <-time.After(5 * time.Second):
		t.Fatal("stream never started")
	}
	for _, args := range [][]string{{"file", "get"}, {"switch"}, {"logout"}} {
		if _, e := nativeGuard(path, args); e != errBusy {
			t.Fatal(args, e)
		}
	}
	if _, e := acquire(path, "transfer", false); e != errBusy {
		t.Fatal("activation admitted")
	}
	cmd.Process.Kill()
	cmd.Wait()
	if deleted.Load() != 0 {
		t.Fatal("deleted interrupted source")
	}
	if _, e := os.Stat(dst + "/item"); !os.IsNotExist(e) {
		t.Fatal("visible before completion")
	}
	done, e := nativeGuard(path, []string{"file", "get"})
	if e != nil {
		t.Fatal(e)
	}
	defer done()
	if collectWaiting(path, dst, "0", io.Discard) != nil || deleted.Load() != 1 {
		t.Fatal("failed recovery")
	}
	verify(t, dst, "item", "done")
}

func TestCollectTimeout(t *testing.T) {
	var deletes atomic.Int32
	path := inboxServer(t, func(w http.ResponseWriter, r *http.Request) {
		if r.Method == "DELETE" {
			deletes.Add(1)
			return
		}
		w.Header().Set("Content-Length", "8")
		io.WriteString(w, "half")
		w.(http.Flusher).Flush()
		<-r.Context().Done()
	})
	dst := t.TempDir()
	d, e := os.Open(dst)
	if e != nil {
		t.Fatal(e)
	}
	defer d.Close()
	if _, e = collectFile(path, "n/1", dst, int(d.Fd()), "item", 8, 100*time.Millisecond); e == nil {
		t.Fatal("accepted timeout")
	}
	entries, _ := os.ReadDir(dst)
	if len(entries) != 0 || deletes.Load() != 0 {
		t.Fatal("incomplete copy escaped")
	}
}

func TestInheritedSweep(t *testing.T) {
	if path := os.Getenv("REBORN_LOCK_FIXTURE"); path != "" {
		if !sweepLocks(path) {
			t.Fatal("lost lock descriptors")
		}
		if _, e := nativeGuard(path, []string{"file", "get"}); e != errBusy {
			t.Fatal("competing collector admitted")
		}
		if _, e := nativeGuard(path, []string{"switch"}); e != errBusy {
			t.Fatal("profile switch admitted")
		}
		return
	}
	root := t.TempDir()
	cmd := exec.Command("sh", "-c", `cd "$1" && exec 5>>transfer.lock 6>>receive-sweep.lock &&
 flock -s -n 5 && flock -n 6 && timeout 8 "$2" -test.run=^TestInheritedSweep$`, "sh", root, os.Args[0])
	cmd.Env = append(os.Environ(), "REBORN_LOCK_FIXTURE="+root+"/api")
	if data, e := cmd.CombinedOutput(); e != nil {
		t.Fatal(e, string(data))
	}
	release, e := nativeGuard(root+"/api", []string{"logout"})
	if e != nil {
		t.Fatal(e)
	}
	release()
}

func TestSlowReceiptIdleBudget(t *testing.T) {
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	c := receiptConn{a, 200 * time.Millisecond}
	go func() {
		for range 6 {
			time.Sleep(50 * time.Millisecond)
			if _, err := b.Write([]byte{1}); err != nil {
				return
			}
		}
	}()
	for range 6 {
		if _, err := c.Read(make([]byte, 1)); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := c.Read(make([]byte, 1)); err == nil {
		t.Fatal("idle stall accepted")
	}
}
