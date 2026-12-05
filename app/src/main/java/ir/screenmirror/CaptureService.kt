
package ir.screenmirror

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import java.io.*
import java.net.*

class CaptureService : Service() {
    companion object {
        @Volatile var active = false
        @Volatile var connected = false
        const val TCP = 48556
        const val UDP = 48555
        const val ACTION_REQUEST = "ir.screenmirror.INCOMING_REQUEST"
        const val NET_MAX_SIDE = 1024f
        const val NET_BITRATE = 1500000
        const val NET_BACKLOG = 400000L
    }

    @Volatile private var alive = false
    private var proj: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var enc: MediaCodec? = null
    private var session: Session? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (i == null || alive) return START_NOT_STICKY

        val ch = "mirror"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(ch, "Screen share", NotificationManager.IMPORTANCE_LOW)
        )

        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val n = Notification.Builder(this, ch)
            .setContentTitle("اشتراک صفحه فعال است")
            .setContentText("برای توقف، برنامه را باز کنید")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(open)
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                1, n,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(1, n)
        }

        val data = i.getParcelableExtra<Intent>("data")
            ?: run {
                stopSelf()
                return START_NOT_STICKY
            }

        val mm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = mm.getMediaProjection(i.getIntExtra("code", 0), data)

        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, null)

        proj = p

        val w0 = i.getIntExtra("w", 720)
        val h0 = i.getIntExtra("h", 1280)
        val dpi = i.getIntExtra("dpi", 320)

        val maxSide = if (Link.active?.remote == true) NET_MAX_SIDE else 1280f
        val scale = minOf(1f, maxSide / maxOf(w0, h0))
        val w = (w0 * scale).toInt() / 16 * 16
        val h = (h0 * scale).toInt() / 16 * 16

        alive = true
        active = true
        connected = false

        Thread { serveSession(w, h, dpi) }.start()
        return START_NOT_STICKY
    }

    private fun serveSession(w: Int, h: Int, dpi: Int) {
        val inc = Link.active
        try {
            val sn = inc?.accept()
            if (sn != null) {
                session = sn
                connected = true
                sn.output.writeInt(w)
                sn.output.writeInt(h)
                sn.output.flush()
                stream(sn, w, h, dpi)
            }
        } catch (_: Exception) {
        }

        if (inc != null) Link.ended(inc)
        if (alive) stopSelf()
    }

    private fun stream(s: Session, w: Int, h: Int, dpi: Int) {
        val out = s.output
        val remote = s.remote

        val format = MediaFormat.createVideoFormat("video/avc", w, h).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, if (remote) NET_BITRATE else 4500000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, if (remote) 2 else 1)
            if (remote) setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1000000L)
        }

        val encoder = MediaCodec.createEncoderByType("video/avc")
        enc = encoder
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)

        val surface = encoder.createInputSurface()
        encoder.start()

        vd = proj!!.createVirtualDisplay(
            "mirror", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface, null, null
        )

        var audio: AudioRecord? = null

        if (Build.VERSION.SDK_INT >= 29) {
            try {
                val config = AudioPlaybackCaptureConfiguration.Builder(proj!!)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()

                val af = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(44100)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build()

                val min = AudioRecord.getMinBufferSize(
                    44100,
                    AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT
                )

                audio = AudioRecord.Builder()
                    .setAudioFormat(af)
                    .setBufferSizeInBytes(maxOf(min, 8192))
                    .setAudioPlaybackCaptureConfig(config)
                    .build()

                if (audio.state == AudioRecord.STATE_INITIALIZED) {
                    audio.startRecording()
                } else {
                    audio.release()
                    audio = null
                }
            } catch (_: Exception) {
                audio = null
            }
        }

        // در حالت اینترنت، صدای خام با AAC فشرده می‌شود.
        // نوع بسته‌ها: 4 = تنظیمات، 5 = داده
        var aenc: MediaCodec? = null

        if (remote && audio != null) {
            try {
                val af = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC, 44100, 2
                )
                af.setInteger(
                    MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC
                )
                af.setInteger(MediaFormat.KEY_BIT_RATE, 96000)
                af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)

                val ae = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                ae.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                ae.start()
                aenc = ae
            } catch (_: Exception) {
                aenc = null
                try {
                    audio?.stop()
                    audio?.release()
                } catch (_: Exception) {
                }
                audio = null
            }
        }

        val info = MediaCodec.BufferInfo()
        val ainfo = MediaCodec.BufferInfo()
        val pcm = ByteArray(4096)

        var waitKey = false
        var lastSync = 0L

        while (alive && !s.closed) {
            val idx = encoder.dequeueOutputBuffer(info, 20000)

            if (idx >= 0) {
                val b = encoder.getOutputBuffer(idx)!!
                val bytes = ByteArray(info.size)
                b.position(info.offset)
                b.get(bytes)
                encoder.releaseOutputBuffer(idx, false)

                val cfg = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                var send = true

                if (remote && !cfg) {
                    if (s.backlog > NET_BACKLOG) waitKey = true

                    if (waitKey) {
                        if (
                            (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 &&
                            s.backlog <= NET_BACKLOG
                        ) {
                            waitKey = false
                        } else {
                            send = false
                            val now = System.currentTimeMillis()
                            if (now - lastSync > 1000) {
                                lastSync = now
                                syncFrame(encoder)
                            }
                        }
                    }
                }

                if (send) {
                    out.writeByte(if (cfg) 1 else 2)
                    out.writeInt(bytes.size)
                    out.write(bytes)
                    out.flush()
                }
            }

            val ar = audio
            if (ar != null) {
                val count = ar.read(pcm, 0, pcm.size, AudioRecord.READ_NON_BLOCKING)
                val ae = aenc

                if (ae == null) {
                    if (count > 0) {
                        out.writeByte(3)
                        out.writeInt(count)
                        out.write(pcm, 0, count)
                        out.flush()
                    }
                } else {
                    if (count > 0) {
                        val ix = ae.dequeueInputBuffer(0)
                        if (ix >= 0) {
                            val ib = ae.getInputBuffer(ix)!!
                            ib.clear()
                            val n = minOf(count, ib.capacity())
                            ib.put(pcm, 0, n)
                            ae.queueInputBuffer(ix, 0, n, System.nanoTime() / 1000, 0)
                        }
                    }

                    var oi = ae.dequeueOutputBuffer(ainfo, 0)
                    while (oi >= 0) {
                        val ab = ae.getOutputBuffer(oi)!!
                        val abytes = ByteArray(ainfo.size)
                        ab.position(ainfo.offset)
                        ab.get(abytes)
                        ae.releaseOutputBuffer(oi, false)

                        val acfg = (ainfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0

                        if (abytes.isNotEmpty() && (acfg || s.backlog <= NET_BACKLOG)) {
                            out.writeByte(if (acfg) 4 else 5)
                            out.writeInt(abytes.size)
                            out.write(abytes)
                            out.flush()
                        }

                        oi = ae.dequeueOutputBuffer(ainfo, 0)
                    }
                }
            }
        }

        try {
            audio?.stop()
            audio?.release()
        } catch (_: Exception) {
        }

        try {
            aenc?.stop()
            aenc?.release()
        } catch (_: Exception) {
        }
    }

    private fun syncFrame(e: MediaCodec) {
        try {
            val p = android.os.Bundle()
            p.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            e.setParameters(p)
        } catch (_: Exception) {
        }
    }

    private fun q(f: () -> Unit) {
        try {
            f()
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        alive = false
        active = false
        connected = false

        q { session?.close() }
        q { vd?.release() }
        q { enc?.stop() }
        q { enc?.release() }
        q { proj?.stop() }

        val inc = Link.active
        if (inc != null) {
            if (session == null) inc.reject()
            Link.ended(inc)
        }

        super.onDestroy()
    }
}
