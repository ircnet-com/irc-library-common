package com.ircnet.library.common.connection.ssl;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLException;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * TLS transport driven by the connection service's selector. Only the selector
 * thread accesses the SSLEngine or its buffers; other threads may enqueue writes.
 */
public abstract class SSLProvider {
    private static final ByteBuffer EMPTY = ByteBuffer.allocate(0);

    private final SelectionKey key;
    private final SocketChannel channel;
    private final SSLEngine engine;
    private final Queue<ByteBuffer> outgoing = new ConcurrentLinkedQueue<>();
    // Incoming network and application buffers are in write mode; outgoing
    // network data is in read mode and retained until completely written.
    private ByteBuffer networkInput;
    private ByteBuffer networkOutput;
    private ByteBuffer applicationInput;
    private volatile boolean handshakeComplete;

    public SSLProvider(SelectionKey key, SSLEngine engine) throws SSLException {
        this.key = key;
        this.channel = (SocketChannel) key.channel();
        this.engine = engine;
        this.networkInput = ByteBuffer.allocate(engine.getSession().getPacketBufferSize());
        this.networkOutput = ByteBuffer.allocate(engine.getSession().getPacketBufferSize());
        this.networkOutput.flip();
        this.applicationInput = ByteBuffer.allocate(engine.getSession().getApplicationBufferSize());
        engine.beginHandshake();
    }

    public abstract void onSuccess();

    public abstract void onInput(ByteBuffer decrypted);

    public boolean isHandshakeComplete() {
        return handshakeComplete;
    }

    /** Queue application data without touching the engine from the caller's thread. */
    public synchronized void sendAsync(ByteBuffer data) throws IOException {
        if (!handshakeComplete || !key.isValid()) {
            throw new SSLException("TLS connection is not established");
        }
        if (!data.hasRemaining()) {
            return;
        }
        ByteBuffer copy = ByteBuffer.allocate(data.remaining());
        copy.put(data.duplicate()).flip();
        outgoing.add(copy);
        key.interestOpsOr(SelectionKey.OP_WRITE);
        key.selector().wakeup();
    }

    /** Process the readiness flags of this transport's selection key. */
    public void processReady() throws IOException {
        process(key.isReadable());
    }

    /** Advance the handshake or application I/O without blocking the socket. */
    public void process(boolean readable) throws IOException {
        if (readable && networkInput.hasRemaining() && channel.read(networkInput) == -1) {
            throw new EOFException("TLS connection closed");
        }
        try {
            drive();
        }
        finally {
            if (key.isValid()) {
                updateInterestOps();
            }
        }
    }

    private void drive() throws IOException {
        while (key.isValid()) {
            // Never overwrite ciphertext that a non-blocking write did not finish.
            if (networkOutput.hasRemaining()) {
                channel.write(networkOutput);
                if (networkOutput.hasRemaining()) {
                    return;
                }
            }

            switch (engine.getHandshakeStatus()) {
                case NEED_TASK -> {
                    Runnable task = engine.getDelegatedTask();
                    if (task == null) {
                        throw new SSLException("TLS engine requested a missing delegated task");
                    }
                    do {
                        task.run();
                    } while ((task = engine.getDelegatedTask()) != null);
                }
                case NEED_WRAP -> {
                    if (!wrap(EMPTY.duplicate())) {
                        return;
                    }
                }
                case NEED_UNWRAP -> {
                    if (networkInput.position() == 0 || !unwrap()) {
                        return;
                    }
                }
                case NEED_UNWRAP_AGAIN -> {
                    if (!unwrap()) {
                        return;
                    }
                }
                case NOT_HANDSHAKING, FINISHED -> {
                    if (!handshakeComplete) {
                        throw new SSLException("TLS handshake ended without a FINISHED result");
                    }
                    if (networkInput.position() > 0) {
                        if (unwrap()) {
                            continue;
                        }
                        // A partial TLS record must not block outgoing IRC messages.
                        if (engine.getHandshakeStatus() != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING) {
                            continue;
                        }
                    }
                    ByteBuffer data = outgoing.peek();
                    if (data == null) {
                        return;
                    }
                    boolean progress = wrap(data);
                    if (!data.hasRemaining()) {
                        outgoing.poll();
                    }
                    if (!progress) {
                        return;
                    }
                }
            }
        }
    }

