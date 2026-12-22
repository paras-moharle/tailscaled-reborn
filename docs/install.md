# Installation and migration

[Project home](../README.md) · [All handbooks](README.md)

**These instructions cover the upcoming release.** For the current stable package, see the [1.0.39 installation instructions](https://github.com/paras-moharle/tailscaled-reborn/blob/v1.0.39/README.md). Keep a way to recover locally without Tailscale. A module can affect boot and networking.

## Check compatibility

- ARM64 Android with root. TailBridge requires API 26 or later. This minimum does not certify every Android version or vendor ROM.
- Use Magisk Manager or KernelSU Manager while Android is running. The installer rejects KernelSU version codes below 10670. These are installer paths, not a tested-device guarantee. Other managers are unverified.
- Have enough free space for the download, staging and a previous working generation. Keep an offline copy of your known-good package. Back up important files and protect any backup containing login state.
- Choose **Full** for normal use, unreliable connectivity or recovery. **Slim** needs HTTPS access to the pinned ARM64 payload at install time. Both include jq, module scripts and a companion APK. Neither includes an account.

## If a module is already installed

**Current Reborn installation** · Finish transfers and wait for engine updates to finish. Keep your last working Full ZIP. Install the compatible ZIP over the enabled module, including when reinstalling the same version. Reboot once after the manager finishes. The installer checks the controller, engine and saved state before allowing a live refresh. Changed service scripts take effect at boot. A separate authenticated engine update can activate independently of the module when configured.

**Older or competing module** · Disable it and reboot first if migrating from the legacy layout or when the installer reports an incompatible active service. This temporarily disconnects the phone. A different retained engine or pending recovery may need a matching build or recovery even after reboot. Keep the existing data.

- For **Reborn v1**, keep the disabled module installed and [upgrade in place](#upgrade-from-v1). Do not tap Remove.
- For **another module**, check which files its uninstaller removes before you decide to remove it. Keep it disabled during migration. Do not assume it can safely share enrollment or a data directory with Reborn.

If the installer still detects a running service, stop. Check the other module’s startup instructions before retrying. Do not force a second daemon to start.

## First installation

1. Once released, obtain the module ZIP from the project release, match the version and verify the published digest. Use the manager’s **Modules → Install from storage**. Do not extract the ZIP.
2. If prompted, press **Volume Up** for TailBridge or **Volume Down** to skip it. Skipping leaves an installed app untouched. The installer waits up to 12 seconds and otherwise uses the saved choice, with installation enabled by default. Review any companion installation warning separately from module status.
3. Check that the new Reborn module is enabled and reboot. Open TailBridge, allow root and check the account before signing in. Without the app, [use Termux](usage.md). Open the authentication URL privately and check the server name.
4. Check the connection on Home, then reach a known peer. Run `reborn doctor` and `reborn receiver` if background operation is unclear. A running process alone cannot prove reachability.
5. Allow notifications for alerts if desired. Grant storage access when working with a folder. Receiving continues even when alerts are off.

### Did the app update?

Volume Up requests installation or replacement for the primary Android user. Android requires the same package, a compatible signing certificate and an acceptable version code. An app update can finish before the module activates. A pending result means the installer could not verify the installed APK. Reboot and check `reborn doctor`. If verification still fails, retain the app and use a matching signed build. A different Dev certificate cannot update an existing Dev installation. Uninstalling may destroy app data and grants.

Volume Down leaves any installed app alone and remembers the preference. A later Volume Up opts back in. If installation stops before package installation, no replacement was attempted. Keep the original ZIP and retry only after resolving the reported issue.

## Upgrade from v1

**Disable the legacy module before installing the update.** Stopping the daemon alone can leave the receiver and supervisor running. Do not remove the module. Its uninstaller can erase enrollment.

1. Finish transfers and save the previous Full ZIP for recovery.
2. Disable Reborn in your root manager and reboot. Leave the disabled module installed.
3. Install the new Full ZIP over the existing `paras-tailscaled` module. Choose whether to install TailBridge when prompted.
4. Confirm that Reborn is enabled and reboot again. Run `reborn doctor` from a root shell.

If the installer still detects an active service, stop and investigate. Preserve the existing state.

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
