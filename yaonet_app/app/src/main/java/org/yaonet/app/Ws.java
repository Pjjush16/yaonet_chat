package org.yaonet.app;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 极简 WebSocket 客户端（RFC 6455），只为这个 App 服务：
 * 只做文本帧、分片重组、协议 ping/pong，不引 OkHttp。
 */
public final class Ws {

    // 30 秒 = 2.5 个心跳。以前是 75 秒 / 25 秒心跳：手机侧连接一旦半开（NAT 老化、切网、
    // 系统把无线电压到低功耗），服务端推来的帧会停在黑洞里，最长要等 75 秒才判死重连，
    // 用户看到的就是「来消息了但二三十秒才响」。心跳放到 12 秒、判死压到 30 秒，
    // 既能把休眠的连接捅醒，也能更快发现真死的连接。
    private static final int READ_TIMEOUT_MS = 30000;
    static final int PING_INTERVAL_MS = 12000;

    public interface Listener {
        void onOpen();

        void onText(String text);

        void onClosed(String reason);
    }

    private final String host;
    private final int port;
    private final boolean tls;
    private final String path;
    private final String bearer;
    private final Listener listener;

    private Socket socket;
    private InputStream in;
    private OutputStream out;
    private volatile boolean open;
    private volatile boolean stopped;
    private Thread reader;
    private Thread pinger;

    public Ws(String url, String bearer, Listener l) throws Exception {
        URI u = URI.create(url);
        this.tls = !"http".equalsIgnoreCase(u.getScheme());
        this.host = u.getHost();
        this.port = u.getPort() > 0 ? u.getPort() : (tls ? 443 : 80);
        this.path = (u.getRawPath() == null || u.getRawPath().isEmpty() ? "/" : u.getRawPath())
                + (u.getRawQuery() == null ? "" : "?" + u.getRawQuery());
        this.bearer = bearer;
        this.listener = l;
    }

    public boolean isOpen() {
        return open;
    }

