# Give one phone access to one share

[Start here](README.md) · [Access and revocation](permissions.md)

A network administrator makes this change. TailBridge provides snippets and cannot see, merge or save your existing policy. Never paste an API key into the guide.

## Open the editor

Open [Access controls](https://login.tailscale.com/admin/acls) from the sidebar.

![Access controls in the console sidebar](images/access.webp)

Choose **JSON editor → Edit file**. Keep a private backup before editing. Find the two lists named `nodeAttrs` and `grants`.

![Access controls menu with JSON editor highlighted](images/step2.webp)

## Enable the two device features

![Existing nodeAttrs entry with both drive attributes and a covered target](images/step3.webp)

In chapter 5, copy the example item. Replace the sample login with the actual owner login in Machines. For tagged devices ask the administrator for the existing tag.

The illustrated single-owner example turns on two capabilities across matching devices. `drive:access` enables browsing. `drive:share` enables hosting on supported systems. When targeting separate owners, use one object per owner with just its required capability. Use the phone and computer IPs in the grant, not as owner selectors.

If `nodeAttrs` exists, **copy only missing objects into its square brackets**. If the target is already there, add only missing strings to its existing `attr` list. An example entry for a fictional owner follows.

```json
{
  "target": ["alex@example.com"],
  "attr": ["drive:access", "drive:share"]
}
```

## Limit the folder permission

![Application grant highlighted with the private addresses and share name covered](images/step4.webp)

Copy the example **folder grant** into the existing `grants` array. This example allows a fictional phone to read only the share named `test` on a fictional computer. Replace both addresses with those shown on your own devices.

```json
{
  "src": ["100.90.0.10"],
  "dst": ["100.90.0.20"],
  "app": {
    "tailscale.com/cap/drive": [
      {"shares": ["test"], "access": "ro"}
    ]
  }
}
```

- Separate adjacent objects with a comma. Keep each section's existing outer brackets.
- If a section is absent, use the **No list yet?** option under that example. Insert only the missing key and array within the existing outer braces. Never paste the entire reference over a policy or duplicate a top-level key.
- Preserve SSH rules, groups, tags, posture checks, grants and network connectivity rules. Do not add an allow-everything rule. Review existing overlapping grants because permissions add together.
- Preview changes and rules. Stop if unrelated entries change. Save only after the editor validates the policy. If a selector is rejected, verify the exact owner, tag or group with the administrator. Do not substitute a wildcard.
- Return to the guide and share the folder. Then verify from the phone. If devices change, check addresses again.

Read the [selector syntax](https://tailscale.com/docs/reference/syntax/policy-file) and [official grant examples](https://tailscale.com/docs/features/taildrive).

## If a list is missing

Check the entire policy for the key first. In the JSON editor, the outermost pair of curly braces holds the policy. Inside it, insert **only the missing line** below, separated from neighboring entries by commas. Paste the matching example object between its square brackets before saving.

```text
"nodeAttrs": []
```

```text
"grants": []
```

If you already have a list, leave its name and brackets alone. For a nonempty list, add a comma after the last existing object and paste the new object before the closing bracket. An empty list needs no leading comma. **Never replace the entire policy.**

## Check your replacements

| Example | Replace with | Where to look |
| --- | --- | --- |
| `alex@example.com` | Owner login, only for the single-owner example | Machines → Owner |
| `100.90.0.10` | Phone Tailscale IPv4 address | Machines → phone → Addresses |
| `100.90.0.20` | Computer Tailscale IPv4 address | Machines → computer → Addresses |
| `test` | Share name exactly as published | Computer’s share list |
| `ro` | Keep for reading and downloading | Change only after reviewing permissions |

For write access, edit **only the existing capability entry** after you have tested reading. The equivalent entry for a share named `test` is shown below. Do not add a second top-level grant list.

```json
{"shares": ["test"], "access": "rw"}
```

This can let other compatible clients modify files. TailBridge limits its own operations to guarded additions. The disk location, such as `$HOME/TaildriveTest`, belongs in the host setup only. Never paste a local path into the share name.

## Save and check

Select **Preview changes**, then **Preview rules**. Confirm the source, destination and folder. If the editor highlights an error, check the comma **before** the highlighted object, paired brackets and straight double quotes. Undo only your edits if uncertain. Keep the original policy backup private. Select **Save** once the editor accepts the change.

Continue on [Linux](linux.md), [Windows](windows.md) or [macOS](macos.md), then [open the folder in Drive](android-files.md).
