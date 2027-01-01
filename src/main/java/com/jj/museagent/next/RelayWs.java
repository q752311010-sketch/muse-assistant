package com.jj.museagent.next;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;

import javax.net.ssl.SSLSocketFactory;

/**
 * 中转长连接（门铃模式）：手机主动连出到中转 WebSocket，
 * 收到任务推送立刻唤醒 AgentService 轮询认领（执行/幂等走原路径，
 * IN_FLIGHT_JOBS 防重复）。断线退避重连 1→30 秒，20 秒轮询仍兜底。
 */
public final class RelayWs {
    private RelayWs() {}

    public static volatile boolean connected;
    public static volatile long lastMsgAt;
    public static volatile String state = "未启动";
    private static volatile boolean started;
    private static final SecureRandom RNG = new SecureRandom();

    public static void start(final Context ctx) {
        if (started) return;
        started = true;
        final Context app = ctx.getApplicationContext();
        new Thread(new Runnable() {
            public void run() { loop(app); }
        }, "relay-ws").start();
    }

    private static String callStr(Context ctx, String cls, String method) {
        try {
            Class<?> c = Class.forName("com.jj.museagent." + cls);
            Method m = c.getMethod(method, Context.class);
            Object v = m.invoke(null, ctx);
            return v == null ? null : v.toString();
        } catch (Throwable e) { return null; }
    }

    private static void loop(Context ctx) {
        long backoff = 1000;
        while (true) {
            try {
                connectOnce(ctx);
                backoff = 1000;
            } catch (Throwable e) {
                connected = false;
                state = "断线 " + e;
                Log.i("MuseNext", "RelayWs " + state + "，" + backoff / 1000 + "s 后重连");
            }
            try { Thread.sleep(backoff); } catch (InterruptedException ignored) {}
            backoff = Math.min(30000, backoff * 2);
        }
    }

    /** 只认已保存的中转地址：Prefs.baseUrl() 无保存值时回内置默认域名，
     *  直接读保存键 relay_base_url 才能做到无默认（脱敏）。 */
    private static String savedBase(Context ctx) {
        try {
            Class<?> c = Class.forName("com.jj.museagent.Prefs");
            Object sp = c.getMethod("sp", Context.class).invoke(null, ctx);
            Object v = sp.getClass()
                    .getMethod("getString", String.class, String.class)
                    .invoke(sp, "relay_base_url", null);
            return v == null ? "" : v.toString().trim().replaceAll("/+$", "");
        } catch (Throwable e) { return ""; }
    }

