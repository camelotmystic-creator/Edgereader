package com.example.edgereader

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Client WebSocket cho dịch vụ đọc (Read Aloud) của Microsoft Edge. Không chính thức. */
object EdgeTts {
    private const val TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    private const val CHROMIUM_FULL = "143.0.3650.75"
    private const val CHROMIUM_MAJOR = "143"
    private const val BASE = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1"
    private const val WIN_EPOCH = 11644473600L

    @Volatile
    private var skew = 0L

    private val muid = UUID.randomUUID().toString().replace("-", "").uppercase(Locale.US)

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private fun secMsGec(): String {
        var ticks = System.currentTimeMillis() / 1000 + skew + WIN_EPOCH
        ticks -= ticks % 300
        val input = (ticks * 10_000_000L).toString() + TOKEN
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.US_ASCII))
        return digest.joinToString("") { "%02X".format(it) }
    }

    private fun timestamp(): String {
        val f = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss", Locale.US)
        f.timeZone = TimeZone.getTimeZone("UTC")
        return f.format(Date()) + " GMT+0000 (Coordinated Universal Time)"
    }

    private fun esc(s: String): String = s
        .filter { !it.isISOControl() || it == '\n' }
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    /** Trả về dữ liệu MP3. Chặn luồng gọi, hãy gọi từ luồng nền. */
    fun synthesize(text: String, voice: String, rate: Int): ByteArray {
        val connId = UUID.randomUUID().toString().replace("-", "")
        val url = "$BASE?TrustedClientToken=$TOKEN&ConnectionId=$connId" +
            "&Sec-MS-GEC=${secMsGec()}&Sec-MS-GEC-Version=1-$CHROMIUM_FULL"
        val request = Request.Builder()
            .url(url)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                    "Chrome/$CHROMIUM_MAJOR.0.0.0 Safari/537.36 Edg/$CHROMIUM_MAJOR.0.0.0"
            )
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Cookie", "muid=$muid;")
            .build()

        val out = ByteArrayOutputStream()
        val latch = CountDownLatch(1)
        val finished = AtomicBoolean(false)
        val error = AtomicReference<Throwable?>(null)
        val rateStr = (if (rate >= 0) "+" else "") + rate + "%"

        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val ts = timestamp()
                webSocket.send(
                    "X-Timestamp:$ts\r\nContent-Type:application/json; charset=utf-8\r\nPath:speech.config\r\n\r\n" +
                        "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":" +
                        "{\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"false\"}," +
                        "\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}\r\n"
                )
                val reqId = UUID.randomUUID().toString().replace("-", "")
                webSocket.send(
                    "X-RequestId:$reqId\r\nContent-Type:application/ssml+xml\r\nX-Timestamp:${ts}Z\r\nPath:ssml\r\n\r\n" +
                        "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
                        "<voice name='$voice'><prosody pitch='+0Hz' rate='$rateStr' volume='+0%'>" +
                        esc(text) + "</prosody></voice></speak>"
                )
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.contains("Path:turn.end")) {
                    finished.set(true)
                    webSocket.close(1000, null)
                    latch.countDown()
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val b = bytes.toByteArray()
                if (b.size < 2) return
                val headerLen = ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)
                if (2 + headerLen > b.size) return
                val header = String(b, 2, headerLen, Charsets.UTF_8)
                if (header.contains("Path:audio")) {
                    out.write(b, 2 + headerLen, b.size - 2 - headerLen)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (response != null && response.code == 403) {
                    // Đồng hồ máy lệch so với server: tự điều chỉnh
                    response.header("Date")?.let { d ->
                        try {
                            val f = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
                            val server = f.parse(d)
                            if (server != null) {
                                skew = server.time / 1000 - System.currentTimeMillis() / 1000
                            }
                        } catch (_: Exception) {
                        }
                    }
                }
                error.set(
                    if (response != null) IOException("Edge TTS lỗi HTTP ${response.code}") else t
                )
                latch.countDown()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                latch.countDown()
            }
        })

        try {
            if (!latch.await(40, TimeUnit.SECONDS)) throw IOException("Hết thời gian chờ Edge TTS")
        } finally {
            ws.cancel()
        }
        if (!finished.get()) throw error.get() ?: IOException("Edge TTS bị ngắt kết nối")
        if (out.size() == 0) throw IOException("Edge TTS không trả về âm thanh")
        return out.toByteArray()
    }
}
