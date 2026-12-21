package bridge

import (
	"net/netip"
	"net/url"
	"strings"

	"golang.org/x/net/dns/dnsmessage"
)

// DNSHealth reports only the daemon's view of its own MagicDNS records.
// No caller-selected names, resolver addresses, system DNS or public probes.
type DNSHealth struct {
	Contract   int
	IPv4, IPv6 string
}

func dnsHealth(socket string) (DNSHealth, error) {
	var st struct {
		BackendState   string
		CurrentTailnet struct {
			MagicDNSSuffix  string
			MagicDNSEnabled bool
		}
		Self struct {
			DNSName      string
			TailscaleIPs []netip.Addr
		}
	}
	if err := readLocal(socket, "status?peers=false", &st); err != nil {
		return DNSHealth{}, err
	}
	name := strings.ToLower(st.Self.DNSName)
	suffix := strings.TrimSuffix(strings.ToLower(st.CurrentTailnet.MagicDNSSuffix), ".")
	if st.BackendState != "Running" || !st.CurrentTailnet.MagicDNSEnabled || suffix == "" ||
		!strings.HasSuffix(name, "."+suffix+".") || len(name) > 254 || strings.ContainsAny(name, " /\\\n\r") {
		return DNSHealth{1, "unavailable", "unavailable"}, nil
	}
	check := func(family string) string {
		var expected []netip.Addr
		for _, ip := range st.Self.TailscaleIPs {
			if ip.IsValid() && ip.Is4() == (family == "A") {
				expected = append(expected, ip)
			}
		}
		if len(expected) == 0 {
			return "unassigned"
		}
		var r struct{ Bytes []byte }
		if readLocal(socket, "dns-query?name="+url.QueryEscape(name)+"&type="+family, &r) != nil {
			return "unavailable"
		}
		return checkAnswer(r.Bytes, name, expected)
	}
	return DNSHealth{1, check("A"), check("AAAA")}, nil
}

func checkAnswer(raw []byte, name string, expected []netip.Addr) string {
	var msg dnsmessage.Message
	if len(raw) > 65535 || msg.Unpack(raw) != nil || !msg.Response || msg.Truncated || msg.RCode != dnsmessage.RCodeSuccess {
		return "failed"
	}
	found := false
	for _, ans := range msg.Answers {
		if !strings.EqualFold(ans.Header.Name.String(), name) || ans.Header.Class != dnsmessage.ClassINET {
			continue
		}
		var ip netip.Addr
		switch body := ans.Body.(type) {
		case *dnsmessage.AResource:
			ip = netip.AddrFrom4(body.A)
		case *dnsmessage.AAAAResource:
			ip = netip.AddrFrom16(body.AAAA)
		default:
			continue
		}
		matched := false
		for _, want := range expected {
			if want == ip {
				matched = true
				break
			}
		}
		if !matched {
			return "mismatch"
		}
		found = true
	}
	if !found {
		return "no-answer"
	}
	return "matched"
}
