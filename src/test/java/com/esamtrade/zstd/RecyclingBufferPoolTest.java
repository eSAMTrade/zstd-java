package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;

import java.lang.ref.SoftReference;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.Collection;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RecyclingBufferPoolTest {

    private static final BufferPool POOL = RecyclingBufferPool.INSTANCE;

    @Test
    void aBufferLargerThanThoseOfThePoolIsRefused() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> POOL.get(1 << 30));

        assertTrue(e.getMessage().contains(String.valueOf(1 << 30)), e.getMessage());
    }

    @Test
    void aBufferTooSmallToBeUsedAgainIsDropped() throws ReflectiveOperationException {
        Collection<SoftReference<ByteBuffer>> buffers = getEmptiedBuffers();

        POOL.release(ByteBuffer.allocate(10));

        assertTrue(buffers.isEmpty());
    }

    @Test
    void aCollectedBufferIsSkipped() throws ReflectiveOperationException {
        Collection<SoftReference<ByteBuffer>> buffers = getEmptiedBuffers();
        SoftReference<ByteBuffer> collected = new SoftReference<>(ByteBuffer.allocate(1));
        collected.clear();
        buffers.add(collected);

        ByteBuffer buffer = POOL.get(1000);

        assertTrue(buffer.capacity() >= 1000);
    }

    @Test
    void aReleasedBufferIsGivenAgain() throws ReflectiveOperationException {
        getEmptiedBuffers();
        ByteBuffer buffer = POOL.get(1000);

        POOL.release(buffer);

        assertSame(buffer, POOL.get(1000));
    }

    /** By reflection: the API cannot say whether the pool is empty, nor make the GC collect a buffer of it. */
    private static Collection<SoftReference<ByteBuffer>> getEmptiedBuffers() throws ReflectiveOperationException {
        Field field = RecyclingBufferPool.class.getDeclaredField("pool");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Collection<SoftReference<ByteBuffer>> buffers = (Collection<SoftReference<ByteBuffer>>) field.get(POOL);
        buffers.clear();
        return buffers;
    }
}
