# Troubleshooting and FAQ

[Project home](../README.md) · [All handbooks](README.md)

Start with the symptom you can see. For file issues, first check whether you sent a copy with [Taildrop](guides/taildrop/README.md#find-a-missing-file) or opened a shared folder with [Taildrive](guides/taildrive/troubleshooting.md).

| Symptom | First check | Next step |
| --- | --- | --- |
| Root denied or module missing | Check the installed module and the app’s root grant in your manager. | Reboot after module installation, then retry explicitly. |
| Connected but a computer is missing | Check active account, computer status and policy. | Test a known peer. Inspect [routes and DNS](network.md) separately. |
| No files in Drive | Confirm the computer is awake and still sharing. | Follow [Drive troubleshooting](guides/taildrive/troubleshooting.md). An empty result alone proves little. |
| File visible but inaccessible | Compare saved name and current folder. | Grant the exact receiving folder. If the file changed, inspect it through Files. |
| No incoming alerts | Check Android notifications and individual channels. | Check the actual inbox and `reborn receiver`. |
| Update unavailable | Read the source, compatibility and clock status. | Follow [recovery](updates.md). An unconfigured service cannot supply updates. |

## Frequently asked questions

**Do I need the companion?** No. The root service handles the connection and incoming files. Android sharing and the graphical browser require TailBridge.

**Can I run the official client too?** Avoid managing two overlapping Tailscale connections. A separate VPN-based filter can still affect routes or name resolution.

**What should I include in a report?** Give Android version, architecture, manager version, installed module and app versions, expected behavior and minimal steps. Inspect the Diagnostics export preview and redact identifiers. Never attach raw state, full logs or private keys. See [Security](../SECURITY.md).
