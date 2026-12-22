# Share from macOS

[Taildrive handbook](README.md) · [Access rules](access-policy.md) · [macOS instructions from Tailscale](https://tailscale.com/docs/features/taildrive?tab=macos)

## Find File Sharing

Open **Tailscale → Settings → File Sharing**. If the panel is visible, go straight to [Choose a folder](macos.md#choose-a-folder).

If the panel is hidden, run **only the command for your installation** in Terminal, then quit and reopen Tailscale.

**Mac App Store**

```sh
defaults write io.tailscale.ipn.macos FileSharingConfiguration -string show
```

**Downloaded from Tailscale**

```sh
defaults write "$HOME/Library/Preferences/io.tailscale.ipn.macsys.plist" FileSharingConfiguration show
```

## Choose a folder

1. Create a new folder called `TaildriveTest` in Finder. Put a harmless document inside it.
2. Go to **Settings → File Sharing → Choose Shared Folders → +**. Select only that folder.
3. Double-click the assigned name and change it to `test` if that name is unused. Match the name in the access rule.
4. Confirm that the folder appears in the panel and [open the document on your phone](README.md#check-the-connection).

The sandboxed app uses its own user context. These GUI instructions are not verified for command-line-only installations.

## Stop sharing

To withdraw the folder, select it in the same panel and choose **−**.

**Next** · [Open the test document on your phone](README.md#check-the-connection) · [Troubleshoot missing shares](troubleshooting.md)
