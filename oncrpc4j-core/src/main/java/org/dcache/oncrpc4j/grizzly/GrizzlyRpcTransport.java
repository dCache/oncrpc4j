/*
 * Copyright (c) 2009 - 2026 Deutsches Elektronen-Synchroton,
 * Member of the Helmholtz Association, (DESY), HAMBURG, GERMANY
 *
 * This library is free software; you can redistribute it and/or modify
 * it under the terms of the GNU Library General Public License as
 * published by the Free Software Foundation; either version 2 of the
 * License, or (at your option) any later version.
 *
 * This library is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Library General Public License for more details.
 *
 * You should have received a copy of the GNU Library General Public
 * License along with this program (see the file COPYING.LIB for more
 * details); if not, write to the Free Software Foundation, Inc.,
 * 675 Mass Ave, Cambridge, MA 02139, USA.
 */
package org.dcache.oncrpc4j.grizzly;


import static java.util.Objects.requireNonNull;

import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.CompletionHandler;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.dcache.oncrpc4j.rpc.BackPressureConfig;
import org.dcache.oncrpc4j.rpc.OnQueueFull;
import org.dcache.oncrpc4j.rpc.ReplyQueue;
import org.dcache.oncrpc4j.rpc.RpcAuthError;
import org.dcache.oncrpc4j.rpc.RpcAuthException;
import org.dcache.oncrpc4j.rpc.RpcAuthStat;
import org.dcache.oncrpc4j.rpc.RpcMessageParserTCP;
import org.dcache.oncrpc4j.rpc.RpcTransport;
import org.dcache.oncrpc4j.xdr.Xdr;
import org.glassfish.grizzly.Buffer;
import org.glassfish.grizzly.Connection;
import org.glassfish.grizzly.EmptyCompletionHandler;
import org.glassfish.grizzly.FileChunk;
import org.glassfish.grizzly.WriteResult;
import org.glassfish.grizzly.asyncqueue.WritableMessage;
import org.glassfish.grizzly.filterchain.FilterChain;
import org.glassfish.grizzly.memory.BuffersBuffer;
import org.glassfish.grizzly.nio.transport.TCPNIOTransport;
import org.glassfish.grizzly.ssl.SSLFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class GrizzlyRpcTransport implements RpcTransport {

    /**
     * Shared scheduler for all send-stall detectors. Using a single shared
     * executor avoids creating one thread per transport (transports are
     * created per-request on the server side).
     */
    private static final ScheduledExecutorService STALL_DETECTOR_EXECUTOR =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "oncrpc4j-send-stall-detector");
                t.setDaemon(true);
                return t;
            });

    private final Connection<InetSocketAddress> _connection;
    private final ReplyQueue _replyQueue;
    private final InetSocketAddress _localAddress;
    private final InetSocketAddress _remoteAddress;
    private final BackPressureConfig _config;

    /**
     * If true, then underlying transport is stream-oriented (like TCP) and messages must be separated
     * by record marking.
     */
    private final boolean _isStreaming;

    // Send-stall detector state. Only accessed by the single detector thread
    // and the constructor, so plain fields are sufficient.
    private ScheduledFuture<?> _stallDetectorTask;
    private long _queueFullSinceNanos;
    private volatile boolean _stallDetectorStopped;

    private final static Logger _log = LoggerFactory.getLogger(GrizzlyRpcTransport.class);

    /**
     * Creates a transport with default (disabled) backpressure configuration.
     *
     * @param connection the Grizzly connection
     * @param replyQueue the reply queue for this transport
     */
    public GrizzlyRpcTransport(Connection<InetSocketAddress> connection, ReplyQueue replyQueue) {
        this(connection, connection.getPeerAddress(), replyQueue, BackPressureConfig.DISABLED);
    }

    /**
     * Creates a transport with default (disabled) backpressure configuration.
     *
     * @param connection the Grizzly connection
     * @param remoteAddress the remote address (used for UDP where the connection
     *                      does not know the peer address)
     * @param replyQueue the reply queue for this transport
     */
    public GrizzlyRpcTransport(Connection<InetSocketAddress> connection, InetSocketAddress remoteAddress,
            ReplyQueue replyQueue) {
        this(connection, remoteAddress, replyQueue, BackPressureConfig.DISABLED);
    }

    /**
     * Creates a transport with the given backpressure configuration.
     *
     * @param connection the Grizzly connection
     * @param replyQueue the reply queue for this transport
     * @param config the transport configuration
     */
    public GrizzlyRpcTransport(Connection<InetSocketAddress> connection, ReplyQueue replyQueue,
            BackPressureConfig config) {
        this(connection, connection.getPeerAddress(), replyQueue, config);
    }

    /**
     * Creates a transport with the given backpressure configuration.
     *
     * @param connection the Grizzly connection
     * @param remoteAddress the remote address
     * @param replyQueue the reply queue for this transport
     * @param config the transport configuration
     */
    public GrizzlyRpcTransport(Connection<InetSocketAddress> connection, InetSocketAddress remoteAddress,
            ReplyQueue replyQueue, BackPressureConfig config) {
        _connection = connection;
        _replyQueue = replyQueue;
        _localAddress = _connection.getLocalAddress();
        _remoteAddress = remoteAddress;
        _isStreaming = connection.getTransport() instanceof TCPNIOTransport;
        _config = config;

        if (_isStreaming && config.isBackpressureEnabled()) {
            _connection.setMaxAsyncWriteQueueSize(config.maxAsyncWriteQueueSize());
        }

        if (_isStreaming && config.isStallDetectionEnabled()) {
            startStallDetector();
        }
    }

    /**
     * Starts the send-stall detector. The detector periodically checks whether
     * the connection's async write queue is full ({@code canWrite()} returns
     * false). If the queue stays full continuously for longer than the
     * configured stall timeout, the connection is closed exceptionally.
     *
     * <p>Using {@code canWrite()} rather than queue space in bytes avoids a
     * blind spot with zero-copy file chunk records, which reserve only a
     * single byte in the queue accounting for the entire transfer duration.
     */
    private void startStallDetector() {
        long timeoutMs = _config.sendStallTimeout().toMillis();
        long checkIntervalMs = Math.max(100, timeoutMs / 4);
        _queueFullSinceNanos = 0;
        _stallDetectorTask = STALL_DETECTOR_EXECUTOR.scheduleWithFixedDelay(
                this::checkSendStall, checkIntervalMs, checkIntervalMs, TimeUnit.MILLISECONDS);
    }

    /**
     * Periodic stall check. Tracks how long {@code canWrite()} has been
     * continuously false. If it exceeds the configured timeout, the connection
     * is closed.
     */
    private void checkSendStall() {
        if (_stallDetectorStopped || !_connection.isOpen()) {
            stopStallDetector();
            return;
        }

        boolean canWrite;
        try {
            canWrite = _connection.canWrite();
        } catch (Exception e) {
            _log.warn("Failed to check canWrite() for {}", _remoteAddress, e);
            return;
        }

        long now = System.nanoTime();
        if (canWrite) {
            // Queue has space — progress is being made, reset the stall timer.
            _queueFullSinceNanos = 0;
            return;
        }

        if (_queueFullSinceNanos == 0) {
            // First observation of a full queue.
            _queueFullSinceNanos = now;
            return;
        }

        long stalledNanos = now - _queueFullSinceNanos;
        long timeoutNanos = _config.sendStallTimeout().toNanos();
        if (stalledNanos > timeoutNanos) {
            _log.warn("Send stall detected for {}: write queue full for {} ms",
                    _remoteAddress, _config.sendStallTimeout().toMillis());
            closeExceptionally(new SocketTimeoutException(
                    "Send stall detected: write queue full for more than "
                    + _config.sendStallTimeout() + " on " + _remoteAddress));
        }
    }

    private void stopStallDetector() {
        _stallDetectorStopped = true;
        if (_stallDetectorTask != null) {
            _stallDetectorTask.cancel(false);
            _stallDetectorTask = null;
        }
    }

    @Override
    public boolean isOpen() {
        return _connection.isOpen();
    }

    /**
     * Send XDR message.
     *
     * <p>All messages of a connection must pass through Grizzly's asynchronous write queue, which
     * writes one message completely before it starts the next one. Writing to the channel directly
     * interleaves concurrent replies and corrupts the RPC record stream.
     *
     * <p>When backpressure is enabled, the queue space is checked before the
     * message is built, so a rejected send never takes ownership of a
     * {@link FileChunk}.
     *
     * <p>The check is advisory: a concurrent sender may fill the queue between
     * the check and the {@code write()} call. The queue may then temporarily
     * exceed the configured limit by the number of concurrent senders, which
     * is bounded. No lock is taken — transports are created per message on the
     * server side, so a per-instance lock would neither serialize correctly
     * nor protect the shared connection.
     */
    @Override
    public <A> void send(final Xdr xdr, A attachment, CompletionHandler<Integer, ? super A> handler) {

        requireNonNull(handler, "CompletionHandler can't be null");

        if (_isStreaming && _config.isBackpressureEnabled() && !_connection.canWrite()) {
            SocketTimeoutException cause = new SocketTimeoutException(
                    "Asynchronous write queue is full (limit: "
                    + _connection.getMaxAsyncWriteQueueSize() + " bytes) for "
                    + _remoteAddress);
            if (_config.onQueueFull() == OnQueueFull.CLOSE) {
                closeExceptionally(cause);
            }
            handler.failed(cause, attachment);
            return;
        }

        WritableMessage message;
        if (xdr.hasFileChunk() && _isStreaming && !isTLS()) {
            message = zeroCopyMessage(xdr);
        } else {
            message = defaultMessage(xdr);
        }

        // the written size reported by Grizzly is not the number of bytes for a zero-copy message
        final int size = message.remaining();
        _connection.write(_remoteAddress, message, createWriteHandler(size, handler, attachment));
    }

    private <A> EmptyCompletionHandler<WriteResult<WritableMessage, InetSocketAddress>> createWriteHandler(
            int size, CompletionHandler<Integer, ? super A> handler, A attachment) {
        return new EmptyCompletionHandler<WriteResult<WritableMessage, InetSocketAddress>>() {

            @Override
            public void failed(Throwable throwable) {
                if (throwable instanceof ClosedChannelException) {
                    throwable = new EOFException(throwable.getMessage());
                }
                handler.failed(throwable, attachment);
            }

            @Override
            public void completed(WriteResult<WritableMessage, InetSocketAddress> result) {
                handler.completed(size, attachment);
            }
        };
    }

    /**
     * Get the message for UDP, TLS-protected TCP or TCP without a file chunk. File chunk, if any,
     * is copied into memory.
     */
    private WritableMessage defaultMessage(Xdr xdr) {
        Buffer buffer = xdr.asBuffer();

        // add record marker, if needed
        if (_isStreaming) {
            int len = buffer.remaining() | RpcMessageParserTCP.RPC_LAST_FRAG;
            Buffer marker = _connection.getMemoryManager().allocate(Integer.BYTES);
            marker.order(ByteOrder.BIG_ENDIAN);
            marker.putInt(len);
            marker.flip();
            buffer = BuffersBuffer.create(_connection.getMemoryManager(), marker, buffer);
        }
        return buffer;
    }

    /**
     * Get the message for raw TCP with a file chunk. This is optimized for the zero-copy use-case.
     */
    private WritableMessage zeroCopyMessage(Xdr xdr) {
        WritableMessage[] parts = xdr.asBufferWritableMessages();
        // parts: XDR header, file chunk and optional padding
        Buffer header = (Buffer) parts[0];
        FileChunk chunk = (FileChunk) parts[1];
        int padding = parts.length > 2 ? parts[2].remaining() : 0;

        int len = (header.remaining() + chunk.remaining() + padding) | RpcMessageParserTCP.RPC_LAST_FRAG;
        ByteBuffer head = ByteBuffer.allocate(Integer.BYTES + header.remaining());
        head.putInt(len);
        head.put(header.toByteBuffer());
        head.flip();

        // padding bytes must be zeros
        return new ZeroCopyMessage(head, chunk, ByteBuffer.allocate(padding));
    }

    @Override
    public InetSocketAddress getLocalSocketAddress() {
        return _localAddress;
    }

    @Override
    public InetSocketAddress getRemoteSocketAddress() {
        return _remoteAddress;
    }

    @Override
    public ReplyQueue getReplyQueue() {
        return _replyQueue;
    }

    @Override
    public RpcTransport getPeerTransport() {
        return new GrizzlyRpcTransport(_connection, getReplyQueue(), _config);
    }

    @Override
    public String toString() {
        return getRemoteSocketAddress() + " <=> " + getLocalSocketAddress();
    }

    @Override
    public void startTLS() throws RpcAuthException {
        final FilterChain currentChain = (FilterChain) _connection.getProcessor();
        if (currentChain.indexOfType(SSLFilter.class) >= 0) {
            // already enabled
            throw new IllegalStateException("TLS is already enabled.");
        }

        currentChain.stream()
                .filter(StartTlsFilter.class::isInstance)
                .findAny()
                .map(StartTlsFilter.class::cast)
                .orElseThrow(() -> new RpcAuthException("SSL is not configured",
                        new RpcAuthError(RpcAuthStat.AUTH_FAILED)))
                .startTLS(_connection);
    }

    @Override
    public boolean isTLS() {
        return ((FilterChain) _connection.getProcessor()).stream()
                .anyMatch(SSLFilter.class::isInstance);
    }

    @Override
    public void closeExceptionally(IOException cause) {
        stopStallDetector();
        _connection.terminateWithReason(cause);
    }
}
