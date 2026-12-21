package bridge

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"encoding/xml"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"path"
	"strconv"
	"strings"
	"syscall"
	"time"
	"unicode"
	"unicode/utf8"
)

var errDrive = errors.New("Taildrive unavailable")

type driveQuery struct {
	Contract                            int
	Action, Scope, Path, Peer, Revision string
	peers                               map[string]drivePeer
	Offset, Size, Length                int64
}
type driveItem struct {
	Path, Peer, Revision string
	Online, Seekable     bool
	Directory            bool
	Size                 int64
	Modified             int64
}

type drivePeer struct {
	ID     string
	Online bool
}

func driveAccount(socketPath string) (string, error) {
	scope, _, err := driveState(socketPath)
	return scope, err
}

func driveState(socketPath string) (string, map[string]drivePeer, error) {
	var s struct {
		BackendState string
		Peer         map[string]struct {
			ID, DNSName, HostName string
			Online                bool
		}
		TUN            bool
		CurrentTailnet struct{ StableID string }
		Self           struct {
			ID     string
			UserID int64
			CapMap map[string]json.RawMessage
		}
	}
	if readLocal(socketPath, "status", &s) != nil || !s.TUN || s.BackendState != "Running" || s.Self.ID == "" || s.Self.UserID <= 0 || s.CurrentTailnet.StableID == "" {
		return "", nil, errDrive
	}
	if _, ok := s.Self.CapMap["drive:access"]; !ok {
		return "", nil, errDrive
	}
	peers := map[string]drivePeer{}
	for _, p := range s.Peer {
		if p.ID == "" {
			continue
		}
		dns := strings.TrimSuffix(p.DNSName, ".")
		names := []string{dns, strings.SplitN(dns, ".", 2)[0]}
		if dns == "" {
			names = []string{p.HostName}
		}
		for _, name := range names {
			if name == "" {
				continue
			}
			if old, ok := peers[name]; ok && old.ID != p.ID {
				peers[name] = drivePeer{}
				continue
			}
			peers[name] = drivePeer{p.ID, p.Online}
		}
	}
	return fmt.Sprintf("%x", sha256.Sum256([]byte(fmt.Sprintf("%s\x00%d\x00%s", s.Self.ID, s.Self.UserID, s.CurrentTailnet.StableID)))), peers, nil
}

func drivePath(p string) bool {
	return strings.HasPrefix(p, "/") && p == path.Clean(p) && utf8.ValidString(p) && len(p) <= 2048 &&
		!strings.ContainsAny(p, "\\%") && strings.IndexFunc(p, unicode.IsControl) < 0
}

func driveListing(raw []byte, parent string, stat bool) ([]driveItem, error) {
	var multi struct {
		XMLName   xml.Name `xml:"DAV: multistatus"`
		Responses []struct {
			Href  string `xml:"href"`
			Props []struct {
				Status     string    `xml:"status"`
				Collection *struct{} `xml:"prop>resourcetype>collection"`
				Size       *int64    `xml:"prop>getcontentlength"`
				Modified   string    `xml:"prop>getlastmodified"`
				Revision   string    `xml:"prop>getetag"`
			} `xml:"propstat"`
		} `xml:"response"`
	}
	if xml.Unmarshal(raw, &multi) != nil || len(multi.Responses) > 2049 {
		return nil, errDrive
	}
	seen := make(map[string]bool, len(multi.Responses))
	out := make([]driveItem, 0, len(multi.Responses))
	for _, r := range multi.Responses {
		u, e := url.Parse(r.Href)
		if e != nil || u.IsAbs() || u.Host != "" || u.RawQuery != "" || u.Fragment != "" || strings.Contains(strings.ToLower(u.EscapedPath()), "%2f") {
			return nil, errDrive
		}
		p := strings.TrimSuffix(u.Path, "/")
		if p == "" && u.Path == "/" {
			p = "/"
		}
		if !drivePath(p) || seen[p] || p != parent && (stat || path.Dir(p) != parent) {
			return nil, errDrive
		}
		entry := driveItem{Path: p, Size: -1}
		for _, v := range r.Props {
			fields := strings.Fields(v.Status)
			if len(fields) < 2 || fields[1] != "200" {
				continue
			}
			seen[p] = true
			if v.Collection != nil {
				entry.Directory = true
			}
			if v.Revision != "" && strongTag(v.Revision) {
				if entry.Revision != "" && entry.Revision != v.Revision {
					return nil, errDrive
				}
				entry.Revision = v.Revision
			}
			if v.Size != nil {
				entry.Size = *v.Size
			}
			if t, e := http.ParseTime(v.Modified); e == nil {
				entry.Modified = t.UnixMilli()
			}
		}
		if seen[p] && (stat || p != parent) {
			entry.Seekable = !entry.Directory && seekTag(entry.Revision, entry.Size)
			out = append(out, entry)
		}
	}
	if !seen[parent] {
		return nil, errDrive
	}
	return out, nil
}

