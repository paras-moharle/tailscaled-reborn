# Installation and migration

[Project home](../README.md) · [All handbooks](README.md)

**This release is in development.** These instructions describe the intended signed release. Keep a way to recover locally without Tailscale. A module can affect boot and networking.

## Check compatibility

- ARM64 Android with root. TailBridge requires API 26 or later. This minimum does not certify every Android version or vendor ROM.
- Use Magisk Manager or KernelSU Manager while Android is running. The installer rejects KernelSU version codes below 10670. These are installer paths, not a tested-device guarantee. Other managers are unverified.
- Have enough free space for the download, staging and a previous working generation. Keep an offline copy of your known-good package. Back up important files and protect any backup containing login state.
- Choose **Full** for normal use, unreliable connectivity or recovery. **Slim** needs HTTPS access to the pinned ARM64 payload at install time. Both include jq, module scripts and a companion APK. Neither includes an account.

## If a module is already installed

Finish transfers and keep a local recovery path. Disable the old Tailscale module in your root manager and reboot. The phone may be unreachable over Tailscale while it is disabled.

- For **Reborn v1**, keep the disabled module installed and [upgrade in place](#upgrade-from-v1). Do not tap Remove.
- For **another module**, check which files its uninstaller removes before you decide to remove it. Keep it disabled during migration. Do not assume it can safely share enrollment or a data directory with Reborn.

If the installer still detects a running service, stop. Check the other module’s startup instructions before retrying. Do not force a second daemon to start.

## First installation

1. Once released, obtain the module ZIP from the project release, match the version and verify the published digest. Use the manager’s **Modules → Install from storage**. Do not extract the ZIP.
2. If prompted, press **Volume Up** for TailBridge or **Volume Down** to skip it. Skipping leaves an installed app untouched. The installer waits up to 12 seconds and otherwise uses the saved choice, with installation enabled by default. Review any companion installation warning separately from module status.
3. Check that the new Reborn module is enabled and reboot. Open TailBridge, allow root and check the account before signing in. Without the app, [use Termux](usage.md). Open the authentication URL privately and check the server name.
4. Check the connection on Home, then reach a known peer. Run `reborn doctor` and `reborn receiver` if background operation is unclear. A running process alone cannot prove reachability.
5. Allow notifications for alerts if desired. Grant storage access when working with a folder. Receiving continues even when alerts are off.

## Upgrade from v1

**Upgrade the module in place.** Older uninstallers can erase enrollment. Keep the module ID `paras-tailscaled`. Finish queued transfers first. If the installer refuses to stop an unknown process, stop and review the error rather than deleting state.

The root module owns enrollment. Verify your existing identity, devices, routes, DNS and receiving folder after reboot. If the account is missing, investigate before logging in again.

| Android package | Purpose |
| --- | --- |
| `com.paras.tailbridge` | Previous companion. Retain until you have checked the new app. |
| `com.tailbridge` | Production identity with a separate signing identity. |
| `com.tailbridge.dev` | Local test builds. Disposable certificates can prevent an in-place update. |

Private app data, stored DNS credentials, favorites and grants cannot be assumed to migrate. Save important app-private files first. On Android 9 or later a verified old app may trigger an optional removal offer once the module is running and enrolled. Review the package in Android. Removing the old app deletes its private data. There is no need to uninstall the module to remove an app.

Separately installed desktop extensions and watchers need separate retirement. Preserve pending deliveries before disabling an old receiver.

## Recovery

If normal boot fails, use your manager’s documented safe mode or module disable procedure locally. Preserve private state before recovery. Uninstalling the current development module can leave sensitive account state and backups under `/data/adb/tailscale`. Treat that directory as private. Never post it in an issue. See [troubleshooting](help.md).

[Send your first file](guides/taildrop/README.md) · [Open a computer folder](guides/taildrive/README.md)
