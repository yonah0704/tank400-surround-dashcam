// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// 禁止任何商业用途；详见仓库根目录 LICENSE 与 NOTICE.md
package com.car.fisheye;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * 极简 QNX telnet 执行器（与车外喊话 App 的 QnxClient 同一套握手方式）：
 * QNX 侧 193.18.1.200:23 为 root 无密码 telnetd；拒绝所有 IAC 选项后出现 login:，
 * 发用户名 root 后进入 # 提示符，之后 sendLine 执行 shell 命令。
 */
public class Qnx {
    private static final String TAG = "Fisheye";
    public static final String HOST = "193.18.1.200";
    public static final int PORT = 23;

    private static final int IAC = 0xFF, DONT = 0xFE, DO = 0xFD, WONT = 0xFC, WILL = 0xFB;
    private static final int SB = 0xFA, SE = 0xF0;

    /** 单路配置 + 启动 camcorder（输入 4..7 → RTP 端口 46001..46004）；QNX 无 printf，用 echo 逐行写 */
    public static String launchCommand(int idx, int inputId, int port) {
        String[] lines = {
                "QcarcamInput=" + inputId,
                "OutputFrameWidth=1280", "OutputFrameHeight=960",
                "FrameWidth=1280", "FrameHeight=960",
                "FPS=30", "Bitrate=2000000", "NumFrames=100000000",
                "InputFormat=3", "OutFile=/tmp/fe_" + idx + ".h264",
                "EnableNetworkSink=1", "EnableRTP=1",
                "RemoteIP=193.18.1.201", "DestPort=" + port, "PayLoadType=RTP_H264",
                "IFrameRequestPeriod=15"
        };
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < lines.length; k++) {
            sb.append("echo '").append(lines[k]).append("' ")
              .append(k == 0 ? ">" : ">>")
              .append(" /tmp/fe_").append(idx).append(".cfg; ");
        }
        sb.append("camcorder -n VCAP_ENCODE -s 1 -c /tmp/fe_").append(idx)
          .append(".cfg > /dev/null 2>&1 &");
        return sb.toString();
    }

    /** 只杀某一路（按配置文件名匹配进程） */
    public static String killChannelCommand(int idx) {
        return "p=$(pidin ar | grep 'fe_" + idx + ".cfg' | grep camcorder | awk '{print $1}'); "
                + "if [ -n \"$p\" ]; then kill -9 $p 2>/dev/null; fi";
    }

    /** 停止全部推流并清理临时文件 */
    public static String STOP_ALL =
            "p=$(pidin ar | grep camcorder | awk '{print $1}'); "
            + "if [ -n \"$p\" ]; then kill $p 2>/dev/null; sleep 0.5; fi; "
            + "p=$(pidin ar | grep camcorder | awk '{print $1}'); "
            + "if [ -n \"$p\" ]; then kill -9 $p 2>/dev/null; fi; "
            + "rm -f /tmp/fe_*.cfg /tmp/fe_*.h264";

    private Socket sock;
    private InputStream in;
    private OutputStream out;
    private final ByteArrayOutputStream plain = new ByteArrayOutputStream();

    public boolean isConnected() {
        return sock != null && !sock.isClosed() && in != null && out != null;
    }

    public synchronized void connect() throws IOException {
        close();
        sock = new Socket();
        sock.connect(new InetSocketAddress(HOST, PORT), 4000);
        sock.setSoTimeout(15000);
        in = sock.getInputStream();
        out = sock.getOutputStream();
        plain.reset();
        if (waitFor("login:", 12000)) {
            sendLine("root");
            if (!waitForAny(new String[]{"#", "Password:", "password:"}, 8000))
                throw new IOException("login no response");
            String s = new String(plain.toByteArray(), StandardCharsets.ISO_8859_1);
            if (s.contains("Password:") || s.contains("password:")) {
                sendLine("");
                if (!waitFor("#", 6000)) throw new IOException("auth fail");
            }
        } else if (!waitFor("#", 800)) {
            throw new IOException("no shell prompt");
        }
        Log.w(TAG, "qnx connected");
    }

    public void close() {
        try { if (sock != null) sock.close(); } catch (Exception ignore) { }
        sock = null; in = null; out = null;
    }

    private void sendLine(String line) throws IOException {
        out.write((line + "\n").getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private String plainStr() {
        return new String(plain.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private void pump() throws IOException {
        byte[] buf = new byte[4096];
        int n = in.read(buf);
        if (n < 0) throw new IOException("closed");
        int i = 0;
        while (i < n) {
            int b = buf[i] & 0xFF;
            if (b == IAC) {
                if (i + 1 >= n) break;
                int cmd = buf[i + 1] & 0xFF;
                if (cmd == DO || cmd == DONT || cmd == WILL || cmd == WONT) {
                    if (i + 2 >= n) break;
                    int opt = buf[i + 2] & 0xFF;
                    if (cmd == DO || cmd == DONT) out.write(new byte[]{(byte) IAC, (byte) WONT, (byte) opt});
                    else out.write(new byte[]{(byte) IAC, (byte) DONT, (byte) opt});
                    out.flush();
                    i += 3;
                } else if (cmd == IAC) {
                    plain.write(IAC); i += 2;
                } else if (cmd == SB) {
                    int j = i + 2;
                    while (j + 1 < n && !((buf[j] & 0xFF) == IAC && (buf[j + 1] & 0xFF) == SE)) j++;
                    i = j + 2;
                } else {
                    i += 2;
                }
            } else {
                plain.write(b); i++;
            }
        }
    }

    private boolean waitFor(String marker, int timeoutMs) throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        sock.setSoTimeout(400);
        try {
            while (System.currentTimeMillis() < deadline) {
                if (plainStr().contains(marker)) return true;
                try { pump(); } catch (java.net.SocketTimeoutException ignore) { }
            }
            return false;
        } finally {
            if (sock != null && !sock.isClosed()) sock.setSoTimeout(15000);
        }
    }

    private boolean waitForAny(String[] markers, int timeoutMs) throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        sock.setSoTimeout(400);
        try {
            while (System.currentTimeMillis() < deadline) {
                String s = plainStr();
                for (String m : markers) if (s.contains(m)) return true;
                try { pump(); } catch (java.net.SocketTimeoutException ignore) { }
            }
            return false;
        } finally {
            if (sock != null && !sock.isClosed()) sock.setSoTimeout(15000);
        }
    }

    /** 发送一段命令（可含换行）并等一小会儿，把回显读干净 */
    public synchronized void exec(String cmd, int settleMs) throws IOException {
        plain.reset();
        sendLine(cmd);
        long end = System.currentTimeMillis() + settleMs;
        sock.setSoTimeout(300);
        try {
            while (System.currentTimeMillis() < end) {
                try { pump(); } catch (java.net.SocketTimeoutException e) { }
            }
        } finally {
            if (sock != null && !sock.isClosed()) sock.setSoTimeout(15000);
        }
        plain.reset();
    }
}
