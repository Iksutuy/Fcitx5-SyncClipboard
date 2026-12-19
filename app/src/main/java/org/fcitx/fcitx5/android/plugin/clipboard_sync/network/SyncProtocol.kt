package org.fcitx.fcitx5.android.plugin.clipboard_sync.network

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * Pure SyncClipboard wire-format rules shared by the Android client and JVM tests.
 */
@OptIn(ExperimentalSerializationApi::class)
object SyncProtocol {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        coerceInputValues = true
    }

    fun encode(data: ClipboardData): String = json.encodeToString(data)

    fun decode(body: String): ClipboardData = json.decodeFromString(body.removePrefix("\uFEFF"))

    /**
     * TextProfile on the server uses C# string.Length (UTF-16 code units) for Size.
     * Kotlin String.length has the same semantics; UTF-8 byte counts make non-ASCII text
     * look like it has transfer data when the server rebuilds the profile from history.
     */
    fun textData(text: String): ClipboardData = ClipboardData(
        type = "Text",
        text = text,
        hash = HashUtils.sha256(text),
        hasData = false,
        size = text.length.toLong()
    )

    fun fileData(fileName: String, bytes: ByteArray): ClipboardData {
        val contentHash = HashUtils.sha256(bytes)
        return ClipboardData(
            type = "File",
            text = fileName,
            hash = HashUtils.calculateFileHash(fileName, bytes),
            hasData = true,
            dataName = fileName,
            size = bytes.size.toLong(),
            transferDataHash = contentHash
        )
    }

    fun isInlineText(data: ClipboardData): Boolean = data.type == "Text"

    fun jsonUrl(serverUrl: String): HttpUrl {
        val base = normalizeBase(serverUrl)
        if (base.encodedPath.endsWith("/SyncClipboard.json", ignoreCase = true)) {
            return base
        }
        return base.newBuilder().addPathSegment("SyncClipboard.json").build()
    }

    fun fileUrl(serverUrl: String, fileName: String): HttpUrl {
        val json = jsonUrl(serverUrl)
        val jsonBuilder = json.newBuilder()
        jsonBuilder.removePathSegment(json.pathSize - 1)
        return jsonBuilder
            .addPathSegment("file")
            .addPathSegment(fileName)
            .build()
    }

    private fun normalizeBase(serverUrl: String): HttpUrl {
        val trimmed = serverUrl.trim()
        val withScheme = if (
            trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "http://$trimmed"
        }
        val builder = withScheme.toHttpUrl().newBuilder()
        builder.query(null)
        builder.fragment(null)
        return builder.build()
    }
}
