package com.litfoxy.cast;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.content.pm.PackageManager;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.AudioTrack;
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
import android.os.Process;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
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
import java.util.concurrent.ArrayBlockingQueue;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * FoxyCast Phone (sender) / FoxyCast TV (receiver), separate APKs.
 * Phone: MediaProjection -> hardware H.264 + media audio -> TCP.
 * TV box: TCP -> hardware H.264 decoder -> SurfaceView + AudioTrack.
 * Local WiFi only. No touchpad, no remote-control, no Accessibility:
 * an external USB mouse / TV remote works on the TV app itself only
 * (Android native pointer/focus), it never taps the phone.
 */
public class MainActivity extends Activity {
    static final int TCP_PORT = 48765;
    static final int UDP_PORT = 48766;
    static final int MAGIC = 0x464F5859; // "FOXY"
    static final String MIME = MediaFormat.MIMETYPE_VIDEO_AVC;
    // v2.4 audio: raw PCM 48kHz stereo like PhoneCast (no ADPCM codec in
    // the path; ~1.5Mbps is trivial on WiFi). TV still decodes old ADPCM.
    static final int AUDIO_FLAG = 0x40000000;
    static final int AUDIO_RATE = 48000;
    static final int AUDIO_FRAMES = 960; // 20ms at 48kHz
    // Update feed: version.json in the repo root, APK as a release asset.
    // NOTE: repo/release must be publicly readable for the app to fetch it
    // without a GitHub login. Android still asks the user to tap Install.
    static final String UPDATE_JSON_URL = Flavor.UPDATE_JSON_URL;

    private TextView status;
    private EditText ipField;
    private SurfaceView surfaceView;
    private LinearLayout menu;
    private Button receiveBtn, shareBtn, stopBtn, updateBtn, phoneSoundBtn, tvStopBtn;
    private volatile boolean receiving = false;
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

    private volatile boolean phoneSoundOff = true; // TV only by default
    private volatile boolean audioCaptureActive = false;
    private volatile int receiverVersion = 0;
    private AudioRecord audioRecord;
    private Thread audioThread;
    private volatile boolean audioRunning = false;
    private final ArrayBlockingQueue<byte[]> audioQueue = new ArrayBlockingQueue<>(100);
    private boolean wasMusicMuted = false;
    private boolean weMutedMusic = false;
    private int savedMusicVolume = -1;
    private volatile boolean audioHeard = false;      // non-silent PCM captured
    private volatile boolean audioSilentWarned = false;
    private volatile boolean muteKilledAudio = false; // this ROM captures post-mute silence
    private volatile boolean lowVolumeFallback = false; // mute killed capture: phone at min volume, TV boosted
    private volatile int audioGain = 1;                 // PCM boost in low-volume fallback
    private volatile long audioCaptureStartMs = 0;
    private volatile long lastAudioHeardMs = 0;
    private volatile boolean tvAudioHeard = false;
    private AudioTrack audioTrack;
    private final ArrayBlockingQueue<byte[]> tvAudioQueue = new ArrayBlockingQueue<>(50);
    private volatile boolean tvAudioAlive = false;
    private volatile boolean tvAudioFailed = false;
    private volatile String audioError = ""; // exact capture failure, shown in status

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
        try { setVolumeControlStream(AudioManager.STREAM_MUSIC); } catch (Throwable ignored) {}

