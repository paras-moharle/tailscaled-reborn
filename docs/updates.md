# Engine updates and recovery

[Project home](../README.md) · [All handbooks](README.md) · [CLI](usage.md)

The signed engine channel is live. It requires a module with the trusted update controller and its initial verification metadata. If the app reports no configured source, check the module version. Reinstalling the app alone cannot enable engine updates.

## What gets updated?

| Component | Purpose | How it changes |
| --- | --- | --- |
| Module | Installs the service, controller and initial trust settings | A compatible package in the root manager |
| Engine | Runs Tailscale networking | A verified engine update when the installed module supports it |
| TailBridge | Provides the Android interface | A compatible APK signed with the expected certificate |

## Check your installation

Open **Settings → Updates** or use a root shell. Start with these read-only checks.

```sh
reborn update status
reborn update inspect
reborn update history
```

Compare the running and installed versions. Review the last operation before starting another. With a configured source, use `reborn update check` to ask whether a compatible engine is available.

## Choose a policy

- **Manual** keeps the decision to check and install with you.
- **Notify only** checks on the selected interval and leaves installation to you.
- **Automatic** allows eligible updates after verification. An incompatible or untrusted candidate must still be refused.

For daily checks with notifications, use `reborn update policy notify 24`. The supported interval is 24 to 168 hours. Check status again after a change.

## How verification works

1. Independent ARM64 builds must agree, and compatibility tests must pass. A qualification receipt records that result.
2. Release approval is separate. Only approved targets with valid signed metadata are eligible for distribution.
3. The phone verifies that metadata against trust established by the module, checks the downloaded bytes and verifies compatibility before activation.

An Actions artifact, tag or legacy JSON feed alone cannot authorize an install. If metadata expired, check the phone’s clock and wait for renewed metadata. Never disable verification or turn back the clock.

## Recover an interrupted update

| Situation | Action |
| --- | --- |
| Still running | Check `reborn update progress`. To cancel before activation use `reborn update cancel ID` with the current operation ID. |
| Interrupted before selection | Inspect history. `reborn update recover` works only if the controller can prove the interrupted generation was never selected. |
| New engine is unhealthy | Check whether the retained generation is eligible before using `reborn update rollback`. This cannot restore an arbitrary module or APK. |
| Recovery refused | Preserve state and use your [local recovery path](install.md#recovery). Avoid deleting the engine directory. |

[Diagnose service problems](help.md) · [Return to the project](../README.md)
