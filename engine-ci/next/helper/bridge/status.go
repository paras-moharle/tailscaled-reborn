// One read-only operation. No command parser, forwarding or network fallback.
package bridge

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/netip"
	"strings"
	"time"
)

const limit = 4 << 20

type node struct {
	LastSeen                  string `json:",omitempty"`
	Expired                   bool   `json:",omitempty"`
	UserID                    int64
	OS                        string
	Active                    *bool
	ExitNodeOption            bool
	TaildropTarget            *int `json:"TaildropTarget,omitempty"`
	CurAddr, Relay, PeerRelay string
	ID                        string
	HostName                  string
	TailscaleIPs              []string
	Online                    *bool
}
type Snapshot struct {
	Contract                int
	Version, MagicDNSSuffix string
	TUN                     *bool
	ExitNodeStatus          *struct {
		ID     string
		Online *bool
	}
	Health         []string
	CurrentTailnet *struct{ Name, StableID, MagicDNSSuffix string }
	TailscaleIPs   []string
	BackendState   string
	Self           *node
	Peer           map[string]node
}

// Clients can only select a typed operation. The socket and URL stay private.
func socketClient(path string) http.Client {
	transport := &http.Transport{DisableKeepAlives: true, DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
		return (&net.Dialer{}).DialContext(ctx, "unix", path)
	}}
	return http.Client{Transport: transport, Timeout: 4 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
}
func readLocal(path, endpoint string, dst any) error {
	client := socketClient(path)
	response, err := client.Get(local + endpoint)
	if err != nil {
		return err
	}
	defer response.Body.Close()
	if response.StatusCode != 200 {
		return errors.New("status unavailable")
	}
	data, err := io.ReadAll(io.LimitReader(response.Body, limit+1))
	if err != nil || len(data) > limit {
		return errors.New("invalid status size")
	}
	if err = json.Unmarshal(data, dst); err != nil {
		return err
	}

	return nil
}

type Preferences struct {
	DNS       *bool `json:"dns"`
	Routes    *bool `json:"routes"`
	Shields   *bool `json:"shields"`
	SSH       *bool `json:"ssh"`
	SNAT      *bool `json:"snat,omitempty"`
	OfferExit *bool `json:"offerexit,omitempty"`
}

func preferences(path string) (Preferences, error) {
	var flags struct {
		CorpDNS, RouteAll, ShieldsUp, RunSSH, NoSNAT *bool
		AdvertiseRoutes                              json.RawMessage
	}
	if err := readLocal(path, "prefs", &flags); err != nil {
		return Preferences{}, err
	}
	out := Preferences{DNS: flags.CorpDNS, Routes: flags.RouteAll, Shields: flags.ShieldsUp, SSH: flags.RunSSH}
	if flags.NoSNAT != nil {
		enabled := !*flags.NoSNAT
		out.SNAT = &enabled
	}
	if flags.AdvertiseRoutes != nil {
		// A null slice is the upstream encoding for no routes. A missing
		// field or a single-family default cannot confirm either switch state.
		var routes []netip.Prefix
		if err := json.Unmarshal(flags.AdvertiseRoutes, &routes); err != nil {
			return Preferences{}, err
		}
		v4, v6 := false, false
		for _, r := range routes {
			if !r.IsValid() || r != r.Masked() {
				return Preferences{}, errUnsafe
			}
			if r.Bits() == 0 {
				if r.Addr().Is4() {
					v4 = true
				} else {
					v6 = true
				}
			}
		}
		if v4 == v6 {
			out.OfferExit = &v4
		}
	}
	if out == (Preferences{}) {
		return Preferences{}, errUnsafe
	}
	return out, nil
}

// Owner comes from the adapter, never the daemon's TUN flag or LocalAPI JSON.
type moduleSnapshot struct {
	Snapshot
	Owner    string
	Features string
}

func readModuleSnapshot(path string) (moduleSnapshot, error) {
	status, err := ReadStatus(path)
	return moduleSnapshot{Snapshot: status, Owner: "root-module", Features: bridgeFeatures}, err
}

func ReadStatus(path string) (Snapshot, error) {
	var status Snapshot
	if err := readLocal(path, "status", &status); err != nil {
		return Snapshot{}, err
	}
	if status.BackendState == "" {
		return status, errors.New("missing state")
	}
	status.Contract = 1
	// Preserve diagnostic presence without exposing endpoints or warning text.
	clear(status.Health)
	if status.Self != nil {
		status.Self.CurAddr = ""
		status.Self.Relay = ""
		status.Self.PeerRelay = ""
	}
	// Discard upstream map keys (public node keys) and require stable peer IDs.
	peers := make(map[string]node, len(status.Peer))
	for _, p := range status.Peer {
		if _, exists := peers[p.ID]; exists || p.ID == "" || strings.TrimSpace(p.ID) != p.ID || (status.Self != nil && p.ID == status.Self.ID) {
			return status, errors.New("ambiguous peer")
		}
		if p.CurAddr != "" {
			p.CurAddr = "present"
		}
		if p.Relay != "" {
			p.Relay = "present"
		}
		if p.PeerRelay != "" {
			p.PeerRelay = "present"
		}
		peers[p.ID] = p
	}
	status.Peer = peers
	return status, nil
}
