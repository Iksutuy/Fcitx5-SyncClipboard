package org.fcitx.fcitx5.android.plugin.clipboard_sync.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertFalse(data.hasData)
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
        assertTrue(data.hasData)
        assertEquals(bytes.size.toLong(), data.size)
        assertEquals(
            "83A6F5F7D48C3D1046D7D5C26DE2629BB76DDDAF2DC0E435E59C350A6A0336C1",
            data.transferDataHash
        )
        assertEquals(
            "626249690BD711073BE8204D6864F5107CD773586FB7AF5B78E84262E662F641",
            data.hash
        )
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
        assertFalse(encoded.contains("transferDataHash"))
    }

    @Test
    fun onlyTextProfilesAreInline() {
        assertTrue(SyncProtocol.isInlineText(SyncProtocol.textData("x").copy(hasData = true, dataName = "")))
        assertFalse(SyncProtocol.isInlineText(ClipboardData(type = "File", text = "f", hasData = true, dataName = "f")))
        assertFalse(SyncProtocol.isInlineText(ClipboardData(type = "Image", text = "i", hasData = true, dataName = "i")))
    }

    @Test
    fun decodeCoercesNullSizeToDefault() {
        val body = """{"type":"Text","hash":"H","text":"x","hasData":false,"size":null}"""
        assertEquals(0L, SyncProtocol.decode(body).size)
    }
}
