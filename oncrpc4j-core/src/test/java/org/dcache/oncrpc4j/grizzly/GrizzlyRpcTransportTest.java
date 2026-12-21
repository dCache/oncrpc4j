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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.CompletionHandler;
import java.nio.channels.SocketChannel;
import java.nio.channels.WritableByteChannel;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.dcache.oncrpc4j.xdr.Xdr;
import org.glassfish.grizzly.Buffer;
import org.glassfish.grizzly.Connection;
import org.glassfish.grizzly.FileChunk;
import org.glassfish.grizzly.asyncqueue.TaskQueue;
import org.glassfish.grizzly.filterchain.FilterChainBuilder;
import org.glassfish.grizzly.filterchain.TransportFilter;
import org.glassfish.grizzly.memory.MemoryManager;
import org.glassfish.grizzly.nio.NIOConnection;
import org.glassfish.grizzly.nio.transport.TCPNIOTransport;
import org.glassfish.grizzly.nio.transport.TCPNIOTransportBuilder;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class GrizzlyRpcTransportTest {

    private static final int SIZE = 64 * 1024;

    private ServerSocket server;
    private Socket peer;
    private TCPNIOTransport tcp;
    private Connection<InetSocketAddress> connection;
    private GrizzlyRpcTransport transport;

    @Before
    public void setUp() throws Exception {
        server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        tcp = TCPNIOTransportBuilder.newInstance().build();
        tcp.setProcessor(FilterChainBuilder.stateless().add(new TransportFilter()).build());
        tcp.start();
        connection = tcp
              .connect((InetSocketAddress) server.getLocalSocketAddress())
              .get(10, TimeUnit.SECONDS);
        peer = server.accept();
        peer.setSoTimeout(10_000);
        transport = new GrizzlyRpcTransport(connection, null);
    }

    @After
    public void tearDown() throws IOException {
        tcp.shutdownNow();
        peer.close();
        server.close();
    }

    @Test
    public void shouldNotInterleaveRepliesWithFileChunk() throws Exception {
        byte[] data = new byte[SIZE];
        Arrays.fill(data, (byte) 'd');
        Xdr small = new Xdr(128);
        small.beginEncoding();
        small.xdrEncodeInt(42);
        small.endEncoding();

        // a chunk that needs two writes; an other reply is sent in between
        Xdr big = new Xdr(128);
        big.beginEncoding();
        TwoStepChunk chunk = new TwoStepChunk(data, () -> {
            // the reply must wait for the one that is in progress
            send(small);
            sleep(200);
        });
        big.xdrEncodeFileChunk(chunk);
        big.endEncoding();

        send(big).get(10, TimeUnit.SECONDS);
        assertTrue("file chunk must be written to the socket, not copied", chunk.wroteToSocket);

        DataInputStream in = new DataInputStream(peer.getInputStream());
        byte[] first = readRecord(in);
        byte[] second = readRecord(in);
        byte[] bigRecord = first.length > second.length ? first : second;
        byte[] smallRecord = first.length > second.length ? second : first;

        assertEquals(42, ByteBuffer.wrap(smallRecord).getInt());
        assertEquals(SIZE, ByteBuffer.wrap(bigRecord).getInt());
        assertArrayEquals(data, Arrays.copyOfRange(bigRecord, 4, bigRecord.length));
    }

    @Test
    public void shouldPadUnalignedFileChunkWithZeros() throws Exception {
        for (int size = 1001; size <= 1004; size++) {
            byte[] data = new byte[size];
            Arrays.fill(data, (byte) 'd');

            Xdr xdr = new Xdr(128);
            xdr.beginEncoding();
            xdr.xdrEncodeInt(7);
            xdr.xdrEncodeFileChunk(new StepChunk(data, 100));
            xdr.endEncoding();
            send(xdr).get(10, TimeUnit.SECONDS);

            // the next record must start right after the padding
            Xdr next = new Xdr(128);
            next.beginEncoding();
            next.xdrEncodeInt(8);
            next.endEncoding();
            send(next).get(10, TimeUnit.SECONDS);

            int padding = (4 - (size & 3)) & 3;
            DataInputStream in = new DataInputStream(peer.getInputStream());
            byte[] record = readRecord(in);
            ByteBuffer bb = ByteBuffer.wrap(record);
            assertEquals("record length", 4 + 4 + size + padding, record.length);
            assertEquals(7, bb.getInt());
            assertEquals(size, bb.getInt());
            byte[] payload = new byte[size];
            bb.get(payload);
            assertArrayEquals(data, payload);
            for (int i = 0; i < padding; i++) {
                assertEquals("padding byte " + i, 0, bb.get());
            }
            assertEquals(0, bb.remaining());
            assertEquals(8, ByteBuffer.wrap(readRecord(in)).getInt());
        }
    }

    @Test
    public void shouldKeepRecordsIntactWithSlowReaderAndManyReplies() throws Exception {
        int bigSize = 16 * 1024 * 1024;
        int smallCount = 500;
        byte[] data = new byte[bigSize];
        new java.util.Random(1).nextBytes(data);

        Xdr big = new Xdr(128);
        big.beginEncoding();
        big.xdrEncodeFileChunk(new StepChunk(data, 64 * 1024));
        big.endEncoding();

        CompletableFuture<?> all = send(big);
        for (int i = 0; i < smallCount; i++) {
            Xdr small = new Xdr(128);
            small.beginEncoding();
            small.xdrEncodeInt(42);
            small.endEncoding();
            all = CompletableFuture.allOf(all, send(small));
        }

        sleep(300); // let the socket buffers fill up
        DataInputStream in = new DataInputStream(peer.getInputStream());
        int bigRecords = 0;
        int smallRecords = 0;
        for (int i = 0; i < smallCount + 1; i++) {
            byte[] record = readRecord(in, 2 * bigSize);
            if (record.length == 4) {
                assertEquals(42, ByteBuffer.wrap(record).getInt());
                smallRecords++;
            } else {
                assertEquals(bigSize, ByteBuffer.wrap(record).getInt());
                assertArrayEquals(data, Arrays.copyOfRange(record, 4, record.length));
                bigRecords++;
            }
        }
        all.get(10, TimeUnit.SECONDS);
        assertEquals(1, bigRecords);
        assertEquals(smallCount, smallRecords);
        // the big reply was written in parts by the selector thread
        assertWriteQueueEmpty();
    }

    @Test
    public void shouldReleaseWriteQueueSpaceAfterZeroCopyReply() throws Exception {
        int size = SIZE + 1;
        byte[] data = new byte[size];
        Arrays.fill(data, (byte) 'd');

        Xdr xdr = new Xdr(128);
        xdr.beginEncoding();
        xdr.xdrEncodeFileChunk(new StepChunk(data, 4096));
        xdr.endEncoding();
        int written = send(xdr).get(10, TimeUnit.SECONDS);

        // record marker, file chunk length, data and padding
        assertEquals("written size", 4 + 4 + size + 3, written);
        assertEquals(4 + size + 3, readRecord(new DataInputStream(peer.getInputStream())).length);
        assertWriteQueueEmpty();
    }

    @Test
    public void shouldReleaseHeaderAndPaddingBuffersAfterZeroCopyReply() throws Exception {
        byte[] data = new byte[1001]; // padding of 3 bytes
        Arrays.fill(data, (byte) 'd');

        Buffer header = GrizzlyMemoryManager.allocate(128);
        header.allowBufferDispose(true);
        assertNotNull("header buffer is disposable", header.array());

        int padding = (4 - (data.length & 3)) & 3;
        Buffer pad = GrizzlyMemoryManager.allocate(padding);
        pad.allowBufferDispose(true);
        MemoryManager memoryManager = mock(MemoryManager.class);
        when(memoryManager.allocate(padding)).thenReturn(pad);

        Xdr xdr = new Xdr(header, memoryManager);
        xdr.beginEncoding();
        xdr.xdrEncodeFileChunk(new StepChunk(data, 100));
        xdr.endEncoding();
        send(xdr).get(10, TimeUnit.SECONDS);

        assertNull("header buffer must be released", header.array());
        assertNull("padding buffer must be released", pad.array());
    }

    /**
     * Grizzly's write queue must be empty when all replies are written; otherwise the selector
     * thread spins on write events.
     */
    private void assertWriteQueueEmpty() throws InterruptedException {
        TaskQueue<?> queue = ((NIOConnection) (Object) connection).getAsyncWriteQueue();
        // Grizzly may notify the completion handler before it releases the queue space
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (queue.spaceInBytes() != 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals("write queue size", 0, queue.spaceInBytes());
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private CompletableFuture<Integer> send(Xdr xdr) {
        CompletableFuture<Integer> result = new CompletableFuture<>();
        CompletableFuture.runAsync(() -> transport.send(xdr, null,
              new CompletionHandler<Integer, Object>() {
                  @Override
                  public void completed(Integer written, Object attachment) {
                      result.complete(written);
                  }

                  @Override
                  public void failed(Throwable t, Object attachment) {
                      result.completeExceptionally(t);
                  }
              }));
        return result;
    }

    private static byte[] readRecord(DataInputStream in) throws IOException {
        return readRecord(in, 2 * SIZE);
    }

    private static byte[] readRecord(DataInputStream in, int maxLen) throws IOException {
        int marker = in.readInt();
        assertEquals("last fragment bit", 0x80000000, marker & 0x80000000);
        int len = marker & 0x7fffffff;
        assertTrue("sane record length " + len, len <= maxLen);
        byte[] record = new byte[len];
        in.readFully(record);
        return record;
    }

    /** A chunk that writes at most {@code step} bytes per call. */
    private static class StepChunk implements FileChunk {

        private final ByteBuffer data;
        private final int step;

        StepChunk(byte[] data, int step) {
            this.data = ByteBuffer.wrap(data);
            this.step = step;
        }

        @Override
        public long writeTo(WritableByteChannel channel) throws IOException {
            ByteBuffer part = data.slice();
            part.limit(Math.min(part.remaining(), step));
            int n = channel.write(part);
            data.position(data.position() + n);
            return n;
        }

        @Override
        public boolean hasRemaining() {
            return data.hasRemaining();
        }

        @Override
        public int remaining() {
            return data.remaining();
        }

        @Override
        public boolean release() {
            return true;
        }

        @Override
        public boolean isExternal() {
            return true;
        }
    }

    private static class TwoStepChunk implements FileChunk {

        private final ByteBuffer data;
        private final Runnable inBetween;
        private int calls;
        volatile boolean wroteToSocket;

        TwoStepChunk(byte[] data, Runnable inBetween) {
            this.data = ByteBuffer.wrap(data);
            this.inBetween = inBetween;
        }

        @Override
        public long writeTo(WritableByteChannel channel) throws IOException {
            if (++calls == 2) {
                inBetween.run();
            }
            wroteToSocket = channel instanceof SocketChannel;
            ByteBuffer step = data.slice();
            step.limit(Math.min(step.remaining(), SIZE / 2));
            int n = channel.write(step);
            data.position(data.position() + n);
            return n;
        }

        @Override
        public boolean hasRemaining() {
            return data.hasRemaining();
        }

        @Override
        public int remaining() {
            return data.remaining();
        }

        @Override
        public boolean release() {
            return true;
        }

        @Override
        public boolean isExternal() {
            return true;
        }
    }
}
