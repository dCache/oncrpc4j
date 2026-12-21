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
package org.dcache.oncrpc4j.rpc.gss;

import java.net.InetSocketAddress;
import java.nio.channels.CompletionHandler;

import org.glassfish.grizzly.Connection;
import org.glassfish.grizzly.filterchain.FilterChainContext;

import org.ietf.jgss.GSSContext;

import org.dcache.oncrpc4j.rpc.RpcCall;
import org.dcache.oncrpc4j.rpc.RpcTransport;
import org.dcache.oncrpc4j.xdr.Xdr;

import org.junit.Test;

import org.mockito.ArgumentCaptor;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Regression test for dCache issue #8397.
 *
 * GSSContext.acceptSecContext may legally return null when the acceptor
 * has no token to send back to the client. The null token must be encoded
 * as an empty opaque in the RPCSEC_GSS_INIT reply instead of causing a
 * NullPointerException in GSSINITres.xdrEncode, which used to kill the
 * filter chain without sending any reply to the client.
 */
public class TestDcacheIssue8397 {

    @Test
    public void testNullAcceptorTokenIsEncodedAsEmptyOpaque() throws Exception {

        GSSContext gssContext = mock(GSSContext.class);
        when(gssContext.acceptSecContext(any(byte[].class), anyInt(), anyInt()))
                .thenReturn(null);

        GssSessionManager sessionManager = mock(GssSessionManager.class);
        when(sessionManager.createContext(any(byte[].class))).thenReturn(gssContext);

        RpcAuthGss credential = new RpcAuthGss();
        credential.setProc(GssProc.RPCSEC_GSS_INIT);

        Xdr xdr = new Xdr(64);
        xdr.beginEncoding();
        new GSSINITargs(new byte[] {1, 2, 3, 4}).xdrEncode(xdr);
        xdr.endEncoding();
        xdr.beginDecoding();

        RpcTransport transport = mock(RpcTransport.class);
        when(transport.getRemoteSocketAddress())
                .thenReturn(new InetSocketAddress("127.0.0.1", 2049));

        RpcCall call = new RpcCall(1, 100003, 4, 1, credential, xdr, transport);

        FilterChainContext context = FilterChainContext.create(mock(Connection.class));
        context.setMessage(call);

        new GssProtocolFilter(sessionManager).handleRead(context);

        ArgumentCaptor<Xdr> sent = ArgumentCaptor.forClass(Xdr.class);
        verify(transport).send(sent.capture(), any(InetSocketAddress.class),
                any(CompletionHandler.class));

        Xdr reply = sent.getValue();
        reply.beginDecoding();
        reply.xdrDecodeInt(); // xid
        reply.xdrDecodeInt(); // message type: REPLY
        reply.xdrDecodeInt(); // reply status: MSG_ACCEPTED
        reply.xdrDecodeInt(); // verifier flavor
        reply.xdrDecodeDynamicOpaque(); // verifier body
        reply.xdrDecodeInt(); // accept status: SUCCESS

        GSSINITres res = new GSSINITres();
        res.xdrDecode(reply);
        assertEquals(0, res.getToken().length);
    }
}
