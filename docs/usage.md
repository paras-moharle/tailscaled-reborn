# CLI handbook

[Project home](../README.md) · [All handbooks](README.md) · [Taildrop](guides/taildrop/README.md) · [Taildrive](guides/taildrive/README.md) · [DNS](dns.md)

**Home** shows this phone’s connection. **Devices** lists peers for the active account. Open a device to copy its address, test connectivity or send a file. Check the selected account in Settings before switching profiles. Reopen shared folders after a switch.

## Termux

Open a root shell using your manager. Run the commands individually. If the manager does not mount the command, substitute `/data/adb/tailscale/scripts/reborn` for `reborn`.

```sh
reborn help
reborn capabilities
reborn doctor
reborn version
reborn status
reborn peers
```

Status, peers, login URLs and account lists can identify you. Keep them private. For a new account use `reborn login`. For Headscale, replace the example host in `reborn login https://headscale.example.org` with your trusted control server. Check support for sharing and administration with that server’s operator.

| Task | Command |
| --- | --- |
| Connect or disconnect without signing out | `reborn admin connection on` or `reborn admin connection off` |
| Start, pause or restart the managed daemon | `reborn start`, `reborn stop`, `reborn restart` |
| Check background receipt | `reborn receiver` |
| Inspect the receiving location | `reborn folder` |
| Recheck pending deliveries | `reborn receive` |
| Review categorized events | `reborn logs` |
| Skip future companion installation | `reborn companion off` |
| Restore installation on future upgrades | `reborn companion on` |

Changing the companion preference leaves the installed app alone. For additional native commands check `tailscale help` on the installed engine.

## File transfers

Use [Taildrop](guides/taildrop/README.md) to send a copy or collect the Linux inbox. On the phone, the receiver runs independently of the app. Check `reborn receiver` before trying a manual inbox check. Avoid running a second receiver against the same inbox.

Use [Taildrive](guides/taildrive/README.md) to browse a computer share. Run `tailscale drive list` on the **sharing computer**. A share name differs from the path on disk.

## Network and updates

| Inspect first | What to look for |
| --- | --- |
| `reborn network` | DNS acceptance, routes, incoming access and SSH preferences |
| `reborn dns-health-v1` | Daemon MagicDNS result. Check the Android app separately. |
| `reborn adb status` | Debugging eligibility. Keep this off unless you need it. |
| `reborn update status` | Engine and update availability |
| `reborn update history` | Results of previous operations |

[Network controls](network.md) · [Update recovery](updates.md) · [Return home](../README.md)
