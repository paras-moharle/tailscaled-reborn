package bridge

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/netip"
	"net/url"
	"os/exec"
	"regexp"
	"slices"
	"strings"
	"time"
)

type profile struct{ ID, Name, NodeID, ControlURL string }
type adminPrefs struct {
	CorpDNS, RouteAll, ShieldsUp, RunSSH, NoSNAT               *bool
	WantRunning                                                bool
	Hostname, ExitNodeID, ExitNodeIP, AutoExitNode, ControlURL string
	AdvertiseRoutes                                            []netip.Prefix
	ExitNodeAllowLANAccess                                     bool
}
type administration struct {
	LocalDNS               dnsLease
	Flags                  Preferences
	WantRunning            bool
	Contract               int
	Revision               string
	Current                profile
	Accounts               []profile
	Hostname, Exit, Server string
	Routes                 []string
	LAN, Offering          bool
}
type adminEdit struct{ Revision, Action, Value string }
type prefEdit struct {
	ShieldsUp, ShieldsUpSet                                                                       bool
	CorpDNS, CorpDNSSet                                                                           bool
	RouteAll, RouteAllSet, NoSNAT, NoSNATSet                                                      bool
	WantRunning, WantRunningSet                                                                   bool           `json:",omitempty"`
	Hostname, ExitNodeID, ExitNodeIP, AutoExitNode, ControlURL                                    string         `json:",omitempty"`
	AdvertiseRoutes                                                                               []netip.Prefix `json:",omitempty"`
	HostnameSet, ExitNodeIDSet, ExitNodeIPSet, AutoExitNodeSet, ControlURLSet, AdvertiseRoutesSet bool           `json:",omitempty"`
	ExitNodeAllowLANAccess, ExitNodeAllowLANAccessSet                                             bool           `json:",omitempty"`
}

var hostLabel = regexp.MustCompile("^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$")
var profileID = regexp.MustCompile("^[0-9a-f]{4}$")

func adminRead(path string) (a administration, err error) {
	var prefs adminPrefs
	var end profile
	if readLocal(path, "profiles/current", &a.Current) != nil || readLocal(path, "profiles/", &a.Accounts) != nil ||
		readLocal(path, "prefs", &prefs) != nil || readLocal(path, "profiles/current", &end) != nil || a.Current != end {
		return a, errUnsafe
	}
	a.Contract = 1
	a.WantRunning = prefs.WantRunning
	a.Hostname = prefs.Hostname
	a.Server = prefs.ControlURL
	// Never expose embedded credentials or server query strings.
	if a.Server != "" && !validOrigin(a.Server) {
		return a, errUnsafe
	}
	for i := range a.Accounts {
		if !validOrigin(a.Accounts[i].ControlURL) {
			a.Accounts[i].ControlURL = ""
		}
	}
	if !validOrigin(a.Current.ControlURL) {
		a.Current.ControlURL = ""
	}
	a.Exit = prefs.ExitNodeID
	if a.Exit == "" {
		a.Exit = prefs.ExitNodeIP
	}
	if prefs.AutoExitNode != "" {
		a.Exit = prefs.AutoExitNode
	}
	a.LAN = prefs.ExitNodeAllowLANAccess
	defaults := 0
	for _, p := range prefs.AdvertiseRoutes {
		if !p.IsValid() {
			return a, errUnsafe
		}
		if p.Bits() == 0 {
			if p.Addr().Is4() {
				defaults |= 1
			} else {
				defaults |= 2
			}
		} else {
			a.Routes = append(a.Routes, p.String())
		}
	}
	if defaults == 1 || defaults == 2 {
		return a, errUnsafe
	}
	a.Offering = defaults == 3
	a.Flags = Preferences{DNS: prefs.CorpDNS, Routes: prefs.RouteAll, Shields: prefs.ShieldsUp, SSH: prefs.RunSSH, OfferExit: &a.Offering}
	if prefs.NoSNAT != nil {
		enabled := !*prefs.NoSNAT
		a.Flags.SNAT = &enabled
	}
	slices.Sort(a.Routes)
	slices.SortFunc(a.Accounts, func(x, y profile) int { return strings.Compare(x.ID, y.ID) })
	a.LocalDNS, err = readLease(leasePath(path, a))
	if err != nil {
		a.LocalDNS = dnsLease{Policy: "unknown", Pending: true}
		err = nil
	}
	raw, _ := json.Marshal(a)
	a.Revision = fmt.Sprintf("%x", sha256.Sum256(raw))
	return a, nil
}

func adminWrite(path, method, endpoint string, body any, want int) error {
	var data []byte
	if body != nil {
		var err error
		data, err = json.Marshal(body)
		if err != nil {
			return err
		}
	}
	req, err := http.NewRequest(method, local+endpoint, bytes.NewReader(data))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	client := socketClient(path)
	res, err := client.Do(req)
	if err != nil {
		return err
	}
	defer res.Body.Close()
	if res.StatusCode != want {
		return errUnsafe
	}
	return nil
}

