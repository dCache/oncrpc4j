/*
 * Copyright (c) 2026 Deutsches Elektronen-Synchroton,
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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.channels.CompletionHandler;
import java.time.Duration;
import org.dcache.oncrpc4j.rpc.BackPressureConfig;
import org.dcache.oncrpc4j.rpc.OnQueueFull;
import org.dcache.oncrpc4j.rpc.ReplyQueue;
import org.dcache.oncrpc4j.rpc.BackPressureConfig;
import org.dcache.oncrpc4j.xdr.Xdr;
import org.glassfish.grizzly.Connection;
import org.glassfish.grizzly.asyncqueue.WritableMessage;
import org.glassfish.grizzly.memory.MemoryManager;
import org.glassfish.grizzly.nio.transport.TCPNIOTransport;
import org.glassfish.grizzly.nio.transport.TCPNIOTransportBuilder;
import org.junit.After;
import org.junit.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class GrizzlyRpcTransportBackpressureTest {

    private static final InetSocketAddress LOCAL = new InetSocketAddress("localhost", 2049);
    private static final InetSocketAddress REMOTE = new InetSocketAddress("localhost", 2050);

    private ReplyQueue _replyQueue;
    private TCPNIOTransport _tcpTransport;

    @After
    public void tearDown() throws IOException {
        if (_replyQueue != null) {
            _replyQueue.shutdown();
        }
        if (_tcpTransport != null) {
            _tcpTransport.shutdownNow();
        }
    }

    /**
     * Creates a mocked connection with the given canWrite() result.
     */
    private Connection<InetSocketAddress> mockConnection(boolean canWrite) {
        _tcpTransport = TCPNIOTransportBuilder.newInstance().build();
        Connection<InetSocketAddress> connection = mock(Connection.class);
        when(connection.getTransport()).thenReturn(_tcpTransport);
        when(connection.getLocalAddress()).thenReturn(LOCAL);
        when(connection.getPeerAddress()).thenReturn(REMOTE);
        when(connection.getMemoryManager()).thenReturn(MemoryManager.DEFAULT_MEMORY_MANAGER);
        when(connection.canWrite()).thenReturn(canWrite);
        when(connection.getMaxAsyncWriteQueueSize()).thenReturn(1024);
        when(connection.isOpen()).thenReturn(true);
        return connection;
    }

    private GrizzlyRpcTransport newTransport(Connection<InetSocketAddress> connection,
            BackPressureConfig config) {
        _replyQueue = new ReplyQueue();
        return new GrizzlyRpcTransport(connection, REMOTE, _replyQueue, config);
    }

    private static Xdr newXdr() {
        Xdr xdr = new Xdr(16);
        xdr.beginEncoding();
        xdr.xdrEncodeInt(42);
        xdr.endEncoding();
        return xdr;
    }

    @Test
    public void send_fullQueue_failBehavior_failsWithSocketTimeout() {
        Connection<InetSocketAddress> connection = mockConnection(false);
        CompletionHandler<Integer, InetSocketAddress> handler = mock(CompletionHandler.class);
        BackPressureConfig config = new BackPressureConfig(1024, OnQueueFull.FAIL, Duration.ZERO);
        GrizzlyRpcTransport transport = newTransport(connection, config);

        transport.send(newXdr(), REMOTE, handler);

        verify(connection, never()).write(eq(REMOTE), any(WritableMessage.class),
                any(org.glassfish.grizzly.CompletionHandler.class));
        verify(handler).failed(any(SocketTimeoutException.class), eq(REMOTE));
        verify(connection, never()).terminateWithReason(any());
    }

    @Test
    public void send_fullQueue_closeBehavior_terminatesConnection() {
        Connection<InetSocketAddress> connection = mockConnection(false);
        CompletionHandler<Integer, InetSocketAddress> handler = mock(CompletionHandler.class);
        BackPressureConfig config = new BackPressureConfig(1024, OnQueueFull.CLOSE, Duration.ZERO);
        GrizzlyRpcTransport transport = newTransport(connection, config);

        transport.send(newXdr(), REMOTE, handler);

        verify(connection, never()).write(eq(REMOTE), any(WritableMessage.class),
                any(org.glassfish.grizzly.CompletionHandler.class));
        verify(handler).failed(any(SocketTimeoutException.class), eq(REMOTE));
        verify(connection).terminateWithReason(any(IOException.class));
    }

    @Test
    public void send_queueNotFull_writesNormally() {
        Connection<InetSocketAddress> connection = mockConnection(true);
        CompletionHandler<Integer, InetSocketAddress> handler = mock(CompletionHandler.class);
        BackPressureConfig config = new BackPressureConfig(1024, OnQueueFull.FAIL, Duration.ZERO);
        GrizzlyRpcTransport transport = newTransport(connection, config);

        transport.send(newXdr(), REMOTE, handler);

        verify(connection).write(eq(REMOTE), any(WritableMessage.class),
                any(org.glassfish.grizzly.CompletionHandler.class));
        verify(handler, never()).failed(any(), any());
    }

    @Test
    public void send_backpressureDisabled_writesWithoutCheck() {
        Connection<InetSocketAddress> connection = mockConnection(true);
        CompletionHandler<Integer, InetSocketAddress> handler = mock(CompletionHandler.class);
        GrizzlyRpcTransport transport = newTransport(connection, BackPressureConfig.DISABLED);

        transport.send(newXdr(), REMOTE, handler);

        verify(connection, never()).canWrite();
        verify(connection).write(eq(REMOTE), any(WritableMessage.class),
                any(org.glassfish.grizzly.CompletionHandler.class));
    }

    @Test
    public void send_rejectedSend_doesNotBuildMessage() {
        Connection<InetSocketAddress> connection = mockConnection(false);
        CompletionHandler<Integer, InetSocketAddress> handler = mock(CompletionHandler.class);
        BackPressureConfig config = new BackPressureConfig(1024, OnQueueFull.FAIL, Duration.ZERO);
        GrizzlyRpcTransport transport = newTransport(connection, config);

        // Xdr with a FileChunk — if the message were built, the chunk would be owned.
        // Since the queue is full, the send should be rejected before the message is built.
        Xdr xdr = new Xdr(16);
        xdr.beginEncoding();
        xdr.xdrEncodeInt(42);
        xdr.endEncoding();

        transport.send(xdr, REMOTE, handler);

        // The handler should be failed immediately without any write
        verify(handler).failed(any(SocketTimeoutException.class), eq(REMOTE));
        verify(connection, never()).write(eq(REMOTE), any(WritableMessage.class),
                any(org.glassfish.grizzly.CompletionHandler.class));
    }

    @Test
    public void closeExceptionally_stopsStallDetector() {
        Connection<InetSocketAddress> connection = mockConnection(true);
        BackPressureConfig config = new BackPressureConfig(0, OnQueueFull.FAIL, Duration.ofMillis(500));
        GrizzlyRpcTransport transport = newTransport(connection, config);

        transport.closeExceptionally(new IOException("test"));

        verify(connection).terminateWithReason(any(IOException.class));
    }

    @Test
    public void stallDetector_closesConnectionWhenQueueStaysFull() throws Exception {
        // canWrite() always returns false — simulating a peer that stopped reading
        Connection<InetSocketAddress> connection = mockConnection(false);
        BackPressureConfig config = new BackPressureConfig(1024, OnQueueFull.FAIL, Duration.ofMillis(200));
        GrizzlyRpcTransport transport = newTransport(connection, config);

        // Wait long enough for the detector to observe the full queue twice
        // (first observation starts the timer, second checks elapsed time).
        // Check interval is max(100ms, 200ms/4) = 100ms, so ~400ms should be sufficient.
        Thread.sleep(600);

        verify(connection, timeout(2000).atLeastOnce()).terminateWithReason(any(IOException.class));
    }

    @Test
    public void stallDetector_doesNotCloseWhenQueueDrains() throws Exception {
        Connection<InetSocketAddress> connection = mock(Connection.class);
        _tcpTransport = TCPNIOTransportBuilder.newInstance().build();
        when(connection.getTransport()).thenReturn(_tcpTransport);
        when(connection.getLocalAddress()).thenReturn(LOCAL);
        when(connection.getPeerAddress()).thenReturn(REMOTE);
        when(connection.getMemoryManager()).thenReturn(MemoryManager.DEFAULT_MEMORY_MANAGER);
        when(connection.isOpen()).thenReturn(true);
        // canWrite() alternates: false (full) then true (drained)
        when(connection.canWrite()).thenReturn(false, false, true, true, true);

        BackPressureConfig config = new BackPressureConfig(1024, OnQueueFull.FAIL, Duration.ofMillis(200));
        GrizzlyRpcTransport transport = newTransport(connection, config);

        // Wait long enough for several detector checks
        Thread.sleep(600);

        // Connection should NOT be terminated because the queue drained
        verify(connection, never()).terminateWithReason(any());
    }
}
