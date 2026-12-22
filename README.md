![Tailscaled Reborn for rooted Android with TailBridge](docs/assets/bridge.svg)

<p align="center">
  <strong>Tailscale for rooted Android.</strong><br>
  Transfer files with Taildrop, browse remote folders with Taildrive and manage your connection from TailBridge or Termux.
</p>

<p align="center">
  <a href="https://github.com/paras-moharle/tailscaled-reborn/releases/latest"><img alt="Latest stable release" src="https://img.shields.io/github/v/release/paras-moharle/tailscaled-reborn?sort=date&amp;label=stable&amp;color=829fff"></a>
  <a href="docs/install.md"><img alt="Root required · ARM64" src="https://img.shields.io/badge/root_required-ARM64-65d7e8"></a>
  <a href="LICENSE"><img alt="BSD 3-Clause license" src="https://img.shields.io/badge/license-BSD_3--Clause-ad98ff"></a>
</p>

<p align="center">
  <a href="#install-and-connect">Install</a> ·
  <a href="docs/install.md#if-a-module-is-already-installed">Upgrade</a> ·
  <a href="docs/guides/taildrop/README.md">Taildrop</a> ·
  <a href="docs/guides/taildrive/README.md">Taildrive</a> ·
  <a href="docs/usage.md">CLI</a> ·
  <a href="docs/dns.md">DNS</a> ·
  <a href="docs/help.md">Troubleshooting</a> ·
  <a href="docs/build.md">Build</a>
</p>

<p align="center">
  <a href="docs/assets/screenshots/home.webp"><img width="19%" src="docs/assets/screenshots/home.webp" alt="Home showing a connected phone and a recent outgoing transfer"></a>
  <a href="docs/assets/screenshots/devices.webp"><img width="19%" src="docs/assets/screenshots/devices.webp" alt="Devices showing an online computer and its send shortcut"></a>
  <a href="docs/assets/screenshots/share.webp"><img width="19%" src="docs/assets/screenshots/share.webp" alt="Share with files, photos, a folder as ZIP and text or link options"></a>
  <a href="docs/assets/screenshots/folder.webp"><img width="19%" src="docs/assets/screenshots/folder.webp" alt="Drive browsing folders and a text file on a remote computer"></a>
  <a href="docs/assets/screenshots/network.webp"><img width="19%" src="docs/assets/screenshots/network.webp" alt="Network controls for exit nodes, DNS, incoming connections and routes"></a>
</p>

<p align="center"><sub>Home · Devices · Share · Drive · Network<br>Select a screen to enlarge. Captured on Android with identifying details removed or renamed.</sub></p>

## Overview

