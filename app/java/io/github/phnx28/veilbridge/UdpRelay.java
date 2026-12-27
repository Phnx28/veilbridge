package io.github.phnx28.veilbridge;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.Iterator;
import java.util.Set;

/**
 * Local loopback UDP relay for WireGuard datagrams over SOCKS5 UDP ASSOCIATE.
 * Zero per-packet array allocation on the selector thread, pinned local client,
 * and re-association only on real traffic starvation or connect failure (no 4-min drop).
 */
final class UdpRelay {
    private static final String TAG = "HssRelay";
    // WireGuard transport keepalive datagram = 16-byte header + 16-byte tag = 32 bytes; data packets are larger.
    private static final int WG_KEEPALIVE_LEN = 32;

    private final String proxyHost;
    private final int proxyPort;
    private final String targetHost;
    private final int targetPort;
    private final int listenPort;

    private volatile boolean running;
    private Thread thread;
    private Selector selector;
    private DatagramChannel local;
    private DatagramChannel relay;
    private Socket control;
    private SelectionKey relayKey;
    private InetSocketAddress relayAddr;
    private byte[] targetHdr;
    private InetSocketAddress clientAddr;
    private long lastClientPacket;
    private long lastReply;
    private long lastDataSend;
    private long nextAssocAttempt;

    UdpRelay(String proxyHost, int proxyPort, String targetHost, int targetPort, int listenPort) {
        this.proxyHost = proxyHost;
        this.proxyPort = proxyPort;
        this.targetHost = targetHost;
        this.targetPort = targetPort;
        this.listenPort = listenPort;
    }

    void start() throws IOException {
        try {
            selector = Selector.open();
            local = DatagramChannel.open();
            local.bind(new InetSocketAddress("127.0.0.1", listenPort));
            local.configureBlocking(false);
            local.register(selector, SelectionKey.OP_READ, "local");
            targetHdr = Socks5.encodeTarget(targetHost, targetPort);
            running = true;
            thread = new Thread(this::loop, "udp-relay");
            thread.setDaemon(true);
            thread.start();
        } catch (IOException e) {
            closeAll();
            throw e;
        }
    }