    private boolean wrap(ByteBuffer data) throws IOException {
        SSLEngineResult.HandshakeStatus before = engine.getHandshakeStatus();
        networkOutput.clear();
        SSLEngineResult result = engine.wrap(data, networkOutput);
        while (result.getStatus() == SSLEngineResult.Status.BUFFER_OVERFLOW) {
            networkOutput = grow(networkOutput, engine.getSession().getPacketBufferSize());
            result = engine.wrap(data, networkOutput);
        }
        networkOutput.flip();
        if (result.getStatus() != SSLEngineResult.Status.OK) {
            throw new SSLException("TLS wrap failed: " + result.getStatus());
        }
        finishHandshake(result);
        return madeProgress(result, before);
    }

    private boolean unwrap() throws IOException {
        SSLEngineResult.HandshakeStatus before = engine.getHandshakeStatus();
        networkInput.flip();
        SSLEngineResult result = engine.unwrap(networkInput, applicationInput);
        networkInput.compact();
        while (result.getStatus() == SSLEngineResult.Status.BUFFER_OVERFLOW) {
            applicationInput = grow(applicationInput, engine.getSession().getApplicationBufferSize());
            networkInput.flip();
            result = engine.unwrap(networkInput, applicationInput);
            networkInput.compact();
        }
        if (result.getStatus() == SSLEngineResult.Status.CLOSED) {
            throw new EOFException("TLS peer closed the connection");
        }
        finishHandshake(result);
        if (applicationInput.position() > 0) {
            if (!handshakeComplete) {
                throw new SSLException("Application data received before TLS handshake completed");
            }
            applicationInput.flip();
            onInput(applicationInput);
            applicationInput.clear();
        }
        if (result.getStatus() == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
            int packetSize = engine.getSession().getPacketBufferSize();
            if (!networkInput.hasRemaining() || networkInput.capacity() < packetSize) {
                networkInput = grow(networkInput, packetSize);
            }
            return false;
        }
        return madeProgress(result, before);
    }

    private void finishHandshake(SSLEngineResult result) {
        if (!handshakeComplete && result.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.FINISHED) {
            handshakeComplete = true;
            onSuccess();
        }
    }

    private static boolean madeProgress(SSLEngineResult result, SSLEngineResult.HandshakeStatus before) {
        return result.bytesConsumed() > 0 || result.bytesProduced() > 0
                || result.getHandshakeStatus() != before;
    }

    private static ByteBuffer grow(ByteBuffer buffer, int minimumCapacity) {
        ByteBuffer bigger = ByteBuffer.allocate(Math.max(minimumCapacity, Math.multiplyExact(buffer.capacity(), 2)));
        buffer.flip();
        bigger.put(buffer);
        return bigger;
    }

    // Synchronized with enqueue so an OP_WRITE request cannot be lost while
    // the selector disarms write notifications after draining the queue.
    private synchronized void updateInterestOps() {
        int ops = networkInput.hasRemaining() ? SelectionKey.OP_READ : 0;
        SSLEngineResult.HandshakeStatus status = engine.getHandshakeStatus();
        if (networkOutput.hasRemaining() || status == SSLEngineResult.HandshakeStatus.NEED_WRAP
                || status == SSLEngineResult.HandshakeStatus.NEED_UNWRAP_AGAIN
                || (handshakeComplete && status == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING && !outgoing.isEmpty())) {
            ops |= SelectionKey.OP_WRITE;
        }
        key.interestOps(ops);
    }
}
