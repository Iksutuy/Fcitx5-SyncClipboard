# Fcitx5-SyncClipboard Phase 1 Reliability Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Fix the reproduced protocol, lifecycle, and retry bugs in the Fcitx5-SyncClipboard Android plugin while preserving its Fcitx keyboard integration.

**Architecture:** Move protocol rules (text size/hash, file hash, URL encoding) into a pure Kotlin `SyncProtocol` object, add a pure `SyncState` decision object, then make `MainService` a single-worker sync loop that serializes uploads/pulls, retries pending local text, and recreates its coroutine scope on every start. The network client becomes strict (throws on HTTP/hash failure) so the worker can retry.

**Tech Stack:** Kotlin, Android Gradle Plugin 8.2.0, Gradle 8.13, OkHttp 4.12.0, kotlinx-serialization-json 1.6.0, JUnit 4.13.2, Fcitx5 Android plugin AIDL.

**Spec:** `D:\Project\_research\fix-design.md`

## Global Constraints

- `minSdk = 24`, `compileSdk = 34`, `targetSdk = 34`; do not change package/application id `org.fcitx.fcitx5.android.plugin.clipboard_sync`.
- No new runtime dependencies; JUnit 4 is already on `testImplementation`.
- Server remains unmodified; target server is SyncClipboard v3.3.5.
- Fcitx5 AIDL files and plugin manifest permissions stay unchanged.
- Kotlin/Java target stays 1.8.
- New local text must never be overwritten by a concurrent remote pull.
- No test may depend on a live network or Android device; live-server probes are separate verification scripts.

## Review Focus

1. Text containing Chinese/emoji: `size` must be UTF-16 character count, not UTF-8 byte count; second upload must keep `hasData=false`.
2. Server response `hasData=true` with `dataName=null`: text must still be applied, never downloaded as a file.
3. Fcitx rebind after `stop()`: a new active scope and worker must exist; no reuse of a cancelled scope.
4. Network failure during upload: the latest local text must survive and be retried, with exponential backoff capped at 60 s.
5. File names containing `#`, spaces, `?`, or Unicode: URLs must be built with path segments, not string concatenation.

---

### Task 1: Pure protocol layer and model field

**Files:**
- Create: `app/src/main/java/org/fcitx/fcitx5/android/plugin/clipboard_sync/network/SyncProtocol.kt`
- Modify: `app/src/main/java/org/fcitx/fcitx5/android/plugin/clipboard_sync/network/Models.kt`
- Test: `app/src/test/java/org/fcitx/fcitx5/android/plugin/clipboard_sync/network/SyncProtocolTest.kt`

**Interfaces:**
- Consumes: existing `ClipboardData` model, `HashUtils`.
- Produces:
  - `object SyncProtocol`
  - `fun encode(data: ClipboardData): String`
  - `fun decode(body: String): ClipboardData`
  - `fun textData(text: String): ClipboardData`
  - `fun fileData(fileName: String, bytes: ByteArray): ClipboardData`
  - `fun jsonUrl(serverUrl: String): HttpUrl`
  - `fun fileUrl(serverUrl: String, fileName: String): HttpUrl`
  - `ClipboardData.transferDataHash: String?`

- [ ] **Step 1: Write the failing protocol tests**

