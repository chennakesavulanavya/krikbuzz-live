package live.krikbuzz.ws;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

/**
 * Test-only raw TCP WebSocket peer (no library): completes the HTTP upgrade, can read server frames, and can simply
 * stop reading so the server's socket buffers fill. Used by the TF-94 spike tests.
 */
final class StalledPeer implements AutoCloseable {
    enum End { CLOSE_FRAME, EOF, RESET, STILL_OPEN }

    record Frame(int opcode, byte[] payload) {
        String text() { return new String(payload, StandardCharsets.UTF_8); }
    }

    record Drain(End end, int frames, long payloadBytes, Integer closeCode, String closeReason, long millis, String detail) {
        @Override public String toString() {
            return "end=" + end + " frames=" + frames + " payloadBytes=" + payloadBytes + " closeCode=" + closeCode
                    + " closeReason=" + closeReason + " observedMs=" + millis + (detail == null ? "" : " detail=" + detail);
        }
    }

    final Socket socket;
    final int effectiveReceiveBuffer;
    private final InputStream in;

    private StalledPeer(Socket socket) throws IOException {
        this.socket = socket;
        this.in = socket.getInputStream();
        this.effectiveReceiveBuffer = socket.getReceiveBufferSize();
    }

    /** @param receiveBuffer requested SO_RCVBUF, set before connect so it can take effect */
    static StalledPeer connect(int port, String path, int receiveBuffer) throws IOException {
        Socket s = new Socket();
        try {
            s.setReceiveBufferSize(receiveBuffer);
            s.connect(new InetSocketAddress("localhost", port), 5000);
            s.setSoTimeout(500);
            OutputStream out = s.getOutputStream();
            out.write(("GET " + path + " HTTP/1.1\r\nHost: localhost:" + port + "\r\nUpgrade: websocket\r\n"
                    + "Connection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            StringBuilder head = new StringBuilder();
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (!head.toString().endsWith("\r\n\r\n")) {
                int b = readByte(s.getInputStream(), deadline);
                if (b < 0) throw new EOFException("closed during handshake");
                head.append((char) b);
            }
            if (!head.toString().startsWith("HTTP/1.1 101")) {
                throw new IOException("upgrade refused: " + head.substring(0, Math.min(40, head.length())));
            }
            return new StalledPeer(s);
        } catch (IOException | RuntimeException e) {
            try { s.close(); } catch (IOException ignored) { }
            throw e;
        }
    }

    private static int readByte(InputStream in, long deadlineNanos) throws IOException {
        while (true) {
            try {
                return in.read();
            } catch (SocketTimeoutException e) {
                if (System.nanoTime() - deadlineNanos >= 0) throw e;
            }
        }
    }

    /** Next server frame (server frames are never masked). @return null at a clean end of stream */
    Frame readFrame(long timeoutMs) throws IOException {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        int b0 = readByte(in, deadline);
        if (b0 < 0) return null;
        int b1 = readByte(in, deadline);
        if (b1 < 0) throw new EOFException("truncated frame header");
        long len = b1 & 0x7f;
        if (len == 126) len = (readByte(in, deadline) << 8) | readByte(in, deadline);
        else if (len == 127) { len = 0; for (int i = 0; i < 8; i++) len = (len << 8) | readByte(in, deadline); }
        byte[] payload = new byte[(int) len];
        for (int i = 0; i < payload.length; i++) {
            int b = readByte(in, deadline);
            if (b < 0) throw new EOFException("truncated frame payload");
            payload[i] = (byte) b;
        }
        return new Frame(b0 & 0x0f, payload);
    }

    /** Bytes the kernel is holding for us right now (receive buffer fill level while we are not reading). */
    int available() throws IOException { return in.available(); }

    /** Starts reading again and reports how the connection ends, within a bounded time. */
    Drain drain(long maxMillis) {
        long start = System.nanoTime();
        long deadline = start + maxMillis * 1_000_000L;
        int frames = 0;
        long bytes = 0;
        try {
            while (true) {
                Frame f = readFrame(Math.max(1, (deadline - System.nanoTime()) / 1_000_000L));
                if (f == null) return new Drain(End.EOF, frames, bytes, null, null, ms(start), null);
                if (f.opcode() == 8) {
                    Integer code = f.payload().length >= 2 ? ((f.payload()[0] & 0xff) << 8) | (f.payload()[1] & 0xff) : null;
                    String reason = f.payload().length > 2 ? new String(f.payload(), 2, f.payload().length - 2, StandardCharsets.UTF_8) : "";
                    return new Drain(End.CLOSE_FRAME, frames, bytes, code, reason, ms(start), null);
                }
                frames++;
                bytes += f.payload().length;
            }
        } catch (SocketTimeoutException e) {
            return new Drain(End.STILL_OPEN, frames, bytes, null, null, ms(start), null);
        } catch (EOFException e) {
            return new Drain(End.EOF, frames, bytes, null, null, ms(start), e.getMessage());
        } catch (SocketException e) {
            return new Drain(End.RESET, frames, bytes, null, null, ms(start), e.getMessage());
        } catch (IOException e) {
            return new Drain(End.RESET, frames, bytes, null, null, ms(start), e.toString());
        }
    }

    private static long ms(long startNanos) { return (System.nanoTime() - startNanos) / 1_000_000L; }

    @Override public void close() {
        try { socket.close(); } catch (IOException ignored) { }
    }
}