        FrameLayout root = new FrameLayout(this);
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{Color.parseColor("#070B18"), Color.parseColor("#0B1230"),
                        Color.parseColor("#160E2E")});
        root.setBackground(bg);

        surfaceView = new SurfaceView(this);
        surfaceView.setVisibility(View.GONE);
        // Touch fix: surface must not steal focus/touch from menu buttons.
        surfaceView.setFocusable(false);
        surfaceView.setFocusableInTouchMode(false);
        if (Flavor.IS_TV) installTvSurfaceTouch();
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER));

        menu = new LinearLayout(this);
        menu.setOrientation(LinearLayout.VERTICAL);
        menu.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = dp(Flavor.IS_TV ? 36 : 24);
        menu.setPadding(pad, pad, pad, pad);
        // Foxy glass card: dark translucent, cyan edge, soft corners.
        menu.setBackground(glass(Color.argb(190, 13, 22, 45),
                Color.argb(120, 34, 211, 238), dp(28), dp(1)));

        TextView title = new TextView(this);
        title.setText(Flavor.IS_TV ? "🦊 FoxyCast TV" : "🦊 FoxyCast Phone");
        title.setTextColor(Color.parseColor("#FF7A1A"));
        title.setTextSize(Flavor.IS_TV ? 48 : 36);
        title.setGravity(Gravity.CENTER);
        menu.addView(title);

        TextView sub = new TextView(this);
        sub.setText(Flavor.IS_TV ? "Receiver only — tap Receive, then share from FoxyCast Phone" : "Sender only — share this phone to FoxyCast TV");
        sub.setTextColor(Color.parseColor("#22D3EE"));
        sub.setTextSize(16);
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, dp(8), 0, dp(24));
        menu.addView(sub);

        if (Flavor.IS_TV) {
            receiveBtn = makeButton("📺  Receive on this TV", true);
            receiveBtn.setOnClickListener(v -> startReceiver());
            menu.addView(receiveBtn);
            Button testToneBtn = makeButton("🔊  Test TV sound");
            testToneBtn.setOnClickListener(v -> playTestTone());
            menu.addView(testToneBtn);
        }

        if (!Flavor.IS_TV) {
            ipField = new EditText(this);
            ipField.setHint("TV IP address");
            ipField.setText("192.168.100.3");
            ipField.setTextColor(Color.WHITE);
            ipField.setHintTextColor(Color.parseColor("#5B7186"));
            ipField.setGravity(Gravity.CENTER);
            ipField.setTextSize(20);
            ipField.setSingleLine(true);
            ipField.setBackground(glass(Color.argb(160, 7, 11, 24),
                    Color.argb(140, 34, 211, 238), dp(16), dp(1)));
            ipField.setPadding(dp(16), dp(14), dp(16), dp(14));
            menu.addView(ipField, matchWrap());

            Button discoverBtn = makeButton("🔍  Find TV on WiFi");
            discoverBtn.setOnClickListener(v -> discover());
            menu.addView(discoverBtn);

            shareBtn = makeButton("📱  Share my screen", true);
            shareBtn.setOnClickListener(v -> requestShare());
            menu.addView(shareBtn);

            phoneSoundBtn = makeButton(phoneSoundLabel());
            phoneSoundBtn.setOnClickListener(v -> {
                phoneSoundOff = !phoneSoundOff;
                phoneSoundBtn.setText(phoneSoundLabel());
                if (phoneSoundOff) {
                    muteKilledAudio = false;
                    lowVolumeFallback = false;
                    audioGain = 1;
                    // Never mute unless audio capture is actually
                    // running and heard: muting with no capture just
                    // silences the phone with no sound on the TV.
                    if (running && audioCaptureActive && audioHeard) applyPhoneMute();
                    else if (running) setStatus("Phone sound OFF — phone will mute only once media audio is captured and going to the TV. Not muted yet.");
                    else setStatus("Phone sound OFF — phone will mute when sharing starts and audio is captured.");
                } else restorePhoneMute();
            });
            menu.addView(phoneSoundBtn);

        }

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
        status.setText("This device IP: " + localIp()
                + (Flavor.IS_TV ? "\nTap Receive, then share from your phone."
                        : "\nAndroid " + Build.VERSION.RELEASE + " (SDK "
                          + Build.VERSION.SDK_INT + ")\nTap Find TV, then Share my screen."));
        status.setTextColor(Color.parseColor("#22D3EE"));
        status.setTextSize(16);
        status.setGravity(Gravity.CENTER);
        status.setPadding(dp(16), dp(14), dp(16), dp(14));
        status.setBackground(glass(Color.argb(140, 7, 11, 24),
                Color.argb(90, 34, 211, 238), dp(18), dp(1)));
        LinearLayout.LayoutParams statusLp = matchWrap();
        statusLp.setMargins(0, dp(18), 0, 0);
        status.setLayoutParams(statusLp);
        menu.addView(status);

        // Scrollable menu: on phones the buttons used to overflow the
        // screen and look like touch was turned off.
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        ScrollView.LayoutParams menuLp2 = new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT);
        int m = dp(Flavor.IS_TV ? 48 : 16);
        menuLp2.setMargins(m, m, m, m);
        scroll.addView(menu, menuLp2);
        root.addView(scroll, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        // Always-visible touchable Stop while receiving on TV.
        tvStopBtn = makeButton("⏹ Stop");
        tvStopBtn.setVisibility(View.GONE);
        tvStopBtn.setOnClickListener(v -> stopAll("Stopped."));
        FrameLayout.LayoutParams stopLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        stopLp.setMargins(dp(12), dp(12), dp(12), dp(12));
        root.addView(tvStopBtn, stopLp);
        setContentView(root);
        if (Flavor.IS_TV && receiveBtn != null) receiveBtn.requestFocus();
        else if (shareBtn != null) shareBtn.requestFocus();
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
                c = (HttpURLConnection) new URL(UPDATE_JSON_URL + "?t=" + System.currentTimeMillis()).openConnection();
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
        boolean canInstall = true;
        try {
            if (Build.VERSION.SDK_INT >= 26)
                canInstall = getPackageManager().canRequestPackageInstalls();
        } catch (Throwable ignored) { canInstall = true; }
        if (!canInstall) {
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
                    i.setDataAndType(Uri.parse("content://" + getPackageName() + ".update/update.apk"),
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
        } catch (Throwable ignored) {}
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
    private GradientDrawable glass(int fill, int stroke, int radius, int strokeW) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radius);
        d.setStroke(strokeW, stroke);
        return d;
    }
    private Button makeButton(String text) { return makeButton(text, false); }
    private Button makeButton(String text, boolean primary) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(Flavor.IS_TV ? 24 : 19);
        b.setTextColor(Color.WHITE);
        b.setAllCaps(false);
        // Foxy glass: primary = orange fox gradient, others dark glass
        // with cyan edge. Focused (TV remote) = bright orange border.
        GradientDrawable normal;
        if (primary) {
            normal = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                    new int[]{Color.parseColor("#FF7A1A"), Color.parseColor("#FF3D68")});
            normal.setCornerRadius(dp(18));
            normal.setStroke(dp(1), Color.argb(160, 255, 190, 120));
        } else {
            normal = glass(Color.argb(170, 18, 32, 61),
                    Color.argb(110, 34, 211, 238), dp(18), dp(1));
        }
        GradientDrawable focused = glass(Color.argb(220, 30, 45, 82),
                Color.parseColor("#FF7A1A"), dp(18), dp(3));
        if (primary) {
            focused = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                    new int[]{Color.parseColor("#FF9A3D"), Color.parseColor("#FF5C85")});
            focused.setCornerRadius(dp(18));
            focused.setStroke(dp(3), Color.WHITE);
        }
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, focused);
        states.addState(new int[]{android.R.attr.state_pressed}, focused);
        states.addState(new int[]{}, normal);
        b.setBackground(states);
        b.setPadding(dp(18), dp(Flavor.IS_TV ? 20 : 15), dp(18), dp(Flavor.IS_TV ? 20 : 15));
        b.setFocusable(true);
        LinearLayout.LayoutParams lp = matchWrap();
        b.setLayoutParams(lp);
        return b;
    }
    private String phoneSoundLabel() {
        return phoneSoundOff ? "🔇  Phone sound OFF — audio on TV"
                             : "🔊  Phone sound ON — audio on both";
    }
    private void setStatus(final String s) {
        runOnUiThread(() -> status.setText(s));
    }
    private void setTvImmersive(final boolean on) {
        runOnUiThread(() -> {
            try {
                View decor = getWindow().getDecorView();
                if (on) {
                    // Fullscreen video, but never hide navigation/touch UI.
                    decor.setSystemUiVisibility(
                            View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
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
            if (receiveBtn != null) receiveBtn.setEnabled(!busy);
            if (shareBtn != null) shareBtn.setEnabled(!busy);
            if (tvStopBtn != null) {
                tvStopBtn.setVisibility(receiving ? View.VISIBLE : View.GONE);
                if (receiving) tvStopBtn.bringToFront();
            }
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


    // ------------------------------------------------------------- TV mouse/remote (TV app only)
    /** External USB mouse / touch on the TV controls the TV app itself
     *  only: click/tap the mirrored picture to show/hide the menu (Stop
     *  stays visible). Android draws the real mouse pointer natively.
     *  Nothing is sent to the phone; there is no phone tapping. */
    private void installTvSurfaceTouch() {
        surfaceView.setOnTouchListener((v, e) -> {
            if (!receiving) return false;
            if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                menu.setVisibility(menu.getVisibility() == View.VISIBLE
                        ? View.GONE : View.VISIBLE);
                if (tvStopBtn != null) tvStopBtn.bringToFront();
                if (menu.getVisibility() == View.VISIBLE && receiveBtn != null)
                    receiveBtn.requestFocus();
            }
            return true;
        });
    }

    /** TV remote works on the TV app itself: D-pad/OK navigate the menu
     *  buttons normally; Menu/Back/OK while receiving shows the menu. */
    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (!receiving || e.getAction() != KeyEvent.ACTION_DOWN)
            return super.dispatchKeyEvent(e);
        if (menu.getVisibility() == View.VISIBLE) {
            if (e.getKeyCode() == KeyEvent.KEYCODE_MENU
                    || e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                menu.setVisibility(View.GONE);
                return true;
            }
            return super.dispatchKeyEvent(e);
        }
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                menu.setVisibility(View.VISIBLE);
                if (tvStopBtn != null) tvStopBtn.bringToFront();
                if (receiveBtn != null) receiveBtn.requestFocus();
                return true;
            default:
                return super.dispatchKeyEvent(e);
        }
    }

    // ------------------------------------------------------------- receiver (TV)
    private void startReceiver() {
        if (!Flavor.IS_TV || running) return;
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
                catch (Throwable e) {
                    if (running) setStatus("Stream ended (" + e + "). Waiting again…\nThis TV IP: " + localIp());
                } finally {
                    closeQuietly(s);
                    releaseDecoder();
                    setBusyUi(running, false);
                }
            }
        } catch (Throwable e) {
            if (running) setStatus("Receiver error: " + e);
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
        if ((version < 1 || version > 3) || w < 16 || h < 16 || w > 3840 || h > 3840)
            throw new Exception("Bad stream header");

        // Ack keepalive: tell the phone every second that the TV is alive.
        final boolean[] ackAlive = {true};
        receiving = true;
        Thread ackThread = new Thread(() -> {
            try {
                java.io.OutputStream os = s.getOutputStream();
                synchronized (os) { os.write('3'); os.flush(); }
                while (ackAlive[0] && running) {
                    synchronized (os) { os.write('K'); os.flush(); }
                    Thread.sleep(1000);
                }
            } catch (Throwable ignored) {}
        });
        ackThread.setDaemon(true);
        ackThread.start();

        try {
            // Show surface fitted to screen, preserving aspect.
            final Object lock = new Object();
            final boolean[] surfaceReady = {false};
            runOnUiThread(() -> {
                DisplayMetrics dm = getResources().getDisplayMetrics();
                int viewW, viewH;
                if (w > h) {
                    // Landscape: fill the whole TV, no gaps/background
                    // bars. Surface stretches to full screen (crop-fill
                    // look); slight stretch beats bars on a TV.
                    viewW = dm.widthPixels;
                    viewH = dm.heightPixels;
                } else {
                    // Portrait: fit whole picture, preserve aspect.
                    float scale = Math.min((float) dm.widthPixels / w,
                            (float) dm.heightPixels / h);
                    viewW = (int) (w * scale);
                    viewH = (int) (h * scale);
                }
                // v1 known-good: no setFixedSize (added v1.3, suspect on
                // MXQ), no accumulating holder callbacks. Just fit view.
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                        viewW, viewH, Gravity.CENTER);
                surfaceView.setLayoutParams(lp);
                surfaceView.setVisibility(View.VISIBLE);
                menu.setVisibility(View.GONE);
                setTvImmersive(true);
                synchronized (lock) { surfaceReady[0] = true; lock.notifyAll(); }
            });
            synchronized (lock) {
                long deadline = System.currentTimeMillis() + 5000;
                while (!surfaceReady[0] && System.currentTimeMillis() < deadline) lock.wait(200);
            }
            // Let the surface resize settle before configuring the decoder;
            // phone frames buffer in the socket meanwhile.
            try { Thread.sleep(300); } catch (Exception ignored) {}
            {
                long deadline = System.currentTimeMillis() + 5000;
                while (System.currentTimeMillis() < deadline) {
                    Surface sf = surfaceView.getHolder().getSurface();
                    if (sf != null && sf.isValid()) break;
                    try { Thread.sleep(100); } catch (Exception ignored) {}
                }
            }
            Surface surface = surfaceView.getHolder().getSurface();
            if (surface == null || !surface.isValid()) throw new Exception("No display surface");

            // v1 known-good decoder format (v1.3 removed these keys).
            MediaFormat fmt = MediaFormat.createVideoFormat(MIME, w, h);
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024);
            if (Build.VERSION.SDK_INT >= 30) {
                try { fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1); }
                catch (Throwable ignored) {}
            }
            try {
                decoder = MediaCodec.createDecoderByType(MIME);
                decoder.configure(fmt, surface, null, 0);
                decoder.start();
            } catch (Throwable first) {
                // Weak/spoofed TV decoder: release and retry once, plain.
                releaseDecoder();
                decoder = MediaCodec.createDecoderByType(MIME);
                decoder.configure(MediaFormat.createVideoFormat(MIME, w, h),
                        surface, null, 0);
                decoder.start();
            }
            setStatus("Receiving " + w + "x" + h + " 🦊");
            // TV audio starts lazily on the first audio packet (below), so
            // an audio failure can never take the video down at connect.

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
                    } catch (Throwable e) { break; }
                }
            });
            drain.setDaemon(true);
            drain.start();

            tvAudioFailed = false;
            tvAudioHeard = false;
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
                    if ((flags & AUDIO_FLAG) != 0) {
                        if (audioTrack == null && !tvAudioFailed) startTvAudio();
                        byte[] pkt = new byte[len];
                        System.arraycopy(frame, 0, pkt, 0, len);
                        if (!tvAudioQueue.offer(pkt)) {
                            tvAudioQueue.poll(); // drop oldest, stay live
                            tvAudioQueue.offer(pkt);
                        }
                        continue;
                    }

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
                stopTvAudio();
            }
        } finally {
            ackAlive[0] = false;
            receiving = false;
        }
    }

    // ------------------------------------------------------------- TV audio out
    private void startTvAudio() {
        stopTvAudio();
        try {
            // MXQ boxes often sit with STREAM_MUSIC muted / volume 0 (HDMI
            // volume is separate on the TV itself). Unmute + raise if zero,
            // take audio focus, max the track's own volume.
            try {
                AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                if (am != null) {
                    if (am.isStreamMute(AudioManager.STREAM_MUSIC))
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                                AudioManager.ADJUST_UNMUTE, 0);
                    int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    if (max > 0 && am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0)
                        am.setStreamVolume(AudioManager.STREAM_MUSIC,
                                Math.max(1, (max * 3) / 5), 0);
                    am.requestAudioFocus(null, AudioManager.STREAM_MUSIC,
                            AudioManager.AUDIOFOCUS_GAIN);
                }
            } catch (Throwable ignored) {}
            int minBuf = AudioTrack.getMinBufferSize(AUDIO_RATE,
                    AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(minBuf > 0 ? minBuf * 2 : 0, 16384);
            // Legacy constructor first: present on every Android, unlike
            // Builder paths that crash spoofed/old TV boxes. Builder with
            // USAGE_MEDIA as fallback if legacy won't initialise.
            AudioTrack track0 = null;
            try {
                @SuppressWarnings("deprecation")
                AudioTrack legacy = new AudioTrack(AudioManager.STREAM_MUSIC, AUDIO_RATE,
                        AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT,
                        bufSize, AudioTrack.MODE_STREAM);
                if (legacy.getState() == AudioTrack.STATE_INITIALIZED) track0 = legacy;
                else legacy.release();
            } catch (Throwable ignored) {}
            if (track0 == null && Build.VERSION.SDK_INT >= 23) {
                track0 = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(AUDIO_RATE)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                                .build())
                        .setBufferSizeInBytes(bufSize)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build();
            }
            if (track0 == null || track0.getState() != AudioTrack.STATE_INITIALIZED)
                throw new Exception("AudioTrack not initialized");
            try { track0.setVolume(1.0f); } catch (Throwable ignored) {}
            audioTrack = track0;
            audioTrack.play();
            tvAudioQueue.clear();
            tvAudioAlive = true;
            final AudioTrack track = audioTrack;
            Thread t = new Thread(() -> {
                boolean first = true;
                while (tvAudioAlive) {
                    try {
                        byte[] pkt = tvAudioQueue.poll(200,
                                java.util.concurrent.TimeUnit.MILLISECONDS);
                        if (pkt == null) continue;
                        if (tvAudioQueue.size() > 25) { // >500ms behind: resync
                            tvAudioQueue.clear();
                            continue;
                        }
                        if (first) { Thread.sleep(100); first = false; } // jitter/sync cushion
                        byte[] pcm = pkt.length == AUDIO_FRAMES * 4 ? pkt : decodeAdpcmPacket(pkt);
                        if (pcm != null) {
                            if (!tvAudioHeard && peakOf(pcm) > 200) {
                                tvAudioHeard = true;
                                setStatus("Receiving 🦊 🔊 audio on TV");
                            }
                            int wrote = track.write(pcm, 0, pcm.length);
                            if (wrote < 0) throw new Exception("AudioTrack write " + wrote);
                        }
                    } catch (Throwable e) { break; }
                }
            });
            t.setDaemon(true);
            t.start();
        } catch (Throwable e) {
            // Audio must never kill video. Remember failure for this stream
            // so we don't retry (and re-crash) on every packet.
            tvAudioFailed = true;
            tvAudioAlive = false;
            try { if (audioTrack != null) audioTrack.release(); } catch (Throwable ignored) {}
            audioTrack = null;
        }
    }
    /** Diagnostic: proves TV AudioTrack/HDMI path independent of phone. */
    private void playTestTone() {
        setStatus("Playing test tone on TV… if silent, TV volume/HDMI is the problem, not the phone.");
        new Thread(() -> {
            try {
                try {
                    AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                    if (am != null) {
                        if (am.isStreamMute(AudioManager.STREAM_MUSIC))
                            am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                                    AudioManager.ADJUST_UNMUTE, 0);
                        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                        if (max > 0 && am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0)
                            am.setStreamVolume(AudioManager.STREAM_MUSIC,
                                    Math.max(1, (max * 3) / 5), 0);
                    }
                } catch (Throwable ignored) {}
                int frames = AUDIO_RATE; // 1 second
                byte[] pcm = new byte[frames * 4];
                for (int i = 0; i < frames; i++) {
                    short v = (short) (Math.sin(2 * Math.PI * 880 * i / AUDIO_RATE) * 12000);
                    pcm[i * 4] = (byte) v; pcm[i * 4 + 1] = (byte) (v >> 8);
                    pcm[i * 4 + 2] = (byte) v; pcm[i * 4 + 3] = (byte) (v >> 8);
                }
                int minBuf = AudioTrack.getMinBufferSize(AUDIO_RATE,
                        AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
                @SuppressWarnings("deprecation")
                AudioTrack t = new AudioTrack(AudioManager.STREAM_MUSIC, AUDIO_RATE,
                        AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT,
                        Math.max(minBuf, pcm.length), AudioTrack.MODE_STREAM);
                t.play();
                t.write(pcm, 0, pcm.length);
                Thread.sleep(1100);
                t.stop(); t.release();
                setStatus("Test tone done. Heard it = TV sound path OK 🦊");
            } catch (Throwable e) {
                setStatus("Test tone failed: " + e.getClass().getSimpleName()
                        + ": " + e.getMessage());
            }
        }).start();
    }
    private void stopTvAudio() {
        tvAudioAlive = false;
        tvAudioQueue.clear();
        try { if (audioTrack != null) { audioTrack.stop(); audioTrack.release(); } }
        catch (Throwable ignored) {}
        audioTrack = null;
    }

    private void releaseDecoder() {
        try { if (decoder != null) { decoder.stop(); decoder.release(); } } catch (Throwable ignored) {}
        decoder = null;
    }

    // ------------------------------------------------------------- sender (phone)
    private void requestShare() {
        if (Flavor.IS_TV || running) return;
        pendingIp = ipField.getText().toString().trim();
        if (pendingIp.isEmpty()) { setStatus("Type the TV IP first, or tap Find TV."); return; }
        // RECORD_AUDIO must be granted BEFORE capture: Android requires it
        // for AudioPlaybackCapture (it is not used for the microphone).
        // Ask for it alone, with an explanation first. v2.2 bundled it
        // with POST_NOTIFICATIONS and silently shared video-only on
        // denial, so the dialog could be missed/denied unnoticed and
        // phone-mute never engaged (it waited for captured audio).
        if (Build.VERSION.SDK_INT >= 29
                && checkSelfPermission("android.permission.RECORD_AUDIO")
                        != PackageManager.PERMISSION_GRANTED) {
            boolean askedBefore = getSharedPreferences("foxycast", MODE_PRIVATE)
                    .getBoolean("askedRecordAudio", false);
            boolean canAskAgain = !askedBefore
                    || shouldShowRequestPermissionRationale("android.permission.RECORD_AUDIO");
            AlertDialog.Builder b = new AlertDialog.Builder(this)
                    .setTitle("🎙 Audio permission needed")
                    .setMessage("To send media sound to the TV, Android needs the "
                            + "Microphone permission (RECORD_AUDIO). FoxyCast never "
                            + "uses your microphone — it only captures other apps' "
                            + "media audio. Without it, sharing is video-only and "
                            + "sound stays on the phone.")
                    .setNegativeButton("Share video only", (d, w) -> launchCaptureIntent())
                    .setNeutralButton("Cancel", null);
            if (canAskAgain) {
                b.setPositiveButton("Allow", (d, w) -> {
                    getSharedPreferences("foxycast", MODE_PRIVATE).edit()
                            .putBoolean("askedRecordAudio", true).apply();
                    try {
                        requestPermissions(
                                new String[]{"android.permission.RECORD_AUDIO"}, 43);
                    } catch (Exception e) { showAudioPermissionDenied(); }
                });
            } else {
                // Permanently denied: system will not show the dialog again.
                b.setPositiveButton("Open Settings", (d, w) -> openAppSettings());
            }
            b.show();
            return;
        }
        launchCaptureIntent();
    }

    private void openAppSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
            setStatus("Allow Microphone permission for FoxyCast Phone, then tap Share again.");
        } catch (Exception e) {
            setStatus("Open Settings > Apps > FoxyCast Phone > Permissions > Microphone > Allow, then tap Share again.");
        }
    }

    private void showAudioPermissionDenied() {
        setStatus("Microphone permission denied — TV audio needs it. Allow it in Settings, or share video only.");
        new AlertDialog.Builder(this)
                .setTitle("🎙 Permission denied")
                .setMessage("Without the Microphone permission, Android blocks "
                        + "media-audio capture: the TV gets video only and sound "
                        + "stays on the phone. Allow it in Settings "
                        + "(Permissions > Microphone), then tap Share again.")
                .setPositiveButton("Open Settings", (d, w) -> openAppSettings())
                .setNegativeButton("Share video only", (d, w) -> launchCaptureIntent())
                .setNeutralButton("Cancel", null)
                .show();
    }

    @Override public void onRequestPermissionsResult(int requestCode,
            String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != 43) return;
        boolean granted = grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (granted) launchCaptureIntent();
        else showAudioPermissionDenied(); // never silently go video-only
    }

    private void launchCaptureIntent() {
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
        // Foreground service first AND actually foreground before
        // getMediaProjection (Android 14+ order, PhoneCast-style).
        CastService.started = false;
        Intent svc = new Intent(this, CastService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
        else startService(svc);
        beginProjection(resultCode, data, 0);
    }

    private void beginProjection(final int resultCode, final Intent data, final int tries) {
        if (!CastService.started && tries < 30) {
            new Handler(Looper.getMainLooper()).postDelayed(
                    () -> beginProjection(resultCode, data, tries + 1), 100);
            return;
        }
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
    // H.264 macroblocks are 16px. v1 stream dims happened to be multiples
    // of 16 (e.g. 576x1280) and worked; v1.1 480p gave e.g. 384x852,
    // which weak MXQ decoders can mishandle (crop/pop/black). Align to 16.
    private static int align16(int v) { return Math.max(16, (v / 16) * 16); }

    /** 480p stream size for a given phone orientation, aspect preserved. */
    private static int[] streamDims(int realW, int realH) {
        float scale = Math.min(854f / Math.max(realW, realH),
                480f / Math.min(realW, realH));
        if (scale > 1f) scale = 1f;
        return new int[]{align16((int) (realW * scale)), align16((int) (realH * scale))};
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
            } catch (Throwable e) {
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
        receiverVersion = 0;
        audioQueue.clear(); // no stale audio after reconnect/resize
        // TV ack reader: silence for 8s means the link is dead -> reconnect.
        // A '3' byte means the TV can receive audio (v1.2+); old TVs get
        // video only, exactly like v1.1.
        Thread ackReader = new Thread(() -> {
            try {
                java.io.BufferedInputStream in =
                        new java.io.BufferedInputStream(sock.getInputStream());
                int c;
                while ((c = in.read()) >= 0) {
                    lastAckMs = System.currentTimeMillis();
                    if (c == '3') receiverVersion = 3;
                    // 'K' keepalive: lastAckMs already updated
                }
            } catch (Throwable ignored) {}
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

        int bitrate = 2_000_000; // fixed, v1-style (was 4Mbps at 720p)
        MediaFormat fmt = MediaFormat.createVideoFormat(MIME, pendingW, pendingH);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        // v1 known-good: no forced Baseline profile / CBR mode. Some phone
        // encoders + MXQ decoders dislike that combo; default profile worked.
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
        // Audio only after video capture is up; failure = video-only.
        if (!audioCaptureActive) startAudioCapture();
        // Capture failed: do NOT mute the phone. Sound stays on the
        // phone (nowhere else for it to go) until capture works.
        setStatus("Sharing " + pendingW + "x" + pendingH + " to " + pendingIp + " 🦊\n"
                + (audioCaptureActive
                    ? (phoneSoundOff
                        ? "Audio capturing — phone mutes as soon as media audio is captured, sound comes from the TV. "
                        : "Audio capturing — sound on phone and TV. ")
                    : "Video only (audio capture unavailable: " + audioError + "). "
                      + "Phone NOT muted — sound stays on phone. ")
                + "Tap Stop to end.");

        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        byte[] chunk = new byte[256 * 1024];
        long lastSentMs = System.currentTimeMillis();
        while (running) {
            drainAudio(out);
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
                lastSentMs = System.currentTimeMillis();
            }
            encoder.releaseOutputBuffer(idx, false);
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;

        }
    }

    private void requestSyncFrame() {
        try {
            android.os.Bundle b = new android.os.Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            encoder.setParameters(b);
        } catch (Exception ignored) {}
    }

    // ------------------------------------------------------------- phone audio capture
    /** Capture other apps' media/game audio (Android 10+). Any failure =
     *  video-only share, phone sound untouched. Apps that opt out of
     *  playback capture (some DRM/music apps) produce silence by design. */
    private void startAudioCapture() {
        audioCaptureActive = false;
        // AudioPlaybackCapture exists from Android 10 = SDK 29.
        // Report the phone's real version so a wrong gate is visible
        // in a screenshot instead of a bare "Android <10".
        if (Build.VERSION.SDK_INT < 29) {
            audioError = "this phone reports Android " + Build.VERSION.RELEASE
                    + " (SDK " + Build.VERSION.SDK_INT
                    + "); playback capture needs Android 10+ (SDK 29+)";
            android.util.Log.e("FoxyCast", "Audio capture unavailable: " + audioError);
            return;
        }
        if (projection == null) { audioError = "no MediaProjection token (SDK "
                + Build.VERSION.SDK_INT + ")"; return; }
        if (checkSelfPermission("android.permission.RECORD_AUDIO")
                != PackageManager.PERMISSION_GRANTED) {
            audioError = "RECORD_AUDIO not granted (Android "
                    + Build.VERSION.RELEASE + ", SDK " + Build.VERSION.SDK_INT + ")";
            return;
        }
        audioError = "";
        try {
            AudioPlaybackCaptureConfiguration cfg =
                    new AudioPlaybackCaptureConfiguration.Builder(projection)
                            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                            .addMatchingUsage(AudioAttributes.USAGE_GAME)
                            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                            .build();
            int minBuf = AudioRecord.getMinBufferSize(AUDIO_RATE,
                    AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            audioRecord = new AudioRecord.Builder()
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(AUDIO_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                            .build())
                    .setBufferSizeInBytes(Math.max(minBuf * 2, AUDIO_FRAMES * 4 * 4))
                    .setAudioPlaybackCaptureConfig(cfg)
                    .build();
            if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED)
                throw new Exception("AudioRecord not initialized");
            audioRecord.startRecording();
            if (audioRecord.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
                throw new Exception("AudioRecord not recording");
            audioCaptureActive = true;
            audioRunning = true;
            lowVolumeFallback = false;
            audioGain = 1;
            audioHeard = false;
            audioSilentWarned = false;
            audioCaptureStartMs = System.currentTimeMillis();
            lastAudioHeardMs = 0;
            audioQueue.clear();
            ensurePhoneVolumeForCapture();
            audioThread = new Thread(() -> {
                try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO); }
                catch (Exception ignored) {}
                byte[] pcm = new byte[AUDIO_FRAMES * 4];
                AdpcmState left = new AdpcmState(), right = new AdpcmState();
                while (audioRunning) {
                    int filled = 0;
                    while (filled < pcm.length && audioRunning) {
                        int n = audioRecord.read(pcm, filled, pcm.length - filled);
                        if (n <= 0) break;
                        filled += n;
                    }
                    if (filled < pcm.length) {
                        if (audioRunning) {
                            try { Thread.sleep(20); } catch (Exception ignored) {}
                            continue;
                        }
                        break;
                    }
                    if (audioGain > 1) applyGain(pcm, audioGain);
                    onCapturedPcm(pcm);
                    byte[] pkt = pcm.clone(); // raw PCM, PhoneCast-style
                    if (!audioQueue.offer(pkt)) {
                        audioQueue.poll(); // drop oldest, stay live/synced
                        audioQueue.offer(pkt);
                    }
                }
            });
            audioThread.setDaemon(true);
            audioThread.start();
            // Do NOT mute yet: some ROMs capture post-mute silence, so
            // muting first = silent TV forever. onCapturedPcm mutes only
            // after real audio is heard, and auto-unmutes if that kills it.
        } catch (Throwable e) {
            audioCaptureActive = false;
            audioRunning = false;
            audioError = e.getClass().getSimpleName()
                    + (e.getMessage() != null ? ": " + e.getMessage() : "");
            android.util.Log.e("FoxyCast", "Audio capture unavailable", e);
            try { if (audioRecord != null) audioRecord.release(); } catch (Exception ignored) {}
            audioRecord = null;
        }
    }
    private void stopAudioCapture() {
        audioRunning = false;
        audioCaptureActive = false;
        try { if (audioRecord != null) { audioRecord.stop(); audioRecord.release(); } }
        catch (Exception ignored) {}
        audioRecord = null;
        audioQueue.clear();
        restorePhoneMute();
        lowVolumeFallback = false;
        audioGain = 1;
        audioHeard = false;
    }
    private static int peakOf(byte[] pcm) {
        int peak = 0;
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            int v = Math.abs((short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8)));
            if (v > peak) peak = v;
        }
        return peak;
    }
    /** Runs on the capture thread for every 20ms PCM block. */
    private void onCapturedPcm(byte[] pcm) {
        long now = System.currentTimeMillis();
        if (peakOf(pcm) > 200) {
            lastAudioHeardMs = now;
            if (!audioHeard) {
                audioHeard = true;
                maybeMutePhone();
                setStatus(phoneSoundOff && !lowVolumeFallback
                        ? "Sharing 🦊 🔊 audio captured — phone muted, sound on TV"
                        : "Sharing 🦊 🔊 audio captured — sending to TV");
            } else if (phoneSoundOff && !lowVolumeFallback && !weMutedMusic) {
                maybeMutePhone(); // enforce OFF if something unmuted us
            }
            return;
        }
        // Digital silence. Cases: nothing playing, app blocks capture
        // (DRM/opt-out, silence by design), or our mute killed capture.
        if (weMutedMusic && !lowVolumeFallback && audioHeard && lastAudioHeardMs > 0
                && now - lastAudioHeardMs > 2500) {
            // Was hearing audio, muted, now exact silence: this ROM
            // captures post-mute, so a hard mute also silences the TV.
            // Keep the toggle OFF: drop the phone to minimum volume
            // (barely audible) and boost the captured PCM for the TV.
            muteKilledAudio = true;
            enterLowVolumeFallback();
            setStatus("Sharing 🦊 🔇 phone at minimum volume — full mute killed TV audio on this phone, so TV audio is boosted instead");
        } else if (!audioHeard && !audioSilentWarned
                && now - audioCaptureStartMs > 4000) {
            audioSilentWarned = true;
            if (weMutedMusic && phoneSoundOff && !lowVolumeFallback) {
                // Muted before anything was captured: on post-mute ROMs
                // capture would stay silent forever. Probe at minimum
                // phone volume with TV-side gain instead.
                enterLowVolumeFallback();
                setStatus("Sharing 🦊 🔇 phone at minimum volume — play media, audio should come from the TV");
            } else {
                setStatus("Sharing 🦊 🔇 no audio captured yet — play media in an app that allows capture (local video/music/browser). Spotify/Netflix/DRM apps block capture = silence by Android design");
            }
        }
    }
    private void maybeMutePhone() {
        if (phoneSoundOff && audioHeard && !lowVolumeFallback) applyPhoneMute();
    }
    /** Capture can be post-volume on some ROMs: volume 0 / muted phone =
     *  silent capture. Only raise volume when phone sound is ON; when OFF
     *  we mute after first captured audio instead of blasting the phone. */
    private void ensurePhoneVolumeForCapture() {
        if (phoneSoundOff) return;
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            if (savedMusicVolume < 0) savedMusicVolume = cur;
            if (am.isStreamMute(AudioManager.STREAM_MUSIC) && !weMutedMusic)
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                        AudioManager.ADJUST_UNMUTE, 0);
            if (max > 0 && cur < Math.max(1, max / 4))
                am.setStreamVolume(AudioManager.STREAM_MUSIC,
                        Math.max(1, max / 2), 0);
        } catch (Throwable ignored) {}
    }
    /** Hard-mute phone media: stream-mute AND volume 0, verified. Toggle
     *  OFF must actually silence the phone (v2.2 only stream-muted, and
     *  only after captured audio, so a permission miss left it audible).
     *  Original volume/mute restored on stop or toggle ON. */
    private void applyPhoneMute() {
        // Hard rule: no running audio capture = no phone mute, ever.
        if (!phoneSoundOff || lowVolumeFallback || !audioCaptureActive) return;
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            if (!weMutedMusic) {
                wasMusicMuted = am.isStreamMute(AudioManager.STREAM_MUSIC);
                if (savedMusicVolume < 0)
                    savedMusicVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            }
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_MUTE, 0);
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0);
            weMutedMusic = true;
        } catch (Throwable ignored) {}
    }
    /** This ROM captures post-mute silence: minimum phone volume + PCM
     *  gain keeps the phone near-silent while the TV stays loud. */
    private void enterLowVolumeFallback() {
        lowVolumeFallback = true;
        audioGain = 12;
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_UNMUTE, 0);
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 1, 0);
        } catch (Throwable ignored) {}
    }
    private static void applyGain(byte[] pcm, int gain) {
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            int v = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            v = Math.max(-32768, Math.min(32767, v * gain));
            pcm[i] = (byte) v;
            pcm[i + 1] = (byte) (v >> 8);
        }
    }
    private void restorePhoneMute() {
        lowVolumeFallback = false;
        audioGain = 1;
        if (!weMutedMusic && savedMusicVolume < 0) return;
        boolean wasMuted = wasMusicMuted;
        int saved = savedMusicVolume;
        weMutedMusic = false;
        savedMusicVolume = -1;
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            if (!wasMuted)
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                        AudioManager.ADJUST_UNMUTE, 0);
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int target = saved > 0 ? saved : Math.max(1, max / 2);
            if (!wasMuted) am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
            else if (saved >= 0) am.setStreamVolume(AudioManager.STREAM_MUSIC, saved, 0);
        } catch (Throwable ignored) {}
    }
    /** Interleave queued audio packets into the video stream (same socket,
     *  written only from the sender thread). Old receiver = drop audio. */
    private void drainAudio(DataOutputStream out) throws Exception {
        if (receiverVersion < 3) { audioQueue.clear(); return; }
        byte[] pkt;
        int sent = 0;
        while (sent < 25 && (pkt = audioQueue.poll()) != null) {
            out.writeInt(pkt.length);
            out.writeInt(AUDIO_FLAG);
            out.writeLong(System.nanoTime() / 1000);
            out.write(pkt);
            sent++;
        }
        if (sent > 0) out.flush();
    }

    // ------------------------------------------------------------- IMA-ADPCM codec
    static final int[] ADPCM_STEP = {
        7,8,9,10,11,12,13,14,16,17,19,21,23,25,28,31,34,37,41,45,50,55,60,66,
        73,80,88,97,107,118,130,143,157,173,190,209,230,253,279,307,337,371,408,
        449,494,544,598,658,724,796,876,963,1060,1166,1282,1411,1552,1707,1878,
        2066,2272,2499,2749,3024,3327,3660,4026,4428,4871,5358,5894,6484,7132,
        7845,8630,9493,10442,11487,12635,13899,15289,16818,18500,20350,22385,
        24623,27086,29794,32767};
    static final int[] ADPCM_INDEX = {-1,-1,-1,-1,2,4,6,8,-1,-1,-1,-1,2,4,6,8};
    static class AdpcmState { int pred = 0, idx = 0; }
    private static int clamp16(int v) { return Math.max(-32768, Math.min(32767, v)); }
    private static int adpcmEncode(AdpcmState st, int sample) {
        int diff = sample - st.pred;
        int code = diff < 0 ? 8 : 0;
        diff = Math.abs(diff);
        int step = ADPCM_STEP[st.idx];
        if (diff >= step) { code |= 4; diff -= step; }
        if (diff >= step >> 1) { code |= 2; diff -= step >> 1; }
        if (diff >= step >> 2) { code |= 1; }
        int diffq = step >> 3;
        if ((code & 4) != 0) diffq += step;
        if ((code & 2) != 0) diffq += step >> 1;
        if ((code & 1) != 0) diffq += step >> 2;
        st.pred = clamp16(st.pred + ((code & 8) != 0 ? -diffq : diffq));
        st.idx = Math.max(0, Math.min(88, st.idx + ADPCM_INDEX[code]));
        return code;
    }
    private static int adpcmDecode(AdpcmState st, int code) {
        int step = ADPCM_STEP[st.idx];
        int diffq = step >> 3;
        if ((code & 4) != 0) diffq += step;
        if ((code & 2) != 0) diffq += step >> 1;
        if ((code & 1) != 0) diffq += step >> 2;
        st.pred = clamp16(st.pred + ((code & 8) != 0 ? -diffq : diffq));
        st.idx = Math.max(0, Math.min(88, st.idx + ADPCM_INDEX[code]));
        return st.pred;
    }
    /** Packet: [predL:2][idxL:1][predR:2][idxR:1][nibbles L|R per frame] */
    private static byte[] encodeAdpcmPacket(byte[] pcm, AdpcmState left, AdpcmState right) {
        int frames = pcm.length / 4;
        byte[] pkt = new byte[6 + frames];
        pkt[0] = (byte) (left.pred >> 8); pkt[1] = (byte) left.pred; pkt[2] = (byte) left.idx;
        pkt[3] = (byte) (right.pred >> 8); pkt[4] = (byte) right.pred; pkt[5] = (byte) right.idx;
        for (int i = 0; i < frames; i++) {
            int l = (short) ((pcm[i * 4] & 0xFF) | (pcm[i * 4 + 1] << 8));
            int r = (short) ((pcm[i * 4 + 2] & 0xFF) | (pcm[i * 4 + 3] << 8));
            pkt[6 + i] = (byte) ((adpcmEncode(left, l) << 4) | adpcmEncode(right, r));
        }
        return pkt;
    }
    private static byte[] decodeAdpcmPacket(byte[] pkt) {
        if (pkt == null || pkt.length < 7) return null;
        AdpcmState left = new AdpcmState(), right = new AdpcmState();
        left.pred = (short) (((pkt[0] & 0xFF) << 8) | (pkt[1] & 0xFF));
        left.idx = Math.max(0, Math.min(88, pkt[2] & 0xFF));
        right.pred = (short) (((pkt[3] & 0xFF) << 8) | (pkt[4] & 0xFF));
        right.idx = Math.max(0, Math.min(88, pkt[5] & 0xFF));
        int frames = pkt.length - 6;
        byte[] pcm = new byte[frames * 4];
        for (int i = 0; i < frames; i++) {
            int l = adpcmDecode(left, (pkt[6 + i] >> 4) & 0xF);
            int r = adpcmDecode(right, pkt[6 + i] & 0xF);
            pcm[i * 4] = (byte) l; pcm[i * 4 + 1] = (byte) (l >> 8);
            pcm[i * 4 + 2] = (byte) r; pcm[i * 4 + 3] = (byte) (r >> 8);
        }
        return pcm;
    }

    private void stopSenderOnly() {
        stopAudioCapture();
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