func routeList(value string) ([]netip.Prefix, error) {
	var out []netip.Prefix
	if value == "" {
		return nil, nil
	}
	for _, s := range strings.Split(value, ",") {
		p, e := netip.ParsePrefix(strings.TrimSpace(s))
		if e != nil || p.Bits() == 0 || p.Masked() != p || p.Addr().Is4In6() || conflicts(p, out) || len(out) >= 64 {
			return nil, errUnsafe
		}
		out = append(out, p)
	}
	return out, nil
}

func adminApply(path string, a administration, q adminEdit) string {
	if a.Revision != q.Revision {
		return "stale"
	}
	switch q.Action {
	case "switch", "remove", "add", "connection", "dns-policy", "exit", "lan", "routes", "accept", "snat", "offer", "shields", "ssh":
		release, err := acquire(path, "transfer", false)
		if err != nil {
			return "busy"
		}
		defer release()
	}
	v := q.Value
	var edit prefEdit
	var verify func(administration) bool
	switch q.Action {
	case "dns-policy":
		return setDNSPolicy(path, a, v)
	case "switch", "remove":
		if !profileID.MatchString(v) || v == a.Current.ID || !slices.ContainsFunc(a.Accounts, func(p profile) bool { return p.ID == v }) {
			return "invalid"
		}
		if q.Action == "remove" {
			if a.Current.ID == "" || adminWrite(path, "DELETE", "profiles/"+v, nil, 204) != nil {
				return "unconfirmed"
			}
			verify = func(b administration) bool {
				return b.Current == a.Current && !slices.ContainsFunc(b.Accounts, func(p profile) bool { return p.ID == v })
			}
			break
		}
		if adminWrite(path, "POST", "profiles/"+v, nil, 204) != nil {
			return "unconfirmed"
		}
		verify = func(b administration) bool { return b.Current.ID == v }
	case "add":
		if v == "" {
			v = "https://controlplane.tailscale.com"
		}
		u, e := url.Parse(v)
		if e != nil || !validOrigin(v) || len(v) > 512 || u.Scheme != "https" || u.Hostname() == "" || u.User != nil || u.RawQuery != "" || u.ForceQuery || u.Fragment != "" || strings.ContainsAny(v, "# \\") || u.Path != "" && u.Path != "/" {
			return "invalid"
		}
		v = strings.TrimSuffix(v, "/")
		if adminWrite(path, "PUT", "profiles/", nil, 201) != nil {
			return "unconfirmed"
		}
		var empty profile
		if readLocal(path, "profiles/current", &empty) != nil || empty.ID != "" || empty.NodeID != "" {
			return "unconfirmed"
		}
		edit.ControlURLSet = true
		edit.ControlURL = v
		verify = func(b administration) bool { return b.Current.ID == "" && strings.TrimSuffix(b.Server, "/") == v }
	case "connection":
		if v != "on" && v != "off" || a.Current.ID == "" {
			return "invalid"
		}
		edit.WantRunningSet = true
		edit.WantRunning = v == "on"
		verify = func(b administration) bool { return b.Current == a.Current && b.WantRunning == edit.WantRunning }
	case "hostname":
		if v != "" && !hostLabel.MatchString(v) {
			return "invalid"
		}
		edit.HostnameSet = true
		edit.Hostname = v
		verify = func(b administration) bool { return b.Hostname == v }
	case "accept", "snat", "offer", "shields", "ssh":
		if v != "on" && v != "off" {
			return "invalid"
		}
		enable := v == "on"
		switch q.Action {
		case "ssh":
			if a.Flags.SSH == nil {
				return "unavailable"
			}
			verify = func(b administration) bool { return b.Flags.SSH != nil && *b.Flags.SSH == enable }
		case "shields":
			if a.Flags.Shields == nil {
				return "unavailable"
			}
			edit.ShieldsUpSet = true
			edit.ShieldsUp = enable
			verify = func(b administration) bool { return b.Flags.Shields != nil && *b.Flags.Shields == enable }
		case "accept":
			if a.Flags.Routes == nil {
				return "unavailable"
			}
			edit.RouteAllSet = true
			edit.RouteAll = enable
			verify = func(b administration) bool { return b.Flags.Routes != nil && *b.Flags.Routes == enable }
		case "snat":
			if a.Flags.SNAT == nil {
				return "unavailable"
			}
			if !enable && a.Offering {
				return "offering"
			}
			edit.NoSNATSet = true
			edit.NoSNAT = !enable
			verify = func(b administration) bool { return b.Flags.SNAT != nil && *b.Flags.SNAT == enable }
		case "offer":
			if enable && (a.Exit != "" || a.Flags.SNAT == nil || !*a.Flags.SNAT) {
				return "conflict"
			}
			edit.AdvertiseRoutesSet = true
			for _, raw := range a.Routes {
				p, e := netip.ParsePrefix(raw)
				if e != nil {
					return "invalid"
				}
				edit.AdvertiseRoutes = append(edit.AdvertiseRoutes, p)
			}
			if enable {
				edit.AdvertiseRoutes = append(edit.AdvertiseRoutes, netip.MustParsePrefix("0.0.0.0/0"), netip.MustParsePrefix("::/0"))
			}
			verify = func(b administration) bool { return b.Offering == enable && slices.Equal(a.Routes, b.Routes) }
		}
	case "routes":
		routes, e := routeList(v)
		if e != nil {
			return "invalid"
		}
		var want []string
		for _, p := range routes {
			want = append(want, p.String())
		}
		slices.Sort(want)
		if a.Offering {
			routes = append(routes, netip.MustParsePrefix("0.0.0.0/0"), netip.MustParsePrefix("::/0"))
		}
		edit.AdvertiseRoutesSet = true
		edit.AdvertiseRoutes = routes
		verify = func(b administration) bool { return b.Offering == a.Offering && slices.Equal(b.Routes, want) }
	case "exit":
		if v != "" {
			if a.Offering {
				return "offering"
			}
			s, e := ReadStatus(path)
			peer, ok := s.Peer[v]
			if e != nil || s.Self == nil || s.Self.ID != a.Current.NodeID || s.BackendState != "Running" || s.Self.Expired || peer.Expired || !ok || !peer.ExitNodeOption || peer.Online == nil || !*peer.Online {
				return "unavailable"
			}
		}
		edit.ExitNodeIDSet, edit.ExitNodeIPSet, edit.AutoExitNodeSet = true, true, true
		edit.ExitNodeID = v
		if v == "" {
			edit.ExitNodeAllowLANAccessSet = true
		}
		verify = func(b administration) bool { return b.Exit == v && (v != "" || !b.LAN) }
	case "lan":
		if (v != "on" && v != "off") || a.Exit == "" {
			return "invalid"
		}
		edit.ExitNodeAllowLANAccessSet = true
		edit.ExitNodeAllowLANAccess = v == "on"
		verify = func(b administration) bool { return b.Exit == a.Exit && b.LAN == edit.ExitNodeAllowLANAccess }
	default:
		return "invalid"
	}
	if q.Action != "switch" && q.Action != "remove" {
		if q.Action != "add" && a.Current.ID == "" {
			return "unavailable"
		}
		if q.Action == "ssh" {
			// Use the native command for CheckPrefs and upstream SSH risk checks.
			// Never run it for an alternate socket or test fixture.
			if path != socket {
				return "unavailable"
			}
			ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
			defer cancel()
			if !verify(a) && exec.CommandContext(ctx, "/data/adb/tailscale/bin/tailscale", "set", "--ssh="+fmt.Sprint(v == "on")).Run() != nil {
				return "unconfirmed"
			}
		} else if adminWrite(path, "PATCH", "prefs", edit, 200) != nil {
			return "unconfirmed"
		}
	}
	// Recreate the control client against the new origin before interactive login.
	if q.Action == "add" && adminWrite(path, "POST", "start", struct{}{}, 204) != nil {
		return "unconfirmed"
	}
	b, e := adminRead(path)
	if e != nil || !verify(b) || (q.Action != "switch" && q.Action != "add" && b.Current.ID != a.Current.ID) {
		return "unconfirmed"
	}
	return ""
}

