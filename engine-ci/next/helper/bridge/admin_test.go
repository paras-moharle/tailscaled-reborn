package bridge

import (
	"bytes"
	"encoding/json"
	"net"
	"net/http"
	"net/netip"
	"path/filepath"
	"strings"
	"sync"
	"testing"
)

func TestAdministration(t *testing.T) {
	path := filepath.Join(t.TempDir(), "admin.sock")
	l, err := net.Listen("unix", path)
	if err != nil {
		t.Fatal(err)
	}
	accounts := []profile{{"aa01", "same", "node1", ""}, {"aa02", "same", "node2", "https://head.example"}}
	current := accounts[0]
	enabled, disabled := true, false
	prefs := adminPrefs{ShieldsUp: &disabled, CorpDNS: &disabled, RouteAll: &enabled, NoSNAT: &disabled, AdvertiseRoutes: []netip.Prefix{netip.MustParsePrefix("0.0.0.0/0"), netip.MustParsePrefix("::/0")}}
	var mu sync.Mutex
	var started, refuseDNS bool
	server := http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		defer mu.Unlock()
		enc := json.NewEncoder(w)
		switch r.Method + " " + strings.TrimPrefix(r.URL.Path, "/localapi/v0/") {
		case "GET profiles/current":
			enc.Encode(current)
		case "GET profiles/":
			enc.Encode(accounts)
		case "GET prefs":
			enc.Encode(prefs)
		case "GET status":
			w.Write([]byte(`{"BackendState":"Running","Self":{"ID":"node2"},"Peer":{"k":{"ID":"peer","Online":true,"ExitNodeOption":true},"e":{"ID":"expired","Expired":true,"Online":true,"ExitNodeOption":true},"j":{"ID":"gone","Online":false,"ExitNodeOption":true}}}`))
		case "DELETE profiles/aa01":
			accounts = accounts[1:]
			w.WriteHeader(204)
		case "POST profiles/aa02":
			current = accounts[1]
			prefs = adminPrefs{}
			w.WriteHeader(204)
		case "PUT profiles/":
			current = profile{}
			prefs = adminPrefs{}
			w.WriteHeader(201)
		case "POST start":
			started = true
			w.WriteHeader(204)
		case "PATCH prefs":
			var edit prefEdit
			if json.NewDecoder(r.Body).Decode(&edit) != nil {
				t.Error("bad patch")
				w.WriteHeader(400)
				return
			}
			if edit.ShieldsUpSet {
				prefs.ShieldsUp = &edit.ShieldsUp
			}
			if edit.CorpDNSSet && !refuseDNS {
				prefs.CorpDNS = &edit.CorpDNS
			}
			if edit.RouteAllSet {
				prefs.RouteAll = &edit.RouteAll
			}
			if edit.NoSNATSet {
				prefs.NoSNAT = &edit.NoSNAT
			}
			if edit.HostnameSet && edit.Hostname != "ignore" {
				prefs.Hostname = edit.Hostname
			}
			if edit.AdvertiseRoutesSet {
				prefs.AdvertiseRoutes = edit.AdvertiseRoutes
			}
			if edit.ExitNodeIDSet && edit.ExitNodeIPSet && edit.AutoExitNodeSet {
				prefs.ExitNodeID = edit.ExitNodeID
			}
			if edit.ExitNodeAllowLANAccessSet {
				prefs.ExitNodeAllowLANAccess = edit.ExitNodeAllowLANAccess
			}
			if edit.WantRunningSet {
				prefs.WantRunning = edit.WantRunning
			}
			if edit.ControlURLSet && current.ID == "" {
				prefs.ControlURL = edit.ControlURL
			}
			enc.Encode(prefs)
		default:
			t.Errorf("unexpected %s %s", r.Method, r.URL.Path)
			w.WriteHeader(400)
		}
	})}
	go server.Serve(l)
	defer server.Close()
	show := func() administration {
		a, e := adminRead(path)
		if e != nil {
			t.Fatal(e)
		}
		return a
	}
	old := show()
	if adminApply(path, old, adminEdit{old.Revision, "shields", "on"}) != "" || !*show().Flags.Shields {
		t.Fatal("shields readback")
	}
	initial := show()
	var inspection bytes.Buffer
	var got struct {
		administration
		Observed *networkObservation
	}
	if admin(path, "inspect", nil, &inspection) != 0 || json.Unmarshal(inspection.Bytes(), &got) != nil || got.Observed == nil || got.Revision != initial.Revision || got.Flags.Routes == nil || !*got.Flags.Routes || got.Flags.SNAT == nil || !*got.Flags.SNAT {
		t.Fatal("inconsistent inspection")
	}
	if routeDevice("1.1.1.1 via 192.0.2.1 dev tailscale0 src 192.0.2.5") != "tailscale0" || routeDevice("dev ../wlan0") != "" || routeDevice("unreachable") != "" {
		t.Fatal("route observation")
	}
	apply := func(action, value, expected string) {
		a := show()
		if got := adminApply(path, a, adminEdit{a.Revision, action, value}); got != expected {
			t.Fatalf("%s %q got %q want %q", action, value, got, expected)
		}
	}
	mu.Lock()
	refuseDNS = true
	mu.Unlock()
	apply("dns-policy", "managed", "unconfirmed")
	if !show().LocalDNS.Pending || *show().Flags.DNS {
		t.Fatal("failed DNS write")
	}
	apply("dns-policy", "managed", "drift")
	apply("dns-policy", "released", "")
	mu.Lock()
	refuseDNS = false
	mu.Unlock()
	apply("dns-policy", "managed", "")
	if !*show().Flags.DNS {
		t.Fatal("takeover")
	}
	apply("dns-policy", "automatic", "")
	if *show().Flags.DNS {
		t.Fatal("restore")
	}
	apply("add", "http://bad.invalid", "invalid")
	apply("add", "https://user@bad.invalid", "invalid")
	apply("add", "https://bad.invalid/path", "invalid")
	apply("connection", "on", "")
	apply("connection", "off", "")
	apply("add", "https://bad.invalid:70000", "invalid")
	apply("hostname", "ignore", "unconfirmed")
	apply("hostname", "name with spaces", "invalid")
	apply("hostname", "my-phone", "")
	if adminApply(path, show(), adminEdit{initial.Revision, "hostname", "stale"}) != "stale" {
		t.Fatal("stale edit")
	}
	apply("routes", "10.1.1.1/8", "invalid")
	apply("routes", "::/0", "invalid")
	apply("routes", "10.0.0.0/8,10.0.0.0/8", "invalid")
	apply("routes", "10.0.0.0/8, fd00::/64", "")
	if a := show(); !a.Offering || len(a.Routes) != 2 || a.Hostname != "my-phone" {
		t.Fatal(a)
	}
	apply("routes", "192.168.0.0/16,192.168.1.0/24", "invalid")
	apply("routes", "100.64.1.0/24", "invalid")
	apply("routes", "fd7a:115c:a1e0::/64", "invalid")
	apply("accept", "off", "")
	apply("snat", "off", "offering")
	apply("offer", "off", "")
	apply("snat", "off", "")
	apply("offer", "on", "conflict")
	apply("snat", "on", "")
	apply("offer", "on", "")
	if len(show().Routes) != 2 {
		t.Fatal("offering lost advertised subnets")
	}
	apply("routes", "", "")
	if !show().Offering {
		t.Fatal("lost exit routes")
	}
	apply("exit", "peer", "offering")
	apply("switch", "same", "invalid")
	apply("switch", "aa02", "")
	apply("remove", "aa02", "invalid")
	apply("remove", "same", "invalid")
	apply("remove", "aa01", "")
	apply("remove", "aa01", "invalid")
	apply("exit", "expired", "unavailable")
	apply("exit", "gone", "unavailable")
	apply("exit", "peer", "")
	apply("lan", "on", "")
	apply("exit", "", "")
	if show().LAN {
		t.Fatal("LAN retained")
	}
	apply("add", "https://head.example:8443/", "")
	mu.Lock()
	if !started || prefs.ControlURL != "https://head.example:8443" {
		t.Error("new server not started")
	}
	mu.Unlock()
	var out bytes.Buffer
	if admin(path, "edit", strings.NewReader(`{"Action":"routes","Revision":"bad"}`), &out) == 0 || !strings.Contains(out.String(), "invalid") {
		t.Fatal(out.String())
	}
}
