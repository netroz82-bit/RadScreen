
package ir.screenmirror

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/** درخواستی که از دستگاه مقابل رسیده و منتظر تصمیم کاربر است. */
class Incoming(
    val name: String,
    val id: String,
    val remote: Boolean,
    private val acceptFn: () -> Session?,
    private val rejectFn: () -> Unit
) {
    /** 0 منتظر تصمیم، 1 پذیرفته شد، 2 در حال پخش، 3 پایان */
    @Volatile var state = 0

    fun accept(): Session? = acceptFn()

    fun reject() {
        try {
            rejectFn()
        } catch (_: Exception) {
        }
    }
}

/** وضعیت مشترک بین سرویس پس‌زمینه و صفحه‌ها. */
object Link {
    @Volatile var pending: Incoming? = null
    @Volatile var active: Incoming? = null
    @Volatile var relay: RelayClient? = null
    @Volatile var relayOnline = false
    @Volatile var relayText = ""
    @Volatile var uiVisible = false
    @Volatile var onAnswer: ((Boolean, String) -> Unit)? = null

    fun busy(): Boolean = pending != null || active != null

    /** درخواست تازه رسیده است. */
    fun offer(c: Context, inc: Incoming) {
        val app = c.applicationContext
        pending = inc

        try {
            app.sendBroadcast(
                Intent(CaptureService.ACTION_REQUEST).setPackage(app.packageName)
            )
        } catch (_: Exception) {
        }

        if (!uiVisible) {
            Notifier.request(app, inc)
        }

        Thread {
            try {
                var t = 0
                while (t < 60000 && inc.state == 0) {
                    Thread.sleep(200)
                    t += 200
                }

                if (inc.state == 0) expire(app, inc)

                t = 0
                while (t < 60000 && inc.state == 1) {
                    Thread.sleep(200)
                    t += 200
                }

                if (inc.state == 1) expire(app, inc)
            } catch (_: Exception) {
            }
        }.start()
    }

    fun expire(c: Context, inc: Incoming) {
        if (inc.state == 3) return

        inc.state = 3
        inc.reject()

        if (pending === inc) {
            pending = null
        }

        Notifier.clearRequest(c)
    }

    /** کاربر درخواست را قبول کرده است. */
    fun userAccept(c: Context): Boolean {
        val p = pending ?: return false
        if (p.state != 0) return false

        p.state = 1
        Notifier.clearRequest(c)
        return true
    }

    fun userReject(c: Context) {
        val p = pending

        if (p != null && p.state == 0) {
            p.state = 3
            p.reject()
            pending = null
        }

        Notifier.clearRequest(c)
    }

    /** مجوز ضبط صفحه داده شده است. */
    fun captureGranted(): Boolean {
        val p = pending ?: return false
        if (p.state != 1) return false

        p.state = 2
        active = p
        pending = null
        return true
    }

    fun captureDenied(c: Context) {
        val p = pending

        if (p != null && p.state == 1) {
            p.state = 3
            p.reject()
            pending = null
        }

        Notifier.clearRequest(c)
    }

    fun ended(inc: Incoming) {
        inc.state = 3
        if (active === inc) {
            active = null
        }
    }

    /** بیننده اینترنتی درخواستش را پس گرفته است. */
    fun cancelFrom(c: Context, from: String) {
        val p = pending

        if (p != null && p.remote && p.id == from &&
            p.state != 2 && p.state != 3
        ) {
            p.state = 3
            pending = null
            Notifier.clearRequest(c)
        }
    }
}

object Notifier {
    private const val CH = "radscreen_req"
    private const val NID = 3

