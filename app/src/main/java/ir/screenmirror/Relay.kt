package ir.screenmirror

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * اتصال دائمی به سرور رله (WebSocket). کارهای آن:
 *  - ثبت این دستگاه با کد ۹ رقمی و دریافت درخواست‌های «می‌خواهم صفحه‌ات را ببینم»
 *  - فرستادن درخواست به دستگاه دیگر
 *  - بعد از قبول شدن، عبور تصویر و صدا به‌صورت یک Session (همان قالب بایتی که در Wi-Fi استفاده می‌شود)
 * هر بار که ارتباط قطع شود، خودش دوباره وصل می‌شود.
 */
class RelayClient(
    private val url: String,
    private val id: String,
    private val key: String,
    private val name: String,
    private val cb: Callback
) {
    interface Callback {
        fun onState(online: Boolean, text: String)
        fun onRequest(from: String, fromName: String)
        fun onCancel(from: String)
        fun onAnswer(ok: Boolean, reason: String)
        fun onIdTaken()
    }

    private val http: OkHttpClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val sched: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val inQ = LinkedBlockingQueue<ByteArray>()
    private val eof = ByteArray(0)

    @Volatile private var ws: WebSocket? = null
    @Volatile private var run = false
    @Volatile private var retry = 0
    @Volatile private var cur: Session? = null

    @Volatile var online = false
        private set

    fun start() {
        run = true
        connect()
    }

    fun stop() {
        run = false
        online = false
        val w = ws
        ws = null
        try { w?.send("{\"t\":\"bye\"}") } catch (_: Exception) {}
        try { w?.close(1000, "bye") } catch (_: Exception) {}
        cur?.closed = true
        inQ.offer(eof)
        try { sched.shutdownNow() } catch (_: Exception) {}
        try { http.dispatcher.executorService.shutdown() } catch (_: Exception) {}
    }

    private fun connect() {
        if (!run) return
        try {
            cb.onState(false, "در حال اتصال به سرور…")
            val rq = Request.Builder().url(url).build()
            ws = http.newWebSocket(rq, Listener())
        } catch (_: Exception) {
            cb.onState(false, "آدرس سرور نامعتبر است")
        }
    }

    private fun scheduleRetry() {
        if (!run) return
        val d = minOf(30, 3 + retry * 3).toLong()
        retry++
        try { sched.schedule(Runnable { connect() }, d, TimeUnit.SECONDS) } catch (_: Exception) {}
    }

    private fun lost(w: WebSocket, text: String) {
        if (!run) return
        val now = ws
        if (now != null && w !== now) return
        online = false
        ws = null
        cur?.closed = true
        inQ.offer(eof)
        cb.onState(false, text)
        scheduleRetry()
    }

    private fun handle(text: String) {
        val m = try { JSONObject(text) } catch (_: Exception) { return }
        when (m.optString("t")) {
            "ready" -> { online = true; retry = 0; cb.onState(true, "به سرور وصل است") }
            "taken" -> cb.onIdTaken()
            "req" -> cb.onRequest(m.optString("from"), m.optString("name"))
            "cancel" -> cb.onCancel(m.optString("from"))
            "acc" -> cb.onAnswer(true, "")
            "rej" -> cb.onAnswer(false, m.optString("r"))
            "err" -> cb.onAnswer(false, m.optString("r", "err"))
            "bye" -> { cur?.closed = true; inQ.offer(eof) }
        }
    }

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            val j = JSONObject()
            j.put("t", "hello"); j.put("id", id); j.put("key", key); j.put("name", name)
            webSocket.send(j.toString())
        }

        override fun onMessage(webSocket: WebSocket, text: String) { handle(text) }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (bytes.size > 0) inQ.offer(bytes.toByteArray())
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            try { webSocket.close(1000, null) } catch (_: Exception) {}
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            lost(webSocket, "ارتباط با سرور بسته شد")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            lost(webSocket, "اتصال به سرور برقرار نشد")
        }
    }

    // ---------- پیام‌های کنترلی ----------
    private fun send(j: JSONObject): Boolean = try { ws?.send(j.toString()) ?: false } catch (_: Exception) { false }

    /** بیننده: درخواست دیدن صفحه و شنیدن صدای دستگاه «to». */
    fun request(to: String): Boolean {
        inQ.clear()
        return send(JSONObject().put("t", "req").put("to", to))
    }

    fun cancel(to: String) { send(JSONObject().put("t", "cancel").put("to", to)) }

    /** فرستنده: کاربر رد کرد (یا مشغول است). */
    fun reject(to: String, why: String) { send(JSONObject().put("t", "rej").put("to", to).put("r", why)) }

    /** فرستنده: کاربر قبول کرد و ضبط صفحه آماده است؛ از این لحظه می‌توان داده فرستاد. */
    fun accept(to: String): Session {
        inQ.clear()
        val s = newSession()
        cur = s
        send(JSONObject().put("t", "acc").put("to", to))
        return s
    }

    /** بیننده: بعد از رسیدن «قبول» از طرف مقابل. */
    fun session(): Session {
        val s = newSession()
        cur = s
        return s
    }

    private fun newSession(): Session {
        val din = DataInputStream(BufferedInputStream(QIn(), 65536))
        val dout = DataOutputStream(WOut())
        return Session(din, dout, true, { endSession() }, { try { ws?.queueSize() ?: 0L } catch (_: Exception) { 0L } })
    }

    private fun endSession() {
        send(JSONObject().put("t", "bye"))
        inQ.offer(eof)
    }

    // ---------- تبدیل پیام‌های WebSocket به جریان بایت ----------
    private fun nextChunk(): ByteArray? {
        while (true) {
            val n = inQ.poll(500, TimeUnit.MILLISECONDS)
            if (n != null) return n
            if (!run) return null
        }
    }

    private inner class QIn : InputStream() {
        private var chunk: ByteArray = ByteArray(0)
        private var pos = 0
        private var done = false

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n <= 0) -1 else (one[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (done) return -1
            if (len == 0) return 0
            if (pos >= chunk.size) {
                val n = nextChunk()
                if (n == null || n === eof) { done = true; return -1 }
                chunk = n
                pos = 0
            }
            val k = minOf(len, chunk.size - pos)
            System.arraycopy(chunk, pos, b, off, k)
            pos += k
            return k
        }
    }

    /** هر flush() یک پیام باینری کامل می‌فرستد (نویسنده بعد از هر فریم flush می‌کند). */
    private inner class WOut : OutputStream() {
        private val buf = ByteArrayOutputStream(65536)

        override fun write(b: Int) { buf.write(b) }
        override fun write(b: ByteArray, off: Int, len: Int) { buf.write(b, off, len) }

        override fun flush() {
            if (buf.size() == 0) return
            val arr = buf.toByteArray()
            buf.reset()
            val w = ws ?: throw IOException("closed")
            if (!w.send(arr.toByteString(0, arr.size))) throw IOException("send failed")
        }
    }
}
