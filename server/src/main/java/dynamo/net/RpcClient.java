package dynamo.net;

import dynamo.ring.HostPort;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Sends requests over TCP. All requests from this client to one address share one connection. */
public final class RpcClient implements AutoCloseable {
    private final String name;
    private final int replyTimeoutMillis;
    private final LongSupplier ringVersion;
    private final Supplier<byte[]> trace;
    private final AtomicLong nextRequestId = new AtomicLong(1);
    private final Map<HostPort, Peer> peers = new ConcurrentHashMap<>();
    private final ScheduledThreadPoolExecutor timer;
    private volatile boolean closed;

    /**
     * Creates a client. It connects when it is first used.
     *
     * @param name the component's name, which the {@link FaultHook} sees
     * @param replyTimeoutMillis the limit for the first reply in {@link #call(HostPort, Message, Deadline)}, and for
     *     making a connection
     * @param ringVersion gives the ring version to put on requests, or 0
     * @param trace gives the trace context of the calling thread
     */
    public RpcClient(String name, int replyTimeoutMillis, LongSupplier ringVersion, Supplier<byte[]> trace) {
        this.name = name;
        this.replyTimeoutMillis = replyTimeoutMillis;
        this.ringVersion = ringVersion;
        this.trace = trace;
        this.timer = new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name(name + "-timer").factory());
        timer.setRemoveOnCancelPolicy(true);
        timer.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    /**
     * Sends a request and waits for the final reply. Gives up early if no reply of any kind, not even {@code ACCEPTED},
     * arrives within the reply limit, so that the caller can move on to another node (design §7).
     *
     * @param to the receiver
     * @param message the request
     * @param deadline when to stop waiting for the final reply
     * @return the final reply, never {@code ACCEPTED} or {@code FAILURE}
     * @throws RpcException if there is no reply or it is an error
     */
    public Message call(HostPort to, Message message, Deadline deadline) throws RpcException {
        return call(to, message, deadline, replyTimeoutMillis);
    }