    private static void connectOnce(Context ctx) throws Exception {
        String base = savedBase(ctx);
        if (base.isEmpty()) {
            // 无默认中转：未在设置里自填就不连（组网/局域网仍可用），
            // 慢等后回 loop 再查，用户填好地址后约 30 秒内自动连上
            connected = false;
            state = "未配置中转地址";
            Thread.sleep(30000);
            return;
        }
        String key = callStr(ctx, "Prefs", "agentKey");
        String deviceId = null;
        if (key != null) {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 4; i++) sb.append(String.format("%02x", h[i]));
            deviceId = sb.toString();
        }
        URI uri = URI.create(base.replaceFirst("^https://", "wss://")
                .replaceFirst("^http://", "ws://") + "/agent/ws"
                + (deviceId == null ? "" : "?deviceId=" + deviceId));
        boolean tls = "wss".equals(uri.getScheme());
        int port = uri.getPort() > 0 ? uri.getPort() : (tls ? 443 : 80);
        Socket sock = tls
                ? SSLSocketFactory.getDefault().createSocket(uri.getHost(), port)
                : new Socket(uri.getHost(), port);
        sock.setSoTimeout(35000);
        sock.setTcpNoDelay(true);
        try {
            OutputStream out = sock.getOutputStream();
            InputStream in = new BufferedInputStream(sock.getInputStream());
            byte[] nonce = new byte[16];
            RNG.nextBytes(nonce);
            String wsKey = Base64.encodeToString(nonce, Base64.NO_WRAP);
            String path = uri.getRawPath()
                    + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
            StringBuilder req = new StringBuilder();
            req.append("GET ").append(path).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(uri.getHost()).append("\r\n");
            req.append("Upgrade: websocket\r\nConnection: Upgrade\r\n");
            req.append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n");
            req.append("Sec-WebSocket-Version: 13\r\n");
            if (key != null) req.append("x-agent-key: ").append(key).append("\r\n");
            req.append("\r\n");
            out.write(req.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
            String head = readHead(in);
            if (!head.contains(" 101")) {
                throw new IllegalStateException("WS 握手失败: "
                        + head.substring(0, Math.min(120, head.length())));
            }
            connected = true;
            state = "已连接";
            Log.i("MuseNext", "RelayWs 已连接 " + uri.getHost());
            sendFrame(out, 1, "{\"type\":\"ping\"}".getBytes(StandardCharsets.UTF_8));
            wakePoll();
            long lastPing = System.currentTimeMillis();
            ByteArrayOutputStream frag = null;
            while (true) {
                int b0;
                try {
                    b0 = in.read();
                } catch (java.net.SocketTimeoutException te) {
                    sendFrame(out, 1, "{\"type\":\"ping\"}".getBytes(StandardCharsets.UTF_8));
                    continue;
                }
                if (b0 < 0) throw new IllegalStateException("对端关闭");
                int b1 = in.read();
                if (b1 < 0) throw new IllegalStateException("对端关闭");
                boolean fin = (b0 & 0x80) != 0;
                int op = b0 & 0x0f;
                long len = b1 & 0x7f;
                if (len == 126) len = (readByte(in) << 8) | readByte(in);
                else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | readByte(in);
                }
                byte[] mask = null;
                if ((b1 & 0x80) != 0) {
                    mask = new byte[4];
                    readFully(in, mask);
                }
                if (len > 4 * 1024 * 1024) throw new IllegalStateException("帧过大");
                byte[] payload = new byte[(int) len];
                readFully(in, payload);
                if (mask != null) {
                    for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
                }
                if (op == 8) throw new IllegalStateException("对端 close 帧");
                if (op == 9) { sendFrame(out, 10, payload); continue; }
                if (op == 10) continue;
                if (op == 1 || op == 2 || op == 0) {
                    if (frag == null) frag = new ByteArrayOutputStream();
                    frag.write(payload);
                    if (fin) {
                        String msg = new String(frag.toByteArray(), StandardCharsets.UTF_8);
                        frag = null;
                        lastMsgAt = System.currentTimeMillis();
                        Log.i("MuseNext", "RelayWs 收到推送 len=" + msg.length());
                        wakePoll();
                    }
                }
                long now = System.currentTimeMillis();
                if (now - lastPing > 30000) {
                    lastPing = now;
                    sendFrame(out, 1, "{\"type\":\"ping\"}".getBytes(StandardCharsets.UTF_8));
                }
            }
        } finally {
            connected = false;
            try { sock.close(); } catch (Throwable ignored) {}
        }
    }

    private static void wakePoll() {
        try {
            Class<?> c = Class.forName("com.jj.museagent.AgentService");
            c.getMethod("wakeLoop").invoke(null);
        } catch (Throwable e) {
            Log.i("MuseNext", "RelayWs wakeLoop 失败 " + e);
        }
    }

    private static int readByte(InputStream in) throws Exception {
        int b = in.read();
        if (b < 0) throw new IllegalStateException("对端关闭");
        return b;
    }

    private static void readFully(InputStream in, byte[] buf) throws Exception {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) throw new IllegalStateException("对端关闭");
            off += n;
        }
    }

    private static String readHead(InputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int matched = 0;
        byte[] end = {'\r', '\n', '\r', '\n'};
        while (buf.size() < 16384) {
            int b = in.read();
            if (b < 0) break;
            buf.write(b);
            matched = (b == end[matched]) ? matched + 1 : (b == '\r' ? 1 : 0);
            if (matched == 4) break;
        }
        return buf.toString("UTF-8");
    }

    private static synchronized void sendFrame(OutputStream out, int op, byte[] payload)
            throws Exception {
        ByteArrayOutputStream f = new ByteArrayOutputStream();
        f.write(0x80 | op);
        int len = payload.length;
        if (len < 126) {
            f.write(0x80 | len);
        } else if (len < 65536) {
            f.write(0x80 | 126);
            f.write((len >> 8) & 0xff);
            f.write(len & 0xff);
        } else {
            f.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) f.write((int) ((len >> (8 * i)) & 0xff));
        }
        byte[] mask = new byte[4];
        RNG.nextBytes(mask);
        f.write(mask);
        for (int i = 0; i < len; i++) f.write(payload[i] ^ mask[i % 4]);
        out.write(f.toByteArray());
        out.flush();
    }

    public static String statusText() {
        return String.format(Locale.CHINA, "中转长连接%s（%s）",
                connected ? "已连接" : "未连接", state);
    }
}