```kotlin
package org.fcitx.fcitx5.android.plugin.clipboard_sync.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncProtocolTest {
    @Test
    fun textSizeUsesCharactersNotUtf8Bytes() {
        val text = "中文剪贴板测试🙂"
        val data = SyncProtocol.textData(text)
        assertEquals(text.length.toLong(), data.size)
        assertTrue(data.size < text.toByteArray(Charsets.UTF_8).size.toLong())
        assertEquals("Text", data.type)
        assertEquals(false, data.hasData)
    }

    @Test
    fun textHashMatchesServerSha256() {
        val text = "plugin short text 你好🙂"
        assertEquals(
            "6815E9BDBCC493F2D7AD271474FE2F17932D32C3A7E852931A58D8949BEDCEB6",
            SyncProtocol.textData(text).hash
        )
    }

    @Test
    fun fileDataProvidesCombinedProfileHashAndTransferHash() {
        val bytes = "file content from plugin\n".toByteArray(Charsets.UTF_8)
        val data = SyncProtocol.fileData("note.txt", bytes)
        assertEquals("File", data.type)
        assertEquals("note.txt", data.dataName)
        assertEquals(true, data.hasData)
        assertEquals(bytes.size.toLong(), data.size)
        assertEquals("83A6F5F7D48C3D1046D7D5C26DE2629BB76DDDAF2DC0E435E59C350A6A0336C1", data.transferDataHash)
        assertEquals("626249690BD711073BE8204D6864F5107CD773586FB7AF5B78E84262E662F641", data.hash)
    }

    @Test
    fun fileUrlEncodesSegmentCharacters() {
        assertEquals(
            "http://host/base/file/a%23b%20c%3F.txt",
            SyncProtocol.fileUrl("http://host/base", "a#b c?.txt").toString()
        )
        assertEquals(
            "https://host/clipboard/file/%E4%B8%AD%E6%96%87.txt",
            SyncProtocol.fileUrl("https://host/clipboard/", "中文.txt").toString()
        )
    }

    @Test
    fun decodeTreatsNullDataNameAsEmptyAndIgnoresUnknownFields() {
        val body = """{"type":"Text","hash":"H","text":"中文","hasData":true,"dataName":null,"size":2,"syncedAt":"2026-12-19T00:00:00Z"}"""
        val data = SyncProtocol.decode(body)
        assertEquals("", data.dataName)
        assertEquals("中文", data.text)
        assertTrue(data.hasData)
    }

    @Test
    fun encodeOmitsNullTransferDataHash() {
        val encoded = SyncProtocol.encode(SyncProtocol.textData("x"))
        assertTrue(!encoded.contains("transferDataHash"))
    }
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run (in `D:\Project\Fcitx5-SyncClipboard`):
```powershell
$env:JAVA_HOME='D:\Tools\jdk-21'; $env:ANDROID_HOME='D:\Android\Sdk'
.\gradlew.bat testDebugUnitTest --no-daemon --console=plain
```
Expected: compilation failure because `SyncProtocol` and `transferDataHash` do not exist.

- [ ] **Step 3: Implement `SyncProtocol` and add the optional field**

Add to `ClipboardData`:
```kotlin
@SerialName("transferDataHash")
val transferDataHash: String? = null
```
Keep `@Serializable`, `@JsonNames`, and defaults unchanged.

Implement `SyncProtocol` with the same `Json` options currently used in `SyncClient` (`ignoreUnknownKeys`, `encodeDefaults`, `explicitNulls = false`, `coerceInputValues = true`), and:
- `textData`: `size = text.length.toLong()`, `hash = HashUtils.sha256(text)`, `hasData = false`.
- `fileData`: `hash = HashUtils.calculateFileHash(fileName, bytes)`, `transferDataHash = HashUtils.sha256(bytes)`, `size = bytes.size.toLong()`, `type = "File"`, `text = fileName`, `dataName = fileName`, `hasData = true`.
- URL helpers: prepend `http://` when missing, clear query/fragment, use `toHttpUrl()`, preserve the server path prefix, use `addPathSegment("SyncClipboard.json")` / `addPathSegment("file")` / `addPathSegment(fileName)`. If the URL already ends with `/SyncClipboard.json`, do not append it twice.

- [ ] **Step 4: Run tests to verify they pass**

Run the same Gradle test command. Expected: `BUILD SUCCESSFUL`, all `SyncProtocolTest` tests green.

- [ ] **Step 5: Commit**

```powershell
git add app/src/main/java/org/fcitx/fcitx5/android/plugin/clipboard_sync/network/SyncProtocol.kt app/src/main/java/org/fcitx/fcitx5/android/plugin/clipboard_sync/network/Models.kt app/src/test/java/org/fcitx/fcitx5/android/plugin/clipboard_sync/network/SyncProtocolTest.kt
git commit -m "fix: extract SyncClipboard protocol helpers"
```

---

### Task 2: Pure sync state and retry policy

