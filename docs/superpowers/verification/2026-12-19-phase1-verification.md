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
| `SyncStateTest` | 6 | 0 | 0 |
| **Total** | **15** | **0** | **0** |

Built artifact: `app/build/outputs/apk/debug/app-debug.apk` (debug) and
`app/build/outputs/apk/release/app-release.apk` (5,500,987 bytes at verification time).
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

## Scope review

- Text `size` now uses Kotlin `String.length`, matching server `TextProfile`/`string.Length`.
- File uploads send both the combined profile hash and `transferDataHash`; the server accepted this format in the earlier v3.3.5 probe.
- `SyncProtocol.fileUrl` uses path segments, so `#`, spaces, `?`, and Unicode names are encoded instead of truncated.
- `hasData=true` with empty `dataName` is treated as inline display text, not a file download.
- `MainService` now creates a new scope on `start()`, registers/unregisters the screen receiver in pairs, keeps polling after Fcitx disconnects, and retries pending local text with backoff capped at 60 s.
- The sync worker serialises upload then pull; it checks for a newly arrived local change before applying remote content.

## Not yet verified on an Android device

The host has no connected adb device, and the Android emulator cannot boot because
hardware acceleration is unavailable (`x86_64 emulation currently requires hardware
acceleration`). Device-level verification still needs one of:

```powershell
# Elevated PowerShell, then reboot
Enable-WindowsOptionalFeature -Online -FeatureName HypervisorPlatform -All
```

or a physical device with USB debugging.

Manual on-device checklist once a device is available:

- [ ] Install the test-signed Fcitx5 and plugin; enable the plugin.
- [ ] Copy Chinese/emoji text on the phone → verify PC receives the right text; copy the same text again → verify no broken `dataName=null` profile.
- [ ] Copy text on PC → verify phone updates while unlocked and after locking/unlocking.
- [ ] Copy A then B quickly on the phone → verify server ends with B.
- [ ] Disable network while copying, restore network → verify pending text uploads without another copy.
- [ ] Restart/kill Fcitx → verify the plugin reconnects and polling resumes.
- [ ] Configure download directory and copy a file/image on PC → verify a usable content URI is applied.
- [ ] Copy a file with `#`, space, and Chinese characters → verify upload/download works.