// Only the upstream Quad100 endpoint on our native tunnel. No proxy or redirects.
func driveClient() *http.Client {
	dialer := net.Dialer{Timeout: 4 * time.Second, Control: func(_, _ string, c syscall.RawConn) error {
		var bind error
		if e := c.Control(func(fd uintptr) {
			bind = syscall.SetsockoptString(int(fd), syscall.SOL_SOCKET, syscall.SO_BINDTODEVICE, "tailscale0")
		}); e != nil {
			return e
		}
		return bind
	}}
	return &http.Client{Timeout: 12 * time.Second, Transport: &http.Transport{DisableKeepAlives: true, DisableCompression: true, DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
		return dialer.DialContext(ctx, "tcp4", "100.100.100.100:8080")
	}}, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
}

func driveFetch(c *http.Client, q driveQuery) ([]byte, error) {
	if !drivePath(q.Path) {
		return nil, errDrive
	}
	method := "PROPFIND"
	depth := "1"
	max := int64(2 << 20)
	switch q.Action {
	case "stat":
		depth = "0"
	case "list":
	case "read":
		if !seekTag(q.Revision, q.Size) || q.Offset < 0 || q.Length <= 0 || q.Length > 512<<10 || q.Size < q.Length || q.Offset > q.Size-q.Length {
			return nil, errDrive
		}
		method = "GET"
		max = q.Length
	default:
		return nil, errDrive
	}
	target := url.URL{Scheme: "http", Host: "100.100.100.100:8080", Path: q.Path}
	req, e := http.NewRequest(method, target.String(), nil)
	if e != nil {
		return nil, e
	}
	if method == "GET" {
		req.Header.Set("If-Match", q.Revision)
		req.Header.Set("Range", fmt.Sprintf("bytes=%d-%d", q.Offset, q.Offset+q.Length-1))
	} else {
		req.Header.Set("Depth", depth)
	}
	res, e := c.Do(req)
	if e != nil {
		return nil, e
	}
	defer res.Body.Close()
	if method == "GET" {
		expected := fmt.Sprintf("bytes %d-%d/%d", q.Offset, q.Offset+q.Length-1, q.Size)
		if res.StatusCode != 206 || len(res.Header.Values("Content-Range")) != 1 || res.Header.Get("Content-Range") != expected || !driveResponse(res, q.Revision) || (res.ContentLength >= 0 && res.ContentLength != q.Length) {
			return nil, errDrive
		}
	} else if res.StatusCode != 207 {
		return nil, errDrive
	}
	if method == "GET" {
		data := make([]byte, int(max)+1)
		n, err := io.ReadFull(res.Body, data)
		if n != int(max) || err != io.ErrUnexpectedEOF {
			return nil, errDrive
		}
		return data[:n], nil
	}
	b, e := io.ReadAll(io.LimitReader(res.Body, max+1))
	if e != nil || int64(len(b)) > max {
		return nil, errDrive
	}
	items, e := driveListing(b, q.Path, q.Action == "stat")
	if e != nil {
		return nil, e
	}
	if q.Contract == 2 {
		for i := range items {
			peer, ok := driveOwner(items[i].Path, q.peers)
			if !ok {
				return nil, errDrive
			}
			items[i].Peer = peer.ID
			items[i].Online = peer.Online
		}
	}
	return json.Marshal(items)
}

// Pinned xnet/webdav defaults to hex(mtimeNs)+hex(size). That
// heuristic is not sufficient evidence to splice independent responses.
func strongTag(v string) bool {
	if len(v) < 3 || len(v) > 512 || v[0] != '"' || v[len(v)-1] != '"' {
		return false
	}
	for _, b := range []byte(v[1 : len(v)-1]) {
		if b < 33 || b > 126 || b == '"' {
			return false
		}
	}
	return true
}
func seekTag(v string, size int64) bool {
	if size < 0 || !strongTag(v) {
		return false
	}
	raw := strings.ToLower(v[1 : len(v)-1])
	if strings.HasSuffix(raw, strconv.FormatInt(size, 16)) && strings.Trim(raw, "-0123456789abcdef") == "" {
		return false
	}
	return true
}
func driveResponse(res *http.Response, revision string) bool {
	return !res.Uncompressed && res.Header.Get("Content-Encoding") == "" && (revision == "" || strongTag(revision) && len(res.Header.Values("ETag")) == 1 && res.Header.Get("ETag") == revision)
}

// Upstream composes /domain/device/share/... from a peer display name.
// Reject missing or ambiguous mappings, even when the old path still exists.
func driveOwner(p string, peers map[string]drivePeer) (drivePeer, bool) {
	parts := strings.SplitN(strings.TrimPrefix(p, "/"), "/", 3)
	if len(parts) < 2 {
		return drivePeer{Online: true}, true
	}
	peer := peers[parts[1]]
	return peer, peer.ID != ""
}
func (q driveQuery) authorized(peers map[string]drivePeer) bool {
	p, ok := driveOwner(q.Path, peers)
	return ok && p.Online && (q.Contract == 1 || q.Peer == p.ID)
}