    fun request(c: Context, inc: Incoming) {
        try {
            val nm = c.getSystemService(NotificationManager::class.java)

            nm.createNotificationChannel(
                NotificationChannel(
                    CH,
                    "Requests",
                    NotificationManager.IMPORTANCE_HIGH
                )
            )

            fun act(code: Int, a: String): PendingIntent {
                return PendingIntent.getActivity(
                    c,
                    code,
                    Intent(c, MainActivity::class.java)
                        .addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP
                        )
                        .putExtra("act", a),
                    PendingIntent.FLAG_IMMUTABLE or
                        PendingIntent.FLAG_UPDATE_CURRENT
                )
            }

            val rej = PendingIntent.getService(
                c,
                12,
                Intent(c, LinkService::class.java)
                    .setAction(LinkService.ACT_REJECT),
                PendingIntent.FLAG_IMMUTABLE
            )

            val via = if (inc.remote) {
                "از طریق اینترنت"
            } else {
                "از طریق Wi-Fi"
            }

            val n = Notification.Builder(c, CH)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("درخواست مشاهده صفحه")
                .setContentText("«${inc.name}» $via می‌خواهد صفحه و صدای این گوشی را ببیند")
                .setCategory(Notification.CATEGORY_CALL)
                .setAutoCancel(true)
                .setTimeoutAfter(60000)
                .setContentIntent(act(10, "show"))
                .setFullScreenIntent(act(10, "show"), true)
                .addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(
                            c,
                            android.R.drawable.ic_menu_view
                        ),
                        "قبول",
                        act(11, "accept")
                    ).build()
                )
                .addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(
                            c,
                            android.R.drawable.ic_menu_close_clear_cancel
                        ),
                        "رد",
                        rej
                    ).build()
                )
                .build()

            nm.notify(NID, n)
        } catch (_: Exception) {
        }
    }

    fun clearRequest(c: Context) {
        try {
            c.getSystemService(NotificationManager::class.java).cancel(NID)
        } catch (_: Exception) {
        }
    }
}

/**
 * سرویس اتصال پس‌زمینه:
 * Wi-Fi: پاسخ به جست‌وجو و پذیرش درخواست
 * اینترنت: اتصال به سرور رله
 */
class LinkService : Service() {

