package com.litfoxy.cast;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.util.Enumeration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * FoxyCast — one APK, two modes.
 * Phone = sender: MediaProjection -> hardware H.264 encoder -> TCP.
 * TV box = receiver: TCP -> hardware H.264 decoder -> SurfaceView.
 * Local WiFi only, no cloud, no account. Default 480p, adaptive bitrate,
 * auto-reconnect, keepalive pings/acks. In-app update check via GitHub.
 */
public class MainActivity extends Activity {
    static final int TCP_PORT = 48765;
    static final int UDP_PORT = 48766;
    static final int MAGIC = 0x464F5859; // "FOXY"
    static final String MIME = MediaFormat.MIMETYPE_VIDEO_AVC;
    // Update feed: version.json in the repo root, APK as a release asset.
    // NOTE: repo/release must be publicly readable for the app to fetch it
    // without a GitHub login. Android still asks the user to tap Install.
    static final String UPDATE_JSON_URL =
            "https://raw.githubusercontent.com/littlefoxy067/foxy-cast/main/version.json";

    private TextView status;
    private EditText ipField;
    private SurfaceView surfaceView;
    private LinearLayout menu;
    private Button receiveBtn, shareBtn, stopBtn, updateBtn;
    private volatile String updateApkUrl;
    private volatile String updateVersionName;
    private volatile boolean userStopping = false;
    private volatile long lastAckMs = 0;
    private WifiManager.WifiLock wifiLock;
    private PowerManager.WakeLock wakeLock;

    private volatile boolean running = false;
    private Thread worker;
    private Socket socket;
    private ServerSocket serverSocket;
    private DatagramSocket discoverySocket;

    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private MediaCodec encoder;
    private MediaCodec decoder;

    private int pendingW, pendingH, pendingDpi;
    private volatile boolean resizeRequested = false;
    private volatile int resizeW, resizeH;
    private DisplayManager.DisplayListener displayListener;
    private long lastResizeMs = 0;
    private String pendingIp;

    // ------------------------------------------------------------- UI
    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#070B18"));

