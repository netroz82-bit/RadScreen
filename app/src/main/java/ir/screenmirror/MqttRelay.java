package ir.screenmirror;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * انتقال تصویر و صدا از طریق اینترنت، بدون سرور اختصاصی: از بروکرهای عمومی MQTT استفاده می‌کند.
 *
 * - به همه‌ی بروکرهای فهرست هم‌زمان وصل می‌شود (هر کدام که کار کند کافی است).
 * - سریع‌ترین نوع اتصال MQTT: TCP ساده، QoS 0 (بدون تأیید رسید).
 * - بروکرهای عمومی برای همه باز هستند؛ پس تصویر و صدا قبل از ارسال با کلید مشترک ECDH + AES-GCM
 *   رمز می‌شود و فقط دو گوشی می‌توانند آن را ببینند.
 * - هر گوشی با کد ۴ رقمی‌اش در موضوع «rs1/کد» منتظر درخواست می‌ماند.
 */
public final class MqttRelay {

    public interface Listener {
        void onState(boolean online, String text);
        void onRequest(String from, String fromName);
        void onCancel(String from);
        void onAnswer(boolean ok, String reason);
    }

    /** بروکرهای عمومی (آدرس، پورت TCP). HiveMQ عمداً نیست: شرایط استفاده‌اش برنامه‌های توزیع‌شده را اجازه نمی‌دهد. */
    public static final String[][] DEFAULT_BROKERS = {
            {"broker.emqx.io", "1883"},
            {"test.mosquitto.org", "1883"},
            {"mqtt.fluux.io", "1883"},
    };

    static final String ROOT = "rs1/";
    static final int CHUNK = 28 * 1024;           // بزرگ‌ترین تکه از یک واحد داده
    static final int MSG_MAX = 32 * 1024;         // بزرگ‌ترین پیام MQTT (چند واحد کوچک در یک پیام جمع می‌شوند)
    static final int AGG_FLUSH = 24 * 1024;       // با رسیدن به این حجم پیام فوراً فرستاده می‌شود
    static final int AGG_DELAY_MS = 50;           // وگرنه حداکثر بعد از این مدت
    static final int MAX_QUEUE = 4 * 1024 * 1024; // سقف صف ارسال هر بروکر
    private static final int KEEPALIVE = 30;

    private final String id;
    private final String name;
    private final Listener cb;
    private final String[][] brokers;
    private final List<Bk> bks = new ArrayList<Bk>();
    private final CopyOnWriteArraySet<String> subs = new CopyOnWriteArraySet<String>();
    private final ScheduledExecutorService sched;
    private final SecureRandom rnd = new SecureRandom();
    private final Object lock = new Object();
    private final Object stateLock = new Object();
    private final LinkedHashSet<String> seen = new LinkedHashSet<String>();
    private final Map<String, Req> incoming = new HashMap<String, Req>();

    private volatile boolean running;
    private boolean started;
    private boolean lastOnline;
    private String lastText = "";

    // بیننده
    private int vState;            // 0 بیکار، 1 درخواست فرستاده شد، 2 تأیید شد
    private boolean vAcked;
    private String vTo;
    private String vSid;
    private KeyPair vKp;
    private volatile Channel vChan;

    // فرستنده
    private String sSid;
    private String sPeer;
    private int sBroker = -1;
    private volatile Channel sChan;
    private CountDownLatch rdyLatch;
    private String rdySid;

    private static final class Req {
        final String sid;
        final String pk;
        final int broker;
        Req(String sid, String pk, int broker) { this.sid = sid; this.pk = pk; this.broker = broker; }
    }

    public MqttRelay(String id, String name, Listener cb) {
        this(id, name, cb, DEFAULT_BROKERS);
    }

    MqttRelay(String id, String name, Listener cb, String[][] brokers) {
        this.id = id;
        this.name = clean(name);
        this.cb = cb;
        this.brokers = brokers;
        this.sched = Executors.newScheduledThreadPool(1, r -> {
            Thread t = new Thread(r, "rs-sched");
            t.setDaemon(true);
            return t;
        });
    }