**Files:**
- Create: `app/src/main/java/org/fcitx/fcitx5/android/plugin/clipboard_sync/SyncState.kt`
- Test: `app/src/test/java/org/fcitx/fcitx5/android/plugin/clipboard_sync/SyncStateTest.kt`

**Interfaces:**
- Produces:
  - `class SyncState`
  - `@Synchronized fun onLocalText(text: String): Boolean`
  - `@Synchronized fun pendingForUpload(): String?`
  - `@Synchronized fun uploadSucceeded(sent: String, hash: String)`
  - `@Synchronized fun remoteApplied(text: String, hash: String, etag: String?)`
  - `@Synchronized fun remoteSkipped(hash: String, etag: String?)`
  - `@Synchronized fun remoteUnchanged(etag: String?)`
  - `@Synchronized fun shouldSkipDownload(hash: String): Boolean`
  - `@Synchronized fun remoteText(): String?`
  - `@Synchronized fun lastEtag(): String?`
  - `@Synchronized fun canPull(): Boolean`
  - `@Synchronized fun invalidateRemote(clearLastText: Boolean = false)`
  - `@Synchronized fun noteSuccess()`
  - `@Synchronized fun noteFailure()`
  - `@Synchronized fun retryDelayMs(baseIntervalMs: Long): Long`

- [ ] **Step 1: Write failing state tests**

