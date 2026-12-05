package ir.screenmirror

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.media.*
import android.os.Bundle
import android.view.*
import android.widget.*
import java.io.*
import java.net.*
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ViewerActivity:Activity(),SurfaceHolder.Callback {
    private lateinit var sv:SurfaceView
    private lateinit var st:TextView
    private lateinit var box:FrameLayout
    @Volatile private var alive=false
    private var sock:Socket?=null
    @Volatile private var session:Session?=null
    private var vw=0; private var vh=0
    override fun onCreate(b:Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.systemUiVisibility=5894
        box=FrameLayout(this).apply{setBackgroundColor(Color.BLACK)}
        sv=SurfaceView(this); sv.holder.addCallback(this); box.addView(sv,FrameLayout.LayoutParams(-1,-1))
        st=TextView(this).apply{setTextColor(Color.parseColor("#2196F3"));textSize=18f;gravity=Gravity.CENTER;text="در حال جستجوی دستگاه…"}
        box.addView(st,FrameLayout.LayoutParams(-1,-2,Gravity.CENTER))
        setContentView(box)
    }
    override fun surfaceCreated(h:SurfaceHolder){alive=true;val s=h.surface;Thread{receive(s)}.start()}
    override fun surfaceChanged(h:SurfaceHolder,f:Int,w:Int,hh:Int){}
    override fun surfaceDestroyed(h:SurfaceHolder)
{alive=false;try{sock?.close()}catch(_:Exception){};try{session?.close()}catch(_:Exception){}}
    override fun onConfigurationChanged(c:Configuration){super.onConfigurationChanged(c);box.post{fit()}}
    private fun msg(t:String){runOnUiThread{st.text=t;st.visibility=View.VISIBLE}}
    private fun fit(){if(vw==0)return;val m=resources.displayMetrics;val scale=minOf(m.widthPixels.toFloat()/vw,m.heightPixels.toFloat()/vh);sv.layoutParams=FrameLayout.LayoutParams((vw*scale).toInt(),(vh*scale).toInt(),Gravity.CENTER)}
    private fun reasonText(r:String):String=when(r){
        "offline"->"دستگاه مقابل آنلاین نیست یا کد را اشتباه وارد کرده‌اید."
        "busy"->"دستگاه مقابل در حال حاضر مشغول است."
        "rate"->"درخواست‌های زیادی فرستاده‌اید؛ کمی بعد دوباره تلاش کنید."
        else->"درخواست توسط کاربر دستگاه مقابل رد شد یا زمان آن تمام شد."
    }
    // Wi-Fi: اتصال مستقیم به دستگاهی که از فهرست «دستگاه‌های اطراف» انتخاب شده
    private fun connectWifi():Session? {
        val ip=intent.getStringExtra("ip")
        if(ip.isNullOrEmpty()){msg("دستگاهی انتخاب نشده است. از «دستگاه‌های اطراف» یکی را انتخاب کنید.");return null}
        msg("در حال ارسال درخواست اتصال به دستگاه…")
        val s=Socket();sock=s;s.connect(InetSocketAddress(ip,CaptureService.TCP),5000);s.tcpNoDelay=true
        val out=DataOutputStream(s.getOutputStream())
        val input=DataInputStream(BufferedInputStream(s.getInputStream(),65536))
        out.writeUTF("REQUEST");out.writeUTF(Store.name(this));out.flush()
        s.soTimeout=75000
        if(input.readByte().toInt()!=1){msg("درخواست اتصال توسط کاربر رد شد یا زمان آن تمام شد.");return null}
        s.soTimeout=0
        return Session(input,out,false,{try{s.close()}catch(_:Exception){}},{0L})
    }
    // اینترنت: درخواست از طریق سرور رله؛ بعد از تأیید کاربر مقابل، تصویر و صدا از همان مسیر می‌رسد
    private fun connectNet():Session? {
        val code=intent.getStringExtra("code")?:return null
        val r=Link.relay
        if(r==null||!r.online){msg("به سرور اینترنتی وصل نیستید. تنظیمات برنامه را بررسی کنید.");return null}
        val latch=CountDownLatch(1)
        val res=arrayOfNulls<String>(1)
        Link.onAnswer={ok,why->res[0]=if(ok)"ok" else (if(why.isEmpty())"rej" else why);latch.countDown()}
        try {
            msg("درخواست ارسال شد. منتظر تأیید کاربر دستگاه مقابل…")
            if(!r.request(code)){msg("ارسال درخواست ناموفق بود.");return null}
            var waited=0
            while(alive&&waited<75000&&!latch.await(300,TimeUnit.MILLISECONDS))waited+=300
            val answer=res[0]
            if(!alive||answer==null){r.cancel(code);if(alive)msg(reasonText("timeout"));return null}
            if(answer!="ok"){msg(reasonText(answer));return null}
        } finally {Link.onAnswer=null}
        msg("در حال دریافت تصویر…")
        return r.session()
    }
    private fun receive(surface:Surface) {
        var decoder:MediaCodec?=null
        var track:AudioTrack?=null
        var adec:MediaCodec?=null
        try {
            val ss:Session=(if(intent.getStringExtra("via")=="net") connectNet() else connectWifi())?:return
            session=ss
            val input=ss.input
            vw=input.readInt();vh=input.readInt()
            val sampleRate=44100
            val channel=AudioFormat.CHANNEL_OUT_STEREO
            val min=AudioTrack.getMinBufferSize(sampleRate,channel,AudioFormat.ENCODING_PCM_16BIT)
            track=AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate).setChannelMask(channel).build())
                
.setBufferSizeInBytes(maxOf(min,8192)).setTransferMode(AudioTrack.MODE_STREAM).build()
            track.play()
            runOnUiThread{fit();st.visibility=View.GONE}
            while(alive) {
                val type=input.readByte().toInt()
                val size=input.readInt()
                if(size<=0||size>8*1024*1024)throw IOException("Invalid frame")
                val data=ByteArray(size);input.readFully(data)
                when(type) {
                    1 -> {
                        try{decoder?.stop();decoder?.release()}catch(_:Exception){}
                        val f=MediaFormat.createVideoFormat("video/avc",vw,vh)
                        f.setByteBuffer("csd-0",ByteBuffer.wrap(data))
                        val d=MediaCodec.createDecoderByType("video/avc");d.configure(f,surface,null,0);d.start();decoder=d
                    }
                    2 -> {
                        val d=decoder?:continue
                        val ix=d.dequeueInputBuffer(10000)
                        if(ix>=0){val b=d.getInputBuffer(ix)!!;b.clear();b.put(data);d.queueInputBuffer(ix,0,size,System.nanoTime()/1000,0)}
                        val info=MediaCodec.BufferInfo();var oi=d.dequeueOutputBuffer(info,0)
                        while(oi>=0){d.releaseOutputBuffer(oi,true);oi=d.dequeueOutputBuffer(info,0)}
                    }
                    3 -> track?.write(data,0,size,AudioTrack.WRITE_BLOCKING)
                    4 -> {
                        try{adec?.stop();adec?.release()}catch(_:Exception){}
                        adec=null
                        try {
                            val f=MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC,44100,2)
                            f.setByteBuffer("csd-0",ByteBuffer.wrap(data))
                            val d=MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);d.configure(f,null,null,0);d.start();adec=d
                        } catch(_:Exception){adec=null}
                    
}
                    5 -> {
                        val d=adec?:continue
                        val ix=d.dequeueInputBuffer(5000)
                        if(ix>=0){val b=d.getInputBuffer(ix)!!;b.clear();b.put(data);d.queueInputBuffer(ix,0,size,System.nanoTime()/1000,0)}
                        val info=MediaCodec.BufferInfo();var oi=d.dequeueOutputBuffer(info,0)
                        while(oi>=0) {
                            val ob=d.getOutputBuffer(oi)!!
                            val pcm=ByteArray(info.size);ob.position(info.offset);ob.get(pcm)
                            d.releaseOutputBuffer(oi,false)
                            if(pcm.isNotEmpty())track?.write(pcm,0,pcm.size,AudioTrack.WRITE_BLOCKING)
                            oi=d.dequeueOutputBuffer(info,0)
                        }
                    }
                }
            }
        } catch(e:Exception) {if(alive)msg("ارتباط قطع شد.")}
        finally {
            try{decoder?.stop();decoder?.release()}catch(_:Exception){}
            try{track?.stop();track?.release()}catch(_:Exception){}
            try{adec?.stop();adec?.release()}catch(_:Exception){}
            try{session?.close()}catch(_:Exception){}
            try{sock?.close()}catch(_:Exception){}
        }
    }
    override fun onBackPressed(){alive=false;try{sock?.close()}catch(_:Exception){};try{session?.close()}catch(_:Exception){};super.onBackPressed()}
}
