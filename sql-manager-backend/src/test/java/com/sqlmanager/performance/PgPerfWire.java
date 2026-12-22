package com.sqlmanager.performance;

import javax.net.SocketFactory;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicLong;

/** PGJDBC socketFactory hook for the two single-threaded, isolated sampling sessions only.
 * Count inbound socket payload (including protocol metadata and count queries), not decoded
 * values or a serialization estimate. Take deltas around validate(), excluding login and setup.
 */
public final class PgPerfWire extends SocketFactory {
    enum Side {
        SOURCE, TARGET;
        final AtomicLong bytes = new AtomicLong();
    }

    private final Side side;

    public PgPerfWire(String side) {
        this.side = Side.valueOf(side);
    }

    @Override public Socket createSocket() {
        return new Socket() {
            @Override public InputStream getInputStream() throws IOException {
                return count(super.getInputStream(), side.bytes);
            }
        };
    }

    static InputStream count(InputStream input, AtomicLong bytes) {
        return new FilterInputStream(input) {
            @Override public int read() throws IOException {
                int value = in.read();
                if (value >= 0) bytes.incrementAndGet();
                return value;
            }

            @Override public int read(byte[] dst, int off, int len) throws IOException {
                int n = in.read(dst, off, len);
                if (n > 0) bytes.addAndGet(n);
                return n;
            }
        };
    }

    // PGJDBC 42.7.1 uses the unconnected overload; fail rather than silently lose accounting.
    @Override public Socket createSocket(String host, int port) { throw new UnsupportedOperationException(); }
    @Override public Socket createSocket(InetAddress host, int port) { throw new UnsupportedOperationException(); }
    @Override public Socket createSocket(String host, int port, InetAddress local, int localPort) {
        throw new UnsupportedOperationException();
    }
    @Override public Socket createSocket(InetAddress host, int port, InetAddress local, int localPort) {
        throw new UnsupportedOperationException();
    }
}
