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
package org.dcache.oncrpc4j.rpc;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.CompletionHandler;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.dcache.oncrpc4j.xdr.Xdr;
import org.dcache.oncrpc4j.xdr.XdrVoid;
import org.junit.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class RpcCallTest {

    private Xdr _xdr = new Xdr(1024);
    private RpcCall _call = new RpcCall(0, _xdr, null);

    @Test(expected=RpcMismatchReply.class)
    public void testBadRpcVersion() throws Exception {
        _xdr.beginEncoding();

        _xdr.xdrEncodeInt(3); // rpc version
        _xdr.endEncoding();

        _xdr.beginDecoding();
        _call.accept();

    }

    @Test(expected=RpcAuthException.class)
    public void testBadAuthType() throws Exception {
        _xdr.beginEncoding();

        _xdr.xdrEncodeInt(2); // rpc version
        _xdr.xdrEncodeInt(127); // prog
        _xdr.xdrEncodeInt(1); // vers
        _xdr.xdrEncodeInt(0); // proc

        _xdr.xdrEncodeInt(100);
        _xdr.endEncoding();

        _xdr.beginDecoding();
        _call.accept();
    }

    /**
     * Holds the mocked transport, reply queue, callback and captured write handler
     * for the exactly-once notification tests.
     */
    private static class CallTestFixture {
        final ReplyQueue replyQueue = new ReplyQueue();
        final RpcTransport transport = mock(RpcTransport.class);
        final InetSocketAddress address = new InetSocketAddress("localhost", 2049);
        final CompletionHandler<RpcReply, RpcTransport> callback = mock(CompletionHandler.class);
        final AtomicReference<CompletionHandler<Integer, InetSocketAddress>> writeHandler =
                new AtomicReference<>();

        CallTestFixture() {
            when(transport.getReplyQueue()).thenReturn(replyQueue);
            when(transport.getLocalSocketAddress()).thenReturn(address);
            when(transport.getRemoteSocketAddress()).thenReturn(address);
            doAnswer(invocation -> {
                writeHandler.set(invocation.getArgument(2));
                return null;
            }).when(transport).send(any(Xdr.class), eq(address), any(CompletionHandler.class));
        }

        RpcCall newCall() {
            return new RpcCall(1, 1, new RpcAuthTypeNone(), transport);
        }

        void shutdown() {
            replyQueue.shutdown();
        }
    }

    @Test
    public void call_timeoutBeforeWriteFailure_notifiesCallbackOnce() throws IOException {
        CallTestFixture f = new CallTestFixture();
        f.newCall().call(1, XdrVoid.XDR_VOID, f.callback, 100, TimeUnit.MILLISECONDS);

        // Wait for the reply timeout to fire
        verify(f.callback, timeout(1000)).failed(any(), any());

        // Now simulate the write failing after the timeout already fired
        f.writeHandler.get().failed(new IOException("write failed"), f.address);

        // Callback should still have been invoked exactly once
        verify(f.callback, times(1)).failed(any(), any());

        f.shutdown();
    }

    @Test
    public void call_writeFailureBeforeTimeout_notifiesCallbackOnce() throws IOException {
        CallTestFixture f = new CallTestFixture();
        f.newCall().call(1, XdrVoid.XDR_VOID, f.callback, 10, TimeUnit.SECONDS);

        // Simulate write failing before the timeout
        f.writeHandler.get().failed(new IOException("write failed"), f.address);

        // Callback should be invoked exactly once
        verify(f.callback, times(1)).failed(any(), any());

        f.shutdown();
    }
}
