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
import java.nio.ByteBuffer;
import java.nio.channels.WritableByteChannel;
import org.glassfish.grizzly.FileChunk;

import static java.util.Objects.requireNonNull;

/**
 * A complete RPC record (record marker, XDR header, file chunk and padding) as a single message
 * for Grizzly's asynchronous write queue.
 *
 * <p>The queue writes a message completely before it starts the next one, so replies of other
 * threads can't end up in the middle of the record, while the file data still goes from the file
 * to the socket without being copied into the Java heap.
 *
 * <p>{@link #writeTo(WritableByteChannel)} never blocks: if the socket can't take more data it
 * returns and is called again when the socket is writable.
 *
 * <p>Grizzly accounts a {@link FileChunk} as a single byte of the connection's write queue, but
 * after each {@link #writeTo(WritableByteChannel)} call releases as many bytes as the call
 * returned. Returning the number of bytes written would drive the queue size negative: the queue
 * would never be seen as empty again and the selector thread would spin on write events. Thus,
 * {@code writeTo} returns 0 until the record is complete and 1 on the call that completes it.
 */
class ZeroCopyMessage implements FileChunk {

    private final ByteBuffer head;
    private final FileChunk chunk;
    private final ByteBuffer tail;

    /**
     * @param head record marker and the XDR data that precede the file chunk.
     * @param chunk the file data.
     * @param tail XDR padding that follows the file chunk, can be empty.
     */
    ZeroCopyMessage(ByteBuffer head, FileChunk chunk, ByteBuffer tail) {
        this.head = requireNonNull(head);
        this.chunk = requireNonNull(chunk);
        this.tail = requireNonNull(tail);
    }

    /**
     * Write as much of the record as the socket can take.
     *
     * @return 1 if the record is completely written, 0 otherwise, NOT the number of bytes written
     * (see class description).
     */
    @Override
    public long writeTo(WritableByteChannel channel) throws IOException {
        transfer(channel);
        return hasRemaining() ? 0 : 1;
    }

    private void transfer(WritableByteChannel channel) throws IOException {
        drain(head, channel);
        if (head.hasRemaining()) {
            return;
        }

        while (chunk.hasRemaining()) {
            if (chunk.writeTo(channel) <= 0) {
                // socket buffer is full
                return;
            }
        }

        drain(tail, channel);
    }

    private static void drain(ByteBuffer buffer, WritableByteChannel channel) throws IOException {
        while (buffer.hasRemaining()) {
            if (channel.write(buffer) <= 0) {
                break;
            }
        }
    }

    @Override
    public boolean hasRemaining() {
        return head.hasRemaining() || chunk.hasRemaining() || tail.hasRemaining();
    }

    @Override
    public int remaining() {
        return head.remaining() + chunk.remaining() + tail.remaining();
    }

    @Override
    public boolean release() {
        return chunk.release();
    }

    @Override
    public boolean isExternal() {
        return true;
    }
}
