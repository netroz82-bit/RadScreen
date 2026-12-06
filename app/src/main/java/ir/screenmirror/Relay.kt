package ir.screenmirror

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * اتصال اینترنتی بدون سرور اختصاصی و بدون ورودی کاربر: از بروکرهای عمومی MQTT استفاده می‌کند
 * (جزئیات و فهرست بروکرها در MqttRelay.java). رابط این کلاس همان قبلی است تا بقیه‌ی برنامه تغییر نکند.
 */
class RelayClient(
    @Suppress("UNUSED_PARAMETER") url: String,
    id: String,
    @Suppress("UNUSED_PARAMETER") key: String,
    name: String,
    private val cb: Callback
) {
    interface Callback {
        fun onState(online: Boolean, text: String)
        fun onRequest(from: String, fromName: String)
        fun onCancel(from: String)
        fun onAnswer(ok: Boolean, reason: String)
        fun onIdTaken()
    }

    private val core = MqttRelay(id, name, object : MqttRelay.Listener {
        override fun onState(online: Boolean, text: String) { cb.onState(online, text) }
        override fun onRequest(from: String, fromName: String) { cb.onRequest(from, fromName) }
        override fun onCancel(from: String) { cb.onCancel(from) }
        override fun onAnswer(ok: Boolean, reason: String) { cb.onAnswer(ok, reason) }
    })

    val online: Boolean
        get() = core.online()

    /** وضعیت هر بروکر برای عیب‌یابی. */
    val diag: String
        get() = core.diag()

    fun start() { core.start() }

    fun stop() { core.stop() }

    /** بیننده: درخواست دیدن صفحه و صدای دستگاهی با کد «to». */
    fun request(to: String): Boolean = core.request(to)

    fun cancel(to: String) { core.cancel(to) }

    /** فرستنده: کاربر رد کرد (یا مشغول است). */
    fun reject(to: String, why: String) { core.reject(to, why) }

    /** فرستنده: کاربر قبول کرد و ضبط صفحه آماده است؛ اگر بیننده جواب ندهد null. */
    fun accept(to: String): Session? {
        val ch = core.accept(to) ?: return null
        return wrap(ch)
    }

    /** بیننده: بعد از رسیدن «قبول» از طرف مقابل. */
    fun session(): Session = wrap(core.session())

    private fun wrap(ch: MqttRelay.Channel): Session {
        val s = Session(
            DataInputStream(BufferedInputStream(ch.input, 65536)),
            DataOutputStream(ch.output),
            true,
            { ch.close() },
            { ch.backlog() }
        )
        ch.setOnClosed(Runnable { s.closed = true })
        return s
    }
}
