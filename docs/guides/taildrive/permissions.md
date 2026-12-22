# Who can use a folder?

[Taildrive handbook](README.md) · [Access rules](access-policy.md)

Three checks work together.

1. **Device features.** `drive:access` lets the phone use Drive. `drive:share` lets the computer offer folders. A user selector can cover several devices belonging to the same person.
2. **Network permission.** An [application grant](access-policy.md) names the source, computer and share. Start with `ro` for reading. Use `rw` only when the person should be able to change remote content. Other clients may allow more changes than TailBridge. Matching grants add together. A read-only entry cannot cancel a wider existing write grant.
3. **Computer permission.** The sharing user needs permission to reach the folder through its parents and read its contents. Creating items also requires write access. Use a dedicated folder under a normal user account. Avoid sharing a home directory, drive root or private keys.

A successful folder check proves the listing was accessible at that moment. It cannot establish write permission or guarantee access to a particular file. TailBridge never creates a test file to find out.

## Withdraw permission

To stop sharing for everyone, remove the share on the [Linux](linux.md), [Windows](windows.md) or [Mac](macos.md) host. Keep the original folder. To withdraw access selectively, ask the administrator to remove or narrow the matching grant, review overlapping rules and preview changes before saving. Keep attributes needed by other devices. Refresh Drive and check the result. Revocation cannot recall downloaded copies.

[Disable access on this phone](android-files.md) · [Troubleshooting](troubleshooting.md)

[Back to the Taildrive guide](README.md)
