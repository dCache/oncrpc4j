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
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.CompletionHandler;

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

    private final Connection<InetSocketAddress> _connection;
    private final ReplyQueue _replyQueue;
    private final InetSocketAddress _localAddress;
    private final InetSocketAddress _remoteAddress;

    /**
     * If true, then underlying transport is stream-oriented (like TCP) and messages must be separated
     * by record marking.
     */
    private final boolean _isStreaming;

    private final static Logger _log = LoggerFactory.getLogger(GrizzlyRpcTransport.class);

    public GrizzlyRpcTransport(Connection<InetSocketAddress> connection, ReplyQueue replyQueue) {
        this(connection, connection.getPeerAddress(), replyQueue);
    }

    public GrizzlyRpcTransport(Connection<InetSocketAddress> connection, InetSocketAddress remoteAddress, ReplyQueue replyQueue) {
        _connection = connection;
        _replyQueue = replyQueue;
        _localAddress = _connection.getLocalAddress();
        _remoteAddress = remoteAddress;
        _isStreaming = connection.getTransport() instanceof TCPNIOTransport;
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
     */
    @Override
    public <A> void send(final Xdr xdr, A attachment, CompletionHandler<Integer, ? super A> handler) {

        requireNonNull(handler, "CompletionHandler can't be null");

        WritableMessage message;
        if (xdr.hasFileChunk() && _isStreaming && !isTLS()) {
            message = zeroCopyMessage(xdr);
        } else {
            message = defaultMessage(xdr);
        }

        // the written size reported by Grizzly is not the number of bytes for a zero-copy message
        final int size = message.remaining();
        _connection.write(_remoteAddress, message, new EmptyCompletionHandler<WriteResult<WritableMessage, InetSocketAddress>>() {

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
        });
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
        if (parts.length > 2) {
            // padding bytes are zeros, the buffer from asBufferWritableMessages is not needed anymore
            parts[2].release();
        }

        int len = (header.remaining() + chunk.remaining() + padding) | RpcMessageParserTCP.RPC_LAST_FRAG;
        ByteBuffer head = ByteBuffer.allocate(Integer.BYTES + header.remaining());
        head.putInt(len);
        head.put(header.toByteBuffer());
        head.flip();
        header.release();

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
        return new GrizzlyRpcTransport(_connection, getReplyQueue());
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
}
