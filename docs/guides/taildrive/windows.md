# Share from Windows

[Taildrive handbook](README.md) · [Access rules](access-policy.md) · [Windows instructions from Tailscale](https://tailscale.com/docs/features/taildrive?tab=windows)

## Check existing shares

Connect Tailscale on the computer. Open PowerShell and list existing shares.

```powershell
tailscale drive list
```

If `test` is already listed, choose a different name on the computer and in the [access rule](access-policy.md). Reusing a name can change an existing share.

## Share a test folder

The following command creates a new folder under your Windows profile. It stops if that path already exists.

```powershell
$p = Join-Path $HOME 'TaildriveTest'
if (!(Test-Path -LiteralPath $p)) {
  New-Item -ItemType Directory -Path $p -ErrorAction Stop
  tailscale drive share 'test' $p
} else { Write-Warning 'Choose a new folder' }
```

## Verify the share

Run `tailscale drive list` again. Verify the path and name. An empty **As** field is expected on Windows. Check that the service can access the folder. Do not weaken the whole drive's permissions. Place a test file in the folder and verify from TailBridge.

## Stop sharing

Run this only for the share you created. The folder stays on disk.

```powershell
tailscale drive unshare 'test'
```

## Troubleshooting

Windows Explorer's WebDAV size limit concerns Windows acting as a WebDAV client. Mapping a network drive or changing the registry is unnecessary to share a folder with your phone.

If the installed client does not expose the drive subcommand, check `tailscale version` and `tailscale drive --help` before continuing. Updating the computer client is preferable to exposing an unrelated Windows network share. The [pinned share command](https://github.com/tailscale/tailscale/blob/d2641f8fb86254fe12d145ff57e6846603ef0257/cmd/tailscale/cli/drive.go) can also modify an existing mapping, so always check the name first.

**Next** · [Open the test document on your phone](README.md#check-the-connection) · [Troubleshoot missing shares](troubleshooting.md)