**[Download the latest stable release](https://github.com/paras-moharle/tailscaled-reborn/releases/latest)**

Choose the **Full ZIP** for offline installation or recovery. The **Slim ZIP** downloads the verified engine during setup. Both include **TailBridge.apk**, which is also available separately.

**Upgrading from 1.x?** Disable Reborn and reboot before installing the Full ZIP. Keep the existing module installed to preserve enrollment. [Read the upgrade instructions](docs/install.md#upgrade-from-v1).

**Tailscaled Reborn** runs the Tailscale daemon as a system service on rooted ARM64 Android phones. **TailBridge** puts your devices, files and network settings in one Android app. The module handles the connection and incoming files, so you can close the app or manage everything from [Termux](docs/usage.md).

The module prefers a native kernel tunnel. On compatible phones this leaves Android’s VPN slot available for a filter such as [AdGuard](docs/dns.md#keep-adguard-or-another-vpn-in-charge). Routing and DNS still need to work together. Userspace fallback has different reachability and does not support every feature.

Reborn is an independent project, unaffiliated with Tailscale Inc. For phones without root, use the [official Android app](https://tailscale.com/download/android).

## Your files, across devices

| What you want to do | Where to start |
| --- | --- |
| Send something once and keep a local copy | [Taildrop handbook](docs/guides/taildrop/README.md) |
| Browse a folder that stays on your computer | [Illustrated Taildrive handbook](docs/guides/taildrive/README.md) |

### Send a copy with Taildrop

[**Taildrop**](docs/guides/taildrop/README.md) delivers a copy to another eligible device. Choose **Share → Send** for files, photos, a zipped folder or text. Text arrives as a UTF-8 file. Nothing changes the receiver’s clipboard. From another app, choose **Share → TailBridge**, check the recipients and tap **Send**.

**Try it both ways** · [Send from Android](docs/guides/taildrop/README.md#send-from-android) → [Collect files on Linux](docs/guides/taildrop/README.md#receive-on-linux) → [Send one back](docs/guides/taildrop/README.md#send-back-to-android)

If a transfer says *Accepted for sending*, check the destination before retrying. [Find a missing file](docs/guides/taildrop/README.md#find-a-missing-file).

### Set up Taildrive

Open a document on your computer from your phone without sending it first. Try one harmless file in a dedicated **read-only** folder. The [illustrated guide](docs/guides/taildrive/README.md) follows the same steps as **Drive → ⋮ → How to set up Taildrive**.

1. **On the network** · [Find both devices](docs/guides/taildrive/README.md#find-your-devices), then [give the phone access to one share](docs/guides/taildrive/access-policy.md). The examples show what to replace and where to paste each entry.
2. **On your computer** · Share the folder using the instructions for [Linux](docs/guides/taildrive/linux.md), [Windows](docs/guides/taildrive/windows.md) or [macOS](docs/guides/taildrive/macos.md).
3. **On your phone** · [Browse, download or open a file in another app](docs/guides/taildrive/android-files.md). Read the [permission guide](docs/guides/taildrive/permissions.md) before enabling uploads.

**No folders showing?** [Check the computer, policy and phone in order](docs/guides/taildrive/troubleshooting.md).

## Install and connect

Finish transfers and wait for any engine update to complete. Keep a copy of your last working Full ZIP.

| Installed module | Upgrade procedure |
| --- | --- |
| [Legacy Reborn (1.x)](docs/install.md#upgrade-from-v1) | **Disable the module and reboot first.** Install the new ZIP over the disabled module, enable Reborn and reboot again. |
| [Current Reborn](docs/install.md#if-a-module-is-already-installed) | Leave the module enabled. Install the compatible ZIP directly and reboot once. |

> [!WARNING]
> Do not uninstall the legacy module. Its uninstaller can erase your Tailscale enrollment.

| Requirement | Details |
| --- | --- |
| Device | Rooted ARM64 phone. The optional TailBridge app requires Android 8.0 or later. |
| Root manager | Magisk or KernelSU (version code 10670 or newer for KernelSU). Install from Android, outside recovery. |
| Network | Tailscale or a compatible Headscale server. Sharing and administration depend on server support. |

Choose **Full** for most installations. It includes the engine and works offline during installation. **Slim** is a smaller download that retrieves the pinned engine over HTTPS during setup. Both include the optional companion.

### First boot

1. Check the ZIP against the SHA-256 checksum published with its release. In the manager, choose **Modules → Install from storage** and select **Full**.
2. When prompted, press **Volume Up** to install TailBridge or **Volume Down** to skip it. Skipping leaves an installed app untouched. Check that Reborn is enabled and reboot.
3. Open TailBridge, allow root and check the account. Sign in only if needed. Confirm a known computer is reachable under **Devices**.

[Full installation instructions](docs/install.md) · [Recovery steps](docs/help.md)

### Connect from Termux

Open a root shell and run each command separately. **Already signed in?** Skip `reborn login` to keep using your existing account.

```sh
reborn doctor
reborn login
reborn status
reborn peers
```

Check the service with `doctor`, then use `status` and `peers` to confirm which devices are available. Keep sign-in links and device details private.

| Connection control | Command |
| --- | --- |
| Disconnect and stay signed in | `reborn admin connection off` |
| Reconnect | `reborn admin connection on` |

See the [CLI handbook](docs/usage.md#termux) for more commands and the full script path if Android cannot find `reborn`.

## Beyond file sharing

| Handbook | What you can do |
| --- | --- |
| [CLI](docs/usage.md) | Sign in, inspect peers, check the automatic receiver and restart the service from Termux. |
| [DNS](docs/dns.md) | Keep an existing filter, test MagicDNS and see which changes affect other devices. |
| [Networking](docs/network.md) | Choose an exit node, configure subnet routes or review incoming connections and Tailscale SSH. |
| [ADB over Tailscale](docs/network.md#adb-over-tailscale) | Check whether a temporary debugging session is safe to enable, then revoke access. |
| [Engine updates](docs/updates.md) | Understand verification, installation policies and rollback. |
| [Troubleshooting](docs/help.md) | Recover from missing permissions, offline computers and interrupted transfers. |

[Browse all handbooks](docs/README.md) · [Read the changelog](CHANGELOG.md)

## Build and contribute

Start with the [source build instructions](docs/build.md) for the Android SDK, pinned Go and Gradle versions, local tests and packaging boundaries. Read [Contributing](docs/CONTRIBUTING.md) before changing engine inputs.

[Security and private reporting](docs/SECURITY.md) · [Contribution guidelines](docs/CONTRIBUTING.md)

## Credits and license

Built on [Tailscale](https://github.com/tailscale/tailscale) and descended from [Anas Fanani’s Magisk-Tailscaled](https://github.com/anasfanani/magisk-tailscaled). Thanks to the original maintainers, contributors and Android networking community. See [credits](docs/credits.md) and [third-party notices](THIRD-PARTY-NOTICES.md).

Project code is distributed under the [BSD 3-Clause license](LICENSE). Dependencies and bundled assets retain their own terms.

[Back to the overview](#overview)