    private static String clean(String s) {
        if (s == null) return "";
        String t = s.replace('|', ' ').replace('\n', ' ').replace('\r', ' ').trim();
        return t.length() > 30 ? t.substring(0, 30) : t;
    }

    // ------------------------------------------------------------------ چرخه‌ی کار

    public void start() {
        if (running) return;
        running = true;
        subs.add(ROOT + id);
        for (int i = 0; i < brokers.length; i++) {
            Bk b = new Bk(i, brokers[i][0], Integer.parseInt(brokers[i][1]));
            bks.add(b);
            Thread t = new Thread(b, "rs-bk-" + i);
            t.setDaemon(true);
            t.start();
        }
        sched.scheduleAtFixedRate(new Runnable() {
            public void run() {
                for (Bk b : bks) if (b.up) b.send(PINGREQ, false);
            }
        }, 20, 20, TimeUnit.SECONDS);
        updateState();
    }

    public void stop() {
        if (!running) return;
        endSharer(true);
        endViewer(true);
        running = false;
        final List<Bk> list = new ArrayList<Bk>(bks);
        new Thread(new Runnable() {
            public void run() {
                try { Thread.sleep(150); } catch (InterruptedException e) { /* ignore */ }
                for (Bk b : list) b.shutdown();
                try { sched.shutdownNow(); } catch (RuntimeException e) { /* ignore */ }
            }
        }, "rs-stop").start();
        synchronized (stateLock) { lastOnline = false; }
    }

    /** وضعیت هر بروکر، برای عیب‌یابی: وصل است یا چرا نه. */
    public String diag() {
        StringBuilder sb = new StringBuilder();
        for (Bk b : bks) {
            if (sb.length() > 0) sb.append('\n');
            if (b.up) sb.append("✅ ").append(b.host);
            else sb.append("❌ ").append(b.host).append(" (").append(b.lastError.length() == 0 ? "…" : b.lastError).append(')');
        }
        return sb.toString();
    }

    static String describe(Exception e) {
        if (e instanceof java.net.UnknownHostException) return "DNS";
        if (e instanceof java.net.SocketTimeoutException) return "timeout";
        if (e instanceof java.net.ConnectException) return "refused";
        if (e instanceof EOFException) return "closed";
        String m = e.getMessage();
        if (m != null && m.length() > 0 && m.length() < 24) return m;
        return e.getClass().getSimpleName();
    }

    public boolean online() {
        for (Bk b : bks) if (b.up) return true;
        return false;
    }

    private void updateState() {
        boolean on = online();
        boolean allFailed = !bks.isEmpty();
        for (Bk b : bks) if (b.up || b.fails == 0) allFailed = false;
        String t = on ? "به سرور وصل است"
                : allFailed ? "به سرور اینترنتی دسترسی نیست؛ دوباره تلاش می‌شود…" : "در حال اتصال به سرور…";
        synchronized (stateLock) {
            if (started && on == lastOnline && t.equals(lastText)) return;
            started = true;
            lastOnline = on;
            lastText = t;
        }
        cb.onState(on, t);
    }

    // ------------------------------------------------------------------ دستورهای بیننده

    /** بیننده: درخواست دیدن صفحه و شنیدن صدای دستگاهی با کد «to». */
    public boolean request(String to) {
        if (!running || !isId(to)) return false;
        final String sid;
        final KeyPair kp;
        endViewer(true);
        try {
            kp = newKeyPair();
        } catch (GeneralSecurityException e) {
            return false;
        }
        sid = randHex(16);
        final Channel ch = new Channel(true);
        ch.topic = ROOT + "d/" + sid;
        synchronized (lock) {
            vTo = to; vSid = sid; vKp = kp; vState = 1; vAcked = false; vChan = ch;
        }
        subscribe(ch.topic);
        boolean ok = pubControl(to, "req", sid, name, 
b64(kp.getPublic().getEncoded()));
        if (!ok) {
            endViewer(false);
            return false;
        }
        sched.schedule(new Runnable() {
            public void run() {
                boolean fire;
                synchronized (lock) {
                    fire = vState == 1 && sid.equals(vSid) && !vAcked;
                }
                if (fire) {
                    endViewer(false);
                    cb.onAnswer(false, "offline");
                }
            }
        }, 8, TimeUnit.SECONDS);
        return true;
    }

