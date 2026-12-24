package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static com.esamtrade.zstd.CodecFixtures.ROOM;
import static com.esamtrade.zstd.CodecFixtures.SHORT_JSON;
import static com.esamtrade.zstd.CodecFixtures.SMALL_DICT;
import static com.esamtrade.zstd.CodecFixtures.SMALL_JSON;
import static com.esamtrade.zstd.CodecFixtures.part;
import static com.esamtrade.zstd.CodecFixtures.source;
import static com.esamtrade.zstd.CodecFixtures.target;
import static com.esamtrade.zstd.SeekableFiles.join;
import static com.esamtrade.zstd.SeekableFiles.random;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ZstdBufferDecompressingStreamTest {

    @Test
    void theRecommendedTargetBufferSizeIsKnown() {
        assertTrue(ZstdBufferDecompressingStream.recommendedTargetBufferSize() > 0);
    }

    @Test
    void allOfTheDataIsReadWithTheSettings() throws IOException {
        byte[] compressed = Zstd.compressUsingDict(SMALL_JSON, SMALL_DICT, 3);
        try (ZstdDictDecompress dict = new ZstdDictDecompress(SMALL_DICT);
             ZstdBufferDecompressingStream in = new ZstdBufferDecompressingStream(ByteBuffer.wrap(compressed),
                 ZstdDecompressOptions.builder().windowLogMax(27).dicts(dict).build())) {
            ByteBuffer target = ByteBuffer.allocate(ROOM);
            assertTrue(in.hasRemaining());

            assertEquals(SMALL_JSON.length, in.read(target));

            assertFalse(in.hasRemaining());
            assertEquals(0, in.read(target));
        }
    }

    @Test
    void aFinalizedStreamIsClosed() throws Throwable {
        ZstdBufferDecompressingStream in = new ZstdBufferDecompressingStream(ByteBuffer.wrap(Zstd.compress(SMALL_JSON)));

        in.finalize();

        assertThrows(IOException.class, () -> in.read(ByteBuffer.allocate(ROOM)));
        in.close();
        assertFalse(in.hasRemaining());
    }

    @Test
    void aReadOnlyHeapSourceIsRefusedAtTheRead() throws IOException {
        try (ZstdBufferDecompressingStream in = new ZstdBufferDecompressingStream(ByteBuffer.wrap(SMALL_JSON).asReadOnlyBuffer())) {
            assertThrows(IllegalArgumentException.class, () -> in.read(ByteBuffer.allocate(1)));
        }
    }

    @Test
    void afterARefillWithoutABufferTheStreamKeepsItsSource() throws IOException {
        ZstdBufferDecompressingStream wrapper = new ZstdBufferDecompressingStream(part(Zstd.compress(SMALL_JSON), 0, 20, false)) {
            @Override
            protected ByteBuffer refill(ByteBuffer toRefill) {
                return null;
            }
        };

        assertThrows(NullPointerException.class, () -> wrapper.read(ByteBuffer.allocate(ROOM)));
        assertTrue(wrapper.hasRemaining());
        assertThrows(NullPointerException.class, () -> wrapper.read(ByteBuffer.allocate(ROOM)));
        wrapper.close();
    }

    @Test
    void aSourceThatIsEmptyAtFirstCanBeRefilledLater() throws IOException {
        byte[] compressed = Zstd.compress(SMALL_JSON);
        int[] refills = new int[1];
        try (ZstdBufferDecompressingStream in = new ZstdBufferDecompressingStream(ByteBuffer.allocate(0)) {
            @Override
            protected ByteBuffer refill(ByteBuffer toRefill) {
                return ++refills[0] == 5 ? ByteBuffer.wrap(compressed) : toRefill;
            }
        }) {
            ByteBuffer target = ByteBuffer.allocate(ROOM);

            while (in.hasRemaining()) {
                in.read(target);
            }

            assertEquals(SMALL_JSON.length, target.position());
        }
    }

    @Test
    void nothingRemainsWhenTheCallerMovesTheSourceToItsEnd() throws IOException {
        byte[] compressed = Zstd.compress(SMALL_JSON);
        ByteBuffer twoFrames = ByteBuffer.wrap(join(compressed, compressed));
        try (ZstdBufferDecompressingStream in = new ZstdBufferDecompressingStream(twoFrames)) {
            assertEquals(SMALL_JSON.length, in.read(ByteBuffer.allocate(ROOM)));
            assertTrue(in.hasRemaining());

            ((Buffer) twoFrames).position(twoFrames.limit());

            assertFalse(in.hasRemaining());
        }
    }

    /** With no room in the target nothing can be read, which is not the end of the source. */
    @Test
    void readingIntoAFullBufferIsNotTheEnd() throws IOException {
        byte[] large = random(300_000, 5); // some blocks, so that the source has more as well
        try (ZstdBufferDecompressingStream in = new ZstdBufferDecompressingStream(ByteBuffer.wrap(Zstd.compress(large)))) {
            ByteBuffer target = ByteBuffer.allocate(large.length);
            ((Buffer) target).limit(10);
            for (int i = 0; i < 10; i++) { // zstd gives an error after 16
                in.read(target);
            }
            assertEquals(10, target.position());
            ((Buffer) target).limit(large.length);
            while (in.hasRemaining()) {
                in.read(target);
            }
            assertArrayEquals(large, target.array());
        }
        // Also when all the source was read, but not all that was in it.
        int firstBlock = 128 << 10;
        ByteBuffer source = ByteBuffer.wrap(Zstd.compress(large), 0, firstBlock + 12);
        try (ZstdBufferDecompressingStream in = new ZstdBufferDecompressingStream(source)) {
            ByteBuffer target = ByteBuffer.allocate(large.length);
            ((Buffer) target).limit(10);
            for (int i = 0; i < 10; i++) {
                in.read(target);
            }
            assertEquals(0, source.remaining());
            assertTrue(in.hasRemaining());
            ((Buffer) target).limit(large.length);
            assertThrows(ZstdIOException.class, () -> {
                while (in.hasRemaining()) {
                    in.read(target);
                }
            });
            assertEquals(firstBlock, target.position());
        }
        try (ZstdBufferDecompressingStream in = new ZstdBufferDecompressingStream(ByteBuffer.wrap(Zstd.compress(SHORT_JSON)))) {
            ByteBuffer target = ByteBuffer.allocate(5000);
            ((Buffer) target).limit(10);
            in.read(target);
            for (int i = 0; i < 5; i++) {
                assertEquals(0, in.read(target));
            }
            ((Buffer) target).limit(5000);
            in.read(target);
            assertEquals(SHORT_JSON.length, target.position());
        }
    }

    /** A subclass whose synchronized methods call the stream deadlocked, as refill ran without the lock of the stream. */
    @Test
    void refillRunsWithTheLockOfTheStream() throws IOException {
        List<Boolean> locked = new ArrayList<>();
        try (ZstdBufferDecompressingStream in = new ZstdBufferDecompressingStream(ByteBuffer.wrap(Zstd.compress(SMALL_JSON), 0, 20)) {
            @Override
            protected ByteBuffer refill(ByteBuffer toRefill) {
                locked.add(Thread.holdsLock(this));
                return toRefill;
            }
        }) {
            in.read(ByteBuffer.allocate(ROOM));
        }

        assertEquals(Collections.singletonList(true), locked);
    }
}
