package com.zhuyifeimeng.xiaozhimcp;

import android.util.Base64;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 轻量 WebSocket 客户端（RFC 6455），支持 ws/wss、文本/二进制、ping-pong、分片重组。
 * 不依赖 OkHttp，可直接用于小智 MCP 与抖音弹幕两条通道。
 */
public class Ws {

    public interface L {
        void onOpen();

        void onText(String s);

        void onBinary(byte[] b);

        void onClose(String why);
    }

    private final String url;
    private final Map<String, String> extraHeaders;
    private final L listener;

    private Socket sock;
    private InputStream in;
    private OutputStream out;
    private volatile boolean opened = false;
    private volatile boolean closed = false;
    private volatile long lastIn = 0;
    private final Object writeLock = new Object();
    private final java.util.Random rnd = new java.util.Random();

    public Ws(String url, Map<String, String> headers, L listener) {
        this.url = url == null ? "" : url.trim();
        this.extraHeaders = headers == null ? new HashMap<String, String>() : headers;
        this.listener = listener;
    }

    public boolean isOpen() {
        return opened && !closed;
    }

    /** 最近一次收到服务端数据的时间戳。长时间不动就说明这条连接已经悄悄死了，该重连。 */
    public long lastIn() {
        return lastIn;
    }

    public String url() {
        return url;
    }

