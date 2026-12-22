package bridge

import (
	"fmt"
	"net/netip"
	"net/url"
	"regexp"
	"strings"
)

type resolver struct{ Addr string }
type resolverReport struct {
	Legacy4, Legacy6, ServiceRoute string
	Contract                       int
	Node, Name                     string
	MagicDNS                       bool
	NextDNSFallback                *bool `json:",omitempty"`
	NextDNSMatch                   *bool `json:",omitempty"`
	Global, Fallback, Search       []string
	Split                          map[string][]string
}

var nextID = regexp.MustCompile("^[0-9a-f]{6}$")

func nextProfile(raw string) string {
	raw = strings.ToLower(strings.TrimSpace(raw))
	if nextID.MatchString(raw) {
		return raw
	}
	if ip, e := netip.ParseAddr(raw); e == nil && ip.Is6() && ip.Zone() == "" {
		b := ip.As16()
		if b[0] == 0x2a && b[1] == 7 && b[2] == 0xa8 && (b[3] == 0xc0 || b[3] == 0xc1) {
			for _, part := range b[4:13] {
				if part != 0 {
					return ""
				}
			}
			return fmt.Sprintf("%x", b[13:])
		}
	}
	if id, ok := strings.CutPrefix(raw, "https://dns.nextdns.io/"); ok && nextID.MatchString(id) {
		return id
	}
	return ""
}

func profileMatches(entries []resolver, expected string) bool {
	for _, r := range entries {
		if nextProfile(r.Addr) == expected && expected != "" {
			return true
		}
	}
	return false
}

// Never send URL paths, parameters, identifiers or HTTP headers to the UI.
func resolverLabels(entries []resolver) []string {
	out := make([]string, 0, len(entries))
	for _, entry := range entries {
		label := "Other resolver"
		if ip, e := netip.ParseAddr(entry.Addr); e == nil {
			label = ip.String()
			if nextProfile(entry.Addr) != "" {
				label = "NextDNS · IPv6"
			}
			switch label {
			case "94.140.14.14", "94.140.15.15":
				label = "AdGuard · " + label
			case "94.140.14.15", "94.140.15.16":
				label = "AdGuard Family · " + label
			case "1.1.1.1", "1.0.0.1":
				label = "Cloudflare · " + label
			case "9.9.9.9", "149.112.112.112":
				label = "Quad9 · " + label
			case "208.67.222.222", "208.67.220.220":
				label = "OpenDNS · " + label
			case "8.8.8.8", "8.8.4.4":
				label = "Google · " + label
			}
		} else if endpoint, e := netip.ParseAddrPort(entry.Addr); e == nil {
			label = endpoint.String()
		} else if u, e := url.Parse(entry.Addr); e == nil && u.Scheme == "https" && u.Hostname() != "" {
			label = "DoH · " + u.Hostname()
			if strings.EqualFold(u.Hostname(), "dns.nextdns.io") {
				label = "NextDNS · DoH"
				if u.Path == "" || u.Path == "/" {
					label = "NextDNS · missing profile"
				}
			} else if strings.EqualFold(u.Hostname(), "dns.adguard-dns.com") {
				label = "AdGuard · DoH"
			}
		}
		out = append(out, label)
	}
	return out
}

func resolvers(path, expected string) (resolverReport, error) {
	return readResolverPolicy(path, expected, expected == "")
}

func readResolverPolicy(path, expected string, diagnostics bool) (resolverReport, error) {
	var config struct {
		FallbackResolvers []resolver
		Resolvers         []resolver
		Routes            map[string][]resolver
		Domains           []string
		Proxied           bool
	}
	type identity struct {
		Self           struct{ ID, DNSName string }
		CurrentTailnet struct{ MagicDNSSuffix string }
	}
	var before, after identity
	if readLocal(path, "status?peers=false", &before) != nil || before.Self.ID == "" ||
		readLocal(path, "dns-config", &config) != nil || readLocal(path, "status?peers=false", &after) != nil || before != after {
		return resolverReport{}, errUnsafe
	}
	report := resolverReport{Contract: 1, Node: before.Self.ID, MagicDNS: config.Proxied, Global: resolverLabels(config.Resolvers), Fallback: resolverLabels(config.FallbackResolvers), Search: config.Domains, Split: map[string][]string{}}
	if diagnostics {
		observeDNS(&report)
		var end identity
		if readLocal(path, "status?peers=false", &end) != nil || end != before {
			return resolverReport{}, errUnsafe
		}
	}
	if expected != "" {
		id := nextProfile(expected)
		if id == "" {
			return resolverReport{}, errUnsafe
		}
		matched := profileMatches(config.Resolvers, id)
		report.NextDNSMatch = &matched
		fallback := profileMatches(config.FallbackResolvers, id)
		report.NextDNSFallback = &fallback
	}
	for name, servers := range config.Routes {
		report.Split[name] = resolverLabels(servers)
	}
	suffix := strings.ToLower(strings.TrimSuffix(before.CurrentTailnet.MagicDNSSuffix, "."))
	name := strings.ToLower(strings.TrimSuffix(before.Self.DNSName, "."))
	if config.Proxied && suffix != "" && strings.HasSuffix(name, "."+suffix) && len(name) <= 253 {
		report.Name = name
		for _, part := range strings.Split(name, ".") {
			if !hostLabel.MatchString(part) {
				report.Name = ""
				break
			}
		}
	}
	return report, nil
}
