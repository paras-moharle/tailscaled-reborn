# Find the first check that fails

[Taildrive handbook](README.md) · [Access rules](access-policy.md)

Open **How to set up Taildrive** from Drive or its menu. Use the chapter counter to revisit any topic.

| What you see | What to try |
| --- | --- |
| Root denied or module missing | Allow TailBridge in your root manager and retry once. Check that the compatible Reborn module is enabled. Policy changes cannot repair missing root access. |
| Service unavailable or incompatible | Check the background service and native tunnel. Start the service if you intentionally stopped it and now want to connect. An unavailable check leaves permission unknown. |
| Computer missing | Check the active network on both devices. Compare their addresses in [Machines](https://console.tailscale.com/admin/machines). After switching accounts or replacing a computer, select it again and regenerate any draft. |
| Computer asleep or offline | Wake the host and reconnect Tailscale there. Retry the folder check. A failed refresh alone cannot identify a policy problem. |
| No folders | Check the host's share list first. Compare the share label with the grant, including spaces. An empty list alone does not establish that Drive is disabled. |
| Missing feature or access denied | Ask the administrator to check [both device attributes and the grant](access-policy.md). Confirm the direction is phone to computer. Check local file permissions too. |
| Custom server | Ask your administrator about Taildrive support before entering any private information in an external console. |
| More than one possible computer | Confirm the device name and identity in Machines. Resolve ambiguous names before retrying. |
| Folder opens but a file fails | Check host permissions, refresh and reopen. A changed file may need a fresh download. Try another viewer. |
| Cannot create a folder | Check [write permissions](permissions.md) and choose a new name. Keep read-only access if you only want to browse. |
| Missing from Android Files | Check [local access](android-files.md) for the current account and reopen the system picker. |

The guide never modifies your network. Review the saved rules in the console and refresh Drive after changes.

[Start again](README.md)