func driveStream(ctx context.Context, c *http.Client, q driveQuery, out io.Writer, valid func() bool) error {
	if !drivePath(q.Path) || q.Size < -1 || q.Offset != 0 || q.Length != 0 || q.Revision != "" && !strongTag(q.Revision) {
		return errDrive
	}
	target := url.URL{Scheme: "http", Host: "100.100.100.100:8080", Path: q.Path}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	timer := time.AfterFunc(20*time.Second, cancel)
	defer timer.Stop()
	req, e := http.NewRequestWithContext(ctx, "GET", target.String(), nil)
	if e != nil {
		return e
	}
	if q.Revision != "" {
		req.Header.Set("If-Match", q.Revision)
	}
	res, e := c.Do(req)
	if e != nil {
		return e
	}
	defer res.Body.Close()
	if res.StatusCode != 200 || res.Header.Get("Content-Range") != "" || !driveResponse(res, q.Revision) ||
		(q.Size >= 0 && res.ContentLength >= 0 && q.Size != res.ContentLength) {
		return errDrive
	}
	// Reject close-delimited bodies without independent length evidence.
	if q.Size < 0 && res.ContentLength < 0 && res.ProtoMajor == 1 && len(res.TransferEncoding) == 0 {
		return errDrive
	}
	var count int64
	buffer := make([]byte, 64<<10)
	next := time.Now().Add(2 * time.Second)
	for {
		n, err := res.Body.Read(buffer)
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if n > 0 {
			timer.Reset(20 * time.Second)
			count += int64(n)
			if q.Size >= 0 && count > q.Size {
				return errDrive
			}
			if time.Now().After(next) {
				if !valid() {
					return errDrive
				}
				next = time.Now().Add(2 * time.Second)
			}
			wrote, e := out.Write(buffer[:n])
			if e != nil || wrote != n {
				return errDrive
			}
		}
		if err == io.EOF {
			break
		}
		if err != nil || n == 0 {
			return errDrive
		}
	}
	if (q.Size >= 0 && count != q.Size) || (res.ContentLength >= 0 && count != res.ContentLength) || !valid() {
		return errDrive
	}
	return ctx.Err()
}

func drive(socketPath string, in io.Reader, out io.Writer) error {
	var q driveQuery
	raw, e := io.ReadAll(io.LimitReader(in, 16385))
	if e != nil || len(raw) > 16384 {
		return errDrive
	}
	d := json.NewDecoder(strings.NewReader(string(raw)))
	d.DisallowUnknownFields()
	if d.Decode(&q) != nil || d.Decode(new(any)) != io.EOF || q.Contract != 1 && q.Contract != 2 {
		return errDrive
	}
	if socketPath == "" || q.Action != "discover" && !drivePath(q.Path) {
		return errDrive
	}
	release, e := acquire(socketPath, "transfer", true)
	if e != nil {
		return e
	}
	defer release()
	scope, peers, e := driveState(socketPath)
	if e != nil {
		return e
	}
	if q.Action == "discover" {
		return json.NewEncoder(out).Encode(map[string]any{"Contract": q.Contract, "Scope": scope})
	}
	if !drivePath(q.Path) || scope != q.Scope || !q.authorized(peers) {
		return errDrive
	}
	q.peers = peers
	valid := func() bool {
		after, online, e := driveState(socketPath)
		if e != nil || scope != after || !q.authorized(online) {
			return false
		}
		if q.Action == "list" && strings.Count(q.Path, "/") == 1 {
			for name, p := range peers {
				if online[name] != p {
					return false
				}
			}
		}
		return true
	}
	c := driveClient()
	if q.Action == "stream" {
		if q.Contract != 2 || q.Peer == "" || strings.Count(q.Path, "/") < 4 {
			return errDrive
		}
		c.Timeout = 0
		if e := driveStream(context.Background(), c, q, out, valid); e != nil {
			return e
		}
		// A changed stat must invalidate even a single-response pipe before
		// the caller releases its final bytes. Stat metadata alone never enables seeking.
		q.Action = "stat"
		c.Timeout = 12 * time.Second
		raw, e := driveFetch(c, q)
		var entries []driveItem
		if e != nil || json.Unmarshal(raw, &entries) != nil || len(entries) != 1 || !valid() {
			return errDrive
		}
		f := entries[0]
		if f.Directory || f.Peer != q.Peer || f.Path != q.Path || f.Revision != q.Revision || q.Size >= 0 && f.Size != q.Size {
			return errDrive
		}
		return nil
	}
	if q.Action == "read" && (q.Contract != 2 || q.Peer == "" || strings.Count(q.Path, "/") < 4) {
		return errDrive
	}
	b, e := driveFetch(c, q)
	if e != nil || !valid() {
		return errDrive
	}
	_, e = out.Write(b)
	return e
}
