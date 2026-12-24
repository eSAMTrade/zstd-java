package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.ByteBuffer;

/** What remains in a buffer of a {@link BufferPool}, as a part of its array. */
final class PooledArray {

    private final @NotNull BufferPool pool;
    private final @NotNull ByteBuffer buffer;
    final byte @NotNull [] array;
    final int offset;
    final int size;

    private PooledArray(@NotNull BufferPool pool, @NotNull ByteBuffer buffer) {
        this.pool = pool;
        this.buffer = buffer;
        this.array = buffer.array();
        this.offset = buffer.arrayOffset() + buffer.position();
        this.size = buffer.remaining();
    }

    /** Takes a buffer from the pool. An application can have its own pool, so what that returns is checked. */
    static @NotNull PooledArray take(@NotNull BufferPool pool, int size) throws ZstdIOException {
        @Nullable ByteBuffer buffer = pool.get(size);
        if (buffer == null) {
            throw new ZstdIOException(ZstdConstants.ERROR_MEMORY_ALLOCATION, "Cannot get ByteBuffer of size " + size + " from the BufferPool");
        }
        if (!buffer.hasArray() || !buffer.hasRemaining()) {
            pool.release(buffer);
            throw new IllegalArgumentException("provided ByteBuffer lacks array or remaining bytes");
        }
        return new PooledArray(pool, buffer);
    }

    /** Returns the buffer to the pool. Must be called only once. */
    void release() {
        pool.release(buffer);
    }
}
