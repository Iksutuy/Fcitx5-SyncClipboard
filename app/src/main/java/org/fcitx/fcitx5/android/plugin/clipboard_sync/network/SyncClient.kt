package org.fcitx.fcitx5.android.plugin.clipboard_sync.network

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

object SyncClient {
    private const val TAG = "FcitxClipboardSync"
    private const val MAX_ERROR_BODY = 200

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val OCTET_STREAM_TYPE = "application/octet-stream".toMediaType()

    private fun failure(prefix: String, response: Response): IOException {
        val body = response.body?.string()?.trim()?.take(MAX_ERROR_BODY).orEmpty()
        val detail = if (body.isEmpty()) "" else ": $body"
        return IOException("$prefix: HTTP ${response.code} ${response.message}$detail")
    }

    @Throws(IOException::class)
    fun fetchClipboardJson(
        serverUrl: String,
        username: String,
        pass: String,
        etag: String? = null
    ): Pair<ClipboardData?, String?> {
        val jsonUrl = SyncProtocol.jsonUrl(serverUrl)
        val credential = Credentials.basic(username, pass)
        val requestBuilder = Request.Builder()
            .url(jsonUrl)
            .header("Authorization", credential)
            .get()

        if (!etag.isNullOrEmpty()) {
            requestBuilder.header("If-None-Match", etag)
        }

        client.newCall(requestBuilder.build()).execute().use { response ->
            if (response.code == 304) {
                return null to (response.header("ETag") ?: etag)
            }

            if (!response.isSuccessful) {
                val error = failure("[Pull] Failed", response)
                Log.e(TAG, error.message.orEmpty())
                throw error
            }

            val newETag = response.header("ETag")
            val bodyString = response.body?.string().orEmpty()
            try {
                return SyncProtocol.decode(bodyString) to newETag
            } catch (e: Exception) {
                Log.e(TAG, "[Pull] JSON Parse Error", e)
                throw IOException("Failed to parse JSON: ${e.message}", e)
            }
        }
    }

    @Throws(IOException::class)
    fun downloadDetails(
        context: Context,
        serverUrl: String,
        username: String,
        pass: String,
        data: ClipboardData,
        downloadDirUri: Uri? = null
    ): ClipboardData {
        if (!data.hasData || data.dataName.isNullOrEmpty()) {
            return data
        }

        val fileUrl = SyncProtocol.fileUrl(serverUrl, data.dataName)
        val credential = Credentials.basic(username, pass)
        Log.d(TAG, "[Pull] Downloading extra data from $fileUrl")

        val fileReq = Request.Builder()
            .url(fileUrl)
            .header("Authorization", credential)
            .get()
            .build()

        client.newCall(fileReq).execute().use { response ->
            if (!response.isSuccessful) {
                throw failure("Failed to download ${data.dataName}", response)
            }
            val bytes = response.body?.bytes() ?: throw IOException("Empty response for ${data.dataName}")

            if (data.hash.isNotEmpty()) {
                val calculatedHash = if (data.type == "Text") {
                    HashUtils.sha256(bytes)
                } else {
                    HashUtils.calculateFileHash(data.dataName, bytes)
                }
                if (!calculatedHash.equals(data.hash, ignoreCase = true)) {
                    throw IOException(
                        "Hash mismatch for ${data.dataName}: expected ${data.hash}, got $calculatedHash"
                    )
                }
            }

            if (data.type == "Text") {
                return data.copy(text = String(bytes, Charsets.UTF_8))
            }

            if (downloadDirUri == null) {
                Log.w(TAG, "[Pull] No download directory set, skipping ${data.dataName}")
                return data
            }

            val savedUri = saveFile(context, downloadDirUri, data.dataName, bytes)
                ?: throw IOException("Failed to save ${data.dataName} to download directory")
            Log.d(TAG, "[Pull] Updated ClipboardData text to URI: $savedUri")
            return data.copy(text = savedUri.toString())
        }
    }

    private fun saveFile(context: Context, dirUri: Uri, fileName: String, bytes: ByteArray): Uri? {
        try {
            val dir = DocumentFile.fromTreeUri(context, dirUri)
            if (dir != null && dir.isDirectory) {
                val existing = dir.findFile(fileName)
                existing?.delete()

                val newFile = dir.createFile("*/*", fileName)
                if (newFile != null) {
                    context.contentResolver.openOutputStream(newFile.uri)?.use {
                        it.write(bytes)
                    }
                    Log.d(TAG, "[Pull] Saved file to $fileName")
                    return newFile.uri
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "[Pull] Failed to save file", e)
        }
        return null
    }

    @Throws(IOException::class)
    fun putClipboard(
        context: Context,
        serverUrl: String,
        username: String,
        pass: String,
        content: String
    ) {
        val jsonUrl = SyncProtocol.jsonUrl(serverUrl)
        val credential = Credentials.basic(username, pass)

        val uri = if (content.startsWith("content://") || content.startsWith("file://")) {
            Uri.parse(content)
        } else {
            null
        }

        if (uri != null) {
            val fileName = getFileName(context, uri) ?: "unknown_file"
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: throw IOException("Unable to read file $uri")
            Log.d(TAG, "[Push] Uploading file $fileName (${bytes.size} bytes)")

            val fileUrl = SyncProtocol.fileUrl(serverUrl, fileName)
            val fileBody = bytes.toRequestBody(OCTET_STREAM_TYPE)
            val fileReq = Request.Builder()
                .url(fileUrl)
                .header("Authorization", credential)
                .put(fileBody)
                .build()

            client.newCall(fileReq).execute().use { response ->
                if (!response.isSuccessful) {
                    throw failure("File upload failed", response)
                }
            }

            uploadJson(jsonUrl, credential, SyncProtocol.fileData(fileName, bytes))
        } else {
            Log.d(TAG, "[Push] Uploading text (${content.length} chars)")
            uploadJson(jsonUrl, credential, SyncProtocol.textData(content))
        }
    }

    @Throws(IOException::class)
    private fun uploadJson(url: HttpUrl, credential: String, data: ClipboardData) {
        val body = SyncProtocol.encode(data).toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder()
            .url(url)
            .header("Authorization", credential)
            .put(body)
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val error = failure("[Push] Failed", response)
                Log.e(TAG, error.message.orEmpty())
                throw error
            }
            Log.d(TAG, "[Push] Success")
        }
    }

    private fun getFileName(context: Context, uri: Uri): String? {
        var result: String? = null
        if (uri.scheme == "content") {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index != -1) {
                        result = cursor.getString(index)
                    }
                }
            }
        }
        if (result == null) {
            result = uri.path
            val cut = result?.lastIndexOf('/')
            if (cut != null && cut != -1) {
                result = result?.substring(cut + 1)
            }
        }
        return result
    }

    fun testConnection(serverUrl: String, username: String, pass: String): Result<String> {
        return try {
            val jsonUrl = SyncProtocol.jsonUrl(serverUrl)
            Log.d(TAG, "[Test] Testing connection to $jsonUrl")
            val credential = Credentials.basic(username, pass)
            val request = Request.Builder()
                .url(jsonUrl)
                .header("Authorization", credential)
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw failure("[Test] Failed", response)
                }
                SyncProtocol.decode(response.body?.string().orEmpty())
                Log.d(TAG, "[Test] Success")
                Result.success("Connection Successful: ${response.code}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "[Test] Error", e)
            Result.failure(e)
        }
    }
}