        surfaceView = new SurfaceView(this);
        surfaceView.setVisibility(View.GONE);
        surfaceView.setOnClickListener(v -> {
            // Tap TV screen to bring back menu / Stop button.
            menu.setVisibility(menu.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
        });
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER));

        menu = new LinearLayout(this);
        menu.setOrientation(LinearLayout.VERTICAL);
        menu.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = dp(28);
        menu.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("🦊 FoxyCast");
        title.setTextColor(Color.parseColor("#FF7A1A"));
        title.setTextSize(38);
        title.setGravity(Gravity.CENTER);
        menu.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Fast screen sharing on your own WiFi\nSame app on phone + TV");
        sub.setTextColor(Color.parseColor("#9FB3C8"));
        sub.setTextSize(16);
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, dp(8), 0, dp(24));
        menu.addView(sub);

        receiveBtn = makeButton("📺  Receive on this TV");
        receiveBtn.setOnClickListener(v -> startReceiver());
        menu.addView(receiveBtn);

        TextView or = new TextView(this);
        or.setText("— or share from this device —");
        or.setTextColor(Color.parseColor("#5B7186"));
        or.setGravity(Gravity.CENTER);
        or.setPadding(0, dp(18), 0, dp(10));
        menu.addView(or);

        ipField = new EditText(this);
        ipField.setHint("TV IP address");
        ipField.setText("192.168.100.3");
        ipField.setTextColor(Color.WHITE);
        ipField.setHintTextColor(Color.parseColor("#5B7186"));
        ipField.setGravity(Gravity.CENTER);
        ipField.setTextSize(20);
        ipField.setSingleLine(true);
        menu.addView(ipField, matchWrap());

        Button discoverBtn = makeButton("🔍  Find TV on WiFi");
        discoverBtn.setOnClickListener(v -> discover());
        menu.addView(discoverBtn);

        shareBtn = makeButton("📱  Share my screen");
        shareBtn.setOnClickListener(v -> requestShare());
        menu.addView(shareBtn);

        stopBtn = makeButton("⏹  Stop");
        stopBtn.setVisibility(View.GONE);
        stopBtn.setOnClickListener(v -> stopAll("Stopped."));
        menu.addView(stopBtn);

        updateBtn = makeButton("⬇  Check for update");
        updateBtn.setOnClickListener(v -> {
            if (updateApkUrl != null) downloadUpdate();
            else checkUpdate(true);
        });
        menu.addView(updateBtn);

        status = new TextView(this);
        status.setText("This device IP: " + localIp() + "\nOn the TV tap Receive, on the phone tap Share.");
        status.setTextColor(Color.parseColor("#22D3EE"));
        status.setTextSize(16);
        status.setGravity(Gravity.CENTER);
        status.setPadding(0, dp(22), 0, 0);
        menu.addView(status);

        FrameLayout.LayoutParams menuLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        root.addView(menu, menuLp);
        setContentView(root);
        receiveBtn.requestFocus();
        // Silent update check on launch; only surfaces if a newer build exists.
        new Thread(() -> {
            try { Thread.sleep(1200); } catch (Exception ignored) {}
            checkUpdate(false);
        }).start();
    }

    // ------------------------------------------------------------- updater
    private int currentVersionCode() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
        } catch (Exception e) { return 0; }
    }

    private void checkUpdate(final boolean manual) {
        if (manual) setStatus("Checking for update…");
        new Thread(() -> {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(UPDATE_JSON_URL).openConnection();
                c.setConnectTimeout(6000);
                c.setReadTimeout(6000);
                c.setRequestProperty("Cache-Control", "no-cache");
                if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
                StringBuilder sb = new StringBuilder();
                byte[] buf = new byte[4096];
                InputStream in = c.getInputStream();
                int n;
                while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, "UTF-8"));
                String json = sb.toString();
                int remoteCode = jsonInt(json, "versionCode");
                String remoteName = jsonString(json, "versionName");
                String apkUrl = jsonString(json, "apkUrl");
                if (remoteCode > currentVersionCode() && apkUrl != null) {
                    updateApkUrl = apkUrl;
                    updateVersionName = remoteName;
                    runOnUiThread(() -> {
                        updateBtn.setText("⬇  Update v" + remoteName + " available — tap to install");
                        status.setText("Update v" + remoteName + " available 🦊 Tap the update button.");
                    });
                } else if (manual) {
                    setStatus("You're on the latest FoxyCast ✅");
                }
            } catch (Exception e) {
                if (manual) setStatus("Update check failed (" + e.getMessage()
                        + ").\nRepo/release must be public for in-app updates.");
            } finally {
                if (c != null) c.disconnect();
            }
        }).start();
    }

    private static int jsonInt(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(\\d+)").matcher(json);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }
    private static String jsonString(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        return m.find() ? m.group(1) : null;
    }

    private void downloadUpdate() {
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            setStatus("Allow FoxyCast to install updates, then tap update again.");
            try {
                Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception ignored) {}
            return;
        }
        final String url = updateApkUrl;
        updateBtn.setEnabled(false);
        setStatus("Downloading update v" + updateVersionName + "…");
        new Thread(() -> {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(30000);
                c.setInstanceFollowRedirects(true);
                if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
                int total = c.getContentLength();
                File out = UpdateProvider.updateFile(this);
                FileOutputStream fos = new FileOutputStream(out);
                InputStream in = c.getInputStream();
                byte[] buf = new byte[32768];
                long done = 0;
                int n, lastPct = -1;
                while ((n = in.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                    done += n;
                    if (total > 0) {
                        int pct = (int) (done * 100 / total);
                        if (pct != lastPct) {
                            lastPct = pct;
                            setStatus("Downloading update… " + pct + "%");
                        }
                    }
                }
                fos.close();
                if (done < 10000) throw new Exception("Download too small");
                setStatus("Update downloaded. Tap Install when Android asks 🦊");
                runOnUiThread(() -> {
                    updateBtn.setEnabled(true);
                    Intent i = new Intent(Intent.ACTION_VIEW);
                    i.setDataAndType(Uri.parse("content://com.litfoxy.cast.update/update.apk"),
                            "application/vnd.android.package-archive");
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_ACTIVITY_NEW_TASK);
                    try { startActivity(i); }
                    catch (Exception e) { setStatus("Could not open installer: " + e.getMessage()); }
                });
            } catch (Exception e) {
                setStatus("Update download failed: " + e.getMessage());
                runOnUiThread(() -> updateBtn.setEnabled(true));
            } finally {
                if (c != null) c.disconnect();
            }
        }).start();
    }

    // ------------------------------------------------------------- locks
    private void acquireLocks() {
        try {
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wm != null) wifiLock = wm.createWifiLock(
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "foxycast");
            }
            if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
        } catch (Exception ignored) {}
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) wakeLock = pm.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK, "foxycast:cast");
            }
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire(4 * 60 * 60 * 1000L);
        } catch (Exception ignored) {}
    }
    private void releaseLocks() {
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception ignored) {}
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) {}
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }
    private LinearLayout.LayoutParams matchWrap() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(6), 0, dp(6));
        return lp;
    }
    private Button makeButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(20);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(Color.parseColor("#16233D"));
        b.setPadding(dp(16), dp(16), dp(16), dp(16));
        b.setFocusable(true);
        LinearLayout.LayoutParams lp = matchWrap();
        b.setLayoutParams(lp);
        return b;
    }
    private void setStatus(final String s) {
        runOnUiThread(() -> status.setText(s));
    }
    private void setTvImmersive(final boolean on) {
        runOnUiThread(() -> {
            try {
                View decor = getWindow().getDecorView();
                if (on) {
                    decor.setSystemUiVisibility(
                            View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
                } else {
                    decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
                }
            } catch (Exception ignored) {}
        });
    }

    private void setBusyUi(final boolean busy, final boolean receiving) {
        if (!receiving) setTvImmersive(false);
        runOnUiThread(() -> {
            stopBtn.setVisibility(busy ? View.VISIBLE : View.GONE);
            receiveBtn.setEnabled(!busy);
            shareBtn.setEnabled(!busy);
            surfaceView.setVisibility(receiving ? View.VISIBLE : View.GONE);
            if (receiving) menu.setVisibility(View.GONE);
            else menu.setVisibility(View.VISIBLE);
        });
    }

    static String localIp() {
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    String h = a.getHostAddress();
                    if (h != null && h.contains(".") && !h.startsWith("127.")) return h;
                }
            }
        } catch (Exception ignored) {}
        return "unknown";
    }

    // ------------------------------------------------------------- discovery
    private void discover() {
        setStatus("Searching WiFi for a FoxyCast TV…");
        new Thread(() -> {
            DatagramSocket ds = null;
            try {
                ds = new DatagramSocket();
                ds.setBroadcast(true);
                ds.setSoTimeout(2500);
                byte[] msg = "FOXYCAST_DISCOVER".getBytes("UTF-8");
                String[] targets = {"255.255.255.255", broadcastOf(localIp())};
                for (String t : targets) {
                    if (t == null) continue;
                    try {
                        ds.send(new DatagramPacket(msg, msg.length, InetAddress.getByName(t), UDP_PORT));
                    } catch (Exception ignored) {}
                }
                byte[] buf = new byte[256];
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                ds.receive(p);
                String reply = new String(p.getData(), 0, p.getLength(), "UTF-8").trim();
                // FOXYCAST_HERE <ip> <port>
                String[] parts = reply.split(" ");
                if (parts.length >= 2 && "FOXYCAST_HERE".equals(parts[0])) {
                    final String ip = parts[1];
                    runOnUiThread(() -> {
                        ipField.setText(ip);
                        status.setText("Found TV at " + ip + " ✅ Tap Share my screen.");
                    });
                } else {
                    setStatus("No TV answered. Check Receive is on, or type the TV IP.");
                }
            } catch (Exception e) {
                setStatus("No TV found. Check Receive is on + same WiFi, or type the TV IP.");
            } finally {
                if (ds != null) ds.close();
            }
        }).start();
    }
    private static String broadcastOf(String ip) {
        if (ip == null) return null;
        int i = ip.lastIndexOf('.');
        return i > 0 ? ip.substring(0, i + 1) + "255" : null;
    }
    private void startDiscoveryResponder() {
        new Thread(() -> {
            try {
                discoverySocket = new DatagramSocket(UDP_PORT);
                discoverySocket.setBroadcast(true);
                byte[] buf = new byte[256];
                while (running) {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    discoverySocket.receive(p);
                    String req = new String(p.getData(), 0, p.getLength(), "UTF-8").trim();
                    if ("FOXYCAST_DISCOVER".equals(req)) {
                        byte[] reply = ("FOXYCAST_HERE " + localIp() + " " + TCP_PORT).getBytes("UTF-8");
                        discoverySocket.send(new DatagramPacket(reply, reply.length, p.getAddress(), p.getPort()));
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (discoverySocket != null) discoverySocket.close();
            }
        }).start();
    }

    // ------------------------------------------------------------- receiver (TV)
    private void startReceiver() {
        if (running) return;
        running = true;
        userStopping = false;
        acquireLocks();
        setBusyUi(true, false);
        setStatus("Waiting for phone…\nThis TV IP: " + localIp() + "\nOn the phone open FoxyCast, tap Find TV, then Share.");
        startDiscoveryResponder();
        worker = new Thread(this::receiverLoop);
        worker.start();
    }

    private void receiverLoop() {
        try {
            serverSocket = new ServerSocket(TCP_PORT);
            serverSocket.setReuseAddress(true);
            while (running) {
                Socket s = serverSocket.accept();
                socket = s;
                s.setTcpNoDelay(true);
                try { s.setKeepAlive(true); } catch (Exception ignored) {}
                try { s.setReceiveBufferSize(256 * 1024); } catch (Exception ignored) {}
                try { receiveStream(s); }
                catch (Exception e) {
                    if (running) setStatus("Phone disconnected. Waiting again…\nThis TV IP: " + localIp());
                } finally {
                    closeQuietly(s);
                    releaseDecoder();
                    setBusyUi(running, false);
                }
            }
        } catch (Exception e) {
            if (running) setStatus("Receiver error: " + e.getMessage());
        }
    }

    private void receiveStream(Socket s) throws Exception {
        // No frame/ping for 8s = dead link; close so the phone auto-reconnects.
        s.setSoTimeout(8000);
        DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 256 * 1024));
        int magic = in.readInt();
        if (magic != MAGIC) throw new Exception("Not FoxyCast");
        int version = in.readInt();
        final int w = in.readInt();
        final int h = in.readInt();
        if ((version != 1 && version != 2) || w < 16 || h < 16 || w > 3840 || h > 3840)
            throw new Exception("Bad stream header");

        // Ack keepalive: tell the phone every second that the TV is alive.
        final boolean[] ackAlive = {true};
        Thread ackThread = new Thread(() -> {
            try {
                java.io.OutputStream os = s.getOutputStream();
                while (ackAlive[0] && running) {
                    os.write('K');
                    os.flush();
                    Thread.sleep(1000);
                }
            } catch (Exception ignored) {}
        });
        ackThread.setDaemon(true);
        ackThread.start();

        try {
            // Show surface fitted to screen, preserving aspect.
            final Object lock = new Object();
            final boolean[] surfaceReady = {false};
            runOnUiThread(() -> {
                DisplayMetrics dm = getResources().getDisplayMetrics();
                float streamAspect = (float) w / h;
                float tvAspect = (float) dm.widthPixels / dm.heightPixels;
                int viewW, viewH;
                if (Math.abs(streamAspect - tvAspect) / tvAspect < 0.02f) {
                    // Same shape (e.g. landscape phone on 16:9 TV): exact
                    // fullscreen, no letterbox bars, no crop, no stretch.
                    viewW = dm.widthPixels;
                    viewH = dm.heightPixels;
                } else {
                    // Different shape: fit whole picture, preserve aspect.
                    // Bars are unavoidable without cropping/stretching.
                    float scale = Math.min((float) dm.widthPixels / w,
                            (float) dm.heightPixels / h);
                    viewW = (int) (w * scale);
                    viewH = (int) (h * scale);
                }
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                        viewW, viewH, Gravity.CENTER);
                surfaceView.setLayoutParams(lp);
                surfaceView.setVisibility(View.VISIBLE);
                menu.setVisibility(View.GONE);
                setTvImmersive(true);
                SurfaceHolder holder = surfaceView.getHolder();
                if (holder.getSurface() != null && holder.getSurface().isValid()) {
                    synchronized (lock) { surfaceReady[0] = true; lock.notifyAll(); }
                } else {
                    holder.addCallback(new SurfaceHolder.Callback() {
                        @Override public void surfaceCreated(SurfaceHolder hh) {
                            synchronized (lock) { surfaceReady[0] = true; lock.notifyAll(); }
                        }
                        @Override public void surfaceChanged(SurfaceHolder hh, int f, int ww, int hh2) {}
                        @Override public void surfaceDestroyed(SurfaceHolder hh) {}
                    });
                }
            });
            synchronized (lock) {
                long deadline = System.currentTimeMillis() + 5000;
                while (!surfaceReady[0] && System.currentTimeMillis() < deadline) lock.wait(200);
            }
            Surface surface = surfaceView.getHolder().getSurface();
            if (surface == null || !surface.isValid()) throw new Exception("No display surface");

            MediaFormat fmt = MediaFormat.createVideoFormat(MIME, w, h);
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024);
            if (Build.VERSION.SDK_INT >= 30) {
                try { fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1); } catch (Exception ignored) {}
            }
            decoder = MediaCodec.createDecoderByType(MIME);
            decoder.configure(fmt, surface, null, 0);
            decoder.start();
            setStatus("Receiving " + w + "x" + h + " 🦊");

            // Drain decoded frames on their own thread so the decoder never
            // stalls waiting for the network reader (old freeze/hang cause).
            final MediaCodec dec = decoder;
            final boolean[] drainAlive = {true};
            Thread drain = new Thread(() -> {
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                while (drainAlive[0]) {
                    try {
                        int outIdx = dec.dequeueOutputBuffer(info, 10000);
                        if (outIdx >= 0) dec.releaseOutputBuffer(outIdx, info.size > 0);
                    } catch (Exception e) { break; }
                }
            });
            drain.setDaemon(true);
            drain.start();

            byte[] frame = new byte[512 * 1024];
            boolean dropUntilKeyframe = false;
            try {
                while (running) {
                    int len = in.readInt();
                    int flags = in.readInt();
                    long pts = in.readLong();
                    if (len == 0) continue; // keepalive ping from phone
                    if (len < 0 || len > 4 * 1024 * 1024) throw new Exception("Bad frame size " + len);
                    if (frame.length < len) frame = new byte[len];
                    in.readFully(frame, 0, len);

                    boolean isKey = (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    boolean isConfig = (flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    if (dropUntilKeyframe && !isKey && !isConfig) continue;

                    // Wait properly for a decoder input buffer. Never truncate
                    // a frame (that corrupts the stream and hangs weak decoders).
                    int inIdx = decoder.dequeueInputBuffer(isKey || isConfig ? 500000 : 60000);
                    if (inIdx < 0) {
                        dropUntilKeyframe = true;
                        continue;
                    }
                    ByteBuffer buf = decoder.getInputBuffer(inIdx);
                    if (buf == null || len > buf.capacity()) {
                        decoder.queueInputBuffer(inIdx, 0, 0, pts, 0);
                        dropUntilKeyframe = true;
                        continue;
                    }
                    buf.clear();
                    buf.put(frame, 0, len);
                    decoder.queueInputBuffer(inIdx, 0, len, pts, flags);
                    if (isKey || isConfig) dropUntilKeyframe = false;
                }
            } finally {
                drainAlive[0] = false;
            }
        } finally {
            ackAlive[0] = false;
        }
    }

    private void releaseDecoder() {
        try { if (decoder != null) { decoder.stop(); decoder.release(); } } catch (Exception ignored) {}
        decoder = null;
    }

    // ------------------------------------------------------------- sender (phone)
    private void requestShare() {
        if (running) return;
        pendingIp = ipField.getText().toString().trim();
        if (pendingIp.isEmpty()) { setStatus("Type the TV IP first, or tap Find TV."); return; }
        if (Build.VERSION.SDK_INT >= 33) {
            try { requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 7); }
            catch (Exception ignored) {}
        }
        MediaProjectionManager mpm =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm == null) { setStatus("Screen capture not supported on this device."); return; }
        startActivityForResult(mpm.createScreenCaptureIntent(), 42);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != 42) return;
        if (resultCode != RESULT_OK || data == null) {
            setStatus("Screen share permission denied.");
            return;
        }
        // Foreground service first (required on Android 14+).
        CastService.started = false;
        Intent svc = new Intent(this, CastService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
        else startService(svc);

        MediaProjectionManager mpm =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        projection = mpm.getMediaProjection(resultCode, data);
        if (projection == null) { setStatus("Could not start screen capture."); return; }
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() {
                // Android itself ended capture (not our Stop button). The
                // projection token is single-use, so this needs a fresh tap.
                if (running && !userStopping)
                    stopAll("Screen capture stopped by Android. Tap Share to start again.");
            }
        }, null);

        DisplayMetrics dm = getResources().getDisplayMetrics();
        pendingDpi = dm.densityDpi;
        int[] dims = streamDims(dm.widthPixels, dm.heightPixels);
        pendingW = dims[0];
        pendingH = dims[1];
        registerRotationWatcher();

        running = true;
        userStopping = false;
        acquireLocks();
        setBusyUi(true, false);
        setStatus("Connecting to TV " + pendingIp + "…");
        worker = new Thread(this::senderLoop);
        worker.start();
    }
    private static int even(int v) { return Math.max(16, v & ~1); }

    /** 480p stream size for a given phone orientation, aspect preserved. */
    private static int[] streamDims(int realW, int realH) {
        float scale = Math.min(854f / Math.max(realW, realH),
                480f / Math.min(realW, realH));
        if (scale > 1f) scale = 1f;
        return new int[]{even((int) (realW * scale)), even((int) (realH * scale))};
    }

    /** Phone rotated while sharing (even with FoxyCast in background):
     *  ask the sender thread to rebuild encoder at the new orientation.
     *  TV then gets a fresh stream header and refits fullscreen. */
    private void registerRotationWatcher() {
        unregisterRotationWatcher();
        try {
            DisplayManager dmgr = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
            if (dmgr == null) return;
            displayListener = new DisplayManager.DisplayListener() {
                @Override public void onDisplayAdded(int id) {}
                @Override public void onDisplayRemoved(int id) {}
                @Override public void onDisplayChanged(int id) { checkRotation(); }
            };
            dmgr.registerDisplayListener(displayListener, new Handler(Looper.getMainLooper()));
        } catch (Exception ignored) {}
    }
    private void unregisterRotationWatcher() {
        try {
            if (displayListener != null) {
                DisplayManager dmgr = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
                if (dmgr != null) dmgr.unregisterDisplayListener(displayListener);
            }
        } catch (Exception ignored) {}
        displayListener = null;
    }
    private void checkRotation() {
        if (!running || userStopping) return;
        try {
            Point real = new Point();
            getWindowManager().getDefaultDisplay().getRealSize(real);
            if (real.x <= 0 || real.y <= 0) return;
            boolean nowLandscape = real.x > real.y;
            boolean streamLandscape = pendingW > pendingH;
            if (nowLandscape == streamLandscape) return;
            long now = System.currentTimeMillis();
            if (now - lastResizeMs < 600) return; // debounce rotation flapping
            lastResizeMs = now;
            int[] dims = streamDims(real.x, real.y);
            resizeW = dims[0];
            resizeH = dims[1];
            resizeRequested = true;
        } catch (Exception ignored) {}
    }
    @Override public void onConfigurationChanged(android.content.res.Configuration cfg) {
        super.onConfigurationChanged(cfg);
        checkRotation();
    }

    /** Auto-reconnect: a TV decoder hiccup or WiFi drop no longer ends the
     *  share. Projection stays alive; only socket+encoder are rebuilt. */
    private void senderLoop() {
        int attempt = 0;
        while (running) {
            try {
                connectAndStream();
                attempt = 0;
            } catch (Exception e) {
                if (!running || userStopping) break;
                if ("RESIZE".equals(e.getMessage())) {
                    attempt = 0;
                    cleanupConnection();
                    try { Thread.sleep(200); } catch (Exception ignored) {}
                    continue;
                }
                attempt++;
                if (attempt > 10) {
                    setStatus("Share failed: " + e.getMessage()
                            + "\nCheck TV Receive is on, same WiFi, IP correct.");
                    break;
                }
                setStatus("Connection lost — reconnecting (" + attempt + ")…\nKeep Receive on on the TV.");
                cleanupConnection();
                try { Thread.sleep(Math.min(1000L * attempt, 4000L)); }
                catch (Exception ignored) {}
            }
        }
        stopSenderOnly();
        if (running) { running = false; setBusyUi(false, false); releaseLocks(); }
    }

    private void cleanupConnection() {
        closeQuietly(socket); socket = null;
        try { if (encoder != null) { encoder.stop(); encoder.release(); } } catch (Exception ignored) {}
        encoder = null;
    }

    private void connectAndStream() throws Exception {
        socket = new Socket();
        socket.setTcpNoDelay(true);
        try { socket.setKeepAlive(true); } catch (Exception ignored) {}
        try { socket.setSendBufferSize(128 * 1024); } catch (Exception ignored) {}
        socket.connect(new java.net.InetSocketAddress(pendingIp, TCP_PORT), 6000);
        final Socket sock = socket;
        lastAckMs = System.currentTimeMillis();
        // TV ack reader: silence for 8s means the link is dead -> reconnect.
        Thread ackReader = new Thread(() -> {
            try {
                InputStream in = sock.getInputStream();
                byte[] b = new byte[64];
                while (in.read(b) > 0) lastAckMs = System.currentTimeMillis();
            } catch (Exception ignored) {}
        });
        ackReader.setDaemon(true);
        ackReader.start();

        DataOutputStream out = new DataOutputStream(
                new BufferedOutputStream(sock.getOutputStream(), 128 * 1024));
        out.writeInt(MAGIC);
        out.writeInt(2);
        out.writeInt(pendingW);
        out.writeInt(pendingH);
        out.flush();

        int bitrate = 1_400_000;
        MediaFormat fmt = MediaFormat.createVideoFormat(MIME, pendingW, pendingH);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        try {
            fmt.setInteger(MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
        } catch (Exception ignored) {}
        try {
            fmt.setInteger(MediaFormat.KEY_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
        } catch (Exception ignored) {}
        if (Build.VERSION.SDK_INT >= 30) {
            try { fmt.setInteger(MediaFormat.KEY_LATENCY, 1); } catch (Exception ignored) {}
            try { fmt.setInteger(MediaFormat.KEY_PRIORITY, 0); } catch (Exception ignored) {}
        }
        MediaCodec oldEncoder = encoder;
        encoder = MediaCodec.createEncoderByType(MIME);
        encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        Surface inputSurface = encoder.createInputSurface();
        encoder.start();

        // Android 14+: foreground service must be up before createVirtualDisplay.
        long deadline = System.currentTimeMillis() + 3000;
        while (!CastService.started && System.currentTimeMillis() < deadline) Thread.sleep(50);
        if (virtualDisplay == null) {
            virtualDisplay = projection.createVirtualDisplay(
                    "FoxyCast", pendingW, pendingH, pendingDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    inputSurface, null, null);
        } else {
            virtualDisplay.resize(pendingW, pendingH, pendingDpi);
            virtualDisplay.setSurface(inputSurface);
        }
        if (oldEncoder != null && oldEncoder != encoder) {
            try { oldEncoder.stop(); oldEncoder.release(); } catch (Exception ignored) {}
        }
        setStatus("Sharing " + pendingW + "x" + pendingH + " to " + pendingIp + " 🦊\nTap Stop to end.");

        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        byte[] chunk = new byte[256 * 1024];
        boolean dropping = false;
        long lastSentMs = System.currentTimeMillis();
        long lastAdjustMs = lastSentMs;
        double writeEmaMs = 0;
        while (running) {
            if (resizeRequested) {
                resizeRequested = false;
                pendingW = resizeW;
                pendingH = resizeH;
                setStatus("Rotated — resizing to " + pendingW + "x" + pendingH + "…");
                throw new Exception("RESIZE");
            }
            if (System.currentTimeMillis() - lastAckMs > 8000)
                throw new Exception("TV stopped responding");
            int idx = encoder.dequeueOutputBuffer(info, 10000);
            if (idx < 0) {
                // Static screen: ping so the TV knows we're alive.
                if (System.currentTimeMillis() - lastSentMs > 2000) {
                    out.writeInt(0); out.writeInt(0); out.writeLong(0);
                    out.flush();
                    lastSentMs = System.currentTimeMillis();
                }
                continue;
            }
            boolean isKey = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
            boolean isConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
            ByteBuffer buf = encoder.getOutputBuffer(idx);
            if (buf != null && info.size > 0 && (!dropping || isKey || isConfig)) {
                buf.position(info.offset);
                buf.limit(info.offset + info.size);
                if (chunk.length < info.size) chunk = new byte[info.size];
                buf.get(chunk, 0, info.size);
                long t0 = System.currentTimeMillis();
                out.writeInt(info.size);
                out.writeInt(info.flags);
                out.writeLong(info.presentationTimeUs);
                out.write(chunk, 0, info.size);
                out.flush();
                long took = System.currentTimeMillis() - t0;
                writeEmaMs = writeEmaMs == 0 ? took : writeEmaMs * 0.8 + took * 0.2;
                lastSentMs = System.currentTimeMillis();
                if (isKey) dropping = false;
                if (took > 250) {
                    // Link is behind: drop until next keyframe instead of
                    // letting lag pile up into a hang.
                    dropping = true;
                    requestSyncFrame();
                }
            }
            encoder.releaseOutputBuffer(idx, false);
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;

            // Adaptive bitrate every 2s based on how hard writes are pushing.
            long now = System.currentTimeMillis();
            if (now - lastAdjustMs > 2000) {
                lastAdjustMs = now;
                int next = bitrate;
                if (writeEmaMs > 100 || dropping) next = Math.max(500_000, (int) (bitrate * 0.7));
                else if (writeEmaMs < 25 && bitrate < 2_000_000) next = Math.min(2_000_000, (int) (bitrate * 1.15));
                if (next != bitrate) {
                    bitrate = next;
                    try {
                        android.os.Bundle b = new android.os.Bundle();
                        b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrate);
                        encoder.setParameters(b);
                    } catch (Exception ignored) {}
                }
                writeEmaMs = 0;
            }
        }
    }

    private void requestSyncFrame() {
        try {
            android.os.Bundle b = new android.os.Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            encoder.setParameters(b);
        } catch (Exception ignored) {}
    }

    private void stopSenderOnly() {
        unregisterRotationWatcher();
        try { if (virtualDisplay != null) virtualDisplay.release(); } catch (Exception ignored) {}
        virtualDisplay = null;
        cleanupConnection();
        try { if (projection != null) projection.stop(); } catch (Exception ignored) {}
        projection = null;
        try { stopService(new Intent(this, CastService.class)); } catch (Exception ignored) {}
    }

    // ------------------------------------------------------------- common
    private void stopAll(final String msg) {
        boolean wasRunning = running;
        userStopping = true;
        running = false;
        releaseLocks();
        closeQuietly(socket); socket = null;
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        serverSocket = null;
        try { if (discoverySocket != null) discoverySocket.close(); } catch (Exception ignored) {}
        discoverySocket = null;
        releaseDecoder();
        stopSenderOnly();
        setBusyUi(false, false);
        if (wasRunning || msg != null) setStatus(msg + "\nThis device IP: " + localIp());
    }
    private static void closeQuietly(Socket s) {
        try { if (s != null) s.close(); } catch (Exception ignored) {}
    }

    @Override protected void onDestroy() {
        stopAll(null);
        super.onDestroy();
    }
}
