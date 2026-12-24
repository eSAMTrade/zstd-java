package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.esamtrade.zstd.CodecFixtures.ROOM;
import static com.esamtrade.zstd.CodecFixtures.SHORT_JSON;
import static com.esamtrade.zstd.CodecFixtures.SMALL_DICT;
import static com.esamtrade.zstd.CodecFixtures.SMALL_JSON;
import static com.esamtrade.zstd.CodecFixtures.bytes;
import static com.esamtrade.zstd.CodecFixtures.direct;
import static com.esamtrade.zstd.CodecFixtures.target;
import static com.esamtrade.zstd.SeekableFiles.random;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ZstdDirectBufferCompressingStreamTest {

    @Test
    void theRecommendedOutputBufferSizeIsKnown() {
        assertTrue(ZstdDirectBufferCompressingStream.recommendedOutputBufferSize() > 0);
    }

    /** Scenario: a small target, which the stream has to flush many times, and a prepared dictionary. */
    @Test
    void dataGivenInPiecesIsAllWritten() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] data = random(300_000, 3);
        try (ZstdDictCompress dict = new ZstdDictCompress(SMALL_DICT, 3);
             ZstdDirectBufferCompressingStream out = flushingTo(bytes, ZstdCompressOptions.builder().level(3).dict(dict).build())) {
            out.compress(direct(Arrays.copyOf(data, 100)));
            out.compress(direct(Arrays.copyOfRange(data, 100, data.length)));
            out.flush();
        }

        assertArrayEquals(data, Zstd.decompress(bytes.toByteArray(), SMALL_DICT, data.length));
    }

    @Test
    void aFlushWithNothingToWriteIsAccepted() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZstdDirectBufferCompressingStream out = flushingTo(bytes, ZstdCompressOptions.builder().build())) {
            out.flush();

            assertEquals(0, bytes.size());
        }
    }

    @Test
    void aHeapSourceIsRefused() throws IOException {
        try (ZstdDirectBufferCompressingStream out = new ZstdDirectBufferCompressingStream(ByteBuffer.allocateDirect(ROOM), 3)) {
            assertThrows(IllegalArgumentException.class, () -> out.compress(ByteBuffer.wrap(SMALL_JSON)));
        }
    }

    @Test
    void aClosedStreamRefusesToWork() throws IOException {
        ZstdDirectBufferCompressingStream out = new ZstdDirectBufferCompressingStream(ByteBuffer.allocateDirect(ROOM), 3);

        out.close();
        out.close();

        assertThrows(IOException.class, () -> out.compress(direct(SMALL_JSON)));
        assertThrows(IOException.class, out::flush);
    }

    @Test
    void aHeapTargetIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new ZstdDirectBufferCompressingStream(ByteBuffer.allocate(10), 3));
    }

    @Test
    void aReadOnlyBufferFromFlushBufferIsRefused() {
        ByteBuffer memory = ByteBuffer.allocateDirect(5000);
        ByteBuffer readOnly = memory.asReadOnlyBuffer();

        assertThrows(IllegalArgumentException.class, () -> {
            try (ZstdDirectBufferCompressingStream out = new ZstdDirectBufferCompressingStream(ByteBuffer.allocateDirect(1), 3) {
                @Override
                protected ByteBuffer flushBuffer(ByteBuffer toFlush) {
                    return readOnly;
                }
            }) {
                out.compress(direct(SHORT_JSON));
                assertThrows(IllegalArgumentException.class, out::flush);
            }
        });
        assertEquals(ByteBuffer.allocateDirect(5000), memory);
    }

    /** Its finalizer was off, unlike what the documentation says, so an abandoned stream leaked. */
    @Test
    void theDirectCompressingStreamIsClosedByItsFinalizer() throws Throwable {
        ByteBuffer target = ByteBuffer.allocateDirect(5000);
        ZstdDirectBufferCompressingStream out = new ZstdDirectBufferCompressingStream(target, 3);
        out.compress(direct(SHORT_JSON));
        out.finalize();
        assertThrows(IOException.class, () -> out.compress(direct(SHORT_JSON)));
        ((Buffer) target).flip();
        assertArrayEquals(SHORT_JSON, Zstd.decompress(bytes(target), 5000));
    }

    /** A subclass whose synchronized methods call the stream deadlocked, as flushBuffer ran without the lock of the stream. */
    @Test
    void flushBufferRunsWithTheLockOfTheStream() throws IOException {
        List<Boolean> locked = new ArrayList<>();
        ZstdDirectBufferCompressingStream stream = new ZstdDirectBufferCompressingStream(ByteBuffer.allocateDirect(100), 3) {
            @Override
            protected ByteBuffer flushBuffer(ByteBuffer toFlush) {
                locked.add(Thread.holdsLock(this));
                ((Buffer) toFlush).clear();
                return toFlush;
            }
        };

        stream.compress(direct(random(300_000, 8)));
        int duringCompress = locked.size();
        stream.flush();
        int duringFlush = locked.size();
        stream.close();

        assertTrue(duringCompress > 0 && duringFlush > duringCompress && locked.size() > duringFlush, "calls " + locked.size());
        assertFalse(locked.contains(false));
    }

    private static ZstdDirectBufferCompressingStream flushingTo(ByteArrayOutputStream bytes, ZstdCompressOptions options) throws IOException {
        return new ZstdDirectBufferCompressingStream(ByteBuffer.allocateDirect(100), options) {
            @Override
            protected ByteBuffer flushBuffer(ByteBuffer toFlush) throws IOException {
                ((Buffer) toFlush).flip();
                bytes.write(CodecFixtures.bytes(toFlush));
                ((Buffer) toFlush).clear();
                return toFlush;
            }
        };
    }
}