    void stop() {
        running = false;
        Selector s = selector;
        if (s != null) s.wakeup();
        Thread t;
        synchronized (this) {
            t = thread;
            thread = null;
        }
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
            try { t.join(1500); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
        closeAll();
    }

    int localPort() {
        DatagramChannel c = local;
        try {
            return c != null && c.getLocalAddress() != null ? ((InetSocketAddress) c.getLocalAddress()).getPort() : listenPort;
        } catch (Exception e) {
            return listenPort;
        }
    }

    private void closeAll() {
        try { if (local != null) local.close(); } catch (Exception ignored) {}
        local = null;
        closeRelay();
        try { if (selector != null) selector.close(); } catch (Exception ignored) {}
        selector = null;
    }

    private void closeRelay() {
        if (relayKey != null) { try { relayKey.cancel(); } catch (Exception ignored) {} relayKey = null; }
        if (relay != null) { try { relay.close(); } catch (Exception ignored) {} relay = null; }
        if (control != null) { try { control.close(); } catch (Exception ignored) {} control = null; }
    }

    private void associate() throws IOException {
        closeRelay();
        try {
            Object[] r = Socks5.udpAssociate(proxyHost, proxyPort, 4000);
            control = (Socket) r[0];
            String host = (String) r[1];
            int port = (Integer) r[2];
            relayAddr = new InetSocketAddress(InetAddress.getByName(host), port);
            relay = DatagramChannel.open();
            relay.bind(new InetSocketAddress("127.0.0.1", 0));
            relay.connect(relayAddr); // connected UDP socket drops datagrams from other sources
            relay.configureBlocking(false);
            relayKey = relay.register(selector, SelectionKey.OP_READ, "relay");
            long now = System.currentTimeMillis();
            lastReply = now;
            lastDataSend = 0;
            Logx.i(TAG, "UDP associate -> " + relayAddr);
        } catch (IOException e) {
            closeRelay();
            throw e;
        }
    }

    private void loop() {
        ByteBuffer buf = ByteBuffer.allocateDirect(65536);
        ByteBuffer out = ByteBuffer.allocateDirect(65536 + 300);
        while (running) {
            try {
                long now = System.currentTimeMillis();
                // Let a new client take over after five minutes without traffic from the pinned address.
                if (clientAddr != null && now - lastClientPacket >= 300000L) {
                    clientAddr = null;
                }
                // Re-associate only when real non-keepalive traffic got no replies for 45s, never on a fixed timer.
                boolean starved = lastDataSend > 0 && now - lastReply > 45000 && lastDataSend >= lastReply;
                if ((relay == null || starved) && now >= nextAssocAttempt) {
                    associate();
                }
                long selectMs = 5000L;
                if (relay == null && nextAssocAttempt > now) {
                    selectMs = Math.min(selectMs, nextAssocAttempt - now);
                } else if (lastDataSend > 0 && lastDataSend >= lastReply) {
                    long untilStarved = 45000L - (now - lastReply);
                    selectMs = Math.max(200L, Math.min(selectMs, untilStarved));
                }
                selector.select(selectMs);
                Set<SelectionKey> keys = selector.selectedKeys();
                Iterator<SelectionKey> it = keys.iterator();
                while (it.hasNext() && running) {
                    SelectionKey k = it.next();
                    it.remove();
                    if (!k.isValid()) continue;
                    if ("local".equals(k.attachment())) {
                        buf.clear();
                        SocketAddress from = local.receive(buf);
                        if (from == null) continue;
                        InetSocketAddress src = (InetSocketAddress) from;
                        // Pin to the current WireGuard client socket so local injectors cannot hijack replies.
                        if (clientAddr == null) clientAddr = src;
                        else if (!clientAddr.equals(src)) continue;
                        lastClientPacket = System.currentTimeMillis();
                        buf.flip();
                        int len = buf.remaining();
                        if (len == 0 || relay == null || targetHdr == null) continue;
                        out.clear();
                        out.put((byte) 0).put((byte) 0).put((byte) 0);
                        out.put(targetHdr);
                        out.put(buf);
                        out.flip();
                        relay.write(out);
                        long t = System.currentTimeMillis();
                        if (len != WG_KEEPALIVE_LEN) lastDataSend = t;
                    } else if ("relay".equals(k.attachment())) {
                        buf.clear();
                        SocketAddress from = relay.receive(buf);
                        if (from == null || !relayAddr.equals(from)) continue;
                        buf.flip();
                        int len = buf.remaining();
                        if (len < 10 || clientAddr == null) continue;
                        int off = udpHeaderLength(buf, len);
                        if (off > 0 && off < len) {
                            lastReply = System.currentTimeMillis();
                            buf.position(off);
                            buf.limit(len);
                            local.send(buf, clientAddr);
                        }
                    }
                }
            } catch (Exception e) {
                if (!running) break;
                Logx.w(TAG, "relay loop: " + e.getMessage());
                closeRelay();
                nextAssocAttempt = System.currentTimeMillis() + 2000;
                try { Thread.sleep(300); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        closeAll();
    }

    /** Returns number of header bytes of a SOCKS5 UDP datagram, or -1. Reads via absolute position only. */
    private static int udpHeaderLength(ByteBuffer b, int limit) {
        if (limit < 10) return -1;
        if (b.get(0) != 0 || b.get(1) != 0 || b.get(2) != 0) return -1;
        switch (b.get(3) & 0xff) {
            case 1: return 10;
            case 4: return 22;
            case 3: {
                if (limit < 5) return -1;
                int n = b.get(4) & 0xff;
                int end = 4 + 1 + n + 2;
                return end <= limit ? end : -1;
            }
            default: return -1;
        }
    }
}
