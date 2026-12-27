package io.github.phnx28.veilbridge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Small HTTPS client that can dial through Aether's SOCKS5 proxy. */
final class Http {
    private Http() {}

    static final class Response {
        int status;
        Map<String, String> headers = new HashMap<>();
        byte[] body = new byte[0];
    }

    private static boolean hasCrLf(String s) {
        return s == null || s.indexOf('\r') >= 0 || s.indexOf('\n') >= 0;
    }

    private static int remain(int timeoutMs, long deadline) throws SocketTimeoutException {
        long left = deadline - System.currentTimeMillis();
        if (left <= 0) throw new SocketTimeoutException("HTTP request timed out");
        return (int) Math.min(timeoutMs, left);
    }

    static Response request(String method, String url, Map<String, String> headers,
                            byte[] body, String proxyHost, int proxyPort, int timeoutMs) throws IOException {
        if (!url.startsWith("https://")) throw new IOException("only https is supported: " + url);
        if (hasCrLf(method) || method.isEmpty()) throw new IOException("illegal HTTP method");
        if (hasCrLf(url)) throw new IOException("illegal control chars in URL");
        Map<String, String> merged = new HashMap<>();
        if (headers != null) merged.putAll(headers);
        for (Map.Entry<String, String> e : merged.entrySet()) {
            if (hasCrLf(e.getKey()) || hasCrLf(e.getValue()) || e.getKey().isEmpty()) {
                throw new IOException("illegal CR/LF in HTTP header");
            }
        }
        final long deadline = System.currentTimeMillis() + timeoutMs;
        final int maxWireBytes = 4 * 1024 * 1024 + 65536;
        String rest = url.substring("https://".length());
        int slash = rest.indexOf('/');
        String hostPort = slash < 0 ? rest : rest.substring(0, slash);
        String path = slash < 0 ? "/" : rest.substring(slash);
        String host = hostPort;
        int port = 443;
        int colon = hostPort.lastIndexOf(':');
        if (colon > 0 && hostPort.indexOf(']') < colon) {
            host = hostPort.substring(0, colon);
            try { port = Integer.parseInt(hostPort.substring(colon + 1)); }
            catch (NumberFormatException e) { throw new IOException("bad URL port"); }
            if (port < 1 || port > 65535) throw new IOException("bad URL port");
        }
        Socket raw = null;
        SSLSocket tls = null;
        try {
            if (proxyHost != null) {
                raw = Socks5.connect(proxyHost, proxyPort, host, port, remain(timeoutMs, deadline));
            } else {
                raw = new Socket();
                raw.connect(new InetSocketAddress(host, port), remain(timeoutMs, deadline));
            }
            raw.setSoTimeout(remain(timeoutMs, deadline));
            SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
            tls = (SSLSocket) f.createSocket(raw, host, port, true);
            SSLParameters params = tls.getSSLParameters();
            // Certificate pinning is recommended for the API domains; system CAs are trusted for now.
            params.setProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
            params.setEndpointIdentificationAlgorithm("HTTPS");
            tls.setSSLParameters(params);
            tls.setSoTimeout(remain(timeoutMs, deadline));
            tls.startHandshake();

            StringBuilder head = new StringBuilder();
            head.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
            Map<String, String> h = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            h.put("Host", port == 443 ? host : host + ":" + port);
            h.put("User-Agent", "okhttp/4.12.0");
            h.put("Connection", "close");
            h.put("Accept-Encoding", "identity");
            if (body != null) {
                h.put("Content-Type", "application/x-www-form-urlencoded");
                h.put("Content-Length", String.valueOf(body.length));
            }
            h.putAll(merged);
            for (Map.Entry<String, String> e : h.entrySet()) {
                if (hasCrLf(e.getKey()) || hasCrLf(e.getValue()) || e.getKey().isEmpty()) {
                    throw new IOException("illegal CR/LF in HTTP header");
                }
                head.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
            head.append("\r\n");
            OutputStream out = tls.getOutputStream();
            out.write(head.toString().getBytes(StandardCharsets.UTF_8));
            if (body != null) out.write(body);
            out.flush();

            InputStream in = tls.getInputStream();
            BufStream all = new BufStream();
            byte[] buf = new byte[8192];
            byte[] marker = "\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
            int headEnd = -1;
            long expectedLen = -1;
            boolean chunked = false;
            while (true) {
                if (!chunked && expectedLen >= 0 && all.size() >= headEnd + 4 + expectedLen) break;
                tls.setSoTimeout(remain(timeoutMs, deadline));
                int n = in.read(buf);
                if (n <= 0) break;
                int prev = all.size();
                all.write(buf, 0, n);
                if (all.size() > maxWireBytes) throw new IOException("HTTP response too large");
                if (headEnd < 0) {
                    headEnd = indexOf(all.raw(), marker, Math.max(0, prev - 3), all.size());
                    if (headEnd >= 0) {
                        Map<String, String> rh = parseHeaderMap(new String(all.raw(), 0, headEnd, StandardCharsets.UTF_8));
                        String te = rh.get("transfer-encoding");
                        chunked = te != null && te.toLowerCase(Locale.US).contains("chunked");
                        String cl = rh.get("content-length");
                        if (!chunked && cl != null) {
                            try { expectedLen = Long.parseLong(cl.trim()); } catch (NumberFormatException ignored) { expectedLen = -1; }
                            if (expectedLen > maxWireBytes) throw new IOException("HTTP Content-Length too large");
                        }
                    }
                }
            }
            return parseResponse(all.raw(), all.size());
        } finally {
            if (tls != null) try { tls.close(); } catch (IOException ignored) {}
            else if (raw != null) try { raw.close(); } catch (IOException ignored) {}
        }
    }

    private static Map<String, String> parseHeaderMap(String head) throws IOException {
        Map<String, String> map = new HashMap<>();
        String[] lines = head.split("\r\n");
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            if (c <= 0) continue;
            String k = lines[i].substring(0, c).trim().toLowerCase(Locale.US);
            String v = lines[i].substring(c + 1).trim();
            if ("content-length".equals(k)) {
                String prev = map.get(k);
                if (prev != null && !prev.equals(v)) {
                    throw new IOException("conflicting Content-Length headers");
                }
            }
            map.put(k, v);
        }
        return map;
    }

