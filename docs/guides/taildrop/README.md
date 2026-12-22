# Taildrop handbook

[Project home](../../../README.md) · [All handbooks](../../README.md) · [Taildrive](../taildrive/README.md) · [CLI](../../usage.md)

Send a photo to your laptop, bring a PDF back to your phone or move a whole folder as a ZIP. Each delivery creates a separate copy. Changes on one device stay on that device. For repeated access to a computer folder, use [Taildrive](../taildrive/README.md).

[Send from Android](#send-from-android) · [Receive on Linux](#receive-on-linux) · [Send back to Android](#send-back-to-android) · [Find a missing file](#find-a-missing-file)

## Before your first transfer

1. Connect both devices to the same Tailscale network under **your own user account**. Look for the other device in **Devices**. Two people using the same network may see each other without being eligible Taildrop recipients. Tagged machines cannot use standard Taildrop.
2. On hosted Tailscale, ask a network administrator to check **Send Files** in [General settings](https://login.tailscale.com/admin/settings/general). Tailscale describes Taildrop as an opt-in alpha feature. Check [the official requirements](https://tailscale.com/docs/features/taildrop) before troubleshooting. For Headscale, check support with your server administrator.
3. Start with a small, non-sensitive file. Make sure the destination has room. You do not need to edit Taildrive grants or share a folder to use Taildrop.

## Send from Android

<a href="../../assets/screenshots/share.webp"><img src="../../assets/screenshots/share.webp" width="286" alt="The Send tab with four content choices above an eligible laptop"></a>

*The screenshot uses a generic computer name. Confirm the device you actually intend to use.*

1. Open **Share → Send** and choose the content. You can also select files in Gallery or another app and choose **Share → TailBridge**.
2. Review the selection and choose the recipient. If several devices have similar names, check their details before continuing. Every selected recipient gets a copy.
3. Tap **Send** once. Keep the source available during preparation. Open **Share → Activity** to see each outcome.
4. Open the file on the other device. For a first test, compare the contents before deleting either copy.

| Choose | What arrives | Good to know |
| --- | --- | --- |
| Files | The files you selected | A cloud provider may need to download the source first. |
| Photos & videos | Media supplied by the Android picker | Check the selected count and size. |
| Folder | A ZIP archive | Select the folder in Android and allow access. Extract the ZIP on the other device. |
| Text or link | A UTF-8 text file | Line breaks and emoji travel in the file. Open it to read or copy. Nothing changes the computer clipboard. |

### Send a folder as a ZIP

Pick a small folder containing one document and a nested folder. Keep it unchanged while TailBridge reads the directory tree. Allow local space for preparation. The app limits a selection to 4,096 entries including subfolders and checks nesting depth. If preparation stops, choose a smaller branch or copy inaccessible cloud files to a local folder. On the destination, inspect the archive contents before extracting into a fresh directory.

## Receive on Linux

Files can be waiting in the Linux Taildrop inbox even after the phone reports acceptance. Run this on the **receiving computer** as a user authorized to use Tailscale. It creates an empty directory and retrieves pending files without overwriting conflicts.

```sh
inbox=$(mktemp -d "$HOME/Taildrop.XXXXXX") &&
  tailscale file get --conflict=rename "$inbox" &&
  printf 'Look in %s\n' "$inbox"
```

Open the printed directory in your file manager. This command can collect **all pending files**. If a receiver service already collected them, check its destination before sending again. On other platforms, follow the [receiving instructions for your client](https://tailscale.com/docs/features/taildrop). For command options use `tailscale file get --help`.

## Send back to Android

On a computer with the Tailscale CLI, check `tailscale status`. Put a harmless document called `Notes.txt` in the current directory. Replace `my-phone` with the phone’s actual Tailscale name or address. Keep the trailing colon.

```sh
tailscale file cp ./Notes.txt my-phone:
```

The Reborn module receives automatically, even with TailBridge closed or notifications denied. The default location is **Internal storage → Download → Tailscale**. For a custom location, check **Share → Received → Open receiving folder** or run `reborn folder` on the phone.

- Tap the saved name to open it. If Android asks, choose the current receiving folder and tap **Use this folder**. The grant is separate from notification permission.
- Use **⋮ → Open with** to pick a reader. Small supported text files also offer **Preview & copy**. Open links only if you trust them.
- Existing names can receive suffixes. Check the saved name before acting. **Remove from history** leaves the local file intact. **Delete file** requires confirmation and removes the selected local copy.

## Find a missing file

| What you see | What to do |
| --- | --- |
| Computer missing from Send | Check same user, tags, connection and Send Files. Being visible in Devices alone is insufficient. |
| Preparation stopped | Reopen the source in Android Files. Select it again and check storage space. |
| Progress reaches the end | Wait for the result. The byte count describes streaming, not whether a file is visible on the destination. |
| Accepted for sending | Look in the receiving folder or [collect the Linux inbox](#receive-on-linux). |
| Cancelled or uncertain | Inspect the other device first. Retry only missing items to avoid duplicates. |
| Android file listed but inaccessible | Compare the saved name and folder. Restore access to the same folder. Inspect changed files directly in Files. |
| No Android delivery | Check `reborn receiver` and `reborn doctor`. Use `reborn receive` once to reconcile a pending inbox. Normal receipt needs no manual action. |

[Return to the project](../../../README.md) · [Service recovery](../../help.md) · [Tailscale CLI reference](https://tailscale.com/docs/reference/tailscale-cli)
