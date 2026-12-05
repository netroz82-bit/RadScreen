package ir.screenmirror

import android.content.Context
import android.os.Build
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/** کانال داده بین فرستنده و بیننده؛ هم سوکت محلی (Wi-Fi) و هم رله‌ی اینترنتی از آن استفاده می‌کنند. */
class Session(
    val input: DataInputStream,
    val output: DataOutputStream,
    val remote: Boolean,
    private val closer: () -> Unit,
    private val backlogFn: () -> Long
) {
    @Volatile var closed = false

    /** حجم داده‌ای که هنوز از گوشی خارج نشده (فقط برای اینترنت معنی دارد). */
    val backlog: Long
        get() = try { backlogFn() } catch (_: Exception) { 0L }

    fun close() {
        closed = true
        try { closer() } catch (_: Exception) {}
    }
}

/** تنظیمات ذخیره‌شده: نام دستگاه، کد ۹ رقمی، کلید مالکیت کد و آدرس سرور اینترنتی. */
object Store {
    /** اگر می‌خواهید آدرس سرور از پیش در برنامه باشد، اینجا بنویسید (مثلاً wss://my-relay.example.com). */
    const val DEFAULT_RELAY = ""

    private fun sp(c: Context) = c.applicationContext.getSharedPreferences("radscreen", Context.MODE_PRIVATE)

    fun name(c: Context): String {
        val s = sp(c).getString("name", null)
        if (s != null && s.isNotBlank()) return s
        val d = (Build.MODEL ?: "Android").replace("|", " ").trim()
        return if (d.isEmpty()) "Android" else d
    }

    fun setName(c: Context, v: String) {
        sp(c).edit().putString("name", v.replace("|", " ").trim().take(30)).apply()
    }

    fun id(c: Context): String {
        val cur = sp(c).getString("id", null)
        if (cur != null && cur.length == 9) return cur
        val n = newId()
        sp(c).edit().putString("id", n).apply()
        return n
    }

    fun key(c: Context): String {
        val cur = sp(c).getString("key", null)
        if (cur != null && cur.length >= 16) return cur
        val n = newKey()
        sp(c).edit().putString("key", n).apply()
        return n
    }

    /** وقتی کد روی سرور برای شخص دیگری ثبت شده باشد (بسیار نادر)، کد و کلید جدید ساخته می‌شود. */
    fun regen(c: Context) {
        sp(c).edit().putString("id", newId()).putString("key", newKey()).apply()
    }

    fun relayRaw(c: Context): String = sp(c).getString("relay", "") ?: ""

    fun setRelay(c: Context, v: String) {
        sp(c).edit().putString("relay", v.trim()).apply()
    }

    /** آدرس نهایی WebSocket یا رشته‌ی خالی اگر سرور تنظیم نشده باشد. */
    fun relayUrl(c: Context): String {
        var u = relayRaw(c).trim()
        if (u.isEmpty()) u = DEFAULT_RELAY
        if (u.isEmpty()) return ""
        return when {
            u.startsWith("ws://") || u.startsWith("wss://") -> u
            u.startsWith("http://") -> "ws://" + u.substring(7)
            u.startsWith("https://") -> "wss://" + u.substring(8)
            else -> "wss://$u"
        }
    }

    fun lastCode(c: Context): String = sp(c).getString("last_code", "") ?: ""

    fun setLastCode(c: Context, v: String) {
        sp(c).edit().putString("last_code", v).apply()
    }

    private fun newId(): String = (100000000..999999999).random().toString()
    private fun newKey(): String = java.util.UUID.randomUUID().toString().replace("-", "")
}

object Net {
    /** آدرس‌های پخش (broadcast) برای پیدا کردن گوشی‌های هم‌شبکه، از جمله گروه Wi-Fi Direct. */
    fun broadcasts(): List<InetAddress> {
        val list = mutableListOf(InetAddress.getByName("255.255.255.255"))
        try {
            val en = NetworkInterface.getNetworkInterfaces()
            if (en != null) for (ni in Collections.list(en)) if (ni.isUp && !ni.isLoopback) for (ia in ni.interfaceAddresses) ia.broadcast?.let { list.add(it) }
        } catch (_: Exception) {}
        // Wi-Fi Direct: تمام آدرس‌های زیرشبکه گروه را هم امتحان می‌کنیم
        val base = P2pState.ownerIp?.substringBeforeLast('.') ?: (if (P2pState.connected) "192.168.49" else null)
        if (base != null) for (x in 1..255) try { list.add(InetAddress.getByName("$base.$x")) } catch (_: Exception) {}
        return list
    }
}

class Peer(val id: String, val name: String, val ip: String, val seen: Long)

/** جست‌وجوی مداوم گوشی‌های اطراف (هم‌شبکه) و گزارش فهرست آن‌ها؛ هر گوشی با نام خودش دیده می‌شود. */
class Scanner(private val myId: String, private val onChange: (List<Peer>) -> Unit) {
    @Volatile private var run = false
    private val found = ConcurrentHashMap<String, Peer>()

    fun start() {
        if (run) return
        run = true
        Thread { loop() }.start()
    }

    fun stop() { run = false }

    private fun loop() {
        var u: DatagramSocket? = null
        try {
            val sock = DatagramSocket()
            u = sock
            sock.broadcast = true
            sock.soTimeout = 400
            val q = "SM_DISCOVER".toByteArray()
            var last = 0L
            var lastSig = "?"
            while (run) {
                val now = System.currentTimeMillis()
                if (now - last > 2000) {
                    last = now
                    for (a in Net.broadcasts()) try { sock.send(DatagramPacket(q, q.size, a, CaptureService.UDP)) } catch (_: Exception) {}
                }
                try {
                    val p = DatagramPacket(ByteArray(256), 256)
                    sock.receive(p)
                    val s = String(p.data, 0, p.length)
                    if (s.startsWith("SM_HERE")) {
                        val parts = s.split("|")
                        val ip = p.address?.hostAddress ?: ""
                        val id = if (parts.size > 2) parts[2] else ip
                        val nm = if (parts.size > 1 && parts[1].isNotBlank()) parts[1] else ip
                        if (id != myId && ip.isNotEmpty()) found[id] = Peer(id, nm, ip, System.currentTimeMillis())
                    }
                } catch (_: SocketTimeoutException) {}
                val t = System.currentTimeMillis()
                for (e in found.entries) if (t - e.value.seen > 7000) found.remove(e.key)
                val list = found.values.sortedBy { it.name }
                val sig = list.joinToString(";") { it.id + "|" + it.name + "|" + it.ip }
                if (sig != lastSig) { lastSig = sig; onChange(list) }
            }
        } catch (_: Exception) {
        } finally {
            try { u?.close() } catch (_: Exception) {}
        }
    }
}