    /** بیننده: درخواست را پس می‌گیرد. */
    public void cancel(String to) {
        String sid;
        synchronized (lock) { sid = vSid; }
        endViewer(false);
        if (sid != null) pubControl(to, "cancel", sid, "", "");
    }

    /** بیننده: بعد از رسیدن «قبول»، کانال دریافت تصویر. */
    public Channel session() {
        Channel c = vChan;
        if (c == null) {
            c = new Channel(true);
            c.markClosed();
        }
        return c;
    }

    // ------------------------------------------------------------------ دستورهای فرستنده

    /** فرستنده: کاربر رد کرد (یا مشغول است). */
    public void reject(String to, String why) {
        Req r;
        synchronized (lock) { r = incoming.remove(to); }
        pubControl(to, "rej", r == null ? "" : r.sid, why == null ? "" : why, "");
    }

    /**
     * فرستنده: کاربر قبول کرد و ضبط صفحه آماده است. کلید مشترک ساخته می‌شود و بعد از آماده‌شدن بیننده
     * کانال ارسال برگردانده می‌شود؛ اگر بیننده جواب ندهد null.
     */
    public Channel accept(String to) {
        Req r;
        synchronized (lock) { r = incoming.remove(to); }
        if (r == null) return null;
        final KeyPair kp;
        final SecretKey key;
        try {
            kp = newKeyPair();
            key = deriveKey(kp.getPrivate(), r.pk, r.sid);
        } catch (GeneralSecurityException e) {
            pubControl(to, "rej", r.sid, "crypto", "");
            return null;
        } catch (IllegalArgumentException e) {
            pubControl(to, "rej", r.sid, "crypto", "");
            return null;
        }
        endSharer(true);
        CountDownLatch latch = new CountDownLatch(1);
        Channel ch = new Channel(false);
        ch.key = key;
        ch.topic = ROOT + "d/" + r.sid;
        synchronized (lock) {
            sSid = r.sid; sPeer = to; sBroker = r.broker; sChan = ch; rdyLatch = latch; rdySid = r.sid;
        }
        pubControl(to, "acc", r.sid, "", b64(kp.getPublic().getEncoded()));
        boolean ready = false;
        try {
            ready = latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!ready) {
            endSharer(true);
            return null;
        }
        return ch;
    }

    // ------------------------------------------------------------------ پایان نشست

    private void endViewer(boolean sendBye) {
        String to, sid;
        Channel ch;
        synchronized (lock) {
            if (vState == 0 && vChan == null) return;
            to = vTo; sid = vSid; ch = vChan;
            vState = 0; vTo = null; vSid = null; vKp = null; vChan = null; vAcked = false;
        }
        if (sendBye && to != null && sid != null) pubControl(to, "bye", sid, "", "");
        if (sid != null) unsubscribe(ROOT + "d/" + sid);
        if (ch != null) ch.markClosed();
    }

    private void endSharer(boolean sendBye) {
        String peer, sid;
        Channel ch;
        synchronized (lock) {
            if (sSid == null) return;
            peer = sPeer; sid = sSid; ch = sChan;
            sSid = null; sPeer = null; sChan = null; sBroker = -1; rdyLatch = null; rdySid = null;
        }
        if (sendBye && peer != null) pubControl(peer, "bye", sid, "", "");
        if (ch != null) ch.markClosed();
    }

    // ------------------------------------------------------------------ پیام‌های کنترلی

    private boolean pubControl(String toId, String type, String sid, String a, String 
b) {
        String msg = type + "|" + randHex(4) + "|" + id + "|" + sid + "|" + (a == null ? "" : a) + "|" + (b == null ? "" : b);
        byte[] pkt = publishPacket(ROOT + toId, msg.getBytes(StandardCharsets.UTF_8));
        boolean any = false;
        for (Bk bk : bks) if (bk.send(pkt, false)) any = true;
        return any;
    }

