# Taildrive handbook

<a href="../../../README.md">Project home</a> · <a href="../../README.md">All handbooks</a> · <a href="../taildrop/README.md">Taildrop</a> · <a href="../../usage.md">CLI</a>

## Open a computer folder on your phone

Use **Drive** to browse a folder that stays on your computer. The computer must be awake and connected. Use **Share → Send** (Taildrop) instead when you want to deliver a separate copy. A downloaded copy remains on your phone even if someone later removes access.

Start with a new folder called `test` and one harmless document. Allow reading only. Nothing in the guide changes your policy or runs a command for you.

**Already connected?** Jump to [access rules](access-policy.md), [Linux](linux.md), [Windows](windows.md), [macOS](macos.md) or [open a file on Android](android-files.md).

## Find your devices

[Install Tailscale](https://tailscale.com/download) on your computer. Connect the computer and your phone to the same Tailscale network. Check both in [Machines](https://console.tailscale.com/admin/machines). Match each device by its platform, owner and Tailscale address. Look under **Addresses** for the dotted IPv4 address beginning with `100.`. Copy the phone and computer addresses separately. Use each device’s Tailscale address, not the address from your Wi-Fi settings. Note the owner login under each machine name. The shaded areas below hide private data.

![Machines table with the Addresses column outlined and private device information covered](images/step1.webp)

| Device | What it can do |
| --- | --- |
| Android with TailBridge | Browse, open, download and request guarded additions. Requires root, a compatible Reborn module and native tunnel. |
| Linux, Windows, macOS | Host folders using the platform-specific instructions below. |
| Android or iOS Tailscale client | Access shared folders. Mobile clients do not host shares. |

Tailscale documents Taildrive as alpha, introduced in 1.64.0. Use current compatible clients. A device shared into a different network cannot use that cross-network relationship to browse Taildrive folders.

## Open the guide

Tap **Drive → How to set up Taildrive**. Already browsing? Use **⋮ → How to set up Taildrive** or search Settings for Taildrive. Swipe, use Next, or tap the chapter counter to jump anywhere. The guide works offline. The links open in your browser.

## Give this phone access

Ask the network owner, admin or network admin to follow [the illustrated access steps](access-policy.md). You can skip editing if your network already grants access. Check [what read and write mean](permissions.md) before expanding access.

## Share the folder

Choose [Linux](linux.md), [Windows](windows.md) or [macOS](macos.md). Use the **same share name** as in the grant, even if the folder on disk has a different name. Do not reuse a name that is already shared.

| What you type | What it means |
| --- | --- |
| `test` | The name the phone sees. It must match the grant. |
| `TaildriveTest` | The example directory on disk. Its path stays on the computer. |
| `Notes.txt` | A harmless document to put inside that directory for your first read. |

For example, write a short sentence in Notes.txt and save it on the computer. On Linux or Windows, run `tailscale drive list` and look for `test` next to the directory you chose. On a Mac, check **Tailscale → Settings → File Sharing**. If the name is missing, fix the computer setup before editing the policy again.

## Check the connection

Close the guide. Choose **Enable Drive & Android Files** if needed. Choose the computer under **Shared devices**. If you see a network first, open it. Select **test → Notes.txt**, choose a text reader and confirm the sentence matches. That confirms this file was readable at the time of the test. Listing a folder does not prove that every file can be read or changed. See [Android Files and transfers](android-files.md) or [fix a problem](troubleshooting.md).

<a href="../../assets/screenshots/folder.webp"><img src="../../assets/screenshots/folder.webp" width="290" alt="TailBridge Drive with the Shared folder open on a computer and a text file below four folders"></a>

*An open share in TailBridge. The device, share and file names are examples. Use the share name you chose on your own computer.*

### What runs underneath

The connected Tailscale client provides a local WebDAV endpoint at `http://100.100.100.100:8080`. Paths follow the network, computer and share hierarchy. The Reborn module talks to the local client. No separate WebDAV server, internet-facing port or admin token is required. See [Tailscale's Taildrive reference](https://tailscale.com/docs/features/taildrive).
