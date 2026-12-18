# Export and import settings

Android backup is off for RexPocket on purpose (`android:allowBackup="false"`,
`fullBackupContent="false"`, and data extraction rules that exclude everything from cloud backup and
device transfer): a restore would copy the tailnet node's key to a second phone, which then fights the first
for the same identity, and it would bring back SSH passwords and keys sealed by a keystore key that
did not travel, so they could not be opened. **Settings › Backup › Export and import settings** is
the way to move a phone's setup instead: one file the person makes, keeps and opens on purpose.

## What is in it

| Part | From | Notes |
| --- | --- | --- |
| `appearance` | Settings › Appearance | `app` (`system`, `light`, `dark`), `terminal` (`app`, `dark`, `light`), `text` (`system`, `85`, `115`, `130`, `150`) |
| `terminal.fontScale` | the terminal's text size (pinch, Terminal font) | 0.7 to 1.8 |
| `terminal.font` | Settings › Terminal font | the font's id (`system`, `jetbrains-mono`, `jetbrains-nerd`, ...; `[a-z0-9-]{1,40}`). An import applies it, downloading it first when it is not on the phone (the preview says how many MB); an id this version's font list does not have is a newer app's font and is left alone |
| `keyBar` | Settings › Terminal controls, Arrange keys | `always` (the bar with a desk keyboard), `ctrlC` (`tap`, `hold`), `order` (both pills' keys by their stored names, the wide pill's first), `hidden` (the keys the bar has had by default that are off it, so a key a later version adds lands in its default place), `groups[]` (`id`, `name`, `keys`). A key name this version does not know is a newer app's key and is left out, as a stored one is; a group id that is not one (`[a-z0-9]{1,16}`) or a `ctrlC` of any other value is refused |
| `gestures` | Settings › Terminal controls | `tap` (`keyboard`, `toggle`, `nothing`), `doubleTap` (`full_screen`, `keyboard`, `nothing`), `longPress` (`select`, `full_screen`, `keyboard`), `waitForDoubleTap`, `doubleTapMs` (0 or 100-600) and `longPressMs` (0 or 150-1500); 0 is the phone's own time |
| `security` | Settings › Security (app-lock.md) | `lock`, `lockAfterSeconds` (0, 60, 300, 900, 3600), `blockScreenshots`. The lock is turned on only on a phone with a screen lock; otherwise it stays off and the app says why |
| `notifications` | Background and notifications | `waiting`, `failed`, `done`, `messages`, `bells`, `vibrate`, `progress` (progress bars while away; missing is off) |
| `background.enabled` | Background alerts | turned on only where notifications are allowed (below) |
| `background.hosts[]` | each host's page | `name`, `stay`, `always`, `notify`, `events` (`Waiting`, `Failed`, `Done`, `Message`, `Bell` → on or off), `mutedTabs` (the tabs muted on that host, by Rex's window id, `[]` for none; it replaces what the phone has, and an entry without it, from before tabs could be muted, leaves the phone's muted tabs as they are) |
| `home` | the Home | `filter` (`All`, `Activity`, `NeedsYou`, `Running`), `reopenLastTab`, `activityBySession` and `includeIdle` (the Activity view's arrangement and Include idle; optional, added without a new format: a file without them leaves the phone's as they are), `hostOrder`, `folded` and `unfolded` (host names) |
| `hosts` | the saved hosts | a `rexpocket-hosts/1` list, below |
| `quickReplies` | Settings › Quick replies | the replies and prompts in order, at most 20 of at most 2,000 characters; an import replaces the list |
| `tailnets.accounts[]` | each tailnet account's page | `backend` (`tailscale`), `name`, `first` (the backend's first account, matched whatever its name), `use` (`open`, `needed`), `stopAfterMs` (60000, 300000, 900000, or null for Never), `keep` (`follow`, `always`, `off`), `notify`; optional, added without a new format |
| `tiles[]` | the Quick Settings tiles | `slot` (1 to 3) and either `host` (a host's name in this file) or `tailnet` (its backend); optional, added without a new format |
| `secrets` | SSH passwords and keys | only with **Include SSH keys**, sealed |

Never in it: the tailnet's state (joined, disconnected by hand), its node key, its login or setup
key, the management server (a
host names its tailnet account by the account's name only, below); the session and pane a host had
open; seen marks; the update channel; the font files themselves (only the font's id). Session folds
are left out: a session's id is the Rex's, so it means nothing on a phone that has not connected
yet.

The parts after `quickReplies` (`terminal.font`, `keyBar`, `gestures`, `security`, and the hosts'
`otherUris`, `tryOthers` and `tailnetAccount`) came without a new format: a file from before them
reads as it did and changes none of them, and an older app ignores them.

```json
{
  "format": "rexpocket-settings/1",
  "appearance": { "app": "dark", "terminal": "app", "text": "115" },
  "terminal": { "fontScale": 1.2, "font": "jetbrains-nerd" },
  "keyBar": { "always": false, "ctrlC": "hold", "order": ["tab", "escape", "ctrl_c", "…"], "hidden": ["shift", "alt", "slash"],
              "groups": [ { "id": "fn", "name": "Fn", "keys": ["f1", "…"] } ] },
  "gestures": { "tap": "keyboard", "doubleTap": "full_screen", "longPress": "select", "waitForDoubleTap": false, "doubleTapMs": 0, "longPressMs": 600 },
  "security": { "lock": true, "lockAfterSeconds": 60, "blockScreenshots": false },
  "notifications": { "waiting": true, "failed": true, "done": true, "messages": true, "bells": false, "vibrate": true, "progress": false },
  "background": { "enabled": true, "hosts": [ { "name": "agents", "stay": true, "always": true, "notify": true, "events": { "Bell": true } } ] },
  "home": { "filter": "NeedsYou", "reopenLastTab": false, "hostOrder": ["agents", "Desk mac"], "folded": ["Desk mac"], "unfolded": [] },
  "hosts": {
    "format": "rexpocket-hosts/1",
    "hosts": [
      { "name": "agents", "uri": "ssh://me@100.92.1.2:22", "dnsUri": "ssh://me@agents.example.ts.net:22",
        "hostKeyFingerprint": "SHA256:…", "keyComment": "rexpocket:agents",
        "otherUris": ["ssh://me@100.92.1.2:22", "ssh://me@agents.local:2222"], "tryOthers": true, "tailnetAccount": "Work" },
      { "name": "Desk mac", "uri": null, "dnsUri": "ws://desk.local:7297", "hostKeyFingerprint": null, "keyComment": null,
        "otherUris": [], "tryOthers": false }
    ]
  },
  "quickReplies": ["yes", "continue", "/compact"],
  "tailnets": { "accounts": [
    { "backend": "tailscale", "name": "Tailscale", "first": true, "use": "open", "stopAfterMs": 300000, "keep": "follow", "notify": true },
    { "backend": "tailscale", "name": "Work", "first": false, "use": "needed", "stopAfterMs": null, "keep": "always", "notify": false }
  ] },
  "tiles": [ { "slot": 1, "tailnet": "tailscale" }, { "slot": 3, "host": "agents" } ],
  "secrets": { "kdf": "PBKDF2-HMAC-SHA256", "iterations": 600000, "salt": "…", "cipher": "AES-256-GCM", "nonce": "…", "hosts": 1, "data": "…" }
}
```

Every part is optional: a part that is missing leaves the phone's as it is. Unknown fields are
ignored at every level (a newer app's part, an event this version does not know); a known field
with a value this version does not know is refused. A file is at most 1 MiB.

### Tailnet accounts and tiles

Each tailnet account's choices go by its backend and name; the first account of a backend is
matched as the first whatever it is called, since every phone has one. An account the phone does
not have is added on import by its name, not run, and with no sign-in: it asks for one when it is
used. An account of a backend this build does not have, or a tile on one, is left out, as an
unknown field is. Two accounts of one name, a choice this version does not know, a tile slot
outside 1 to 3, a slot or an item twice, or a tile naming a host the file does not have, refuse
the file. A tile names its host through the import plan, as the background choices do: a host held
back by the plan leaves its tile as it is. Tiles the file does not name are left as they are. The
preview lists each account whose choices change ("Tailnet Tailscale · Work": old and new, or "New
account, no sign-in yet") and each tile that changes ("Quick Settings tile 3": free, then agents).
A file without these parts changes none of them.

### The hosts

`hosts` is a host list (host-import.md) with three widenings, because a backup keeps every host the
phone has rather than the SSH hosts another tool provisions:

- `dnsUri` and `uri` may also be Rex's own port, `ws://host[:port]` or `wss://host[:port]` (no
  account, path, query or fragment). Such a host has no host key: a `hostKeyFingerprint` on it is
  refused.
- A name follows Rex's rule (1-64 characters, no surrounding spaces, no control characters), so
  "Desk mac" goes in; two hosts with the same name (ignoring case) keep the first.
- Up to 200 hosts, and none at all.

Each entry also carries what a host list file carries since `otherUris` (host-import.md): every
other address in order (`otherUris`; `uri` stays the first, for an older reader), Try other
addresses (`tryOthers`), and, for a tailnet host that names its account, the account's name
(`tailnetAccount`). The account is found again by name on import (any backend, ignoring case); a
name this phone has no account of leaves the host following the active account. The name is all
that goes in: never the account's id, its login or anything of its node.

Export names every host it left out and why, each kind on its own line: a second host of a name
(ignoring case) is left out with "rename one to keep both", rather than renamed, since a renamed
host would come back as a new one. The host dialog warns about a name another host has before it
gets that far.

The SSH entries of a backup's list are a valid `rexpocket-hosts/1` list on their own, so a tool can
take them out and hand them to Import hosts. The other way round does not hold: Import hosts refuses
a Rex port.

## Include SSH keys

Off by default. On, export asks for a passphrase twice (at least 8 characters, never stored) and
seals every SSH host's password, private key and key passphrase into `secrets`:

- **Key:** PBKDF2 (RFC 8018) with HMAC-SHA-256, **600,000 iterations** (OWASP's 2023 figure for
  this hash), a fresh random **16-byte salt**, a **256-bit** key. The passphrase is NFC-normalised and
  encoded as UTF-8, so the same words typed on another keyboard give the same key. PBKDF2 is written
  out on `HmacSHA256` (`BackupCrypto.derive`) rather than taken from `SecretKeyFactory`, whose Android
  providers have not always agreed on how a passphrase's characters become bytes; the tests hold it to
  RFC 7914's vector and to the JVM's own PBKDF2.
- **Cipher:** AES-256-GCM, a fresh random **96-bit nonce**, a **128-bit tag**; the associated data is
  `rexpocket-settings/1 secrets`, so the box opens in this kind of file only.
- **Plaintext:** `{"hosts":[{"name","password","privateKey","passphrase"}]}`, by the names in `hosts`.
- A file may name other rounds between 100,000 and 5,000,000; outside that, a salt that is not 16-64
  bytes, a nonce that is not 12, or another `kdf` or `cipher`, the file is refused. `hosts` (the
  count) is shown before the box is opened; it is not trusted for anything else.

A wrong passphrase and a changed byte fail the same way (the tag does not match): "That passphrase
does not open them." A box that opens but names a host the file does not have, a Rex-port host, a
host twice, or a key that is not PEM text, fails the whole import.

Derivation takes about 0.2 s on a laptop and a second or more on a phone; it runs off the main
thread, with the sheet saying it is working. There is no recovery without the passphrase.

## Import

The same steps as Import hosts: **read and check all of it → plan → preview → one confirm → apply**.

- **Sources:** Settings › Backup › Choose a file (the system picker) or the clipboard; a file opened
  with RexPocket ("Open with"); a share. A share or an opened file is a backup when its text, or its
  first 64 KiB, names `rexpocket-settings/`; otherwise it goes on to Import hosts, and then to the
  share sheet, as before. A backup also names `rexpocket-hosts/1` (its list), so it is looked for
  first.
- **All or nothing.** The whole file is read and checked before the preview: one bad value, one name
  that is not one of the file's hosts, one bad host entry, imports nothing, and the sheet says where
  (`appearance.app`, `background.hosts[2].name`, or the host entry's number and name).
- **Preview.** The hosts' counts (New, Changed, Unchanged), then each setting that would change, as
  old → new; only what differs is listed. Each host is shown as Import hosts shows it.
- **Hosts** go through Import hosts' own plan (`ImportPlan`): matched by name, then by address; a
  host key that is set is pinned, one that would change is shown side by side and changed only if
  that host's own box is ticked, and unticked, that host is left exactly as it was - its address,
  its background choices, its fold and its place too. **Nothing is removed**: a host that is not in
  the file keeps everything, its place included.
- **Order.** `home.hostOrder` lays the file's order onto the hosts it names, in the places those
  hosts take; every other host keeps its place. New hosts come after the phone's, as in Import hosts,
  before the order is laid on.
- **Sign-ins.** With a box in the file, the preview offers **Unlock SSH keys**. Unlocked, an SSH host
  that is new, or saved with nothing to sign in with, signs in with the backup's password or key
  (kept sealed by the keystore, as a pasted one is) instead of getting a fresh key; a saved host that
  has its own keeps it. Not unlocked, the import goes on without them, and Import hosts' rule
  applies: every SSH host that needs one gets a fresh Ed25519 key of its own, shown afterwards on
  the new keys' page.
- **Background mode** is turned on only where Android lets the app post notifications; otherwise
  it stays off and the app says to allow notifications and turn it on in Background and
  notifications. An always-connected host connects when its choice is written, as the switch does.
- **Logs** get counts, kinds and field names, never a value, a password, a key or the passphrase.

## Export

Settings › Backup › Save to a file (the system's create-document picker) or Share (the share sheet,
as text). Include SSH keys asks for the passphrase first. The sheet then says how many hosts went in,
how many hosts' sign-ins were sealed, and names the hosts left out, by why (a name Rex's rule
refuses; a second host of one name, with "rename one to keep both").

## One-time reinstall after the fork's signing-key recovery

The old fork CI signing key was lost with its Actions cache. Android cannot install the new
permanently signed APK over that app. **Export before uninstalling**; uninstall removes the app's
saved hosts and its Android-keystore-protected SSH credentials.

Download the new APKs before removing the old app. Check their signer against
[the permanent fork certificate](signing.md); do not uninstall until you have the backup and
the replacement APKs available outside the app's storage.

1. In the installed app, open **Settings › Backup › Export and import settings**.
   Turn on **Include SSH keys** if you want to keep SSH passwords/private keys, choose a passphrase
   of at least eight characters twice, then **Save to a file**. Keep the file outside RexPocket's
   app storage (for example, Documents) and keep the passphrase separately. Check the export's
   host/sign-in counts and any hosts left out before continuing.
2. Before uninstalling, securely record each tailnet's phone node name and identify its existing
   device entry. For Netbird, keep the management server address and a usable setup key available
   (obtain a fresh one if needed). These are **not in the backup**. Make sure you can sign in to
   Tailscale/Netbird and reach the admin console without this phone's current node.
3. Uninstall RexPocket. If you use the separate Netbird add-on, uninstall that too: its signature
   must match RexPocket's, and the old add-on cannot be updated with the new key either.
   Remove only this old phone's device entry from the Tailscale admin console or Netbird dashboard;
   removing it before joining again allows the new node to reuse the name without a suffix.
4. Install the variant you used from the fork's **rexpocket-apks** artifact: **rexpocket.apk** for
   the usual app, or **rexpocket-netbird.apk** for embedded Netbird. For the usual app's separate
   Netbird add-on, also install **rexpocket-netbird-addon.apk** from the same artifact.
   Do not mix the old and new signers.
5. Open **Settings › Backup › Choose a file**, select the saved backup, and review the preview.
   Choose **Unlock SSH keys** and enter the export passphrase before confirming if the backup
   includes sign-ins. Otherwise SSH hosts may receive fresh keys rather than keep their old ones.
6. Confirm the import. Rejoin Tailscale/Netbird with the saved node name and, for Netbird, management
   server/setup key: node keys and sign-ins are never exported, so this creates a new node.
   Do not assume its previous tailnet IP is preserved. Recheck notification permission/background
   mode, update channel, and the font download; these may need restoring or downloading.

Keep the backup securely until the hosts connect successfully, then remove temporary export
copies you no longer need. Later APKs signed with the permanent fork key install normally as
updates; this export/uninstall/import is not a routine update step.

## Code

- `core/…/SettingsBackup.kt`: `SettingsFormat` (read, check, write, `open` the box), `settingChanges`
  (the preview's settings), `inFileOrder`, `credentialsFor`. `BackupCrypto.kt`: PBKDF2 and AES-GCM.
  `HostImport.kt`: `HostListFormat.read`/`writeList` with `HostListRules` (the backup's widenings).
- `core/…/TailnetBackup.kt`: the `tailnets` and `tiles` parts (`TailnetChoices`, `TileBinding`);
  `app/…/ui/TailnetBackup.kt` reads and writes them on the phone.
- `app/…/ui/SettingsBackup.kt`: `SettingsBackupper` (export, the sources, the plan, unlock, apply)
  and the sheet; `RexViewModel.writeSettings` writes each setting through its own setter.
  `MainActivity` routes "Open with" and shares to it before Import hosts.

## Tests

- `SettingsBackupTest` (core): every part round-trips; the hosts are a host list (and a plain one
  still refuses a Rex port); no credential without a passphrase and none in the clear with one; the
  box opens with its passphrase only, a changed byte and a wrong passphrase both fail; 600,000 rounds
  and NFC; PBKDF2 against RFC 7914 and the JVM; unknown fields ignored; each kind of bad file refused
  with where; a box outside the rules refused; the preview's changes; the file's order; who gets the
  backup's sign-in.
- `TailnetBackupTest` (core): accounts and tiles round-trip with no sign-in in the file; an older
  file without them loads and changes none of them; a backend this build lacks is left out; each
  kind of bad value refused with where; the preview's changed choices, new accounts and tiles.
- `TailnetBackupScreenTest` (app, JVM and emulator): the tiles and each account's choices written
  out and put back through the preview, an account the phone lacks added by name and not run.
- `SettingsBackupScreenTest` (app, JVM and emulator): a backup read back puts every setting back and
  removes no host; a bad file imports nothing and says where, and never opens Import hosts; a plain
  host list still goes to Import hosts; sealed keys come in only with their passphrase.
- `BackupPartsTest` (core): the font, key bar, gestures and Security round-trip (export, import, and
  no change on the phone that wrote it), at their defaults too; each host's whole ordered list of
  other addresses, Try other addresses and account round-trip, and a host list file carries them
  with `uri` still the first; a backup exactly as the first version wrote it still loads and changes
  none of the new parts; a newer app's key name is left out and each bad value refused with where;
  why each host was left out; no tailnet secret in the file.
- `HostsAndSecurityTest` (app, JVM and emulator): the key bar, gestures, Security and a host's other
  addresses and Try other addresses come back from a backup on the real view model and store; a
  backup's lock stays off on a phone with no screen lock.
