# Credits and provenance

[Project home](../README.md) · [All handbooks](README.md)

## Source lineage

- [Anas Fanani and contributors](https://github.com/anasfanani/magisk-tailscaled) established the original Magisk module. Reborn retains that attribution in the [BSD 3-Clause license](../LICENSE). [paras-moharle](https://github.com/paras-moharle) maintains Reborn.
- Thanks to [historical contributors](https://github.com/paras-moharle/tailscaled-reborn/graphs/contributors), including the authors of the [download version correction](https://github.com/paras-moharle/tailscaled-reborn/commit/af3c26b) and [getent correction](https://github.com/paras-moharle/tailscaled-reborn/commit/36bdd38).
- [Tailscale Inc. and contributors](https://github.com/tailscale/tailscale) provide the daemon, CLI and protocols under BSD 3-Clause. Reborn applies its [Android patch](../builder/patches/android-core.patch) and integrates the local controller. The modified build is unofficial.

## Software and artwork

| Component | Use and terms |
| --- | --- |
| [jq](https://github.com/jqlang/jq) | JSON processing. The pinned Android executable is attributed to [jq-build-for-android](https://github.com/theshoqanebi/jq-build-for-android). See the bundled MIT and component notices. |
| [AndroidX](https://android.googlesource.com/platform/frameworks/support/) | Activity, Compose Material 3 and Lifecycle. Apache 2.0. Direct versions are in [Gradle](../next/build.gradle.kts). |
| [Outfit Project Authors](https://github.com/Outfitio/Outfit-Fonts) | Display font under the [SIL Open Font License 1.1](../next/OFL-Outfit.txt). |
| [go-tuf](https://github.com/theupdateframework/go-tuf) and [Sigstore Go](https://github.com/sigstore/sigstore) | Update verification, Apache 2.0. See [module versions](../next/helper/go.mod) and [notices](../THIRD-PARTY-NOTICES.md). |
| TailBridge | The documentation banner reuses the geometry of the [launcher vector](../next/src/main/res/drawable/ic_launcher.xml). The annotated console crops show Tailscale’s interface with personal details covered. |

## Community research

Thank you to [bioluks/TailMate](https://github.com/bioluks/TailMate) for examples of Android sharing workflows, [bropines/tailsocks](https://github.com/bropines/tailsocks) for remote file and LocalAPI comparisons, [KyuubiRan/Shellscaled](https://github.com/KyuubiRan/Shellscaled) for DNS research, [doccstat/magisk-tailscaled](https://github.com/doccstat/magisk-tailscaled) for process supervision ideas and [WayneShao/KernelSU-Tailscaled](https://github.com/WayneShao/KernelSU-Tailscaled) for runtime management comparisons.

These links acknowledge research. They imply no endorsement, code licensing grant or bundled fork. Each project retains its own terms.
