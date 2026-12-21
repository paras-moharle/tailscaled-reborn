package bridge

import (
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"testing"
	"time"
)

// Compare the old split request pattern against the bundled projection.
// Same status parser in both arms. No Android, superuser or real daemon.
func TestStatusHostProbe(t *testing.T) {
	if os.Getenv("REBORN_STATUS_PROBE") != "1" {
		t.Skip("explicit performance run")
	}
	if mode := os.Getenv("REBORN_STATUS_CHILD"); mode != "" {
		if mode == "features" {
			fmt.Println(bridgeFeatures)
			return
		}
		snap, err := readModuleSnapshot(os.Getenv("REBORN_STATUS_SOCKET"))
		if err != nil || len(snap.Peer) != 1000 {
			t.Fatal(err)
		}
		if mode == "split" {
			snap.Features = ""
		}
		if err := json.NewEncoder(os.Stdout).Encode(snap); err != nil {
			t.Fatal(err)
		}
		return
	}
	path := filepath.Join(t.TempDir(), "status.sock")
	l, err := net.Listen("unix", path)
	if err != nil {
		t.Fatal(err)
	}
	nodes := map[string]node{}
	for i := range 1000 {
		id := fmt.Sprint(i)
		nodes[id] = node{ID: id, HostName: "host-" + id, TailscaleIPs: []string{"100.64.0.1"}}
	}
	body, err := json.Marshal(Snapshot{BackendState: "Running", Peer: nodes})
	if err != nil {
		t.Fatal(err)
	}
	srv := http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.Write(body) })}
	go srv.Serve(l)
	defer srv.Close()
	run := func(mode string) {
		cmd := exec.Command(os.Args[0], "-test.run=^TestStatusHostProbe$")
		cmd.Env = append(os.Environ(), "REBORN_STATUS_SOCKET="+path, "REBORN_STATUS_CHILD="+mode)
		cmd.Stdout = io.Discard
		if err := cmd.Run(); err != nil {
			t.Fatal(err)
		}
	}
	var timings [2][]time.Duration
	for i := range 31 {
		for _, arm := range []int{i % 2, 1 - i%2} {
			start := time.Now()
			if arm == 0 {
				run("split")
				run("features")
			} else {
				run("bundled")
			}
			timings[arm] = append(timings[arm], time.Since(start))
		}
	}
	for i, v := range timings {
		slices.Sort(v)
		t.Log("calls", 2-i, "median", v[15], "p95", v[29])
	}
}

// Synthetic routing panel, no Android route commands on host.
func TestNetworkHostProbe(t *testing.T) {
	if os.Getenv("REBORN_NETWORK_PROBE") != "1" {
		t.Skip("explicit performance run")
	}
	if mode := os.Getenv("REBORN_NETWORK_CHILD"); mode != "" {
		path := os.Getenv("REBORN_NETWORK_SOCKET")
		if mode == "features" {
			prefs, e := preferences(path)
			if e != nil {
				t.Fatal(e)
			}
			json.NewEncoder(os.Stdout).Encode(prefs)
		} else {
			action := "show"
			if mode == "bundled" {
				action = "inspect"
			}
			if admin(path, action, nil, os.Stdout) != 0 {
				t.Fatal(action)
			}
		}
		return
	}
	path := filepath.Join(t.TempDir(), "status.sock")
	l, err := net.Listen("unix", path)
	if err != nil {
		t.Fatal(err)
	}
	srv := http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/localapi/v0/profiles/":
			fmt.Fprint(w, "[]")
		case "/localapi/v0/profiles/current":
			fmt.Fprint(w, `{"ID":"aaaa","NodeID":"self"}`)
		case "/localapi/v0/prefs":
			fmt.Fprint(w, `{"AdvertiseRoutes":[],"RouteAll":true,"NoSNAT":false}`)
		default:
			w.WriteHeader(404)
		}
	})}
	go srv.Serve(l)
	defer srv.Close()
	run := func(mode string) {
		cmd := exec.Command(os.Args[0], "-test.run=^TestNetworkHostProbe$")
		cmd.Env = append(os.Environ(), "REBORN_NETWORK_SOCKET="+path, "REBORN_NETWORK_CHILD="+mode)
		cmd.Stdout = io.Discard
		if err := cmd.Run(); err != nil {
			t.Fatal(err)
		}
	}
	var timings [2][]time.Duration
	for i := range 31 {
		for _, arm := range []int{i % 2, 1 - i%2} {
			start := time.Now()
			if os.Getenv("REBORN_DNS_PANEL") == "1" {
				// Batch 09 inspection plus a second admin read to gate hosted editing.
				run("bundled")
				if arm == 0 {
					run("split")
				}
			} else if arm == 0 {
				run("split")
				run("features")
			} else {
				run("bundled")
			}
			timings[arm] = append(timings[arm], time.Since(start))
		}
	}
	for i, v := range timings {
		slices.Sort(v)
		t.Log("calls", 2-i, "median", v[15], "p95", v[29])
	}
}
