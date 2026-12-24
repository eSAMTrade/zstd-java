package com.esamtrade.zstd;

import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.stream.Stream;

import static com.esamtrade.zstd.CodecFixtures.ROOM;
import static com.esamtrade.zstd.CodecFixtures.SHORT_JSON;
import static com.esamtrade.zstd.CodecFixtures.SMALL_DICT;
import static com.esamtrade.zstd.CodecFixtures.SMALL_JSON;
import static com.esamtrade.zstd.CodecFixtures.bytes;
import static com.esamtrade.zstd.CodecFixtures.target;
import static com.esamtrade.zstd.SeekableFiles.random;
import static com.esamtrade.zstd.SeekableFiles.readAll;
import static com.esamtrade.zstd.SettingsFixtures.write;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The tests of the constructors take both {@link ZstdOutputStream} and {@link ZstdOutputStreamNoFinalizer}. */
class ZstdOutputStreamTest {

    /** Scenario: every setting that goes with the others, then calls after close. */
    @Test
    void everySettingOfTheOutputStreamTogether() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZstdDictCompress dict = new ZstdDictCompress(SMALL_DICT, 3)) {
            ZstdCompressOptions options = ZstdCompressOptions.builder().workers(0).overlapLog(5).jobSize(1 << 20).targetLength(100).level(5)
                .checksum(true).dict(dict).longDistance(0).minMatch(5).searchLog(4).chainLog(15).hashLog(15).windowLog(20).strategy(3).build();
            ZstdOutputStream out = new ZstdOutputStream(bytes, options);
            out.write(SMALL_JSON);
            out.close();

            assertThrows(IOException.class, () -> out.write(1));
            assertThrows(IOException.class, out::flush);
        }
        try (ZstdDictDecompress dict = new ZstdDictDecompress(SMALL_DICT)) {
            assertArrayEquals(SMALL_JSON, Zstd.decompress(bytes.toByteArray(), dict, ROOM));
        }
    }

    @SuppressWarnings("deprecation")
    static Stream<Arguments> constructorsOfBothOutputStreams() {
        return Stream.of(
            constructor("(out, level)", out -> new ZstdOutputStream(out, 3)),
            constructor("(out, level, closeFrameOnFlush)", out -> new ZstdOutputStream(out, 3, true)),
            constructor("(out, level, closeFrameOnFlush, useChecksums)", out -> new ZstdOutputStream(out, 3, true, true)),
            constructor("(out, pool)", out -> new ZstdOutputStream(out, NoPool.INSTANCE)),
            constructor("(out, pool, level)", out -> new ZstdOutputStream(out, RecyclingBufferPool.INSTANCE, 3)),
            constructor("NoFinalizer(out, level)", out -> new ZstdOutputStreamNoFinalizer(out, 3)),
            constructor("NoFinalizer(out, pool, level)", out -> new ZstdOutputStreamNoFinalizer(out, RecyclingBufferPool.INSTANCE, 3)));
    }

    @ParameterizedTest
    @MethodSource("constructorsOfBothOutputStreams")
    void aConstructedStreamWritesAllOfTheData(Constructor constructor) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        try (OutputStream out = constructor.create(bytes)) {
            out.write(SMALL_JSON, 0, 1000);
            out.flush();
            out.write(SMALL_JSON, 1000, 2000);
        }

        assertArrayEquals(SMALL_JSON, readAll(new ZstdInputStream(new ByteArrayInputStream(bytes.toByteArray()))));
    }

    @Test
    void aFinalizedStreamIsClosed() throws Throwable {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ZstdOutputStream out = new ZstdOutputStream(bytes, 3);
        out.write(SMALL_JSON);

        out.finalize();

        assertThrows(IOException.class, () -> out.write(1));
        assertArrayEquals(SMALL_JSON, readAll(new ZstdInputStream(new ByteArrayInputStream(bytes.toByteArray()))));
    }

    @Test
    void theRecommendedBufferSizeIsKnown() {
        assertTrue(ZstdOutputStream.recommendedCOutSize() > 0);
    }

    @Test
    void writesOutsideOfTheArrayAreRefused() throws IOException {
        try (ZstdOutputStream out = new ZstdOutputStream(new ByteArrayOutputStream())) {
            for (int[] range : new int[][] {{-1, 1}, {0, -1}, {1, 10}}) {
                assertThrows(IndexOutOfBoundsException.class, () -> out.write(new byte[10], range[0], range[1]));
            }
        }
    }

    /** Scenario: a flush ends the frame, then close() with nothing more to write. Expected: no empty frame is added. */
    @Test
    void aFrameThatAFlushEnded() throws IOException {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        ZstdOutputStream out = new ZstdOutputStream(compressed, ZstdCompressOptions.builder().build(), true);
        out.write(SMALL_JSON);
        out.flush();
        int size = compressed.size();
        assertEquals(size, Zstd.findFrameCompressedSize(compressed.toByteArray()));
        out.close();
        assertEquals(size, compressed.size());
    }

    /** Scenario: the builder got one dictionary, then another. Expected: only the last is in use, and it is the one that counts. */
    @Test
    void theOutputStreamUsesTheLastDictionary() throws IOException {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        ZstdDictCompress first = new ZstdDictCompress(random(1000, 1), 3);
        ZstdDictCompress second = new ZstdDictCompress(SMALL_JSON, 3);
        ZstdCompressOptions options = ZstdCompressOptions.builder().dict(first).dict(second).build();
        try (ZstdOutputStream out = new ZstdOutputStream(compressed, options)) {
            first.close();
            assertThrows(IllegalStateException.class, second::close);
            out.write(SMALL_JSON);
        }
        second.close();
        assertArrayEquals(SMALL_JSON, Zstd.decompress(compressed.toByteArray(), SMALL_JSON, SMALL_JSON.length));
        assertThrows(ZstdException.class, () -> Zstd.decompress(compressed.toByteArray(), random(1000, 1), SMALL_JSON.length));
    }

    /** With a pool that gives small buffers, or one that starts later in its array. */
    @Test
    void anyBufferOfAPoolIsGood() throws IOException {
        BufferPool pool = new BufferPool() {
            @Override
            public ByteBuffer get(int capacity) {
                ByteBuffer buffer = ByteBuffer.allocate(60);
                ((Buffer) buffer).position(10);
                return ((ByteBuffer) ((Buffer) buffer.slice()).position(3));
            }

            @Override
            public void release(ByteBuffer buffer) {
            }
        };
        byte[] data = random(300_000, 2);
        for (boolean closeFrames : new boolean[] {false, true}) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ZstdOutputStream out = new ZstdOutputStream(bytes, ZstdCompressOptions.builder().build(), closeFrames, pool)) {
                out.write(data, 0, 200_000);
                out.flush();
                out.write(data, 200_000, 100_000);
            }
            try (ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(bytes.toByteArray()), pool)) {
                assertEquals(1000, in.skip(1000));
                assertArrayEquals(Arrays.copyOfRange(data, 1000, data.length), readAll(in));
            }
        }
    }

    @Test
    void aStreamThatDoesNotCloseFramesOnFlushKeepsTheFrameOpen() throws IOException {
        ByteArrayOutputStream target = new ByteArrayOutputStream();
        try (ZstdOutputStream out = new ZstdOutputStream(target, ZstdCompressOptions.builder().build(), false)) {
            out.write(SMALL_JSON);

            out.flush();

            byte[] flushed = target.toByteArray();
            assertThrows(ZstdException.class, () -> Zstd.findFrameCompressedSize(flushed));
        }
    }

    /** The wrapped stream stayed open for good, as a second close did nothing. */
    @Test
    void theWrappedStreamIsClosedAlsoWhenTheLastWriteFails() throws IOException {
        int[] closed = new int[1];
        OutputStream full = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("disk full");
            }

            @Override
            public void close() throws IOException {
                closed[0]++;
                throw new IOException("close fails too");
            }
        };
        ZstdOutputStream out = new ZstdOutputStream(full);
        out.write(SHORT_JSON);
        IOException e = assertThrows(IOException.class, out::close);
        assertEquals("disk full", e.getMessage());
        assertEquals("close fails too", e.getSuppressed()[0].getMessage());
        assertEquals(1, closed[0]);
        out.close();
        assertEquals(1, closed[0]);
    }

    @Test
    void flushReachesTheWrappedStreamAlsoBetweenFrames() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        BufferedOutputStream buffered = new BufferedOutputStream(bytes);
        try (ZstdOutputStream out = new ZstdOutputStream(buffered)) {
            buffered.write(7);
            out.flush();
            assertEquals(1, bytes.size());
        }
    }

    @Test
    void aPoolThatGivesNoBufferIsAnError() {
        BufferPool empty = new BufferPool() {
            @Override
            public ByteBuffer get(int capacity) {
                return null;
            }

            @Override
            public void release(ByteBuffer buffer) {
            }
        };

        assertThrows(ZstdIOException.class, () -> new ZstdOutputStream(new ByteArrayOutputStream(), empty));
    }

    private interface Constructor {
        OutputStream create(OutputStream out) throws IOException;
    }

    private static Arguments constructor(String name, Constructor constructor) {
        return Arguments.of(Named.of(name, constructor));
    }
}