    companion object {
        const val ACT_STOP = "ir.screenmirror.LINK_STOP"
        const val ACT_REJECT = "ir.screenmirror.LINK_REJECT"
        const val ACT_RELOAD = "ir.screenmirror.LINK_RELOAD"

        @Volatile var running = false

        fun start(c: Context, action: String? = null) {
            val i = Intent(c, LinkService::class.java)

            if (action != null) {
                i.action = action
            }

            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    c.startForegroundService(i)
                } else {
                    c.startService(i)
                }
            } catch (_: Exception) {
            }
        }
    }

    @Volatile private var alive = false
    private var udp: DatagramSocket? = null
    private var server: ServerSocket? = null
    private var lock: WifiManager.MulticastLock? = null
    private var relay: RelayClient? = null

    private val wifiRx = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val ia = intent ?: return

            if (ia.action != WifiManager.WIFI_STATE_CHANGED_ACTION) {
                return
            }

            val st = ia.getIntExtra(WifiManager.EXTRA_WIFI_STATE, -1)

            if (
                st == WifiManager.WIFI_STATE_DISABLED &&
                Store.relayUrl(this@LinkService).isEmpty() &&
                Link.active == null
            ) {
                stopSelf()
            }
        }
    }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        val act = i?.action

        if (act == ACT_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (act == ACT_REJECT) {
            Link.userReject(this)
            if (!alive) stopSelf()
            return START_NOT_STICKY
        }

        goForeground()

        if (alive) {
            if (act == ACT_RELOAD) restartRelay()
            return START_NOT_STICKY
        }

        alive = true
        running = true

        lock = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
            .createMulticastLock("radscreen")
            .apply {
                setReferenceCounted(false)
                acquire()
            }

        Thread { discovery() }.start()
        Thread { serveLocal() }.start()

        registerWifi()
        startRelay()

        return START_NOT_STICKY
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)

        nm.createNotificationChannel(
            NotificationChannel(
                "link",
                "RadScreen",
                NotificationManager.IMPORTANCE_LOW
            )
        )

        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                ),
            PendingIntent.FLAG_IMMUTABLE
        )

        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, LinkService::class.java).setAction(ACT_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )

        val n = Notification.Builder(this, "link")
            .setContentTitle("RadScreen آماده است")
            .setContentText("این گوشی برای دریافت درخواست‌ها قابل مشاهده است")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(
                        this,
                        android.R.drawable.ic_menu_close_clear_cancel
                    ),
                    "خروج",
                    stop
                ).build()
            )
            .build()

        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    2,
                    n,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(2, n)
            }
        } catch (_: Exception) {
            try {
                startForeground(2, n)
            } catch (_: Exception) {
            }
        }
    }

    private fun registerWifi() {
        try {
            val f = IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION)

            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(
                    wifiRx,
                    f,
                    Context.RECEIVER_NOT_EXPORTED
                )
            } else {
                registerReceiver(wifiRx, f)
            }
        } catch (_: Exception) {
        }
    }

    // Wi-Fi: پاسخ به جست‌وجو
    private fun discovery() {
        try {
            val u = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(CaptureService.UDP))
            }

            udp = u

            while (alive) {
                val p = DatagramPacket(ByteArray(128), 128)
                u.receive(p)

                if (String(p.data, 0, p.length) == "SM_DISCOVER") {
                    val r = (
                        "SM_HERE|" + Store.name(this) +
                            "|" + Store.id(this)
                        ).toByteArray()

                    u.send(
                        DatagramPacket(
                            r,
                            r.size,
                            p.address,
                            p.port
                        )
                    )
                }
            }
        } catch (_: Exception) {
        }
    }

    // Wi-Fi: پذیرش درخواست
    private fun serveLocal() {
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(CaptureService.TCP))
            server = ss

            while (alive) {
                val c = ss.accept()
                Thread { handleLocal(c) }.start()
            }
        } catch (_: Exception) {
        }
    }

    private fun handleLocal(c: Socket) {
        try {
            c.tcpNoDelay = true
            c.soTimeout = 8000

            val input = DataInputStream(
                BufferedInputStream(c.getInputStream())
            )

            val output = DataOutputStream(
                BufferedOutputStream(c.getOutputStream(), 65536)
            )

            val head = try {
                input.readUTF()
            } catch (_: Exception) {
                ""
            }

            if (head != "REQUEST") {
                c.close()
                return
            }

            val vn = try {
                input.readUTF()
            } catch (_: Exception) {
                ""
            }

            c.soTimeout = 0

            if (Link.busy()) {
                output.writeByte(0)
                output.flush()
                c.close()
                return
            }

            val ip = c.inetAddress?.hostAddress ?: ""

            val inc = Incoming(
                if (vn.isBlank()) ip else vn,
                ip,
                false,
                {
                    output.writeByte(1)
                    output.flush()

                    Session(
                        input,
                        output,
                        false,
                        { try { c.close() } catch (_: Exception) {} },
                        { 0L }
                    )
                },
                {
                    try {
                        output.writeByte(0)
                        output.flush()
                    } catch (_: Exception) {
                    }

                    try {
                        c.close()
                    } catch (_: Exception) {
                    }
                }
            )

            Link.offer(this, inc)
        } catch (_: Exception) {
            try {
                c.close()
            } catch (_: Exception) {
            }
        }
    }

    // اتصال اینترنتی
    private fun startRelay() {
        val u = Store.relayUrl(this)

        if (u.isEmpty()) {
            Link.relayOnline = false
            Link.relayText = "آدرس سرور اینترنتی تنظیم نشده"
            return
        }

        val r = RelayClient(
            u,
            Store.id(this),
            Store.key(this),
            Store.name(this),
            object : RelayClient.Callback {

                override fun onState(online: Boolean, text: String) {
                    Link.relayOnline = online
                    Link.relayText = text
                }

                override fun onRequest(from: String, fromName: String) {
                    incomingRemote(from, fromName)
                }

                override fun onCancel(from: String) {
                    Link.cancelFrom(this@LinkService, from)
                }

                override fun onAnswer(ok: Boolean, reason: String) {
                    Link.onAnswer?.invoke(ok, reason)
                }

                override fun onIdTaken() {
                    Store.regen(this@LinkService)
                    Thread { restartRelay() }.start()
                }
            }
        )

        relay = r
        Link.relay = r
        r.start()
    }

    private fun stopRelay() {
        try {
            relay?.stop()
        } catch (_: Exception) {
        }

        relay = null
        Link.relay = null
        Link.relayOnline = false
    }

    private fun restartRelay() {
        stopRelay()
        startRelay()
    }

    private fun incomingRemote(from: String, fromName: String) {
        val r = relay ?: return

        if (Link.busy()) {
            r.reject(from, "busy")
            return
        }

        val inc = Incoming(
            if (fromName.isBlank()) from else fromName,
            from,
            true,
            { r.accept(from) },
            { r.reject(from, "") }
        )

        Link.offer(this, inc)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (Link.active == null) {
            stopSelf()
        }

        super.onTaskRemoved(rootIntent)
    }

    private fun q(f: () -> Unit) {
        try {
            f()
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        alive = false
        running = false

        q { udp?.close() }
        q { server?.close() }
        q { lock?.release() }
        q { unregisterReceiver(wifiRx) }

        stopRelay()

        val p = Link.pending
        if (p != null) {
            Link.expire(this, p)
        }

        Notifier.clearRequest(this)
        super.onDestroy()
    }
}