    private static final class BufStream extends ByteArrayOutputStream {
        byte[] raw() { return buf; }
    }

    static Response parseResponse(byte[] data) throws IOException {
        return parseResponse(data, data.length);
    }

    static Response parseResponse(byte[] data, int dataLen) throws IOException {
        int sep = indexOf(data, "\r\n\r\n".getBytes(StandardCharsets.US_ASCII), 0, dataLen);
        if (sep < 0) throw new IOException("no HTTP header terminator");
        String head = new String(data, 0, sep, StandardCharsets.UTF_8);
        String[] lines = head.split("\r\n");
        if (lines.length == 0 || lines[0].isEmpty()) throw new IOException("empty HTTP status line");
        Response r = new Response();
        String[] st = lines[0].split(" ");
        if (st.length < 2) throw new IOException("bad HTTP status line");
        try { r.status = Integer.parseInt(st[1]); }
        catch (NumberFormatException e) { throw new IOException("bad HTTP status code"); }
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            if (c <= 0) continue;
            String k = lines[i].substring(0, c).trim().toLowerCase(Locale.US);
            String v = lines[i].substring(c + 1).trim();
            if ("content-length".equals(k)) {
                String prev = r.headers.get(k);
                if (prev != null && !prev.equals(v)) {
                    throw new IOException("conflicting Content-Length headers");
                }
            }
            r.headers.put(k, v);
        }
        int bodyStart = sep + 4;
        int avail = dataLen - bodyStart;
        String te = r.headers.get("transfer-encoding");
        boolean chunked = te != null && te.toLowerCase(Locale.US).contains("chunked");
        if (chunked) {
            r.body = decodeChunked(data, bodyStart, avail);
        } else {
            String cl = r.headers.get("content-length");
            if (cl != null) {
                long expected;
                try { expected = Long.parseLong(cl.trim()); } catch (NumberFormatException e) { throw new IOException("bad Content-Length"); }
                if (expected < 0) throw new IOException("bad Content-Length");
                if (expected > avail) throw new IOException("truncated HTTP body");
                r.body = Arrays.copyOfRange(data, bodyStart, bodyStart + (int) expected);
            } else {
                r.body = Arrays.copyOfRange(data, bodyStart, bodyStart + avail);
            }
        }
        return r;
    }

    private static int indexOf(byte[] hay, byte[] needle, int start, int limit) {
        int end = Math.min(hay.length, limit) - needle.length;
        outer:
        for (int i = Math.max(0, start); i <= end; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    static byte[] decodeChunked(byte[] data) throws IOException {
        return decodeChunked(data, 0, data.length);
    }

    static byte[] decodeChunked(byte[] data, int offset, int length) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int i = offset;
        int n = offset + length;
        while (i < n) {
            int eol = i;
            while (eol + 1 < n && !(data[eol] == '\r' && data[eol + 1] == '\n')) eol++;
            if (eol + 1 >= n) throw new IOException("truncated chunk line");
            String line = new String(data, i, eol - i, StandardCharsets.US_ASCII).trim();
            int semi = line.indexOf(';');
            if (semi >= 0) line = line.substring(0, semi).trim();
            if (line.isEmpty()) throw new IOException("empty chunk size");
            long size;
            try { size = Long.parseLong(line, 16); }
            catch (NumberFormatException e) { throw new IOException("bad chunk size"); }
            i = eol + 2;
            if (size == 0) return out.toByteArray();
            if (size < 0 || size > n - i) throw new IOException("truncated chunk data");
            out.write(data, i, (int) size);
            i += (int) size;
            if (i + 2 > n) throw new IOException("truncated chunk terminator");
            if (data[i] != '\r' || data[i + 1] != '\n') throw new IOException("bad chunk terminator");
            i += 2;
        }
        throw new IOException("unterminated chunked body");
    }
}
