# Persistent multi-host monitoring

This branch changes the client connection lifetime, not the Rex server protocol.
All saved hosts start independent PocketSession control connections, including hosts
that were never selected. Disconnecting a host persists an opt-out until it is
connected again. A host failure does not intentionally stop another host.

## Invariants

- Each host owns its PocketSession, SSH tunnel, ready signal, control/reconnect jobs,
  state collector, tailnet path and attention ledger.
- The shared built-in Tailscale node is not duplicated. Changing the tailnet mode
  restarts the affected tailnet hosts, not unrelated direct hosts.
- Home reads state from the host's ID; the eye and search see all live hosts.
  Disconnected hosts show cached session lists, not cached live Agent status.
- Terminal selection is separate from monitoring. Navigation epochs guard callbacks
  and the terminal coordinator explicitly retires streams and actions, waits for
  predecessor cleanup, and then permits the next terminal. A transient release
  failure is retried; if release cannot be confirmed, the affected control client
  is abandoned without reusing its reconnect token. This is a fail-closed client
  policy, not a guarantee about when the remote server detects transport loss.
  After forwarded keys that may execute Lua, a bounded server-wide session cleanup
  retires this client's extra attachments and claims; an unsupported or failed
  sweep falls back to a fresh control client. Independently running server scripts
  are outside this client's ownership guarantee.
- A process-local Activity admission gate and a prior-owner teardown barrier
  prevent a second Activity from starting a second set of host connections.
- Background alerts retain all monitored control connections with the existing
  foreground service while the Android process remains alive. Android may still
  terminate the process, and force-stop is not supported as a monitoring state.

## Home visibility and navigation

Home offers All Hosts, Online Hosts, and a manual host selection. Online Hosts
tracks each host's live connection state; manual selection uses saved host IDs.
The manual selection is retained when switching filter modes. Search and the
activity filter narrow the visible hosts and sessions further, with an explicit
way to clear filters when nothing matches.

Filtering only changes Home's displayed rows. It never disconnects a hidden host,
changes its monitoring preference, or disables its background alerts. An alert
can still open a terminal on a hidden host. A manual disconnect remains a separate
action with the existing persisted monitoring opt-out.

Home's filter, search, folds, and scroll position survive opening a full-screen
terminal and window recreation. Browsing Home cancels an automatic terminal
restore, while an in-flight session or tab creation remains guarded against
duplicate requests. Explicit opens and busy indicators are scoped to the host,
session, and requested tab or notification pane.

## Verification

Run the Core and Android unit tests and lint before building a debug APK:

```sh
./gradlew :core:test :app:testDebugUnitTest :app:lintDebug
./gradlew :app:assembleDebug
```

The core regression test starts two independent mock Rex servers using the same
session and block IDs, checks that non-interactive status updates stay isolated,
switches terminal ownership, retries a transient disown failure, checks control
connection counts, and stops one server's client without stopping the other.
The normal retirement case waits for locally acknowledged ownership. A separate
fault-injection case withholds that acknowledgement and verifies cancellation
uses a fresh control client without resuming the uncertain ownership claim.

## Device acceptance checklist

1. Configure at least three hosts and confirm all reachable hosts become Online.
2. Open a pane on A, return to Home, then open B and C. Confirm the other
   hosts remain Online and their Session/Tab/Agent updates remain visible.
3. Rapidly switch hosts and send input, including a pending keyboard batch, resize,
   Take over, an open session request, and a file picker. No action may target an
   unrelated host. Old panes must not remain held at the phone's size.
4. Shut down a server; its reconnect state must not disturb other hosts. Verify
   per-host retry, disconnect, deletion, edit, and persisted monitoring opt-out.
5. Repeat on direct LAN, external Tailscale, embedded Tailscale and SSH.
   Confirm and reject SSH host keys independently.
6. Enable Background alerts, leave the app, trigger blocked/error states on
   different hosts, and verify independent notifications and navigation.
7. Measure the battery, reconnect traffic and memory cost on a real Android
   device with several connected hosts. No device performance claim is made here.
8. Switch between All Hosts, Online Hosts, and a manual selection, including no
   selected hosts. Change a host's connection state and confirm Online Hosts
   updates immediately. Combine filtering with search and the activity filter,
   then recover from an empty result without leaving Home.
9. Hide a connected host, trigger an alert there, and open its terminal from the
   notification. Confirm it remained connected, and returning to Home preserves
   the filter, search, expanded rows, and scroll position. Repeat after rotation.
10. During startup or reconnect, browse Home before terminal restore finishes.
    Confirm it stays on Home. Rapidly open tabs on different hosts with identical
    session IDs and confirm loading indicators and the opened pane stay scoped
    to the requested host and tab.

The existing foreground-service lifetime, notification permission and server
event contract still apply. This is not a promise of monitoring after Android
kills the process. A debug-signed APK may not install over an official release signed by a different key. Do not uninstall an existing installation just to bypass a signing mismatch.
