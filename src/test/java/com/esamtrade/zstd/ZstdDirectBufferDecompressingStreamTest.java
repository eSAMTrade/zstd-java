package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static com.esamtrade.zstd.CodecFixtures.ROOM;
import static com.esamtrade.zstd.CodecFixtures.SMALL_DICT;
import static com.esamtrade.zstd.CodecFixtures.SMALL_JSON;
import static com.esamtrade.zstd.CodecFixtures.direct;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ZstdDirectBufferDecompressingStreamTest {

    @Test
    void theRecommendedTargetBufferSizeIsKnown() {
        assertTrue(ZstdDirectBufferDecompressingStream.recommendedTargetBufferSize() > 0);
    }

    @Test
    void allOfTheDataIsReadWithTheSettings() throws IOException {
        byte[] compressed = Zstd.compressUsingDict(SMALL_JSON, SMALL_DICT, 3);
        try (ZstdDirectBufferDecompressingStream in = new ZstdDirectBufferDecompressingStream(direct(compressed),
                 ZstdDecompressOptions.builder().windowLogMax(27).dict(SMALL_DICT).build())) {
            assertTrue(in.hasRemaining());

            assertEquals(SMALL_JSON.length, in.read(ByteBuffer.allocateDirect(ROOM)));
        }
    }

    @Test
    void aFinalizedStreamIsClosed() throws Throwable {
        ZstdDirectBufferDecompressingStream in = new ZstdDirectBufferDecompressingStream(direct(Zstd.compress(SMALL_JSON)));

        in.finalize();

        assertThrows(IOException.class, () -> in.read(ByteBuffer.allocateDirect(ROOM)));
        in.close();
    }

    /** A subclass whose synchronized methods call the stream deadlocked, as refill ran without the lock of the stream. */
    @Test
    void refillRunsWithTheLockOfTheStream() throws IOException {
        List<Boolean> locked = new ArrayList<>();
        try (ZstdDirectBufferDecompressingStream in = new ZstdDirectBufferDecompressingStream(direct(Arrays.copyOf(Zstd.compress(SMALL_JSON), 20))) {
            @Override
            protected ByteBuffer refill(ByteBuffer toRefill) {
                locked.add(Thread.holdsLock(this));
                return toRefill;
            }
        }) {
            in.read(ByteBuffer.allocateDirect(ROOM));
        }

        assertEquals(Collections.singletonList(true), locked);
    }
}
