package dynamo.net;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/** One TCP connection that many requests share. Used by both the client and the server side. */
final class Connection implements AutoCloseable {
    private static final int BUFFER = 64 * 1024;
    private static final long IDLE = 0;
    private static final long STUCK_NANOS = 1_000_000_000;

    private final Socket socket;
    private final OutputStream out;
    private final FrameReader reader;
    private final ReentrantLock writing = new ReentrantLock();
    private volatile long writingSince = IDLE;

    Connection(Socket socket) throws IOException {
        this.socket = socket;
        socket.setTcpNoDelay(true);
        this.out = new BufferedOutputStream(socket.getOutputStream(), BUFFER);
        this.reader = new FrameReader(new BufferedInputStream(socket.getInputStream(), BUFFER));
    }

    /** Sends a message. The parts of a large one let other messages go in between. */
    void write(Frame.Header header, byte[] body) throws IOException {
        for (int part = 0; part < Frame.parts(body); part++) {
            writing.lock();
            writingSince = System.nanoTime() | 1; // Never 0, which means idle.
            try {
                Frame.writePart(out, header, body, part);
                out.flush();
            } catch (IOException e) {
                close();
                throw e;
            } finally {
                writingSince = IDLE;
                writing.unlock();
            }
        }
    }

    /** Passes on every message until the connection ends, then closes it. Returns why it ended, or null if normally. */
    IOException readAll(Consumer<FrameReader.Received> receiver) {
        try (this) {
            FrameReader.Received received;
            while ((received = reader.next()) != null) {
                receiver.accept(received);
            }
            return null;
        } catch (IOException e) {
            return e;
        }
    }

    /** Closes the connection if one write has been blocked for a second, because the peer stopped reading. */
    void closeIfStuck() {
        long since = writingSince;
        if (since != IDLE && System.nanoTime() - since > STUCK_NANOS) {
            close();
        }
    }

    boolean isClosed() {
        return socket.isClosed();
    }

    /** Also frees a thread that is blocked in a write. */
    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException e) {
            // The connection is unusable either way.
        }
    }
}
