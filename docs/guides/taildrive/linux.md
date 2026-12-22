# Share from Linux

[Taildrive handbook](README.md) · [Access rules](access-policy.md) · [Linux instructions from Tailscale](https://tailscale.com/docs/features/taildrive?tab=linux)

## Check existing shares

Connect Tailscale. Open a terminal as your normal user. Run each command separately. Begin with the list so you avoid changing another share.

```sh
tailscale drive list
```

## Share a test folder

If `test` is unused, create a new private directory and share it. The second command runs only if the folder was created.

```sh
mkdir -m 700 -- "$HOME/TaildriveTest" && tailscale drive share 'test' "$HOME/TaildriveTest"
```

## Verify the share

Expect a sharing confirmation. Add a harmless file and run the list command again. Check the name, path and **As** column. The sharing user needs directory traversal and read permission. To publish your own folder instead, replace the example path in the terminal with a quoted absolute path to a dedicated folder.

If permission is denied, ask the computer administrator whether your normal account is an authorized Tailscale operator. Operator privileges permit other Tailscale configuration changes too. Do not grant them casually. Avoid sudo for folder sharing. On Linux a root caller may serve files with root privileges. Avoid home directories, credential folders and links to private data.

## Stop sharing

To stop sharing for everyone, run the following command and check the list again. The folder stays on disk.

```sh
tailscale drive unshare 'test'
```

<details>
<summary>Command behavior in the bundled Tailscale version</summary>

The [pinned CLI](https://github.com/tailscale/tailscale/blob/d2641f8fb86254fe12d145ff57e6846603ef0257/cmd/tailscale/cli/drive.go) takes two positional arguments for sharing. There is no share-as flag. The [local API](https://github.com/tailscale/tailscale/blob/d2641f8fb86254fe12d145ff57e6846603ef0257/ipn/localapi/localapi_drive.go) uses the calling identity where supported. The [pinned validator](https://github.com/tailscale/tailscale/blob/d2641f8fb86254fe12d145ff57e6846603ef0257/drive/remote.go) also accepts digits, which the documentation's character list omits. The guide caps names at 64 characters and asks for lowercase input without edge spaces.

</details>

**Next** · [Open the test document on your phone](README.md#check-the-connection) · [Troubleshoot missing shares](troubleshooting.md)
