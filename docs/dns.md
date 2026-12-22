# DNS handbook

[Project home](../README.md) · [All handbooks](README.md) · [Network and routes](network.md) · [CLI](usage.md)

DNS turns names into network addresses. If a computer works by address but fails by name, start here. If it also fails by address, check [connectivity and routing](network.md) first.

## Keep AdGuard or another VPN in charge

1. Open **Network → DNS**. Check **Accept Tailscale DNS**, **Android VPN** and **Private DNS**. These report different things. Android can report a VPN without identifying its resolver or proving filtering.
2. If your filter already manages DNS, select **Change phone DNS → Keep existing DNS**. Review the scope and confirm. This requests that the active Tailscale profile stop accepting network DNS. It cannot switch on filtering inside another app.
3. Return to the overview and confirm the reported preference. Check a public website and a private device name in the app you use. Verify filtering in the filter’s own tools.
4. If the private name alone fails, check [MagicDNS](#test-magicdns). Do not point two resolvers at each other or change the entire network to fix one phone.

## Pick a phone setting

| Choice | Effect |
| --- | --- |
| Automatic | Returns to the recorded prior DNS preference when safe. It does not detect a particular VPN brand. |
| Keep existing DNS | Turns off acceptance of Tailscale DNS for this profile. Useful when a separate app handles DNS. |
| Use Tailscale DNS | Accepts network DNS settings. Other Android apps can still use their own resolvers. |
| Network domains only | Accepts an eligible network policy with private domain rules or MagicDNS and no global resolvers. It cannot turn a global resolver into a private one. |
| Leave unchanged | Releases management while preserving the current preference. This differs from restoring the earlier setting. |

If the CLI or another app changed the preference, refresh the overview before deciding. Do not repeatedly apply a stale change. Check the active account after switching profiles.

## Test MagicDNS

MagicDNS lets you use a device name instead of memorizing an IP address. Split DNS sends questions for selected domains to specific resolvers.

1. In **Devices**, confirm a known computer is reachable. Copy its full network name.
2. Use **Network → DNS → Test DNS & MagicDNS**. In a root shell, `reborn dns-health-v1` checks this phone’s MagicDNS answers through the daemon.
3. Try the computer’s full name in the Android app you care about. A successful daemon lookup cannot establish which resolver that app used.
4. If only network names fail, check the network’s MagicDNS setting and whether your existing DNS manager supports the required private domains. If public names fail too, return to your known working configuration.

## Change a network provider

The [hosted Tailscale DNS console](https://login.tailscale.com/admin/dns) can change DNS for other participating devices. Ask the administrator before making changes. Check the current nameservers, search domains and override setting and save a private record for recovery.

In **DNS providers & domains**, review the scope first. Presets include Cloudflare, Google, AdGuard DNS, AdGuard Family, Quad9 and OpenDNS. NextDNS requires the configuration ID from your own setup page. Custom resolvers must pass the editor’s validation. An AdGuard DNS preset is independent of the AdGuard VPN app on your phone.

For NextDNS, use the six-character configuration ID, never your password or API key in the ID field. Keep identifiers private. Check saved network settings after a change, then check actual queries with the provider. A saved entry cannot prove filtering or leak protection. Use your own server’s supported administration path for Headscale.

[Official DNS guide](https://tailscale.com/docs/reference/dns-in-tailscale) · [MagicDNS](https://tailscale.com/docs/features/magicdns) · [Back to Reborn](../README.md)
