package bridge

import (
	"encoding/json"
	"io"
	"net"
	"net/http"
	"path/filepath"
	"testing"

	"golang.org/x/net/dns/dnsmessage"
)

func TestLocalDNSHealth(t *testing.T) {
	path := filepath.Join(t.TempDir(), "local")
	l, err := net.Listen("unix", path)
	if err != nil {
		t.Fatal(err)
	}
	name := dnsmessage.MustNewName("test.lab.invalid.")
	srv := http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/localapi/v0/status" && r.URL.RawQuery == "peers=false" {
			io.WriteString(w, `{"BackendState":"Running","CurrentTailnet":{"MagicDNSEnabled":true,"MagicDNSSuffix":"lab.invalid"},"Self":{"DNSName":"test.lab.invalid.","TailscaleIPs":["100.64.0.1","fd00::1"]}}`)
			return
		}
		if r.URL.Path != "/localapi/v0/dns-query" || r.URL.Query().Get("name") != name.String() {
			t.Error("unexpected query")
			w.WriteHeader(400)
			return
		}
		var body dnsmessage.ResourceBody = &dnsmessage.AResource{A: [4]byte{100, 64, 0, 1}}
		if r.URL.Query().Get("type") == "AAAA" {
			body = &dnsmessage.AAAAResource{AAAA: [16]byte{0xfd, 15: 2}}
		}
		msg := dnsmessage.Message{Header: dnsmessage.Header{Response: true}, Answers: []dnsmessage.Resource{{
			Header: dnsmessage.ResourceHeader{Name: name, Class: dnsmessage.ClassINET}, Body: body,
		}}}
		raw, err := msg.Pack()
		if err != nil {
			t.Error(err)
		}
		json.NewEncoder(w).Encode(map[string][]byte{"Bytes": raw})
	})}
	go srv.Serve(l)
	defer srv.Close()
	health, err := dnsHealth(path)
	if err != nil || health != (DNSHealth{1, "matched", "mismatch"}) {
		t.Fatal(health, err)
	}
	if checkAnswer([]byte("broken"), name.String(), nil) != "failed" {
		t.Fatal("invalid response")
	}
}

func TestResolverPolicy(t *testing.T) {
	path := filepath.Join(t.TempDir(), "resolver")
	l, e := net.Listen("unix", path)
	if e != nil {
		t.Fatal(e)
	}
	server := http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/localapi/v0/status":
			io.WriteString(w, `{"Self":{"ID":"node","DNSName":"phone.team.invalid."},"CurrentTailnet":{"MagicDNSSuffix":"team.invalid"}}`)
		case "/localapi/v0/dns-config":
			io.WriteString(w, `{"Proxied":true,"FallbackResolvers":[{"Addr":"2a07:a8c1::c3:a884"}],"Resolvers":[{"Addr":"https://dns.nextdns.io/privateid"},{"Addr":"https://name.invalid/dns-query?token=privateid"}],"Routes":{"team.invalid":[],"lab.invalid":[{"Addr":"10.1.2.3"}]},"Domains":["lab.invalid"]}`)
		default:
			w.WriteHeader(400)
		}
	})}
	go server.Serve(l)
	defer server.Close()
	result, e := resolvers(path, "")
	if e != nil || len(result.Fallback) != 1 || result.Fallback[0] != "NextDNS · IPv6" || result.Name != "phone.team.invalid" || result.Global[0] != "NextDNS · DoH" || result.Global[1] != "DoH · name.invalid" || result.Split["lab.invalid"][0] != "10.1.2.3" || len(result.Split["team.invalid"]) != 0 || result.Search[0] != "lab.invalid" {
		t.Fatal(result, e)
	}
	matched, err := resolvers(path, "c3a884")
	if err != nil || *matched.NextDNSMatch || !*matched.NextDNSFallback {
		t.Fatal("fallback confused with active profile")
	}
}

func TestNextProfile(t *testing.T) {
	for _, v := range []string{"c3a884", "C3A884", "https://dns.nextdns.io/c3a884", "2a07:a8c0::c3:a884", "2a07:a8c1::c3:a884"} {
		if nextProfile(v) != "c3a884" {
			t.Error(v)
		}
	}
	for _, v := range []string{"", "abc", "xxxxxx", "https://dns.nextdns.io/", "https://other.invalid/c3a884", "https://dns.nextdns.io/c3a884?x=1", "2a07:a8c2::c3:a884"} {
		if nextProfile(v) != "" {
			t.Error(v)
		}
	}
	mixed := []resolver{{"94.140.14.14"}, {"2a07:a8c0::c3:a884"}}
	if !profileMatches(mixed, "c3a884") || profileMatches(mixed, "ffffff") {
		t.Fatal("profile mismatch")
	}
	labels := resolverLabels(mixed)
	if labels[0] != "AdGuard · 94.140.14.14" || labels[1] != "NextDNS · IPv6" {
		t.Fatal(labels)
	}
}