    /** 阻塞：握手成功后进入读循环，直到连接关闭。请放在独立线程调用。 */
    public void connect() throws IOException {
        String reason = "连接已断开";
        try {
            URI u = URI.create(url);
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
            boolean tls = scheme.equals("wss") || scheme.equals("https");
            if (!tls && !scheme.equals("ws")) throw new IOException("地址需以 wss:// 或 ws:// 开头");
            String host = u.getHost();
            if (host == null || host.isEmpty()) throw new IOException("地址缺少主机名");
            int port = u.getPort() > 0 ? u.getPort() : (tls ? 443 : 80);
            String path = u.getRawPath();
            if (path == null || path.isEmpty()) path = "/";
            if (u.getRawQuery() != null) path = path + "?" + u.getRawQuery();

            Socket raw = new Socket();
            raw.connect(new InetSocketAddress(host, port), 10000);
            raw.setTcpNoDelay(true);
            raw.setKeepAlive(true);
            if (tls) {
                SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket ss = (SSLSocket) f.createSocket(raw, host, port, true);
                try {
                    SSLParameters p = ss.getSSLParameters();
                    p.setServerNames(Collections.singletonList(new SNIHostName(host)));
                    ss.setSSLParameters(p);
                } catch (Throwable ignored) {}
                ss.startHandshake();
                sock = ss;
            } else {
                sock = raw;
            }
            sock.setSoTimeout(10000);   // 握手阶段最多等 10 秒，不至于一条死连接卡半分钟
            in = new BufferedInputStream(sock.getInputStream());
            out = sock.getOutputStream();

            byte[] rnd16 = new byte[16];
            rnd.nextBytes(rnd16);
            String key = Base64.encodeToString(rnd16, Base64.NO_WRAP);

            StringBuilder req = new StringBuilder();
            req.append("GET ").append(path).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(host);
            if (port != (tls ? 443 : 80)) req.append(":").append(port);
            req.append("\r\n");
            req.append("Upgrade: websocket\r\n");
            req.append("Connection: Upgrade\r\n");
            req.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
            req.append("Sec-WebSocket-Version: 13\r\n");
            req.append("User-Agent: Mozilla/5.0 (Linux; Android 14) XiaoZhiMcp/1.0\r\n");
            req.append("Accept-Language: zh-CN,zh;q=0.9\r\n");
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                req.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
            req.append("\r\n");
            out.write(req.toString().getBytes("UTF-8"));
            out.flush();

            String status = readLine();
            if (status == null) throw new IOException("握手无响应");
            if (!status.contains("101")) {
                throw new IOException("握手失败：" + status.trim());
            }
            String accept = null;
            for (int i = 0; i < 60; i++) {
                String h = readLine();
                if (h == null || h.isEmpty()) break;
                int c = h.indexOf(':');
                if (c > 0) {
                    String name = h.substring(0, c).trim();
                    if (name.equalsIgnoreCase("Sec-WebSocket-Accept")) accept = h.substring(c + 1).trim();
                }
            }
            String expect = Base64.encodeToString(sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes("UTF-8")), Base64.NO_WRAP);
            if (accept != null && !accept.equals(expect)) throw new IOException("握手校验失败");

            opened = true;
            lastIn = System.currentTimeMillis();
            sock.setSoTimeout(0);
            listener.onOpen();
            readLoop();
        } catch (Exception e) {
            reason = e.getMessage() == null ? e.toString() : e.getMessage();
        } finally {
            boolean wasOpen = opened;
            closed = true;
            opened = false;
            try { if (sock != null) sock.close(); } catch (Exception ignored) {}
            if (wasOpen || !reason.isEmpty()) listener.onClose(reason);
        }
    }

    private void readLoop() throws IOException {
        ByteArrayOutputStream frag = new ByteArrayOutputStream();
        int fragOp = -1;
        while (!closed) {
            int b0 = in.read();
            if (b0 < 0) { closed = true; break; }
            int b1 = in.read();
            if (b1 < 0) { closed = true; break; }
            boolean fin = (b0 & 0x80) != 0;
            int op = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7F;
            if (len == 126) {
                len = ((long) readByte() << 8) | readByte();
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) len = (len << 8) | readByte();
            }
            byte[] mask = null;
            if (masked) {
                mask = new byte[4];
                readFully(mask);
            }
            if (len < 0 || len > 32L * 1024 * 1024) throw new IOException("帧长度异常");
            byte[] payload = new byte[(int) len];
            readFully(payload);
            lastIn = System.currentTimeMillis();
            if (mask != null) {
                for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
            }

            if (op == 0x9) {                       // ping
                sendFrame(0xA, payload);
            } else if (op == 0xA) {                // pong
                // 忽略
            } else if (op == 0x8) {                // close
                closed = true;
                break;
            } else if (op == 0x0 || op == 0x1 || op == 0x2) {
                int realOp = op == 0x0 ? fragOp : op;
                if (op != 0x0) { frag.reset(); fragOp = op; }
                frag.write(payload);
                if (fin) {
                    byte[] all = frag.toByteArray();
                    frag.reset();
                    if (realOp == 0x1) listener.onText(new String(all, "UTF-8"));
                    else listener.onBinary(all);
                }
            }
        }
    }

    private int readByte() throws IOException {
        int b = in.read();
        if (b < 0) throw new IOException("连接已关闭");
        return b;
    }

    private void readFully(byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) throw new IOException("连接已关闭");
            off += n;
        }
    }

    private String readLine() throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b < 0) return bo.size() == 0 ? null : bo.toString("UTF-8");
            if (prev == '\r' && b == '\n') {
                byte[] a = bo.toByteArray();
                return new String(a, 0, Math.max(0, a.length - 1), "UTF-8");
            }
            bo.write(b);
            prev = b;
            if (bo.size() > 16384) break;
        }
        return bo.toString("UTF-8");
    }

    private static byte[] sha1(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        return md.digest(data);
    }

    public void sendText(String s) {
        sendFrame(0x1, s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public void sendBinary(byte[] b) {
        if (b == null) return;
        sendFrame(0x2, b);
    }

    public void sendPing(byte[] b) {
        sendFrame(0x9, b == null ? new byte[0] : b);
    }

    private void sendFrame(int op, byte[] payload) {
        if (closed || out == null) return;
        try {
            synchronized (writeLock) {
                int len = payload.length;
                ByteArrayOutputStream bo = new ByteArrayOutputStream(len + 14);
                bo.write(0x80 | op);
                if (len < 126) {
                    bo.write(0x80 | len);
                } else if (len < 65536) {
                    bo.write(0x80 | 126);
                    bo.write((len >>> 8) & 0xFF);
                    bo.write(len & 0xFF);
                } else {
                    bo.write(0x80 | 127);
                    for (int i = 7; i >= 0; i--) bo.write((int) (((long) len >>> (8 * i)) & 0xFF));
                }
                byte[] mask = new byte[4];
                rnd.nextBytes(mask);
                bo.write(mask);
                byte[] body = new byte[len];
                for (int i = 0; i < len; i++) body[i] = (byte) (payload[i] ^ mask[i & 3]);
                bo.write(body);
                out.write(bo.toByteArray());
                out.flush();
            }
        } catch (Exception e) {
            closed = true;
            try { if (sock != null) sock.close(); } catch (Exception ignored) {}
        }
    }

    public void close() {
        try { sendFrame(0x8, new byte[0]); } catch (Exception ignored) {}
        closed = true;
        try { if (sock != null) sock.close(); } catch (Exception ignored) {}
    }
}