    private static boolean isId(String s) {
        if (s == null || s.length() != 4) return false;
        for (int i = 0; i < 4; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    void onMessage(int bkIdx, String topic, byte[] payload) {
        if (topic.equals(ROOT + id)) {
            onControl(bkIdx, new String(payload, StandardCharsets.UTF_8));
        } else if (topic.startsWith(ROOT + "d/")) {
            Channel c = vChan;
            if (c != null && topic.equals(c.topic)) c.onData(payload);
        }
    }

    private void onControl(int bkIdx, String s) {
        String[] p = s.split("\\|", -1);
        if (p.length < 6) return;
        String type = p[0], mid = p[1], from = p[2], sid = p[3], a = p[4], b = p[5];
        if (!isId(from) || from.equals(id)) return;
        synchronized (seen) {
            if (!seen.add(mid)) return;   // همان پیام از بروکر دیگر هم رسیده
            if (seen.size() > 300) {
                Iterator<String> it = seen.iterator();
                it.next();
                it.remove();
            }
        }
        if (type.equals("req")) {
            if (sid.length() != 32 || b.length() == 0) return;
            synchronized (lock) { incoming.put(from, new Req(sid, b, bkIdx)); }
            pubControl(from, "ack", sid, "", "");
            cb.onRequest(from, a.length() == 0 ? from : a);
        } else if (type.equals("ack")) {
            synchronized (lock) {
                if (vState == 1 && sid.equals(vSid)) vAcked = true;
            }
        } else if (type.equals("acc")) {
            onAcc(from, sid, b);
        } else if (type.equals("rej")) {
            boolean mine;
            synchronized (lock) { mine = vState == 1 && sid.equals(vSid); }
            if (mine) {
                endViewer(false);
                cb.onAnswer(false, a);
            }
        } else if (type.equals("rdy")) {
            synchronized (lock) {
                if (rdyLatch != null && sid.equals(rdySid)) rdyLatch.countDown();
            }
        } else if (type.equals("cancel")) {
            boolean had;
            synchronized (lock) {
                Req r = incoming.get(from);
                had = r != null && r.sid.equals(sid);
                if (had) incoming.remove(from);
            }
            if (had) cb.onCancel(from);
        } else if (type.equals("bye")) {
            boolean isViewer, isSharer;
            synchronized (lock) {
                isViewer = vState != 0 && sid.equals(vSid);
                isSharer = sSid != null && sid.equals(sSid);
            }
            if (isViewer) endViewer(false);
            else if (isSharer) endSharer(false);
        }
    }

    private void onAcc(String from, String sid, String peerKey) {
        Channel ch;
        synchronized (lock) {
            if (vState != 1 || !sid.equals(vSid) || !from.equals(vTo)) return;
            try {
                ch = vChan;
                ch.key = deriveKey(vKp.getPrivate(), peerKey, sid);
            } catch (GeneralSecurityException e) {
                ch = null;
            } catch (IllegalArgumentException e) {
                ch = null;
            }
            if (ch != null) vState = 2;
        }
        if (ch == null) {
            endViewer(true);
            cb.onAnswer(false, "crypto");
            return;
        }
        pubControl(from, "rdy", sid, "", "");
        cb.onAnswer(true, "");
    }

    // ------------------------------------------------------------------ MQTT: اشتراک

    private void subscribe(String topic) {
        subs.add(topic);
        for (Bk b : bks) b.sendSubscribe(topic);
    }

    private void unsubscribe(String topic) {
        subs.remove(topic);
        for (Bk b : bks) b.sendUnsubscribe(topic);
    }

    // ------------------------------------------------------------------ رمزنگاری

    static KeyPair newKeyPair() throws GeneralSecurityException {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        return g.generateKeyPair();
    }

    static SecretKey deriveKey(PrivateKey mine, String peerB64, String sid) throws GeneralSecurityException {
        byte[] der = Base64.getUrlDecoder().decode(peerB64);
        PublicKey peer = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(der));
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(mine);
        ka.doPhase(peer, true);
        byte[] secret = ka.generateSecret();
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(("RadScreen1|" + sid).getBytes(StandardCharsets.UTF_8));
        md.update(secret);
        return new SecretKeySpec(md.digest(), "AES");
    }

    private static byte[] iv(long ctr) {
        byte[] iv = new byte[12];
        for (int i = 0; i < 8; i++) iv[11 - i] = (byte) (ctr >>> (8 * i));
        return iv;
    }

    static byte[] encrypt(SecretKey key, long ctr, byte[] plain) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv(ctr)));
        byte[] ct = c.doFinal(plain);
        byte[] out = new byte[8 + ct.length];
        for (int i = 0; i < 8; i++) out[7 - i] = (byte) (ctr >>> (8 * i));
        System.arraycopy(ct, 0, out, 8, ct.length);
        return out;
    }

    static byte[] decrypt(SecretKey key, byte[] wire) throws GeneralSecurityException {
        if (wire.length < 8 + 16) throw new GeneralSecurityException("short");
        long ctr = 0;
        for (int i = 0; i < 8; i++) ctr = (ctr << 8) | (wire[i] & 0xFF);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv(ctr)));
        return c.doFinal(wire, 8, wire.length - 8);
    }

    private static String b64(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private String randHex(int bytes) {
        byte[] b = new byte[bytes];
        rnd.nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }

    // ------------------------------------------------------------------ کانال داده

    /** جریان بایت بین دو گوشی. فرستنده روی output می‌نویسد (هر flush یک واحد)، بیننده از input می‌خواند. */
    public final class Channel {
        public final InputStream input = new In();
        public final OutputStream output = new Out();
        private final LinkedBlockingQueue<byte[]> q = new LinkedBlockingQueue<byte[]>();
        private final byte[] eofMark = new byte[0];
        private final boolean viewer;
        volatile boolean closed;
        private volatile Runnable onClosed;
        volatile SecretKey key;
        volatile String topic;
        private long ctr;
        private int msgSeq;
        private int asmSeq = -1;
        private int asmNext;
        private final ByteArrayOutputStream asm = new ByteArrayOutputStream();

        Channel(boolean viewer) { this.viewer = viewer; }

        public boolean isClosed() { return closed; }

        public void setOnClosed(Runnable r) {
            onClosed = r;
            if (closed && r != null) r.run();
        }

        /** حجم داده‌ای که هنوز از گوشی بیرون نرفته. */
        public long backlog() {
            Bk b = dataBroker();
            return (b == null ? 0L : b.queued.get()) + pendingBytes();
        }

        /** کاربر نشست را می‌بندد: به طرف مقابل خبر می‌دهیم. */
        public void close() {
            if (closed) return;
            if (viewer) {
                if (vChan == this) endViewer(true);
            } else {
                if (sChan == this) endSharer(true);
            }
            markClosed();
        }

        void markClosed() {
            if (closed) return;
            closed = true;
            q.offer(eofMark);
            Runnable r = onClosed;
            if (r != null) {
                try { r.run(); } catch (RuntimeException e) { /* ignore */ }
            }
        }

        // ---- دریافت (بیننده)
        void onData(byte[] wire) {
            SecretKey k = key;
            if (k == null || closed) return;
            byte[] plain;
            try {
                plain = decrypt(k, wire);
            } catch (GeneralSecurityException e) {
                return;   // پیام خراب یا جعلی
            }
            int p = 0;
            while (p + 9 <= plain.length) {
                int seq = ((plain[p] & 0xFF) << 24) | ((plain[p + 1] & 0xFF) << 16) | ((plain[p + 2] & 0xFF) << 8) | (plain[p + 3] & 0xFF);
                int idx = plain[p + 4] & 0xFF;
                int cnt = plain[p + 5] & 0xFF;
                int len = ((plain[p + 6] & 0xFF) << 16) | ((plain[p + 7] & 0xFF) << 8) | (plain[p + 8] & 0xFF);
                p += 9;
                if (p + len > plain.length) return;
                onRecord(seq, idx, cnt, Arrays.copyOfRange(plain, p, p + len));
                p += len;
            }
        }

        private void onRecord(int seq, int idx, int cnt, byte[] data) {
            if (cnt == 0 || idx >= cnt) return;
            if (cnt == 1) {
                asmSeq = -1;
                asm.reset();
                q.offer(data);
                return;
            }
            if (idx == 0) {
                asm.reset();
                asm.write(data, 0, data.length);
                asmSeq = seq;
                asmNext = 1;
                return;
            }
            if (seq != asmSeq || idx != asmNext) {   // تکه‌ای گم شده؛ کل این واحد دور ریخته می‌شود
                asmSeq = -1;
                asm.reset();
                return;
            }
            asm.write(data, 0, data.length);
            asmNext++;
            if (asmNext == cnt) {
                q.offer(asm.toByteArray());
                asm.reset();
                asmSeq = -1;
            }
        }

        // ---- ارسال (فرستنده)
        // هر واحد (یک فریم تصویر یا صدا) به رکوردهای [seq 4][idx 1][cnt 1][len 3][data] تبدیل می‌شود
        // و چند رکورد کوچک در یک پیام MQTT جمع می‌شوند تا تعداد پیام‌ها در ثانیه کم باشد
        // (بروکرهای عمومی نرخ پیام را محدود می‌کنند).
        private final Object aggLock = new Object();
        private final ByteArrayOutputStream agg = new ByteArrayOutputStream(MSG_MAX + 64);
        private boolean aggTimer;

        void sendUnit(byte[] unit) throws IOException {
            if (closed) throw new IOException("closed");
            if (key == null) throw new IOException("no key");
            if (dataBroker() == null) throw new IOException("offline");
            int cnt = (unit.length + CHUNK - 1) / CHUNK;
            if (cnt == 0) return;
            if (cnt > 255) throw new IOException("too big");
            int seq = msgSeq++;
            for (int i = 0; i < cnt; i++) {
                int off = i * CHUNK;
                int len = Math.min(CHUNK, unit.length - off);
                synchronized (aggLock) {
                    if (agg.size() > 0 && agg.size() + 9 + len > MSG_MAX) flushAggLocked();
                    agg.write(seq >>> 24);
                    agg.write(seq >>> 16);
                    agg.write(seq >>> 8);
                    agg.write(seq);
                    agg.write(i);
                    agg.write(cnt);
                    agg.write(len >>> 16);
                    agg.write(len >>> 8);
                    agg.write(len);
                    agg.write(unit, off, len);
                    if (agg.size() >= AGG_FLUSH) {
                        flushAggLocked();
                    } else if (!aggTimer) {
                        aggTimer = true;
                        try {
                            sched.schedule(new Runnable() {
                                public void run() {
                                    synchronized (aggLock) {
                                        aggTimer = false;
                                        flushAggLocked();
                                    }
                                }
                            }, AGG_DELAY_MS, TimeUnit.MILLISECONDS);
                        } catch (RuntimeException e) {
                            aggTimer = false;
                            flushAggLocked();
                        }
                    }
                }
            }
        }

        /** باید داخل aggLock صدا زده شود. اگر صف پر باشد یا بروکری وصل نباشد، این پیام رها می‌شود. */
        private void flushAggLocked() {
            if (agg.size() == 0) return;
            byte[] plain = agg.toByteArray();
            agg.reset();
            SecretKey k = key;
            Bk b = dataBroker();
            if (k == null || b == null || closed) return;
            try {
                byte[] wire = encrypt(k, ctr++, plain);
                b.send(publishPacket(topic, wire), true);
            } catch (GeneralSecurityException e) {
                // این پیام رها می‌شود
            }
        }

        long pendingBytes() {
            synchronized (aggLock) { return agg.size(); }
        }

        private final class In extends InputStream {
            private byte[] cur = new byte[0];
            private int pos;
            private boolean done;

            @Override
            public int read() throws IOException {
                byte[] one = new byte[1];
                int n = read(one, 0, 1);
                return n <= 0 ? -1 : (one[0] & 0xFF);
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (done) return -1;
                if (len == 0) return 0;
                if (pos >= cur.length) {
                    byte[] n = null;
                    while (n == null) {
                        try {
                            n = q.poll(500, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException e) {
                            done = true;
                            return -1;
                        }
                        if (n == null && closed && q.isEmpty()) {
                            done = true;
                            return -1;
                        }
                    }
                    if (n == eofMark) {
                        done = true;
                        return -1;
                    }
                    cur = n;
                    pos = 0;
                }
                int k = Math.min(len, cur.length - pos);
                System.arraycopy(cur, pos, b, off, k);
                pos += k;
                return k;
            }
        }

        private final class Out extends OutputStream {
            private final ByteArrayOutputStream buf = new ByteArrayOutputStream(65536);

            @Override
            public void write(int b) { buf.write(b); }

            @Override
            public void write(byte[] b, int off, int len) { buf.write(b, off, len); }

            @Override
            public void flush() throws IOException {
                if (buf.size() == 0) return;
                byte[] u = buf.toByteArray();
                buf.reset();
                sendUnit(u);
            }
        }
    }

    private Bk dataBroker() {
        int i = sBroker;
        if (i >= 0 && i < bks.size() && bks.get(i).up) return bks.get(i);
        for (Bk b : bks) if (b.up) return b;
        return null;
    }

    // ------------------------------------------------------------------ بسته‌های MQTT 3.1.1

    private static final byte[] PINGREQ = {(byte) 0xC0, 0x00};

    static void writeStr(ByteArrayOutputStream o, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        o.write(b.length >> 8);
        o.write(b.length);
        o.write(b, 0, b.length);
    }

    static void writeLen(ByteArrayOutputStream o, int len) {
        do {
            int d = len % 128;
            len /= 128;
            if (len > 0) d |= 128;
            o.write(d);
        } while (len > 0);
    }

    static byte[] packet(int header, byte[] body) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(body.length + 5);
        o.write(header);
        writeLen(o, body.length);
        o.write(body, 0, body.length);
        return o.toByteArray();
    }

    static byte[] connectPacket(String clientId, int keepAlive) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        writeStr(b, "MQTT");
        b.write(4);              // MQTT 3.1.1
        b.write(0x02);           // clean session
        b.write(keepAlive >> 8);
        b.write(keepAlive);
        writeStr(b, clientId);
        return packet(0x10, b.toByteArray());
    }

    static byte[] publishPacket(String topic, byte[] payload) {
        ByteArrayOutputStream b = new ByteArrayOutputStream(payload.length + topic.length() + 4);
        writeStr(b, topic);
        b.write(payload, 0, payload.length);
        return packet(0x30, b.toByteArray());   // QoS 0، بدون retain
    }

    static byte[] subscribePacket(int pid, String topic) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(pid >> 8);
        b.write(pid);
        writeStr(b, topic);
        b.write(0);              // QoS 0
        return packet(0x82, b.toByteArray());
    }

    static byte[] unsubscribePacket(int pid, String topic) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(pid >> 8);
        b.write(pid);
        writeStr(b, topic);
        return packet(0xA2, b.toByteArray());
    }

    static int readLen(InputStream in) throws IOException {
        int mult = 1, value = 0, d, n = 0;
        do {
            d = in.read();
            if (d < 0) throw new EOFException();
            value += (d & 127) * mult;
            mult *= 128;
            if (++n > 4) throw new IOException("bad length");
        } while ((d & 128) != 0);
        return value;
    }

    // ------------------------------------------------------------------ اتصال به یک بروکر

    private final class Bk implements Runnable {
        final int idx;
        final String host;
        final int port;
        volatile boolean up;
        volatile int fails;
        volatile String lastError = "";
        volatile Socket sock;
        final LinkedBlockingQueue<byte[]> q = new LinkedBlockingQueue<byte[]>();
        final AtomicLong queued = new AtomicLong();
        private int packetId;

        Bk(int idx, String host, int port) {
            this.idx = idx;
            this.host = host;
            this.port = port;
        }

        private synchronized int nextPid() {
            packetId = (packetId + 1) & 0xFFFF;
            if (packetId == 0) packetId = 1;
            return packetId;
        }

        /** @return false اگر بروکر وصل نیست، یا صف داده پر است */
        boolean send(byte[] pkt, boolean data) {
            if (!up) return false;
            if (data && queued.get() > MAX_QUEUE) return false;
            queued.addAndGet(pkt.length);
            q.offer(pkt);
            return true;
        }

        void sendSubscribe(String topic) { if (up) send(subscribePacket(nextPid(), topic), false); }

        void sendUnsubscribe(String topic) { if (up) send(unsubscribePacket(nextPid(), topic), false); }

        void shutdown() {
            up = false;
            Socket s = sock;
            if (s != null) {
                try { s.close(); } catch (IOException e) { /* ignore */ }
            }
        }

        public void run() {
            int delay = 2;
            while (running) {
                Socket s = null;
                try {
                    s = new Socket();
                    s.connect(new InetSocketAddress(host, port), 8000);
                    s.setTcpNoDelay(true);
                    s.setKeepAlive(true);
                    s.setSoTimeout(60000);
                    sock = s;
                    OutputStream out = s.getOutputStream();
                    DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(s.getInputStream(), 16384));
                    out.write(connectPacket("rs" + randHex(8), KEEPALIVE));
                    out.flush();
                    int b0 = in.read();
                    if (b0 != 0x20) throw new IOException("no connack");
                    int len = readLen(in);
                    byte[] ack = new byte[len];
                    in.readFully(ack);
                    if (len < 2 || ack[1] != 0) throw new IOException("refused");
                    q.clear();
                    queued.set(0);
                    up = true;
                    fails = 0;
                    lastError = "";
                    delay = 2;
                    startWriter(s, out);
                    for (String t : subs) sendSubscribe(t);
                    updateState();
                    readLoop(in);
                } catch (IOException e) {
                    lastError = describe(e);   // ارتباط قطع شد؛ دوباره تلاش می‌کنیم
                } catch (RuntimeException e) {
                    lastError = "error";       // خطای غیرمنتظره در پردازش پیام؛ دوباره وصل می‌شویم
                }
                up = false;
                fails++;
                if (s != null) {
                    try { s.close(); } catch (IOException e) { /* ignore */ }
                }
                if (!running) break;
                updateState();
                try {
                    Thread.sleep(delay * 1000L);
                } catch (InterruptedException e) {
                    break;
                }
                delay = Math.min(30, delay * 2);
            }
        }

        private void startWriter(final Socket s, final OutputStream out) {
            Thread w = new Thread(new Runnable() {
                public void run() {
                    try {
                        while (up && sock == s && running) {
                            byte[] p = q.poll(500, TimeUnit.MILLISECONDS);
                            if (p == null) continue;
                            queued.addAndGet(-p.length);
                            out.write(p);
                            out.flush();
                        }
                    } catch (Exception e) {
                        try { s.close(); } catch (IOException x) { /* ignore */ }
                    }
                }
            }, "rs-w-" + idx);
            w.setDaemon(true);
            w.start();
        }

        private void readLoop(DataInputStream in) throws IOException {
            while (running && up) {
                int b0 = in.read();
                if (b0 < 0) throw new EOFException();
                int len = readLen(in);
                if (len > 4 * 1024 * 1024) throw new IOException("too big");
                byte[] body = new byte[len];
                in.readFully(body);
                if ((b0 >> 4) != 3) continue;   // فقط PUBLISH مهم است
                int qos = (b0 >> 1) & 3;
                if (len < 2) continue;
                int tl = ((body[0] & 0xFF) << 8) | (body[1] & 0xFF);
                if (2 + tl > len) continue;
                String topic = new String(body, 2, tl, StandardCharsets.UTF_8);
                int off = 2 + tl;
                if (qos > 0) {
                    if (off + 2 > len) continue;
                    if (qos == 1) send(new byte[]{0x40, 0x02, body[off], body[off + 1]}, false);
                    off += 2;
                }
                onMessage(idx, topic, Arrays.copyOfRange(body, off, len));
            }
        }
    }
}
