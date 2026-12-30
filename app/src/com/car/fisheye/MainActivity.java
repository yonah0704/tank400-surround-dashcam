// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// 禁止任何商业用途；详见仓库根目录 LICENSE 与 NOTICE.md
package com.car.fisheye;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.view.PixelCopy;
import android.graphics.Rect;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 车机端四路鱼眼实时显示（QNX camcorder VCAP_ENCODE → RTP/UDP → MediaCodec 硬解 → SurfaceView）。
 *
 * 说明：
 *  - 窗口不再使用全屏/沉浸式，保持车机自己的状态栏与侧边 dock 可见；
 *  - 四路使用 SurfaceView 由 SurfaceFlinger 独立合成，避免单 UI 线程重绘 4 个 TextureView 造成的卡顿；
 *  - 解码器启动/重建/丢包后等待下一个关键帧（IDR）再送解码，避免 P 帧无参考导致的满屏花块；
 *  - 每路一帧到达节奏与解码异常都会反映在顶部状态条上，便于排查。
 */
public class MainActivity extends Activity {
    private static final String TAG = "Fisheye";
    private static final int SRC_W = 1280, SRC_H = 960;
    private static final int BASE_PORT = 46001;          // 通道 0..3 → 46001..46004
    private static final String[] LABELS = {"通道1", "通道2", "通道3", "通道4"};
    private static final String[] NAV_LABELS = {"四路", "通道1", "通道2", "通道3", "通道4"};
    // 编码器配置固定时 SPS/PPS 恒定；作为配置包解析失败时的兜底
    private static final byte[] FALLBACK_SPS = hex("67428020da01401e6806d0a135");
    private static final byte[] FALLBACK_PPS = hex("68ce06fa");

    private LinearLayout root;
    private LinearLayout videoRow;
    private TextView statusView;
    private final Button[] navButtons = new Button[5];
    private final Cam[] cams = new Cam[4];
    private int mode = 0;              // 0=四路同屏，1..4=单路
    private volatile boolean running = true;
    private boolean dumpMode = false;
    private boolean dumpDone = false;
    private long startAt;
    private String lastStatus = "";

