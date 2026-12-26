package com.litfoxy.cast;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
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
import java.nio.ByteBuffer;
import java.util.Enumeration;

/**
 * FoxyCast — one APK, two modes.
 * Phone = sender: MediaProjection -> hardware H.264 encoder -> TCP.
 * TV box = receiver: TCP -> hardware H.264 decoder -> SurfaceView.
 * Local WiFi only, no cloud, no account. Default 720p30.
 */
public class MainActivity extends Activity {
    static final int TCP_PORT = 48765;
    static final int UDP_PORT = 48766;
    static final int MAGIC = 0x464F5859; // "FOXY"
    static final String MIME = MediaFormat.MIMETYPE_VIDEO_AVC;

    private TextView status;
    private EditText ipField;
    private SurfaceView surfaceView;
    private LinearLayout menu;
    private Button receiveBtn, shareBtn, stopBtn;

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
    private void setBusyUi(final boolean busy, final boolean receiving) {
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
        DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 256 * 1024));
        int magic = in.readInt();
        if (magic != MAGIC) throw new Exception("Not FoxyCast");
        int version = in.readInt();
        final int w = in.readInt();
        final int h = in.readInt();
        if (version != 1 || w < 16 || h < 16 || w > 3840 || h > 3840) throw new Exception("Bad stream header");

        // Show surface fitted to screen, preserving aspect.
        final Object lock = new Object();
        final boolean[] surfaceReady = {false};
        runOnUiThread(() -> {
            DisplayMetrics dm = getResources().getDisplayMetrics();
            float scale = Math.min((float) dm.widthPixels / w, (float) dm.heightPixels / h);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    (int) (w * scale), (int) (h * scale), Gravity.CENTER);
            surfaceView.setLayoutParams(lp);
            surfaceView.setVisibility(View.VISIBLE);
            menu.setVisibility(View.GONE);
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
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024);
        if (Build.VERSION.SDK_INT >= 30) {
            try { fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1); } catch (Exception ignored) {}
        }
        decoder = MediaCodec.createDecoderByType(MIME);
        decoder.configure(fmt, surface, null, 0);
        decoder.start();
        setStatus("Receiving " + w + "x" + h + " 🦊");

        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        byte[] frame = new byte[512 * 1024];
        while (running) {
            int len = in.readInt();
            int flags = in.readInt();
            long pts = in.readLong();
            if (len <= 0 || len > 4 * 1024 * 1024) throw new Exception("Bad frame size " + len);
            if (frame.length < len) frame = new byte[len];
            in.readFully(frame, 0, len);

            int inIdx = decoder.dequeueInputBuffer(10000);
            if (inIdx >= 0) {
                ByteBuffer buf = decoder.getInputBuffer(inIdx);
                if (buf != null) {
                    buf.clear();
                    int n = Math.min(len, buf.capacity());
                    buf.put(frame, 0, n);
                    decoder.queueInputBuffer(inIdx, 0, n, pts, flags);
                }
            }
            // Render every decoded frame immediately — no queue, lowest lag.
            int outIdx;
            while ((outIdx = decoder.dequeueOutputBuffer(info, 0)) >= 0) {
                decoder.releaseOutputBuffer(outIdx, info.size > 0);
            }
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
            @Override public void onStop() { stopAll("Screen share stopped."); }
        }, null);

        DisplayMetrics dm = getResources().getDisplayMetrics();
        // 720p30 default: long side max 1280, keep aspect, even dimensions.
        float scale = Math.min(1280f / Math.max(dm.widthPixels, dm.heightPixels),
                720f / Math.min(dm.widthPixels, dm.heightPixels));
        if (scale > 1f) scale = 1f;
        pendingW = even((int) (dm.widthPixels * scale));
        pendingH = even((int) (dm.heightPixels * scale));
        pendingDpi = dm.densityDpi;

        running = true;
        setBusyUi(true, false);
        setStatus("Connecting to TV " + pendingIp + "…");
        worker = new Thread(this::senderLoop);
        worker.start();
    }
    private static int even(int v) { return Math.max(16, v & ~1); }

    private void senderLoop() {
        try {
            socket = new Socket();
            socket.setTcpNoDelay(true);
            try { socket.setSendBufferSize(256 * 1024); } catch (Exception ignored) {}
            socket.connect(new java.net.InetSocketAddress(pendingIp, TCP_PORT), 6000);
            DataOutputStream out = new DataOutputStream(
                    new BufferedOutputStream(socket.getOutputStream(), 256 * 1024));
            out.writeInt(MAGIC);
            out.writeInt(1);
            out.writeInt(pendingW);
            out.writeInt(pendingH);
            out.flush();

            MediaFormat fmt = MediaFormat.createVideoFormat(MIME, pendingW, pendingH);
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000);
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            if (Build.VERSION.SDK_INT >= 30) {
                try { fmt.setInteger(MediaFormat.KEY_LATENCY, 1); } catch (Exception ignored) {}
                try { fmt.setInteger(MediaFormat.KEY_PRIORITY, 0); } catch (Exception ignored) {}
            }
            encoder = MediaCodec.createEncoderByType(MIME);
            encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            Surface inputSurface = encoder.createInputSurface();
            encoder.start();

            // Android 14+: foreground service must be up before createVirtualDisplay.
            long deadline = System.currentTimeMillis() + 3000;
            while (!CastService.started && System.currentTimeMillis() < deadline) Thread.sleep(50);
            virtualDisplay = projection.createVirtualDisplay(
                    "FoxyCast", pendingW, pendingH, pendingDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    inputSurface, null, null);
            setStatus("Sharing " + pendingW + "x" + pendingH + " to " + pendingIp + " 🦊\nTap Stop to end.");

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            byte[] chunk = new byte[256 * 1024];
            while (running) {
                int idx = encoder.dequeueOutputBuffer(info, 10000);
                if (idx < 0) continue;
                ByteBuffer buf = encoder.getOutputBuffer(idx);
                if (buf != null && info.size > 0) {
                    buf.position(info.offset);
                    buf.limit(info.offset + info.size);
                    if (chunk.length < info.size) chunk = new byte[info.size];
                    buf.get(chunk, 0, info.size);
                    out.writeInt(info.size);
                    out.writeInt(info.flags);
                    out.writeLong(info.presentationTimeUs);
                    out.write(chunk, 0, info.size);
                    out.flush();
                }
                encoder.releaseOutputBuffer(idx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
        } catch (Exception e) {
            if (running) setStatus("Share failed: " + e.getMessage()
                    + "\nCheck TV Receive is on, same WiFi, IP correct.");
        } finally {
            stopSenderOnly();
            if (running) { running = false; setBusyUi(false, false); }
        }
    }

    private void stopSenderOnly() {
        try { if (virtualDisplay != null) virtualDisplay.release(); } catch (Exception ignored) {}
        virtualDisplay = null;
        try { if (encoder != null) { encoder.stop(); encoder.release(); } } catch (Exception ignored) {}
        encoder = null;
        try { if (projection != null) projection.stop(); } catch (Exception ignored) {}
        projection = null;
        try { stopService(new Intent(this, CastService.class)); } catch (Exception ignored) {}
    }

    // ------------------------------------------------------------- common
    private void stopAll(final String msg) {
        boolean wasRunning = running;
        running = false;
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
