# Security

Reborn runs privileged code. Only install a package from a release you trust. Check its digest independently. A qualification tag or passing CI run is insufficient. The next release is still in development.

## Report privately

Use [GitHub private vulnerability reporting](https://github.com/paras-moharle/tailscaled-reborn/security/advisories/new) if available. Otherwise ask for a private contact using a public issue with **no vulnerability details**. Wait for a private channel before sharing reproduction steps. Include affected versions, prerequisites and impact.

Never send authentication URLs, keys, certificates with private material, state directories, personal policies, raw logs or a real transfer. Prefer a minimal synthetic example. Inspect any diagnostic preview before exporting.

## Boundaries

- Treat the module ZIP as a trust decision. Preserve verified backups and a local recovery path.
- Restrict shares and debugging to the smallest intended audience. Revoking access cannot remove existing copies.
- Report cross-account access, unexpected writes, unsafe update acceptance or exposed debugging endpoints privately. Avoid testing on anyone else’s devices.

[Update model](docs/updates.md) · [Recovery](docs/help.md)