    /**
     * Does the same with another limit for the first reply.
     *
     * @param to the receiver
     * @param message the request
     * @param deadline when to stop waiting for the final reply
     * @param firstReplyMillis the limit for the first reply
     * @return the final reply, never {@code ACCEPTED} or {@code FAILURE}
     * @throws RpcException if there is no reply or it is an error
     */
    public Message call(HostPort to, Message message, Deadline deadline, int firstReplyMillis) throws RpcException {
        Pending pending = start(to, message, deadline);
        try {
            pending.firstReply.get(firstReplyMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            pending.giveUp("No reply from " + to + " within " + firstReplyMillis + " ms");
        } catch (ExecutionException | InterruptedException e) {
            restoreInterrupt(e);
        }
        try {
            return pending.reply.get();
        } catch (ExecutionException e) {
            throw (RpcException) e.getCause();
        } catch (InterruptedException e) {
            restoreInterrupt(e);
            throw pending.giveUp("Interrupted");
        }
    }

    private static void restoreInterrupt(Exception e) {
        if (e instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Sends a request without waiting. Late replies still count until the deadline.
     *
     * @param to the receiver
     * @param message the request
     * @param deadline when to stop waiting
     * @return completes with the final reply, or fails with an {@link RpcException}
     */
    public CompletableFuture<Message> send(HostPort to, Message message, Deadline deadline) {
        return start(to, message, deadline).reply;
    }

    private Pending start(HostPort to, Message message, Deadline deadline) {
        Pending pending = new Pending(nextRequestId.getAndIncrement(), to, message, deadline);
        if (closed) {
            pending.fail(RpcException.notSent(name + " is closed"));
            return pending;
        }
        if (deadline != Deadline.none()) {
            ScheduledFuture<?> expiry;
            try {
                expiry = timer.schedule(() -> pending.giveUp("No answer from " + to + " in time"),
                        deadline.remainingMillis(), TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException e) {
                pending.fail(RpcException.notSent(name + " is closed"));
                return pending;
            }
            pending.reply.whenComplete((_, _) -> expiry.cancel(false));
        }
        Thread.ofVirtual().name(name + "-send").start(pending::deliver);
        return pending;
    }

    /** Closes every connection. Requests in progress fail. */
    @Override
    public void close() {
        closed = true;
        timer.shutdownNow();
        peers.values().forEach(Peer::close);
    }

    private enum State { WAITING, SENDING, ABANDONED }

    /** A request whose final reply has not arrived. */
    private final class Pending {
        private final long id;
        private final HostPort to;
        private final Message message;
        private final Frame.Header header;
        private final AtomicReference<State> state = new AtomicReference<>(State.WAITING);
        private final CompletableFuture<Void> firstReply = new CompletableFuture<>();
        private final CompletableFuture<Message> reply = new CompletableFuture<>();
        private volatile PeerConnection connection;

        Pending(long id, HostPort to, Message message, Deadline deadline) {
            this.id = id;
            this.to = to;
            this.message = message;
            this.header = new Frame.Header(message.type(), id, ringVersion.getAsLong(), deadline.toFrame(), trace.get());
            this.reply.whenComplete((_, _) -> firstReply.complete(null));
        }

        void deliver() {
            FaultHook.Effect effect = FaultHooks.current.apply(
                    new FaultHook.Traffic(name, to, message.type(), false));
            pause(effect.delayMillis());
            try {
                PeerConnection target = effect.drop() ? null : peers.computeIfAbsent(to, Peer::new).connect();
                // After this step the request may arrive, so "not sent" is no longer certain.
                if (!state.compareAndSet(State.WAITING, State.SENDING) || effect.drop()) {
                    return;
                }
                connection = target;
                target.pending.put(id, this);
                reply.whenComplete((_, _) -> target.pending.remove(id));
                target.connection.write(header, message.encode());
                if (target.connection.isClosed()) {
                    fail(RpcException.noReply("Lost the connection to " + to));
                }
            } catch (IOException e) {
                fail(state.get() == State.WAITING
                        ? RpcException.notSent("Cannot reach " + to + ": " + e.getMessage())
                        : RpcException.noReply("Lost the connection to " + to + ": " + e.getMessage()));
            }
        }

        void receive(Message answer) {
            FaultHook.Effect effect = FaultHooks.current.apply(new FaultHook.Traffic(name, to, message.type(), true));
            if (effect.drop()) {
                return;
            }
            if (effect.delayMillis() > 0) {
                Thread.ofVirtual().start(() -> {
                    pause(effect.delayMillis());
                    finish(answer);
                });
            } else {
                finish(answer);
            }
        }

        private void finish(Message answer) {
            switch (answer) {
                case Message.Accepted _ -> firstReply.complete(null);
                case Message.Failure failure -> fail(RpcException.refused(failure));
                default -> reply.complete(answer);
            }
        }

        RpcException giveUp(String reason) {
            boolean neverSent = state.compareAndSet(State.WAITING, State.ABANDONED);
            PeerConnection used = connection;
            if (used != null) {
                used.connection.closeIfStuck();
            }
            return fail(neverSent ? RpcException.notSent(reason) : RpcException.noReply(reason));
        }

        RpcException fail(RpcException error) {
            reply.completeExceptionally(error);
            return error;
        }
    }

    private static void pause(long millis) {
        if (millis > 0) {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** One address, and the connection to it while there is one. */
    private final class Peer {
        private final HostPort address;
        private final ReentrantLock connecting = new ReentrantLock();
        private volatile PeerConnection current;

        Peer(HostPort address) {
            this.address = address;
        }

        PeerConnection connect() throws IOException {
            PeerConnection open = current;
            if (open != null && !open.connection.isClosed()) {
                return open;
            }
            connecting.lock();
            try {
                if (current != null && !current.connection.isClosed()) {
                    return current;
                }
                Socket socket = new Socket();
                try {
                    socket.connect(new InetSocketAddress(address.host(), address.port()), replyTimeoutMillis);
                    current = new PeerConnection(new Connection(socket));
                } catch (IOException e) {
                    socket.close();
                    throw e;
                }
                if (closed) {
                    current.connection.close();
                }
                Thread.ofVirtual().name(name + "-replies").start(current::readReplies);
                return current;
            } finally {
                connecting.unlock();
            }
        }

        void close() {
            PeerConnection open = current;
            if (open != null) {
                open.connection.close();
            }
        }
    }

    private static final class PeerConnection {
        private final Connection connection;
        private final Map<Long, Pending> pending = new ConcurrentHashMap<>();

        PeerConnection(Connection connection) {
            this.connection = connection;
        }

        void readReplies() {
            connection.readAll(received -> {
                Pending request = pending.get(received.header().requestId());
                if (request == null) {
                    return; // The caller stopped waiting.
                }
                try {
                    request.receive(Message.decode(received.header().type(), received.body()));
                } catch (IllegalArgumentException e) {
                    request.fail(RpcException.noReply("Unreadable reply: " + e.getMessage()));
                }
            });
            pending.values().forEach(request -> request.fail(RpcException.noReply("Lost the connection")));
        }
    }
}
