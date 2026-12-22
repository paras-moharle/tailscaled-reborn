# Network and access

[Project home](../README.md) · [All handbooks](README.md)

Start with `reborn network` for preferences and `reborn doctor` for the running mode. Configuration, kernel support and actual connectivity are separate observations.

## DNS with AdGuard or another VPN

Use the [DNS handbook](dns.md) to keep an existing filter, test MagicDNS and review provider changes. Check the active profile before changing any preference.

## Internet and local routes

Choose **Network → Exit node**, select an eligible computer and verify connectivity. Choose Off to return to direct internet access. In a root terminal, `reborn admin` shows available account and network details. Use `reborn admin exit PEER_ID` with the correct peer ID, or `reborn admin exit ''` to clear it. Local network access while using an exit node is a separate choice.

Accepting routes uses subnets offered by peers. Advertising a subnet offers another network through this phone. Check overlapping networks, administrator approval, forwarding, source NAT and firewall behavior before advertising. Keep a local recovery path. Avoid changing remote routes over your only working connection.

## Incoming access

**Shields up** blocks new incoming connections from other tailnet devices. Tailscale SSH needs compatible software and policy permission. Check whether opening a service is necessary before enabling it.

## ADB over Tailscale

Debugging grants powerful access to the phone. Use only a trusted same-account computer. Keep Android authentication enabled. Run `reborn adb status` first. If eligible, use `reborn adb session`, review the warning and confirm on the phone. Use the exact connection command shown by status on the trusted computer and verify the Android authorization prompt. End with `reborn adb off` and check status again. If isolation checks fail, leave debugging off. Never expose a general LAN debugging socket as a workaround.

[Check the service in Termux](usage.md) · [Troubleshoot a connection](help.md)
