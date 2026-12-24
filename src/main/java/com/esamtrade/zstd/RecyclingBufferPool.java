package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.lang.ref.SoftReference;
import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.IntStream;

/**
 * A pool of buffers which uses a simple reference queue to recycle buffers.
 *
 * Do not use it as generic buffer pool - it is optimized and supports only buffer sizes used by the Zstd classes.
 */
public class RecyclingBufferPool implements BufferPool {
    @NotNull
    public static final BufferPool INSTANCE = new RecyclingBufferPool();

    private static final int BUFFER_SIZE = IntStream.of(ZstdConstants.CSTREAM_OUT_SIZE, ZstdConstants.DSTREAM_IN_SIZE, ZstdConstants.DSTREAM_OUT_SIZE).max().getAsInt();

    @NotNull
    private final ConcurrentLinkedQueue<SoftReference<ByteBuffer>> pool = new ConcurrentLinkedQueue<>();

    private RecyclingBufferPool() {
    }

    @Override
    @NotNull
    public ByteBuffer get(int capacity) {
        if (capacity > BUFFER_SIZE) {
            throw new IllegalArgumentException("Unsupported buffer size: " + capacity + ". Supported buffer sizes: " + BUFFER_SIZE + " or smaller.");
        }
        while (true) {
            // Another thread can release a buffer right after this finds none. One more allocation costs little.
            SoftReference<ByteBuffer> reference = pool.poll();
            if (reference == null) {
                return ByteBuffer.allocate(BUFFER_SIZE);
            }
            ByteBuffer buffer = reference.get();
            if (buffer != null) {
                return buffer;
            }
        }
    }

    @Override
    public void release(@NotNull ByteBuffer buffer) {
        if (buffer.capacity() >= BUFFER_SIZE) {
            buffer.clear();
            SoftReference<ByteBuffer> reference = new SoftReference<>(buffer);
            pool.add(reference);
        }
    }
}