func admin(path, action string, in io.Reader, out io.Writer) int {
	enc := json.NewEncoder(out)
	fail := func(reason string) int { enc.Encode(map[string]any{"Contract": 1, "Error": reason}); return 1 }
	a, e := adminRead(path)
	if e != nil {
		return fail("unavailable")
	}
	switch action {
	case "inspect":
		report := struct {
			administration
			Observed networkObservation
		}{a, observeNetwork()}
		var end profile
		if readLocal(path, "profiles/current", &end) != nil || end != a.Current || enc.Encode(report) != nil {
			return 1
		}
	case "show":
		if enc.Encode(a) != nil {
			return 1
		}
	case "edit":
		var q adminEdit
		raw, e := io.ReadAll(io.LimitReader(in, 8193))
		var fields map[string]json.RawMessage
		if e != nil || len(raw) > 8192 || json.Unmarshal(raw, &fields) != nil || len(fields) != 3 ||
			len(fields["Value"]) == 0 || string(fields["Value"]) == "null" || json.Unmarshal(raw, &q) != nil {
			return fail("invalid")
		}
		if reason := adminApply(path, a, q); reason != "" {
			return fail(reason)
		}
		if enc.Encode(map[string]any{"Contract": 1, "Verified": true, "Action": q.Action}) != nil {
			return 1
		}
	default:
		return fail("invalid")
	}
	return 0
}