```kotlin
package org.fcitx.fcitx5.android.plugin.clipboard_sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncStateTest {
    @Test
    fun ignoresEchoOfAppliedRemoteText() {
        val state = SyncState()
        state.remoteApplied("remote", "H1", "etag")
        assertFalse(state.onLocalText("remote"))
        assertEquals(null, state.pendingForUpload())
    }

    @Test
    fun latestLocalTextReplacesOlderPendingText() {
        val state = SyncState()
        assertTrue(state.onLocalText("A"))
        assertTrue(state.onLocalText("B"))
        assertEquals("B", state.pendingForUpload())
        assertFalse(state.canPull())
    }

    @Test
    fun uploadSuccessClearsOnlyMatchingPendingText() {
        val state = SyncState()
        state.onLocalText("A")
        state.onLocalText("B")
        state.uploadSucceeded("A", "HASH_A")
        assertEquals("B", state.pendingForUpload())
        state.uploadSucceeded("B", "HASH_B")
        assertEquals(null, state.pendingForUpload())
        assertTrue(state.canPull())
        assertEquals("B", state.remoteText())
    }

    @Test
    fun retryDelayGrowsAndCapsAtSixtySeconds() {
        val state = SyncState()
        assertEquals(3000L, state.retryDelayMs(3000L))
        state.noteFailure()
        assertEquals(6000L, state.retryDelayMs(3000L))
        state.noteFailure()
        assertEquals(12000L, state.retryDelayMs(3000L))
        repeat(10) { state.noteFailure() }
        assertEquals(60000L, state.retryDelayMs(3000L))
        state.noteSuccess()
        assertEquals(3000L, state.retryDelayMs(3000L))
    }

    @Test
    fun invalidateRemoteForcesNextDownloadButKeepsPendingUpload() {
        val state = SyncState()
        state.remoteApplied("remote", "H1", "etag")
        state.onLocalText("local")
        state.invalidateRemote()
        assertFalse(state.shouldSkipDownload("H1"))
        assertEquals(null, state.lastEtag())
        assertEquals("local", state.pendingForUpload())
        assertEquals("remote", state.remoteText())
    }
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run Gradle test command. Expected: compilation failure because `SyncState` does not exist.

- [ ] **Step 3: Implement `SyncState`**

Use private fields and synchronized methods:
- `pendingUpload`, `lastRemoteText`, `lastRemoteHash`, `lastETag`, `consecutiveFailures`.
- `onLocalText`: ignore only when text equals `lastRemoteText`; otherwise replace pending and return true.
- `uploadSucceeded(sent, hash)`: clear pending only if it still equals `sent`; set `lastRemoteText = sent`, `lastRemoteHash = hash`, `lastETag = null`.
- `remoteApplied`: set remote text, hash (if non-empty), ETag.
- `remoteSkipped`: set hash/ETag, don't touch remote text.
- `remoteUnchanged`: only set ETag.
- `shouldSkipDownload`: hash non-empty and equals `lastRemoteHash`.
- `retryDelayMs`: no failures → base; otherwise `base * 2^failures`, capped at 60_000, with shift capped to avoid overflow.
- `invalidateRemote`: clear hash/ETag; optionally clear `lastRemoteText`.
- `noteFailure`/`noteSuccess`: manage failure count.

- [ ] **Step 4: Run tests to verify they pass**

Run Gradle test command. Expected: both `SyncProtocolTest` and `SyncStateTest` green.

- [ ] **Step 5: Commit**

```powershell
git add app/src/main/java/org/fcitx/fcitx5/android/plugin/clipboard_sync/SyncState.kt app/src/test/java/org/fcitx/fcitx5/android/plugin/clipboard_sync/SyncStateTest.kt
git commit -m "fix: add serialized sync state and retry policy"
```

---

### Task 3: Strict network client

**Files:**
- Modify: `app/src/main/java/org/fcitx/fcitx5/android/plugin/clipboard_sync/network/SyncClient.kt`

**Interfaces:**
- Consumes: `SyncProtocol` from Task 1.
- Produces: existing public methods with strict failure behavior:
  - `fetchClipboardJson(...)`: still `Pair<ClipboardData?, String?>`, but throws `IOException` on non-2xx or parse failure.
  - `downloadDetails(...)`: throws `IOException` on HTTP/hash/file failure; returns data for text/inline dataName-null without file download.
  - `putClipboard(...)`: throws `IOException` on any upload failure.
  - `testConnection(...)`: returns `Result<String>`; uses parsed JSON URL and strict GET.

- [ ] **Step 1: Write a failing test for URL usage through the client**

Add to `SyncProtocolTest`:
```kotlin
@Test
fun jsonUrlDoesNotDuplicateSyncClipboardJson() {
    assertEquals(
        "http://host/base/SyncClipboard.json",
        SyncProtocol.jsonUrl("http://host/base/SyncClipboard.json").toString()
    )
    assertEquals(
        "http://host/base/SyncClipboard.json",
        SyncProtocol.jsonUrl("http://host/base/").toString()
    )
}
```
Run Gradle tests to see the expected implementation gap if not already covered by Task 1; otherwise this test is the guard for the client refactor.

- [ ] **Step 2: Refactor `SyncClient`**

- Delete its local `Json` object and `getBaseAndJsonUrl`/`resolveUrl`; use `SyncProtocol.encode`, `decode`, `jsonUrl`, `fileUrl`, `textData`, `fileData`.
- `fetchClipboardJson`: remove BOM before decode; on non-2xx read body and throw `IOException("HTTP ${response.code}: ...")`.
- `downloadDetails`:
  - return immediately when `!data.hasData || data.dataName.isNullOrEmpty()`;
  - use `SyncProtocol.fileUrl(serverUrl, data.dataName)`;
  - if hash verification fails, throw `IOException` instead of only logging;
  - for text, use downloaded bytes as UTF-8 text; for non-text, require a saved URI and log when no download directory is set.
- `putClipboard`: remove the outer swallowing `try/catch`; use `SyncProtocol.fileData`/`textData`; upload file and JSON; let `uploadJson` throw on non-2xx.
- `uploadJson`: include response body summary in the thrown `IOException`.
- `testConnection`: check the JSON URL and parse the returned JSON with `SyncProtocol.decode`; return failure for non-2xx or malformed JSON.
- Remove the unused `getClipboard` legacy method and unused imports.

- [ ] **Step 3: Run unit tests**

Run Gradle test command. Expected: all unit tests pass. The client is Android-dependent (`Context`/`Uri`), so JVM tests only cover its pure helpers.

- [ ] **Step 4: Build debug APK**

```powershell
.\gradlew.bat assembleDebug --no-daemon --console=plain
```
Expected: `BUILD SUCCESSFUL`, APK at `app/build/outputs/apk/debug/app-debug.apk`.

- [ ] **Step 5: Commit**

```powershell
git add app/src/main/java/org/fcitx/fcitx5/android/plugin/clipboard_sync/network/SyncClient.kt app/src/test/java/org/fcitx/fcitx5/android/plugin/clipboard_sync/network/SyncProtocolTest.kt
git commit -m "fix: make sync client strict and URL-safe"
```

---

### Task 4: MainService lifecycle, worker, retry, and background preference

**Files:**
- Modify: `app/src/main/java/org/fcitx/fcitx5/android/plugin/clipboard_sync/MainService.kt`
- Modify: `app/src/main/res/xml/preferences.xml`
- Modify: `app/src/main/res/values/strings.xml`

**Interfaces:**
- Consumes: `SyncProtocol`, `SyncState`, strict `SyncClient`.
- Produces: no external API changes; service handles Fcitx binding, transformer registration, worker, retry, and preference changes.

- [ ] **Step 1: Write failing tests where state is involved**

The pure behavior is already covered by `SyncStateTest`. Add one more test for failure then success:
```kotlin
@Test
fun failureThenSuccessResetsBackoff() {
    val state = SyncState()
    state.noteFailure()
    state.noteFailure()
    assertEquals(12000L, state.retryDelayMs(3000L))
    state.noteSuccess()
    assertEquals(3000L, state.retryDelayMs(3000L))
    assertTrue(state.canPull())
}
```
Run Gradle tests and confirm it passes against the Task 2 implementation (this is a regression guard for the service's retry wiring).

- [ ] **Step 2: Rewrite `MainService` around one worker**

Key structure:
```kotlin
private var scope: CoroutineScope? = null
private var syncJob: Job? = null
private var connection: FcitxRemoteConnection? = null
private var receiverRegistered = false
private val state = SyncState()
private val wakeSignal = Channel<Unit>(Channel.CONFLATED)
private val transformer = object : IClipboardEntryTransformer.Stub() {
    override fun getPriority() = 100
    override fun getDescription() = "SyncClipboard"
    override fun transform(text: String): String {
        if (state.onLocalText(text)) wakeSignal.trySend(Unit)
        return text
    }
}
```
Implement:
- `onCreate`: initialize `prefs`; do not register screen receiver here.
- `start`: create a fresh active scope if null/cancelled; register receiver if not registered; register preference listener; bind Fcitx if not bound; start worker if allowed.
- `stop`: stop worker; cancel and null scope; unregister receiver/preferences; unregister transformer; unbind; null connection.
- `onDisconnect`: do not cancel the worker; null/close the dead connection and schedule a rebind after 5 s.
- `onConnected`: register transformer; start worker.
- Worker: one `syncJob`; loop checks `canSyncNow()`, performs upload-first then pull, uses `state` pending/backoff, waits on `wakeSignal` with `withTimeoutOrNull(interval)`, and exits when cancelled.
- `runSyncCycle`:
  - if URL blank return true;
  - if pending exists: upload it, call `state.uploadSucceeded(pending, HashUtils.sha256(pending))`; on failure return false;
  - if no pending: fetch JSON with ETag; on 304/unchanged call `state.remoteUnchanged`/`state.noteSuccess`; if remote hash unchanged call `state.remoteSkipped`;
  - text or `hasData=false` inline: apply to clipboard (if changed and no pending), call `state.remoteApplied`;
  - non-text: if no download dir, log and `state.remoteSkipped` without writing an invalid URI; otherwise download, require saved content URI, apply, then `remoteApplied`.
  - Check `state.pendingForUpload() == null` immediately before applying remote content; if a local copy arrived during the network request, skip applying.
- Preferences:
  - add `background_sync` `SwitchPreferenceCompat` default `true` with string resources;
  - `canSyncNow = quick_sync && (background_sync || powerManager.isInteractive)`;
  - screen off stops worker only when `background_sync` is false; screen on restarts it;
  - on server/account/download path changes, `state.invalidateRemote(...)`, restart/wake worker;
  - on `quick_sync`/`sync_interval`/`background_sync` changes, restart worker.
- Clipboard helpers stay as `setPrimaryClip` on main thread.
- `onDestroy`/`stop` defensive cleanup; no double unregister/unbind failures.

- [ ] **Step 3: Build and run tests**

```powershell
.\gradlew.bat testDebugUnitTest assembleDebug --no-daemon --console=plain
```
Expected: tests pass and APK builds. Fix compile errors before proceeding.

- [ ] **Step 4: Manual code review of lifecycle invariants**

Confirm:
- a second `start()` does not create two scopes/workers;
- `stop()` can be followed by `start()` and worker launches on the new scope;
- receiver registration matches unregistration;
- worker never applies remote while pending;
- no internal exception is swallowed in `SyncClient`.

- [ ] **Step 5: Commit**

```powershell
git add app/src/main/java/org/fcitx/fcitx5/android/plugin/clipboard_sync/MainService.kt app/src/main/res/xml/preferences.xml app/src/main/res/values/strings.xml app/src/test/java/org/fcitx/fcitx5/android/plugin/clipboard_sync/SyncStateTest.kt
git commit -m "fix: restore sync worker lifecycle and retry pending uploads"
```

---

### Task 5: Integration verification and documentation

**Files:**
- Create: `docs/superpowers/verification/2026-12-19-phase1-verification.md`
- Modify: `README.md` (short section about reliability/background pref and server compatibility)
- Modify: `D:\Project\_research\repro_nonoascii_size.mjs` only if needed to use corrected size

- [ ] **Step 1: Run local protocol probe against a fresh v3.3.5 server**

Start a clean server with `SYNCCLIPBOARD_USERNAME=test`, `SYNCCLIPBOARD_PASSWORD=test`, `Kestrel__Endpoints__http__Url=http://127.0.0.1:5034`, run `repro_nonoascii_size.mjs`, then verify the plugin-style size uses `text.length` and two consecutive uploads keep `hasData=false`.

