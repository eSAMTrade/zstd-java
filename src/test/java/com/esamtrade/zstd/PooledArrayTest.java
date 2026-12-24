package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;

import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PooledArrayTest {

    /** Gives one buffer, and remembers what came back. */
    private static final class OneBufferPool implements BufferPool {
        private final ByteBuffer buffer;
        final List<ByteBuffer> released = new ArrayList<>();

        OneBufferPool(ByteBuffer buffer) {
            this.buffer = buffer;
        }

        @Override
        public ByteBuffer get(int capacity) {
            return buffer;
        }

        @Override
        public void release(ByteBuffer returned) {
            released.add(returned);
        }
    }

    @Test
    void theArrayPartIsWhatRemainsInTheBuffer() throws ZstdIOException {
        byte[] array = new byte[30];
        ByteBuffer whole = ByteBuffer.wrap(array);
        ((Buffer) whole).position(10);
        ByteBuffer buffer = whole.slice();
        ((Buffer) buffer).position(2).limit(9);

        PooledArray pooled = PooledArray.take(new OneBufferPool(buffer), 7);

        assertSame(array, pooled.array);
        assertEquals(12, pooled.offset);
        assertEquals(7, pooled.size);
    }

    @Test
    void releasingGivesTheBufferBack() throws ZstdIOException {
        ByteBuffer buffer = ByteBuffer.allocate(8);
        OneBufferPool pool = new OneBufferPool(buffer);

        PooledArray.take(pool, 8).release();

        assertEquals(Arrays.asList(buffer), pool.released);
    }

    @Test
    void aPoolWithoutABufferIsAnErrorOfMemory() {
        ZstdIOException e = assertThrows(ZstdIOException.class, () -> PooledArray.take(new OneBufferPool(null), 8));

        assertEquals(Zstd.errMemoryAllocation(), e.getErrorCode());
    }
}
