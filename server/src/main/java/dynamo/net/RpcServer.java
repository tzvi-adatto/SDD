package dynamo.net;

import dynamo.ring.HostPort;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/** Receives requests over TCP. Each request gets its own virtual thread, so a slow one does not hold up the others. */
public final class RpcServer implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(RpcServer.class.getName());
    private static final int BACKLOG = 1024;

    private final String name;
    private final LongSupplier ringVersion;
    private final Handler handler;
    private final ServerSocket socket;
    private final HostPort address;
    private final Set<Connection> connections = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    /**
     * A request from another component.
     *
     * @param message the request
     * @param ringVersion the sender's ring version, or 0 if it has no ring map
     * @param deadline when the sender stops waiting
     * @param trace the sender's trace context, {@link Frame#TRACE_BYTES} long
     */
    public record Request(Message message, long ringVersion, Deadline deadline, byte[] trace) {}

    /** Answers requests. */
    @FunctionalInterface
    public interface Handler {
        /**
         * Handles one request. Called from many threads at once.
         *
         * @param request the request
         * @return the reply
         * @throws RequestFailedException to reply with an error
         * @throws Exception for anything unexpected, which the sender sees as {@link ErrorCode#INTERNAL}
         */
        Message handle(Request request) throws Exception;
    }

    /**
     * Starts listening.
     *
     * @param name the component's name, used for its threads
     * @param bind where to listen; port 0 picks a free port
     * @param ringVersion gives the ring version to put on replies, or 0
     * @param handler answers the requests
     * @throws IOException if the address cannot be used
     */
    public RpcServer(String name, HostPort bind, LongSupplier ringVersion, Handler handler) throws IOException {
        this.name = name;
        this.ringVersion = ringVersion;
        this.handler = handler;
        this.socket = new ServerSocket();
        try {
            socket.bind(new InetSocketAddress(bind.host(), bind.port()), BACKLOG);
        } catch (IOException e) {
            socket.close();
            throw new IOException("Cannot listen on " + bind + ": " + e.getMessage(), e);
        }
        this.address = new HostPort(bind.host(), socket.getLocalPort());
        Thread.ofVirtual().name(name + "-accept").start(this::acceptAll);
    }

    /**
     * Returns where the server listens.
     *
     * @return the address with the real port
     */
    public HostPort address() {
        return address;
    }

    int openConnections() {
        return connections.size();
    }

    private void acceptAll() {
        while (!closed) {
            try {
                Socket accepted = socket.accept();
                Thread.ofVirtual().name(name + "-read").start(() -> serve(accepted));
            } catch (IOException e) {
                if (!closed) {
                    LOG.log(System.Logger.Level.WARNING, name + " could not accept a connection: " + e);
                    pause();
                }
            }
        }
    }

    /** Running out of file handles would otherwise turn the accept loop into a busy loop. */
    private static void pause() {
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void serve(Socket accepted) {
        Connection connection;
        try {
            connection = new Connection(accepted);
        } catch (IOException e) {
            return;
        }
        connections.add(connection);
        try {
            if (closed) {
                connection.close();
                return;
            }
            IOException problem = connection.readAll(received ->
                    Thread.ofVirtual().name(name + "-request").start(() -> answer(connection, received)));
            if (problem instanceof ProtocolException) {
                LOG.log(System.Logger.Level.WARNING, name + " closed a connection: " + problem.getMessage());
            }
        } finally {
            connections.remove(connection);
        }
    }

    private void answer(Connection connection, FrameReader.Received received) {
        Frame.Header header = received.header();
        if (header.type().acceptedFirst() && !reply(connection, header, new Message.Accepted())) {
            return;
        }
        Message result;
        try {
            Message message = Message.decode(header.type(), received.body());
            result = handler.handle(new Request(
                    message, header.ringVersion(), Deadline.fromFrame(header.timeLeftMillis()), header.trace()));
        } catch (RequestFailedException e) {
            result = new Message.Failure(e.code(), e.getMessage());
        } catch (IllegalArgumentException e) {
            result = new Message.Failure(ErrorCode.INVALID, String.valueOf(e.getMessage()));
        } catch (Exception e) {
            if (!closed) {
                LOG.log(System.Logger.Level.ERROR, name + " failed to handle " + header.type(), e);
            }
            result = new Message.Failure(ErrorCode.INTERNAL, "Unexpected failure");
        }
        reply(connection, header, result);
    }

    private boolean reply(Connection connection, Frame.Header request, Message reply) {
        try {
            connection.write(new Frame.Header(
                    reply.type(), request.requestId(), ringVersion.getAsLong(), 0, request.trace()), reply.encode());
            return true;
        } catch (IOException e) {
            return false; // The sender is gone. It treats the lost connection as a missing reply.
        }
    }

    /** Stops listening and closes every connection. Requests in progress lose their reply. */
    @Override
    public void close() {
        closed = true;
        try {
            socket.close();
        } catch (IOException e) {
            // Nothing more can be done, and the port is freed when the process ends.
        }
        connections.forEach(Connection::close);
    }
}