    public void connect() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    handshake();
                    open = true;
                    listener.onOpen();
                    startPing();
                    readLoop();
                } catch (final Exception e) {
                    open = false;
                    if (!stopped) listener.onClosed("连接失败：" + e.getMessage());
                }
            }
        }, "ws-connect").start();
    }

    private void handshake() throws Exception {
        Socket s = tls ? SSLSocketFactory.getDefault().createSocket() : new Socket();
        s.connect(new InetSocketAddress(host, port), 12000);
        if (tls) {
            SSLSocket ss = (SSLSocket) s;
            SSLParameters p = ss.getSSLParameters();
            p.setServerNames(java.util.Collections.singletonList(
                    (javax.net.ssl.SNIHostName) new javax.net.ssl.SNIHostName(host)));
            ss.setSSLParameters(p);
            ss.startHandshake();
        }
        // 必须有读超时：手机锁屏、切网、NAT 老化之后，这条 TCP 会变成「半开」——
        // 写还能成功（进内核缓冲），读永远等不到东西。没有超时，客户端就以为一直在线，
        // 既不重连也收不到任何推送。75 秒 = 3 个心跳包（25 秒一个），正常连接必有 pong 回来。
        s.setSoTimeout(READ_TIMEOUT_MS);
        socket = s;
        out = new BufferedOutputStream(s.getOutputStream());
        in = new BufferedInputStream(s.getInputStream(), 8192);

        byte[] nonce = new byte[16];
        new SecureRandom().nextBytes(nonce);
        String key = b64(nonce);

        StringBuilder req = new StringBuilder();
        req.append("GET ").append(path).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(host).append("\r\n");
        req.append("Upgrade: websocket\r\n");
        req.append("Connection: Upgrade\r\n");
        req.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
        req.append("Sec-WebSocket-Version: 13\r\n");
        req.append("User-Agent: YAONET-Chat/0.4\r\n");
        if (bearer != null) req.append("Authorization: Bearer ").append(bearer).append("\r\n");
        req.append("\r\n");
        out.write(req.toString().getBytes("UTF-8"));
        out.flush();

        String status = readLine();
        if (status == null || !status.contains("101")) {
            String line;
            int n = 0;
            while (n++ < 20 && (line = readLine()) != null && !line.isEmpty()) {
                // 排掉响应头
            }
            throw new IOException("握手被拒：" + status);
        }
        String line;
        while ((line = readLine()) != null && !line.isEmpty()) {
            // 忽略响应头
        }
    }

    private String readLine() throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                byte[] b = buf.toByteArray();
                int len = b.length;
                if (len > 0 && b[len - 1] == '\r') len--;
                return new String(b, 0, len, "UTF-8");
            }
            buf.write(c);
        }
        return null;
    }

    private void readLoop() {
        reader = Thread.currentThread();
        ByteArrayOutputStream frag = new ByteArrayOutputStream();
        int fragOp = 0;
        try {
            while (!stopped) {
                int b0 = in.read();
                if (b0 < 0) break;
                int b1 = in.read();
                boolean fin = (b0 & 0x80) != 0;
                int op = b0 & 0x0f;
                int len = b1 & 0x7f;
                if (len == 126) {
                    len = (in.read() << 8) | in.read();
                } else if (len == 127) {
                    long l = 0;
                    for (int i = 0; i < 8; i++) l = (l << 8) | in.read();
                    len = (int) l;
                }
                byte[] mask = null;
                if ((b1 & 0x80) != 0) {
                    mask = new byte[4];
                    readFully(mask, 0, 4);
                }
                byte[] payload = new byte[len];
                readFully(payload, 0, len);
                if (mask != null) {
                    for (int i = 0; i < len; i++) payload[i] ^= mask[i % 4];
                }
                if (op == 0x8) break;               // close
                if (op == 0x9) {                     // ping → pong
                    sendFrame(0xA, payload);
                    continue;
                }
                if (op == 0xA) continue;             // pong
                if (op == 0x0 && fragOp != 0) {      // 续帧
                    frag.write(payload);
                    if (fin) {
                        deliver(fragOp, frag.toByteArray());
                        frag.reset();
                        fragOp = 0;
                    }
                    continue;
                }
                if (!fin) {
                    fragOp = op;
                    frag.reset();
                    frag.write(payload);
                } else {
                    deliver(op, payload);
                }
            }
        } catch (Exception ignored) {
        } finally {
            open = false;
            cleanup();
            if (!stopped) listener.onClosed("连接已断开");
        }
    }

    private void deliver(int op, byte[] payload) {
        if (op == 0x1) {
            try {
                listener.onText(new String(payload, "UTF-8"));
            } catch (Exception ignored) {
            }
        }
    }

    private void readFully(byte[] b, int off, int len) throws IOException {
        int done = 0;
        while (done < len) {
            int r = in.read(b, off + done, len - done);
            if (r < 0) throw new IOException("连接结束");
            done += r;
        }
    }

    public void send(String text) {
        if (!open) return;
        try {
            sendFrame(0x1, text.getBytes("UTF-8"));
        } catch (Exception ignored) {
        }
    }

    private synchronized void sendFrame(int op, byte[] payload) throws IOException {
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
            for (int i = 7; i >= 0; i--) f.write((int) ((long) len >> (8 * i)) & 0xff);
        }
        byte[] mask = new byte[4];
        new SecureRandom().nextBytes(mask);
        f.write(mask);
        for (int i = 0; i < len; i++) f.write(payload[i] ^ mask[i % 4]);
        out.write(f.toByteArray());
        out.flush();
    }

    private void startPing() {
        pinger = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!stopped && open) {
                    try {
                        Thread.sleep(PING_INTERVAL_MS);
                        sendFrame(0x9, new byte[]{'h', 'b'});
                    } catch (Exception e) {
                        // 心跳写不出去 = 这条连接已经废了：直接掐 socket，
                        // 让读线程抛异常走 onClosed，交给上层重连。
                        if (!stopped) {
                            try {
                                if (socket != null) socket.close();
                            } catch (Exception ignored) {
                            }
                        }
                        break;
                    }
                }
            }
        }, "ws-ping");
        pinger.setDaemon(true);
        pinger.start();
    }

    public void close() {
        stopped = true;
        open = false;
        try {
            sendFrame(0x8, new byte[0]);
        } catch (Exception ignored) {
        }
        cleanup();
    }

    private void cleanup() {
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {
        }
        socket = null;
    }

    private static String b64(byte[] b) {
        return android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP);
    }
}
