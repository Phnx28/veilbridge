package io.github.phnx28.veilbridge;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.channels.SocketChannel;

/** Minimal SOCKS5 client helpers (CONNECT and UDP ASSOCIATE) for Aether. */
final class Socks5 {
    private Socks5() {}

    static void handshake(Socket s) throws IOException {
        OutputStream out = s.getOutputStream();
        DataInputStream in = new DataInputStream(s.getInputStream());
        out.write(new byte[]{5, 1, 0});
        out.flush();
        byte[] r = new byte[2];
        in.readFully(r);
        if (r[0] != 5) throw new IOException("not a SOCKS5 proxy");
        if (r[1] != 0) throw new IOException("SOCKS5 proxy requires authentication");
    }

    static boolean looksLikeIp(String host) {
        if (host == null || host.isEmpty()) return false;
        if (host.indexOf(':') >= 0) {
            try {
                return InetAddress.getByName(host).getAddress().length == 16;
            } catch (UnknownHostException e) {
                return false;
            }
        }
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) return false;
            int v = 0;
            for (int i = 0; i < p.length(); i++) {
                char c = p.charAt(i);
                if (c < '0' || c > '9') return false;
                v = v * 10 + (c - '0');
            }
            if (v > 255) return false;
        }
        return true;
    }

    static byte[] encodeTarget(String host, int port) throws IOException {
        if (port < 0 || port > 65535) throw new IOException("invalid port: " + port);
        if (looksLikeIp(host)) {
            byte[] ip = InetAddress.getByName(host).getAddress();
            if (ip.length == 4) {
                byte[] b = new byte[7];
                b[0] = 1;
                System.arraycopy(ip, 0, b, 1, 4);
                b[5] = (byte) (port >> 8);
                b[6] = (byte) port;
                return b;
            }
            byte[] b = new byte[19];
            b[0] = 4;
            System.arraycopy(ip, 0, b, 1, 16);
            b[17] = (byte) (port >> 8);
            b[18] = (byte) port;
            return b;
        }
        byte[] name = host.getBytes("UTF-8");
        if (name.length > 255) throw new IOException("hostname too long");
        byte[] b = new byte[4 + name.length];   // ATYP(1) + len(1) + name + port(2)
        b[0] = 3;
        b[1] = (byte) name.length;
        System.arraycopy(name, 0, b, 2, name.length);
        b[2 + name.length] = (byte) (port >> 8);
        b[3 + name.length] = (byte) port;
        return b;
    }

    /** Reads a SOCKS5 reply; returns {address, port} with address as string. */
    static Object[] readReply(DataInputStream in) throws IOException {
        byte[] h = new byte[4];
        in.readFully(h);
        if (h[0] != 5) throw new IOException("bad SOCKS5 reply");
        int rep = h[1] & 0xff;
        String addr;
        int port;
        if (h[3] == 1) {
            byte[] b = new byte[4];
            in.readFully(b);
            addr = InetAddress.getByAddress(b).getHostAddress();
        } else if (h[3] == 3) {
            int len = in.readUnsignedByte();
            byte[] b = new byte[len];
            in.readFully(b);
            addr = new String(b, "UTF-8");
        } else if (h[3] == 4) {
            byte[] b = new byte[16];
            in.readFully(b);
            addr = InetAddress.getByAddress(b).getHostAddress();
        } else {
            throw new IOException("unknown address type in SOCKS5 reply");
        }
        byte[] p = new byte[2];
        in.readFully(p);
        port = ((p[0] & 0xff) << 8) | (p[1] & 0xff);
        return new Object[]{rep, addr, port};
    }

    static Socket connect(String proxyHost, int proxyPort, String host, int port, int timeoutMs) throws IOException {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(proxyHost, proxyPort), timeoutMs);
            s.setSoTimeout(timeoutMs);
            handshake(s);
            OutputStream out = s.getOutputStream();
            byte[] t = encodeTarget(host, port);
            byte[] req = new byte[3 + t.length];
            req[0] = 5;
            req[1] = 1;
            req[2] = 0;
            System.arraycopy(t, 0, req, 3, t.length);
            out.write(req);
            out.flush();
            DataInputStream in = new DataInputStream(s.getInputStream());
            Object[] r = readReply(in);
            if (((Integer) r[0]) != 0) {
                throw new IOException("SOCKS5 CONNECT failed with reply code " + r[0]);
            }
            return s;
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignored) {}
            throw e;
        }
    }

    /** UDP ASSOCIATE: returns {SocketChannel control, String relayHost, int relayPort}. */
    static Object[] udpAssociate(String proxyHost, int proxyPort, int timeoutMs) throws IOException {
        SocketChannel ch = SocketChannel.open();
        try {
            Socket s = ch.socket();
            s.connect(new InetSocketAddress(proxyHost, proxyPort), timeoutMs);
            s.setSoTimeout(timeoutMs);
            handshake(s);
            OutputStream out = s.getOutputStream();
            out.write(new byte[]{5, 3, 0, 1, 0, 0, 0, 0, 0, 0});
            out.flush();
            DataInputStream in = new DataInputStream(s.getInputStream());
            Object[] r = readReply(in);
            if (((Integer) r[0]) != 0) {
                throw new IOException("SOCKS5 UDP ASSOCIATE failed with reply code " + r[0]);
            }
            String relay = (String) r[1];
            if ("0.0.0.0".equals(relay) || "::".equals(relay)) relay = proxyHost;
            return new Object[]{ch, relay, r[2]};
        } catch (IOException e) {
            try { ch.close(); } catch (IOException ignored) {}
            throw e;
        }
    }
}
