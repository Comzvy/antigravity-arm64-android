package com.agy.remote;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;

/**
 * Pure-Java RFC 6455 WebSocket server handshake & framing helper.
 * Zero external dependencies; handles masked/unmasked frames, 7/16/64-bit
 * payload lengths, fragmented continuation frames, and PING/PONG/CLOSE control frames.
 */
public final class RelayWebSocket {

    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int MAX_FRAME_BYTES = 32 * 1024 * 1024; // 32 MB safety cap

    public static final int OP_CONT = 0x0;
    public static final int OP_TEXT = 0x1;
    public static final int OP_BINARY = 0x2;
    public static final int OP_CLOSE = 0x8;
    public static final int OP_PING = 0x9;
    public static final int OP_PONG = 0xA;

    public static final class Frame {
        public final int opcode;
        public final byte[] payload;

        public Frame(int opcode, byte[] payload) {
            this.opcode = opcode;
            this.payload = payload != null ? payload : new byte[0];
        }

        public String text() {
            return new String(payload, StandardCharsets.UTF_8);
        }
    }

    private RelayWebSocket() {
    }

    public static String computeAcceptKey(String secWebSocketKey) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] digest = sha1.digest((secWebSocketKey.trim() + WS_GUID).getBytes(StandardCharsets.US_ASCII));
            return RelayCodec.base64Encode(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 unavailable", e);
        }
    }

    public static boolean performServerHandshake(OutputStream out, Map<String, String> headers) throws IOException {
        if (headers == null) {
            return false;
        }
        String key = null;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if ("sec-websocket-key".equalsIgnoreCase(e.getKey())) {
                key = e.getValue();
                break;
            }
        }
        if (key == null || key.trim().isEmpty()) {
            return false;
        }
        String accept = computeAcceptKey(key);
        String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.US_ASCII));
        out.flush();
        return true;
    }

    /**
     * Reads one complete logical WebSocket message (reassembling fragmented
     * continuation frames). Returns null on clean EOF.
     */
    public static Frame readFrame(InputStream in) throws IOException {
        int assembledOpcode = -1;
        ByteArrayOutputStream assembled = null;

        while (true) {
            int b0 = in.read();
            if (b0 < 0) {
                return null;
            }
            int b1 = in.read();
            if (b1 < 0) {
                throw new EOFException("Unexpected EOF in WebSocket frame header");
            }
            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7F;

            if (len == 126) {
                int hi = readByteOrEof(in);
                int lo = readByteOrEof(in);
                len = ((hi & 0xFFL) << 8) | (lo & 0xFFL);
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) {
                    len = (len << 8) | (readByteOrEof(in) & 0xFFL);
                }
            }

            if (len < 0 || len > MAX_FRAME_BYTES) {
                throw new IOException("WebSocket frame too large: " + len);
            }

            byte[] maskKey = null;
            if (masked) {
                maskKey = new byte[4];
                readFully(in, maskKey, 0, 4);
            }

            byte[] payload = new byte[(int) len];
            if (len > 0) {
                readFully(in, payload, 0, (int) len);
                if (masked) {
                    for (int i = 0; i < payload.length; i++) {
                        payload[i] = (byte) (payload[i] ^ maskKey[i & 3]);
                    }
                }
            }

            // Control frames (CLOSE/PING/PONG) may arrive mid-fragmentation; return directly.
            if ((opcode & 0x08) != 0) {
                return new Frame(opcode, payload);
            }

            if (opcode != OP_CONT) {
                if (fin && assembled == null) {
                    return new Frame(opcode, payload);
                }
                assembledOpcode = opcode;
                assembled = new ByteArrayOutputStream(payload.length);
                assembled.write(payload);
            } else {
                if (assembled == null) {
                    throw new IOException("Unexpected WebSocket continuation frame");
                }
                if (assembled.size() + payload.length > MAX_FRAME_BYTES) {
                    throw new IOException("Assembled WebSocket message exceeds limit");
                }
                assembled.write(payload);
                if (fin) {
                    return new Frame(assembledOpcode, assembled.toByteArray());
                }
            }
        }
    }

    public static void writeTextFrame(OutputStream out, String text) throws IOException {
        byte[] bytes = text != null ? text.getBytes(StandardCharsets.UTF_8) : new byte[0];
        writeServerFrame(out, OP_TEXT, bytes);
    }

    public static void writeBinaryFrame(OutputStream out, byte[] payload) throws IOException {
        writeServerFrame(out, OP_BINARY, payload != null ? payload : new byte[0]);
    }

    public static void writePingFrame(OutputStream out, byte[] payload) throws IOException {
        writeServerFrame(out, OP_PING, payload != null ? payload : new byte[0]);
    }

    public static void writePongFrame(OutputStream out, byte[] payload) throws IOException {
        writeServerFrame(out, OP_PONG, payload != null ? payload : new byte[0]);
    }

    public static void writeCloseFrame(OutputStream out, int code, String reason) throws IOException {
        byte[] reasonBytes = reason != null ? reason.getBytes(StandardCharsets.UTF_8) : new byte[0];
        byte[] payload = new byte[2 + reasonBytes.length];
        payload[0] = (byte) ((code >>> 8) & 0xFF);
        payload[1] = (byte) (code & 0xFF);
        System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.length);
        writeServerFrame(out, OP_CLOSE, payload);
    }

    public static void writeMaskedTextFrame(OutputStream out, String text) throws IOException {
        byte[] bytes = text != null ? text.getBytes(StandardCharsets.UTF_8) : new byte[0];
        writeMaskedFrame(out, OP_TEXT, bytes);
    }

    public static void writeMaskedFrame(OutputStream out, int opcode, byte[] payload) throws IOException {
        writeFrame(out, opcode, payload != null ? payload : new byte[0], true);
    }

    private static void writeServerFrame(OutputStream out, int opcode, byte[] payload) throws IOException {
        writeFrame(out, opcode, payload != null ? payload : new byte[0], false);
    }

    private static void writeFrame(OutputStream out, int opcode, byte[] payload, boolean mask) throws IOException {
        int len = payload.length;
        int maskBit = mask ? 0x80 : 0;
        ByteArrayOutputStream header = new ByteArrayOutputStream(14);
        header.write(0x80 | (opcode & 0x0F));
        if (len <= 125) {
            header.write(maskBit | len);
        } else if (len <= 65535) {
            header.write(maskBit | 126);
            header.write((len >>> 8) & 0xFF);
            header.write(len & 0xFF);
        } else {
            header.write(maskBit | 127);
            long l = len & 0xFFFFFFFFL;
            for (int shift = 56; shift >= 0; shift -= 8) {
                header.write((int) ((l >>> shift) & 0xFF));
            }
        }
        if (mask) {
            byte[] maskKey = new byte[4];
            java.util.concurrent.ThreadLocalRandom.current().nextBytes(maskKey);
            header.write(maskKey);
            out.write(header.toByteArray());
            if (len > 0) {
                byte[] masked = new byte[len];
                for (int i = 0; i < len; i++) {
                    masked[i] = (byte) (payload[i] ^ maskKey[i & 3]);
                }
                out.write(masked);
            }
        } else {
            out.write(header.toByteArray());
            if (len > 0) {
                out.write(payload);
            }
        }
        out.flush();
    }

    private static int readByteOrEof(InputStream in) throws IOException {
        int v = in.read();
        if (v < 0) {
            throw new EOFException("Unexpected EOF in WebSocket frame");
        }
        return v;
    }

    private static void readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        int read = 0;
        while (read < len) {
            int n = in.read(buf, off + read, len - read);
            if (n < 0) {
                throw new EOFException("Unexpected EOF reading WebSocket payload");
            }
            read += n;
        }
    }
}