- [ ] **Step 2: Run Gradle unit tests and build**

Run `testDebugUnitTest` and `assembleDebug`; capture the exact commands and results in the verification doc.

- [ ] **Step 3: Update README**

Document:
- plugin v0.1.3 compatibility with server 3.3.5;
- `background_sync` switch and battery/Doze caveat;
- no outbound image/file support in Phase 1;
- how to view logs and test connection.

- [ ] **Step 4: Commit**

```powershell
git add docs/superpowers/verification/2026-12-19-phase1-verification.md README.md
git commit -m "docs: record Phase 1 verification and limitations"
```

---

### Task 6: Test-signed distribution artifacts

**Files:**
- Create outside the plugin repo: `D:\Project\signing\syncclipboard-test.jks` (do not commit)
- Create: `D:\Project\dist\README.txt`, test-signed APKs
- Modify: none in plugin repo unless README needs installation notes

**Steps:**
- [ ] Generate a dedicated test keystore (RSA 2048, validity 10000 days) and record its alias/passwords in `D:\Project\signing\README.txt`.
- [ ] Build plugin APK, then `zipalign` + `apksigner sign` with the test keystore.
- [ ] Download the latest Fcitx5 re-signed `arm64-v8a` and `x86_64` APKs, then re-sign both with the same test keystore.
- [ ] Verify both APKs have the same certificate SHA-256 (`apksigner verify --print-certs`).
- [ ] Write `D:\Project\dist\README.txt` with uninstall/install commands and the warning that replacing the signature loses Fcitx5 data.
- [ ] Commit plugin code/docs only; never commit the keystore or passwords.

---

## Self-Review Notes

- Spec coverage: protocol bug (Task 1/3), lifecycle bug (Task 4), retry/serialization (Task 2/4), file URL and dataName fallback (Task 1/3/4), screen-off behavior (Task 4), tests/build (Task 5), signing (Task 6).
- Not covered by this plan: foreground service/Doze deep sleep, outbound image/file upload, SignalR real-time, server changes. These are explicitly Phase 2.
- Testability risk: `MainService` is Android-specific; only its pure state/protocol logic has JVM tests. Lifecycle is verified by code review and will need an on-device checklist after a device or accelerated emulator is available.
