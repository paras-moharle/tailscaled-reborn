package bridge

import (
	"encoding/json"
	"io"
	"net/http"
	"net/netip"
	"net/url"
)

type peerCheck struct {
	Self, Tailnet, Peer string
	User                int64
}

func (q peerCheck) address(s Snapshot) string {
	if s.BackendState != "Running" || s.Self == nil || s.CurrentTailnet == nil || q.Self == "" || q.User <= 0 || q.Tailnet == "" || s.Self.ID != q.Self || s.Self.UserID != q.User || s.CurrentTailnet.StableID != q.Tailnet || s.Self.Expired {
		return ""
	}
	p, ok := s.Peer[q.Peer]
	if !ok || p.Expired || p.Online == nil || !*p.Online {
		return ""
	}
	for _, v := range p.TailscaleIPs {
		ip, e := netip.ParseAddr(v)
		if e == nil && (netip.MustParsePrefix("100.64.0.0/10").Contains(ip) || netip.MustParsePrefix("fd7a:115c:a1e0::/48").Contains(ip)) {
			return ip.String()
		}
	}
	return ""
}

// Only the current daemon can resolve the selected peer to a ping destination.
func checkPeer(path string, in io.Reader, out io.Writer) error {
	var q peerCheck
	data, e := io.ReadAll(io.LimitReader(in, 1025))
	if e != nil || len(data) > 1024 || json.Unmarshal(data, &q) != nil {
		return errUnsafe
	}
	release, e := acquire(path, "transfer", true)
	if e != nil {
		return e
	}
	defer release()
	before, e := ReadStatus(path)
	ip := q.address(before)
	if e != nil || ip == "" {
		return errUnsafe
	}
	client := socketClient(path)
	res, e := client.PostForm(local+"ping", url.Values{"ip": {ip}, "type": {"disco"}})
	if e != nil {
		return errUnsafe
	}
	defer res.Body.Close()
	var reply struct {
		IP, Err, Endpoint, PeerRelay string
		DERPRegionID                 int
		LatencySeconds               float64
	}
	b, e := io.ReadAll(io.LimitReader(res.Body, 16385))
	if e != nil || res.StatusCode != http.StatusOK || len(b) > 16384 || json.Unmarshal(b, &reply) != nil || reply.IP != ip || reply.Err != "" || reply.LatencySeconds <= 0 || reply.LatencySeconds > 60 {
		return errUnsafe
	}
	after, e := ReadStatus(path)
	if e != nil || q.address(after) != ip {
		return errUnsafe
	}
	route := "unknown"
	switch {
	case reply.PeerRelay != "":
		route = "peer relay"
	case reply.DERPRegionID > 0:
		route = "DERP"
	case reply.Endpoint != "":
		route = "direct"
	}
	return json.NewEncoder(out).Encode(map[string]any{"Peer": q.Peer, "Path": route, "Micros": int64(reply.LatencySeconds * 1e6)})
}
