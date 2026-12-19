# Phase 1 Verification — 2026-12-19

Branch: `fix/phase1-sync-reliability`

## Automated tests

Command:

```powershell
$env:JAVA_HOME='D:\Tools\jdk-21'
$env:ANDROID_HOME='D:\Android\Sdk'
.\gradlew.bat testDebugUnitTest assembleDebug --no-daemon --console=plain
```

Result: `BUILD SUCCESSFUL`.

| Test suite | Tests | Failures | Errors |
| --- | ---: | ---: | ---: |
| `SyncProtocolTest` | 9 | 0 | 0 |
| `SyncStateTest` | 15 | 0 | 0 |
| **Total** | **24** | **0** | **0** |

Built artifact: `app/build/outputs/apk/debug/app-debug.apk` (debug) and
`app/build/outputs/apk/release/app-release.apk`.
The test-signed release artifact is `D:\Project\dist\Fcitx5-SyncClipboard-0.1.4-test.apk`.

## Protocol probe against SyncClipboard v3.3.5

Fresh local server, test credentials, port 5035. The probe sends the same payload
as the new `SyncProtocol.textData` (size = `text.length`, UTF-16 code units) twice:

```text
PUT #1: 200
GET #1: {"hasData":false,"dataName":null,"size":10}
PUT #2: 200
GET #2: {"hasData":false,"dataName":null,"size":10}
PASS: corrected text size keeps repeated uploads inline
```

Script: `D:\Project\_research\verify_fixed_size.mjs`.

Before the fix, the reproduction script `D:\Project\_research\repro_nonoascii_size.mjs`
showed the second GET returning `hasData=true, dataName=null` for Chinese text when
`size` was sent as UTF-8 bytes (21) rather than characters (7).

## Pre-corrupted server history

`D:\Project\_research\repro_corrupted_history.mjs` verifies the upgrade edge case:
an old-plugin byte-size record already exists in server history, then the fixed
plugin re-uploads the same text with the correct character size. The server dedupes
by hash and still returns the old broken record:

```text
old plugin: PUT size=28 -> 200
after old upload: hasData=false, dataName=null, size=28
fixed plugin re-upload: PUT size=10 -> 200
after fixed re-upload: hasData=true, dataName=null, size=28
REPRODUCED: existing corrupted server history is not repaired by re-upload
```

So the fresh-server probe above is necessary but not sufficient for an upgraded
deployment. The plugin now logs a warning when it receives `Text` with
`hasData=true, dataName=null` and applies the inline text, but repairing PC clients
requires deleting the affected server history record and re-uploading (or equivalent
server-side cleanup).

## Scope review

- Text `size` now uses Kotlin `String.length`, matching server `TextProfile`/`string.Length`.
- `SyncProtocol.fileData` sends both the combined profile hash and `transferDataHash`; the server accepted this format in the earlier v3.3.5 probe. Local file-URI upload was removed from the text push path in Phase 1 because Fcitx only supplies text.
- `SyncProtocol.fileUrl` uses path segments, so `#`, spaces, `?`, and Unicode names are encoded instead of truncated.
- Only `Text` profiles are treated as inline clipboard text; a `Text` profile with `hasData=true, dataName=null` is applied inline, while non-Text profiles require a usable downloaded URI.
- `MainService` now creates a new scope on `start()`, registers/unregisters the screen receiver in pairs, keeps polling after Fcitx disconnects, and retries pending local text with backoff capped at 60 s.
- The sync worker serialises upload then pull; it checks for a newly arrived local change before applying remote content. `SyncState.applyRemoteIfCurrent` performs the pending/generation check, clipboard write and baseline commit atomically.

## Review follow-up

Independent review of the branch found five Important issues; fixes are in commit
`3866752`:

1. Remote apply is now guarded by `SyncState.applyRemoteIfCurrent`, which runs the
   clipboard write under the state monitor and commits only when the write succeeds.
2. URI-like local text no longer enters a file-upload path that could block pulls forever;
   Phase 1 text push always sends text, so the uploaded baseline hash is always correct.
3. Sync-relevant preference changes now restart the worker, a config generation counter
   rejects stale in-flight cycle mutations, and a cycle mutex prevents overlapping cycles.
4. Existing corrupted server history is documented and has a reproduction probe; the
   plugin logs a warning when it encounters the broken profile.
5. Echo suppression is separated from the upload baseline, and the echo expectation is
   bounded by a 2 s TTL. A delayed echo arriving after a newer local copy cannot replace
   that pending copy; a genuine copy of the same text after the TTL is accepted. This
   trades away re-copying the exact remote text within 2 s (the server already has that
   text, so the cost is only that the duplicate is not re-uploaded).

## Not yet verified on an Android device

The host has no connected adb device, and the Android emulator cannot boot because
hardware acceleration is unavailable (`x86_64 emulation currently requires hardware
acceleration`; an ARM64 system image is rejected on the x86_64 host). Device-level
verification still needs one of:

```powershell
# Elevated PowerShell, then reboot
Enable-WindowsOptionalFeature -Online -FeatureName HypervisorPlatform -All
```

or a physical device with USB debugging.

Manual on-device checklist once a device is available:

- [ ] Install the test-signed Fcitx5 and plugin; enable the plugin.
- [ ] On a fresh server, copy Chinese/emoji text on the phone → verify PC receives the right text; copy the same text again → verify no broken `dataName=null` profile. On an upgraded server, clear the affected server history record first.
- [ ] Copy text on PC → verify phone updates while unlocked and after locking/unlocking.
- [ ] Copy A then B quickly on the phone → verify server ends with B.
- [ ] Disable network while copying, restore network → verify pending text uploads without another copy.
- [ ] Restart/kill Fcitx → verify the plugin reconnects and polling resumes.
- [ ] Configure download directory and copy a file/image on PC → verify a usable content URI is applied.
- [ ] Copy a file/image with `#`, space, and Chinese characters on PC → verify phone downloads and applies a usable URI.