    private final Qnx qnx = new Qnx();
    private volatile boolean autoQnx = true;
    private final long[] lastLaunch = new long[4];
    private final ArrayDeque<Integer> pendingLaunch = new ArrayDeque<Integer>();
    private volatile boolean launcherBusy = false;
    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        startAt = System.currentTimeMillis();
        dumpMode = getIntent() != null && getIntent().getBooleanExtra("dump", false);
        autoQnx = getIntent() == null || !getIntent().getBooleanExtra("manual", false);

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);

        // 顶部状态条：独占一行，不与画面/车机状态栏重叠
        statusView = new TextView(this);
        statusView.setTextColor(Color.WHITE);
        statusView.setTextSize(24);
        statusView.setSingleLine(true);
        statusView.setPadding(20, 0, 20, 0);
        statusView.setGravity(Gravity.CENTER_VERTICAL);
        statusView.setBackgroundColor(0xFF14181D);
        statusView.setText("鱼眼环视 1280×960 · 正在启动四路…");
        root.addView(statusView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 56));

        // 中间：四路视频（一行并列，每路 4:3 居中，尽量大）
        videoRow = new LinearLayout(this);
        videoRow.setOrientation(LinearLayout.HORIZONTAL);
        videoRow.setBackgroundColor(Color.BLACK);
        root.addView(videoRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        for (int i = 0; i < 4; i++) {
            cams[i] = new Cam(i);
            cams[i].buildCell();
            videoRow.addView(cams[i].cell, cellParams());
        }

        // 底部 dock 栏：独立一行，不再压住视频
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(0xFF14181D);
        for (int i = 0; i < 5; i++) {
            navButtons[i] = makeNavButton(i);
            bar.addView(navButtons[i]);
        }
        root.addView(bar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 90));

        setContentView(root);
        int startMode = getIntent() != null ? getIntent().getIntExtra("mode", 0) : 0;
        if (startMode >= 1 && startMode <= 4) setMode(startMode);
        else highlightNav();

        for (int i = 0; i < 4; i++) cams[i].startReceiver();
        if (autoQnx) for (int i = 0; i < 4; i++) scheduleLaunch(i);

        ui.postDelayed(new Runnable() {
            @Override public void run() { refreshStatus(); }
        }, 500);
    }

    private LinearLayout.LayoutParams cellParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        lp.setMargins(2, 2, 2, 2);
        return lp;
    }

    private Button makeNavButton(final int idx) {
        Button b = new Button(this);
        b.setText(NAV_LABELS[idx]);
        b.setTextSize(30);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setPadding(0, 0, 0, 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        lp.setMargins(6, 8, 6, 8);
        b.setLayoutParams(lp);
        b.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setMode(idx); }
        });
        return b;
    }

    private void highlightNav() {
        for (int i = 0; i < 5; i++) {
            if (navButtons[i] == null) continue;
            navButtons[i].setBackgroundColor(i == mode ? 0xFF2E6BD6 : 0xFF232B33);
        }
    }

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++)
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return out;
    }

    /** 切换 0=四路 / 1..4=单路：只改同一行的 weight 与显隐，不搬迁视图 */
    private void setMode(int m) {
        if (m < 0 || m > 4 || m == mode) return;
        Log.w(TAG, "setMode " + m);
        mode = m;
        for (int i = 0; i < 4; i++) {
            Cam c = cams[i];
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) c.cell.getLayoutParams();
            boolean show = (m == 0) || (i == m - 1);
            lp.weight = show ? 1f : 0f;
            c.cell.setLayoutParams(lp);
            c.cell.setVisibility(show ? View.VISIBLE : View.GONE);
        }
        highlightNav();
    }

    private void refreshStatus() {
        if (!running) return;
        StringBuilder sb = new StringBuilder();
        sb.append("四路鱼眼 1280×960   ");
        for (int i = 0; i < 4; i++) {
            if (i > 0) sb.append("   ");
            sb.append(LABELS[i]).append(": ").append(cams[i].shortState());
        }
        String text = sb.toString();
        if (!text.equals(lastStatus)) {
            lastStatus = text;
            statusView.setText(text);
            Log.w(TAG, "STATUS " + text);
        }
        if (dumpMode && !dumpDone) maybeDump();
        if (autoQnx && running) {
            long now = System.currentTimeMillis();
            for (int k = 0; k < 4; k++) {
                boolean dead = now - cams[k].lastPkt > 5000;
                boolean noCsd = !dead && !cams[k].csdReady && now - lastLaunch[k] > 9000;
                if ((dead || noCsd) && now - lastLaunch[k] > 8000) {
                    Log.w(TAG, "retry ch" + (k + 1) + " dead=" + dead + " noCsd=" + noCsd);
                    scheduleLaunch(k);
                }
            }
        }
        ui.postDelayed(new Runnable() {
            @Override public void run() { refreshStatus(); }
        }, 1000);
    }

    // ------------------------- 调试截图（仅 --ez dump true 时一次） -------------------------
    private int dumpCount = 0;
    private long lastDumpAt = 0;

    private void maybeDump() {
        long now = System.currentTimeMillis();
        if (startAt == 0 || now - startAt < 15000) return;
        if (dumpCount >= 3) { dumpDone = true; return; }
        if (now - lastDumpAt < 8000) return;
        for (int i = 0; i < 4; i++) {
            if (cams[i].cell.getVisibility() == View.VISIBLE && cams[i].frames < 30) return;
        }
        lastDumpAt = now;
        dumpCount++;
        captureDebug();
    }

    private void captureDebug() {
        if (Build.VERSION.SDK_INT < 24 || root.getWidth() <= 0) return;
        final int rw = root.getWidth(), rh = root.getHeight();
        final Bitmap win = Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888);
        final Bitmap[] svShots = new Bitmap[4];
        final Object lock = new Object();
        final int[] remain = {5};
        PixelCopy.request(getWindow(), win, new PixelCopy.OnPixelCopyFinishedListener() {
            @Override public void onPixelCopyFinished(int result) {
                Log.w(TAG, "pixelcopy window result=" + result);
                synchronized (lock) { remain[0]--; if (remain[0] == 0) composeAndSave(win, svShots, rw, rh); }
            }
        }, ui);
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            SurfaceView sv = cams[i].sv;
            int w = sv.getWidth(), h = sv.getHeight();
            if (w <= 0 || h <= 0 || sv.getHolder().getSurface() == null || !sv.getHolder().getSurface().isValid()) {
                synchronized (lock) { remain[0]--; if (remain[0] == 0) composeAndSave(win, svShots, rw, rh); }
                continue;
            }
            final Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            svShots[i] = bmp;
            PixelCopy.request(sv, bmp, new PixelCopy.OnPixelCopyFinishedListener() {
                @Override public void onPixelCopyFinished(int result) {
                    Log.w(TAG, "pixelcopy sv" + idx + " result=" + result + " " + bmp.getWidth() + "x" + bmp.getHeight());
                    synchronized (lock) { remain[0]--; if (remain[0] == 0) composeAndSave(win, svShots, rw, rh); }
                }
            }, ui);
        }
    }

    private void composeAndSave(Bitmap win, Bitmap[] svShots, int rw, int rh) {
        try {
            Bitmap comp = win.copy(Bitmap.Config.ARGB_8888, true);
            Canvas cv = new Canvas(comp);
            int[] rl = new int[2];
            root.getLocationInWindow(rl);
            for (int i = 0; i < 4; i++) {
                Bitmap b = svShots[i];
                SurfaceView sv = cams[i].sv;
                if (b == null || sv == null || sv.getVisibility() != View.VISIBLE) continue;
                int[] sl = new int[2];
                sv.getLocationInWindow(sl);
                int l = sl[0] - rl[0], t = sl[1] - rl[1];
                Rect dst = new Rect(l, t, l + sv.getWidth(), t + sv.getHeight());
                cv.drawBitmap(b, null, dst, null);
                // 单独存一份每路画面，检查顶部噪声带
                saveBitmap(b, "sv" + i + ".png", 1);
            }
            saveBitmap(comp, "screen.png", 2);
            Log.w(TAG, "debug shots saved " + rw + "x" + rh);
        } catch (Exception e) {
            Log.w(TAG, "compose fail " + e);
        }
    }

    private void saveBitmap(Bitmap b, String name, int scaleDiv) {
        try {
            Bitmap out = b;
            if (scaleDiv > 1) out = Bitmap.createScaledBitmap(b, b.getWidth() / scaleDiv, b.getHeight() / scaleDiv, true);
            File f = new File(getExternalFilesDir(null), name);
            FileOutputStream fos = new FileOutputStream(f);
            out.compress(Bitmap.CompressFormat.PNG, 92, fos);
            fos.close();
        } catch (Exception e) {
            Log.w(TAG, "save " + name + " fail " + e);
        }
    }

    // ------------------------- QNX 推流管理 -------------------------
    private void scheduleLaunch(final int idx) {
        synchronized (pendingLaunch) {
            if (!pendingLaunch.contains(idx)) pendingLaunch.add(idx);
        }
        startLauncher();
    }

    private void startLauncher() {
        if (launcherBusy) return;
        launcherBusy = true;
        new Thread(new Runnable() { public void run() { launcherLoop(); } }, "launcher").start();
    }

    /** 串行逐路拉起/重拉 QNX 侧 camcorder（同时起多个会抢 vcap/编码器） */
    private boolean cleanedOnce = false;

    private void launcherLoop() {
        try {
            if (!cleanedOnce) {
                cleanedOnce = true;
                try {
                    if (!qnx.isConnected()) qnx.connect();
                    qnx.exec(Qnx.STOP_ALL + "; sleep 1", 1800);
                    Log.w(TAG, "pre-clean all camcorders");
                } catch (Exception e) {
                    Log.w(TAG, "pre-clean fail " + e);
                    qnx.close();
                }
            }
            while (running) {
                Integer idx;
                synchronized (pendingLaunch) { idx = pendingLaunch.poll(); }
                if (idx == null) break;
                try {
                    if (!qnx.isConnected()) qnx.connect();
                    lastLaunch[idx] = System.currentTimeMillis();
                    String cmd = Qnx.killChannelCommand(idx) + "; sleep 0.3; "
                            + Qnx.launchCommand(idx, 4 + idx, BASE_PORT + idx);
                    qnx.exec(cmd, 500);
                    Log.w(TAG, "launch ch" + (idx + 1));
                } catch (Exception e) {
                    Log.w(TAG, "launch fail " + idx + " " + e);
                    qnx.close();
                    synchronized (pendingLaunch) { pendingLaunch.addFirst(idx); }
                    try { Thread.sleep(2000); } catch (InterruptedException ignore) { }
                }
                try { Thread.sleep(2200); } catch (InterruptedException ignore) { }
            }
        } finally {
            launcherBusy = false;
            synchronized (pendingLaunch) {
                if (!pendingLaunch.isEmpty() && running) {
                    launcherBusy = true;
                    new Thread(new Runnable() { public void run() { launcherLoop(); } }, "launcher").start();
                }
            }
        }
    }

    @Override protected void onDestroy() {
        running = false;
        for (int i = 0; i < 4; i++) cams[i].release();
        if (autoQnx) {
            Thread t = new Thread(new Runnable() {
                public void run() {
                    try { qnx.exec(Qnx.STOP_ALL, 800); } catch (Exception ignore) { }
                    qnx.close();
                }
            });
            t.start();
            try { t.join(2000); } catch (InterruptedException ignore) { }
        }
        super.onDestroy();
    }

    // ---------------------------------------------------------------------
    /** 一路相机：UDP RTP 接收 → 重组 → MediaCodec 解码到 SurfaceView */
    private class Cam {
        final int index;
        final int port;
        FrameLayout cell;
        SurfaceView sv;
        TextView label;
        volatile Surface surface;
        volatile MediaCodec codec;
        volatile boolean csdReady;
        volatile byte[] sps, pps;
        volatile boolean needKey = true;   // 解码器新建或丢包后必须等到 IDR
        volatile String state = "等待信号";
        volatile long frames = 0;
        volatile int fps = 0;
        volatile long enqCount = 0, inCount = 0, dropCount = 0, skipNoKey = 0;
        volatile long lastPkt = 0;
        private long fpsCount = 0, fpsTime = System.currentTimeMillis();
        private final ArrayBlockingQueue<Au> queue = new ArrayBlockingQueue<Au>(32);
        private final ByteArrayOutputStream cfgBlob = new ByteArrayOutputStream();
        private boolean cfgParsed = false;
        private int cfgPkts = 0;
        private Thread recvThread, decThread;
        private boolean fmtLogged = false;
        private FileOutputStream rawOut = null;
        private int rawNalCount = 0;

        Cam(int index) {
            this.index = index;
            this.port = BASE_PORT + index;
            // 本机编码器配置固定：SPS 13 字节、PPS 4 字节(68ce06fa)。
            // 注意 RTP 配置包的 PPS 后面是填充字节，之前盲目截 10 字节做 CSD 会把垃圾字节喂进 PPS，
            // 导致 OMX 解码器 P 帧解码出错（画面花块 + 掉帧卡顿）。
            sps = FALLBACK_SPS;
            pps = FALLBACK_PPS;
            csdReady = true;
        }

        String shortState() {
            if (System.currentTimeMillis() - lastPkt > 4000) return "无信号";
            String s = fps + "fps";
            if (dropCount > 0) s += " d" + dropCount;
            return s;
        }

        void buildCell() {
            cell = new FrameLayout(MainActivity.this);
            cell.setBackgroundColor(Color.BLACK);
            sv = new SurfaceView(MainActivity.this);
            sv.getHolder().addCallback(new SurfaceHolder.Callback() {
                @Override public void surfaceCreated(SurfaceHolder h) {
                    Log.w(TAG, "svCreated ch" + (index + 1));
                    surface = h.getSurface();
                }
                @Override public void surfaceChanged(SurfaceHolder h, int fmt, int w, int hh) { }
                @Override public void surfaceDestroyed(SurfaceHolder h) {
                    Log.w(TAG, "svDestroyed ch" + (index + 1));
                    surface = null;
                    needKey = true;
                }
            });
            sv.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    setMode(mode == index + 1 ? 0 : index + 1);
                }
            });
            cell.addView(sv, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            cell.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                @Override public void onLayoutChange(View v, int l, int t, int r, int b,
                        int ol, int ot, int or, int ob) { fitView(); }
            });
            label = new TextView(MainActivity.this);
            label.setText(LABELS[index]);
            label.setTextColor(Color.WHITE);
            label.setTextSize(26);
            label.setPadding(14, 4, 14, 4);
            label.setBackgroundColor(0x99000000);
            FrameLayout.LayoutParams llp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
            llp.gravity = Gravity.TOP | Gravity.START;
            llp.setMargins(12, 10, 0, 0);
            cell.addView(label, llp);
            cell.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    setMode(mode == index + 1 ? 0 : index + 1);
                }
            });
        }

        /** 让 SurfaceView 按 4:3 居中铺在格子里 */
        void fitView() {
            int cw = cell.getWidth(), ch = cell.getHeight();
            if (cw == 0 || ch == 0) return;
            int w = cw, h = cw * SRC_H / SRC_W;
            if (h > ch) { h = ch; w = ch * SRC_W / SRC_H; }
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) sv.getLayoutParams();
            if (lp.width != w || lp.height != h) {
                lp.width = w;
                lp.height = h;
                lp.gravity = Gravity.CENTER;
                sv.setLayoutParams(lp);
                Log.w(TAG, "fit[" + index + "] " + w + "x" + h + " in " + cw + "x" + ch);
            }
        }

        void startReceiver() {
            recvThread = new Thread(new Runnable() { @Override public void run() { recvLoop(); } },
                    "rtp-" + index);
            recvThread.start();
            decThread = new Thread(new Runnable() { @Override public void run() { decLoop(); } },
                    "dec-" + index);
            decThread.start();
        }

        void release() {
            try { if (recvThread != null) recvThread.interrupt(); } catch (Exception ignore) { }
            try { if (decThread != null) decThread.interrupt(); } catch (Exception ignore) { }
        }

        // ---------------- RTP 接收与重组 ----------------
        private void recvLoop() {
            DatagramSocket ds = null;
            try {
                ds = new DatagramSocket(port);
                ds.setReceiveBufferSize(4 * 1024 * 1024);
                ds.setSoTimeout(1000);
                byte[] buf = new byte[4096];
                ByteArrayOutputStream cur = null;
                int lastSeq = -1;
                boolean gap = false, curBad = false;
                while (running) {
                    DatagramPacket dp = new DatagramPacket(buf, buf.length);
                    try {
                        ds.receive(dp);
                    } catch (SocketTimeoutException te) {
                        if (System.currentTimeMillis() - fpsTime > 3000) { fps = 0; state = "等待信号"; }
                        continue;
                    }
                    lastPkt = System.currentTimeMillis();
                    int len = dp.getLength();
                    int off = 12 + (buf[0] & 0x0f) * 4;
                    if (len <= off + 1) continue;
                    int t = buf[off] & 0x1f;
                    int seq = ((buf[2] & 0xff) << 8) | (buf[3] & 0xff);
                    if (lastSeq >= 0 && (((seq - lastSeq) & 0xffff) != 1)) {
                        gap = true;
                        needKey = true;     // 丢包后等下一个关键帧，避免花屏传染
                    }
                    lastSeq = seq;
                    long ts = ((buf[4] & 0xffL) << 24) | ((buf[5] & 0xffL) << 16)
                            | ((buf[6] & 0xffL) << 8) | (buf[7] & 0xffL);
                    if (t == 28) {          // FU-A
                        int fu = buf[off + 1] & 0xff;
                        if ((fu & 0x80) != 0) {
                            cur = new ByteArrayOutputStream(65536);
                            cur.write((buf[off] & 0xe0) | (fu & 0x1f));
                            cur.write(buf, off + 2, len - off - 2);
                            curBad = gap;
                            gap = false;
                        } else if (cur != null) {
                            if (gap) curBad = true;
                            cur.write(buf, off + 2, len - off - 2);
                        }
                        if ((fu & 0x40) != 0 && cur != null) {
                            byte[] nal = cur.toByteArray();
                            cur = null;
                            int nt = nal[0] & 0x1f;
                            if (nt == 1 || nt == 5) {
                                if (curBad || gap) {
                                    dropCount++;
                                    if (nt == 5) needKey = false;
                                } else {
                                    enqueue(nal, ts);
                                }
                            }
                            curBad = false;
                            gap = false;
                        }
                    } else if (t == 7 || t == 8) {
                        cfgPkts++;
                    } else if (t == 1 || t == 5) {
                        if (gap) {
                            dropCount++;
                            gap = false;
                            if (t == 5) needKey = false;
                        } else {
                            enqueue(Arrays.copyOfRange(buf, off, len), ts);
                        }
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "recv " + index + " err " + e);
            } finally {
                if (ds != null) ds.close();
            }
        }

        private void enqueue(byte[] nal, long ts) {
            enqCount++;
            // OMX 硬解要求 Annex-B（起始码开头），否则解析不到 NAL 边界、不出帧
            byte[] data = new byte[nal.length + 4];
            data[0] = 0; data[1] = 0; data[2] = 0; data[3] = 1;
            System.arraycopy(nal, 0, data, 4, nal.length);
            Au au = new Au();
            au.data = data;
            au.key = (nal[0] & 0x1f) == 5;
            au.ptsUs = ts * 1000000L / 90000L;
            if (!queue.offer(au)) {
                queue.poll();
                queue.offer(au);
            }
            // 调试：dump 模式下把第 2 路实际收到的码流存盘，用于离线比对编码/解码
            if (dumpMode && index == 1) {
                try {
                    if (rawOut == null && rawNalCount == 0 && sps != null && pps != null) {
                        rawOut = new FileOutputStream(new File(getExternalFilesDir(null), "stream_ch2.h264"));
                        rawOut.write(withStartCode(sps));
                        rawOut.write(withStartCode(pps));
                    }
                    if (rawOut != null) {
                        rawOut.write(data);
                        rawNalCount++;
                        if (rawNalCount >= 120) { rawOut.close(); rawOut = null; }
                    }
                } catch (Exception ignore) { }
            }
        }

        // ---------------- 解码（SurfaceView 输出） ----------------
        private void decLoop() {
            Log.w(TAG, "decLoop enter ch" + (index + 1));
            MediaCodec c = null;
            Surface cs = null;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            Au pending = null;
            long hb = 0;
            try {
                while (running) {
                    Surface s = surface;
                    if (c != null && (s == null || s != cs || !s.isValid())) {
                        releaseCodec(c);
                        c = null; cs = null; codec = null;
                        needKey = true;
                    }
                    if (c == null) {
                        if (s == null || !s.isValid() || !csdReady) { sleep(30); continue; }
                        try {
                            byte[] a = withStartCode(sps != null ? sps : FALLBACK_SPS);
                            byte[] b2 = withStartCode(pps != null ? pps : FALLBACK_PPS);
                            MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", SRC_W, SRC_H);
                            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(a));
                            fmt.setByteBuffer("csd-1", ByteBuffer.wrap(b2));
                            c = MediaCodec.createDecoderByType("video/avc");
                            c.configure(fmt, s, null, 0);
                            c.start();
                            codec = c; cs = s;
                            needKey = true;
                            fmtLogged = false;
                            fpsCount = frames;
                            fpsTime = System.currentTimeMillis();
                            Log.w(TAG, "decoder[" + index + "] started");
                        } catch (Exception e) {
                            Log.w(TAG, "decoder init fail " + index + " " + e);
                            releaseCodec(c);
                            c = null; cs = null; codec = null;
                            sleep(500);
                            continue;
                        }
                    }
                    try {
                        if (pending == null)
                            pending = queue.poll(30, TimeUnit.MILLISECONDS);
                        if (pending != null && needKey) {
                            if (pending.key) {
                                needKey = false;
                            } else {
                                skipNoKey++;
                                pending = null;
                            }
                        }
                        if (pending != null) {
                            int inIdx = c.dequeueInputBuffer(0);
                            if (inIdx >= 0) {
                                ByteBuffer ib = c.getInputBuffer(inIdx);
                                ib.clear();
                                ib.put(pending.data);
                                int flags = pending.key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                                c.queueInputBuffer(inIdx, 0, pending.data.length, pending.ptsUs, flags);
                                inCount++;
                                pending = null;
                            }
                        }
                        while (true) {
                            int oi = c.dequeueOutputBuffer(info, 0);
                            if (oi >= 0) {
                                c.releaseOutputBuffer(oi, true);
                                frames++;
                            } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                if (!fmtLogged) {
                                    fmtLogged = true;
                                    Log.w(TAG, "decoder[" + index + "] fmt " + c.getOutputFormat());
                                }
                            } else {
                                break;
                            }
                        }
                        long now = System.currentTimeMillis();
                        if (now - fpsTime >= 1000) {
                            fps = (int) ((frames - fpsCount) * 1000 / Math.max(1, now - fpsTime));
                            fpsCount = frames;
                            fpsTime = now;
                            state = fps + "fps " + frames + "帧 e" + enqCount + " i" + inCount
                                    + (dropCount > 0 ? " d" + dropCount : "");
                        }
                        if (System.currentTimeMillis() - hb > 5000) {
                            hb = System.currentTimeMillis();
                            Log.w(TAG, "hb ch" + (index + 1) + " s=" + (s != null) + " csd=" + csdReady
                                    + " frames=" + frames + " skip=" + skipNoKey + " drop=" + dropCount);
                        }
                        if (pending != null) sleep(2);
                    } catch (Exception e) {
                        Log.w(TAG, "dec err " + index + " " + e);
                        releaseCodec(c);
                        c = null; cs = null; codec = null;
                        needKey = true;
                        sleep(200);
                    }
                }
            } finally {
                releaseCodec(c);
                codec = null;
            }
        }

        private void releaseCodec(MediaCodec c) {
            if (c == null) return;
            try { c.stop(); } catch (Exception ignore) { }
            try { c.release(); } catch (Exception ignore) { }
        }

        private byte[] withStartCode(byte[] nal) {
            byte[] out = new byte[nal.length + 4];
            out[0] = 0; out[1] = 0; out[2] = 0; out[3] = 1;
            System.arraycopy(nal, 0, out, 4, nal.length);
            return out;
        }

        private void sleep(long ms) {
            try { Thread.sleep(ms); } catch (InterruptedException ignore) { }
        }
    }

    private static class Au {
        byte[] data;
        boolean key;
        long ptsUs;
    }
}
