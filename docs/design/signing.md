# Permanent fork signing and recovery

The fork's phone APKs use one permanent signing identity. A build type describes optimization
and debugging, not whether its signer is disposable: both `optimized` and `debug` phone builds
must keep this key across runs, machines and CI cache eviction.

## Public identity

| Field | Value |
| --- | --- |
| Keystore | JKS, RSA 3072-bit key |
| Alias | `rexpocket-fork` |
| Certificate SHA-256 | `D9:8C:73:B2:38:E1:28:B3:3C:B8:76:82:8A:8F:A5:BD:2D:73:89:4B:D7:D6:44:C7:8D:34:AB:C7:86:55:C5:BB` |

This fingerprint identifies the public signing certificate; it is not a private key. Never
commit private key bytes, the JKS, password files or password values to the repository, docs,
logs or artifacts. Base64 is an encoding, not encryption.

### Why one reinstall is unavoidable

The previous phone signer lived only in an Actions cache. That cache is gone, and the old
private key cannot be recovered from an installed APK or its public certificate. Android
refuses an in-place update signed with a different key, regardless of whether either APK is
called debug or optimized. Moving from that lost signer to this permanent fork signer therefore
requires one uninstall/reinstall, not another build flag or a regenerated debug keystore.

Export before uninstalling: uninstall erases the app's local data. Follow
[the one-time export → uninstall → install → import procedure](settings-backup.md) for the exact
phone steps, including SSH credentials and tailnet sign-in. Replace an old-signed Netbird add-on
as well, if installed; the app and add-on must agree on their signer. Subsequent builds using
this same key can update in place subject to Android's package/version rules. Do not rotate the
key casually: losing it again recreates this migration problem.

## CI and the four phone APKs

The [android-apk workflow](../../.github/workflows/android-apk.yml) publishes the usual
`rexpocket-apks` artifact:

| APK | Purpose |
| --- | --- |
| `rexpocket.apk` | Usual optimized app, Tailscale built in, Netbird through the add-on |
| `rexpocket-netbird-addon.apk` | Separate Netbird add-on, installed beside the usual app |
| `rexpocket-netbird.apk` | Optimized app with embedded Netbird, replacing the usual app |
| `rexpocket-debug.apk` | Debuggable version of the usual app |

All four must be signed with the public identity above. The three app variants share a package;
the add-on is a separate package protected by same-signer access. See [R8](r8.md) for build-type
and mapping details.

The repository Actions secrets are:

- `REXPOCKET_KEYSTORE_BASE64`: base64-encoded permanent JKS.
- `REXPOCKET_KEYSTORE_PASSWORD`: the store password.
- `REXPOCKET_KEY_ALIAS`: `rexpocket-fork`.
- `REXPOCKET_KEY_PASSWORD`: the key password.

All four repository secrets were set for this signing recovery on 2026-12-19.

CI decodes the supplied JKS into a private temporary file and uses the existing
`-Prexpocket.debugKeystore=<file>` path API for both app and add-on builds. When that property is
supplied, `REXPOCKET_KEYSTORE_PASSWORD`, `REXPOCKET_KEY_ALIAS` and `REXPOCKET_KEY_PASSWORD` are all
required, with no default credentials. Missing or empty secrets, an invalid key, or a signer
mismatch must stop publication: never generate a replacement key, restore a signer from an
Actions cache, or fall back to a runner's debug key. Ordinary local debug builds without that
property retain the machine's normal debug signing; they are not the published fork signer.

The in-app updater currently reads the upstream `leizhiyuan` GitHub release feed. A fork CI APK
in `rexpocket-apks` is **not auto-discovered** there. Download the fork artifact explicitly; an
upstream update signed by another key cannot update this fork installation.

## Private custody and encrypted backup

Local private files live outside the repository:

```text
~/.config/rexpocket/signing/                 mode 0700
  rexpocket-fork.jks                        mode 0600
  store-password                           mode 0600
  key-password                             mode 0600
```

The age-encrypted backup was created locally on 2026-12-19 at
`~/.config/rexpocket/signing/rexpocket-signing-20261219.tar.gz.age`, with companion
`~/.config/rexpocket/signing/rexpocket-signing-20261219.tar.gz.age.sha256`, both mode 0600.
Its ciphertext SHA-256 is
`b2058ec8c4bb62a2502c631e96cbe7f80f0f8f88a09dbf39bdb8b55ab3134e37`.
The tar archive contains exactly the JKS and both password files, using their relative filenames
above. Encrypt directly from tar rather than leaving a plaintext archive behind. The archive was
encrypted to both public age recipients:

- Mac: `age1z6zuxq8f9rlskqsge7yy685lku4c3y6h2pfxrayn7nnk5taqeplq4waycy`
- Recovery: `age1r2z70ln2af8xywnjvq4hdyf70tymatky45fy9x6dpapahrtsn36s974z92`

Either matching private age identity can decrypt the backup; recipients alone cannot. Keep the
private age identities out of this repository and separate from the encrypted archive.

Intended remote archive:

```text
fileninja:/mnt/external/root/usr/bauchdj/device-backups/macbooks/macbook-pro-m1-max/rexpocket-signing-20261219/rexpocket-signing-20261219.tar.gz.age
```

The remote directory must be mode 0700 and the archive and checksum files mode 0400. Status:
**fileninja copy pending a non-founder route**. This is a planned destination, not a claim that
an off-machine copy exists; the parent integration task owns the upload.

## Restore the existing identity, never generate another

1. Obtain the encrypted archive and its `.sha256` companion, plus either matching private age
   identity. Work locally in a private directory; do not print passwords or enable shell tracing.
   Verify the archive checksum before decrypting (`shasum -a 256 -c` from the directory containing
   the pair). The checksum detects copy damage; age also authenticates the encrypted contents.
2. Restore into a **new, empty** private directory, not over live signing files. For example, in
   Bash, set `archive` to the encrypted archive's absolute path and `identity` to the private age
   identity file's path, then run:

   ```bash
   restore_dir="$HOME/.config/rexpocket/signing-restored"
   (
     set -euo pipefail
     umask 077
     mkdir -p -m 700 "$HOME/.config/rexpocket"
     mkdir -m 700 "$restore_dir"
     age --decrypt --identity "$identity" "$archive" | tar -xz -C "$restore_dir"
     chmod 600 "$restore_dir/rexpocket-fork.jks" \
       "$restore_dir/store-password" "$restore_dir/key-password"
   )
   ```

   The subshell keeps these shell options and umask local; `restore_dir` remains available for the
   certificate check below. The second `mkdir` deliberately refuses an existing restore directory.
   If any command in the subshell fails, stop and do not use the partial restore. No plaintext tar
   file is needed.
3. Verify the restored **public certificate before use**, reading the store password from its
   private file rather than putting it on the command line:

   ```bash
   keytool -list -v -storetype JKS \
     -keystore "$restore_dir/rexpocket-fork.jks" \
     -storepass:file "$restore_dir/store-password" -alias rexpocket-fork
   ```

   Confirm the alias, RSA 3072-bit key and certificate SHA-256 against the public identity above.
   Stop on any mismatch; do not substitute a new key. Only then put the restored files into the
   canonical private signing directory, retaining directory mode 0700 and private file mode 0600.
4. Restore/update the **same four repository secrets** listed above from the verified JKS and
   password files. Transfer values through private input/files, never docs, chat or logs. Restore
   the signer, not a new identity. Before distributing APKs, use `apksigner verify --print-certs`
   on each of the four and compare its signer SHA-256 with the public certificate above (ignoring
   only colon separators and letter case).
