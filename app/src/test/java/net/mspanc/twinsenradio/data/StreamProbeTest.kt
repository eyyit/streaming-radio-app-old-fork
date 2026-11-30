package net.mspanc.twinsenradio.data

import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class StreamProbeTest {
    private class Connection(
        private val mime: String?,
        bytes: ByteArray,
        private val status: Int = 200
    ) : HttpURLConnection(URL("https://radio.test/live")) {
        var disconnected = false
        var closed = false
        val body = object : ByteArrayInputStream(bytes) {
            // Exercise prefixes split across individual socket reads.
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, minOf(len, 1))
            override fun close() { closed = true; super.close() }
        }
        override fun connect() = Unit
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getContentType() = mime
        override fun getInputStream() = body
        override fun getHeaderField(name: String?): String? = null
    }

    private fun probe(connection: Connection): StreamProbe.Report = runBlocking {
        StreamProbe.check("https://radio.test/live") { connection }
    }

    @Test fun rejectsDeclaredHtmlAndJson() {
        listOf("text/html; charset=UTF-8", "TEXT/HTML", "application/xhtml+xml",
            "application/json", "text/json", "application/problem+json").forEach { mime ->
            val connection = Connection(mime, byteArrayOf(1, 2, 3))
            assertEquals(mime, StreamProbe.Result.FAILED, probe(connection).result)
            assertTrue(connection.disconnected)
        }
    }

    @Test fun rejectsSniffedPagesEvenWithAudioMimeAndFragmentedReads() {
        listOf("\uFEFF \r\n<HTML>error", "\n<!DOCTYPE html>", " \t{\"error\":\"denied\"}")
            .forEach { body ->
                val connection = Connection("audio/mpeg", body.toByteArray())
                assertEquals(body, StreamProbe.Result.FAILED, probe(connection).result)
                assertTrue(connection.closed)
                assertTrue(connection.disconnected)
            }
    }

    @Test fun acceptsAudioUnknownBinaryAndHls() {
        listOf(
            "audio/mpeg" to byteArrayOf(0xff.toByte(), 0xfb.toByte(), 0, 0),
            "application/octet-stream" to "fLaC".toByteArray(),
            "application/vnd.apple.mpegurl" to "#EXTM3U\n#EXTINF:5,\na.ts\n".toByteArray(),
            "text/plain" to "#EXTM3U\nhttps://radio.test/live\n".toByteArray()
        ).forEach { (mime, bytes) ->
            val connection = Connection(mime, bytes)
            assertEquals(mime, StreamProbe.Result.OK, probe(connection).result)
            assertTrue(connection.closed)
            assertTrue(connection.disconnected)
        }
    }

    @Test fun preservesHttpErrorsEmptyBodyAndReadBound() {
        assertEquals(StreamProbe.Result.HTTP_ERROR,
            probe(Connection("audio/mpeg", byteArrayOf(1), 403)).result)
        assertEquals(StreamProbe.Result.FAILED,
            probe(Connection(null, byteArrayOf())).result)
        val connection = Connection(null, ByteArray(2048) { 0x55 })
        assertEquals(StreamProbe.Result.OK, probe(connection).result)
        assertEquals(1024, connection.body.available())
    }
}
