package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import java.util.stream.Stream;

import static com.esamtrade.zstd.CodecFixtures.NOISE;
import static com.esamtrade.zstd.CodecFixtures.ROOM;
import static com.esamtrade.zstd.CodecFixtures.SHORT_JSON;
import static com.esamtrade.zstd.CodecFixtures.SMALL_DICT;
import static com.esamtrade.zstd.CodecFixtures.SMALL_JSON;
import static com.esamtrade.zstd.CodecFixtures.bytes;
import static com.esamtrade.zstd.CodecFixtures.source;
import static com.esamtrade.zstd.SeekableFiles.join;
import static com.esamtrade.zstd.SeekableFiles.json;
import static com.esamtrade.zstd.SeekableFiles.readAll;
import static com.esamtrade.zstd.SeekableFiles.slice;
import static com.esamtrade.zstd.SettingsFixtures.Reader;
import static com.esamtrade.zstd.SettingsFixtures.SAMPLE;
import static com.esamtrade.zstd.SettingsFixtures.compress;
import static com.esamtrade.zstd.SettingsFixtures.readStream;
import static com.esamtrade.zstd.SettingsFixtures.reader;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test of mark and reset takes {@link ZstdInputStreamNoFinalizer} too. */
class ZstdInputStreamTest {

    /** Scenario: an input stream with a dictionary, two frames; skip over them, then calls after it was finalized. */
    @Test
    void anInputStreamWithSettings() throws Throwable {
        byte[] compressed = Zstd.compressUsingDict(SMALL_JSON, SMALL_DICT, 3);
        ZstdDecompressOptions options = ZstdDecompressOptions.builder().windowLogMax(27).dict(SMALL_DICT).build();
        ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(join(compressed, compressed)), options, false, NoPool.INSTANCE);
        assertTrue(ZstdInputStream.recommendedDInSize() > 0);
        assertTrue(ZstdInputStream.recommendedDOutSize() > 0);
        assertFalse(in.getContinuous());
        assertEquals(SMALL_JSON[0], in.read());
        assertEquals(0, in.skip(0));
        assertEquals(0, in.skip(-5));
        assertEquals(2 * SMALL_JSON.length - 1, in.skip(Long.MAX_VALUE));
        assertEquals(-1, in.read());
        in.finalize();
        assertThrows(IOException.class, in::read);
        assertThrows(IOException.class, in::available);
        assertThrows(IOException.class, () -> in.skip(1));
    }

    @Test
    void anInputStreamKnowsThatItIsContinuous() throws IOException {
        try (ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(SMALL_JSON), ZstdDecompressOptions.builder().build(), true)) {
            assertTrue(in.getContinuous());
        }
    }

    @Test
    void readsOutsideOfTheArrayAreRefused() throws IOException {
        try (ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(SMALL_JSON))) {
            for (int[] range : new int[][] {{-1, 1}, {0, -1}, {1, 10}}) {
                assertThrows(IndexOutOfBoundsException.class, () -> in.read(new byte[10], range[0], range[1]));
            }
        }
    }

    @Test
    void aReadOfNothingGivesNothing() throws IOException {
        try (ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(SMALL_JSON))) {
            assertEquals(0, in.read(new byte[0]));
        }
    }

    @Test
    void aSourceThatGivesMoreThanAskedIsAnError() throws IOException {
        try (ZstdInputStream in = new ZstdInputStream(new InputStream() {
            @Override
            public int read() {
                return -1;
            }

            @Override
            public int read(byte[] b, int offset, int length) {
                return length + 1;
            }
        })) {
            assertThrows(IOException.class, in::read);
        }
    }

    /** Scenario: a source cut inside a frame that says it has more. Expected: an error, or in continuous mode what there is, then the end. */
    @Test
    void aSourceThatEndsWhileItSaysItHasMore() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ZstdOutputStream out = new ZstdOutputStream(bytes);
        out.write(SMALL_JSON);
        out.flush();
        for (boolean continuous : new boolean[] {false, true}) {
            InputStream source = new ByteArrayInputStream(bytes.toByteArray()) {
                @Override
                public synchronized int available() {
                    return 1;
                }
            };
            try (ZstdInputStream in = new ZstdInputStream(source, ZstdDecompressOptions.builder().build(), continuous)) {
                byte[] got = new byte[ROOM];
                if (continuous) {
                    assertEquals(SMALL_JSON.length, in.read(got));
                    assertEquals(-1, in.read(got));
                } else {
                    assertEquals(Zstd.errCorruptionDetected(), assertThrows(ZstdIOException.class, () -> in.read(got)).getErrorCode());
                }
            }
        }
        out.close();
    }

    static Stream<Arguments> continuousReaders() {
        ZstdDecompressOptions options = ZstdDecompressOptions.builder().build();
        BufferPool pool = RecyclingBufferPool.INSTANCE;
        return Stream.of(
            reader("ZstdInputStream(in, options, true)", f -> readStream(new ZstdInputStream(new ByteArrayInputStream(f), options, true))),
            reader("ZstdInputStreamNoFinalizer(in, options, true, pool)",
                f -> readStream(new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(f), options, true, pool))));
    }

    @ParameterizedTest
    @MethodSource("continuousReaders")
    void aContinuousStreamTakesAnUnfinishedFrame(Reader reader) throws Exception {
        byte[] frame = compress(ZstdCompressOptions.builder().build(), NOISE);

        byte[] result = reader.read(Arrays.copyOf(frame, frame.length / 2));

        assertTrue(result.length > 0 && result.length < NOISE.length, "size " + result.length);
    }

    @Test
    void aStreamThatIsNotContinuousRefusesAnUnfinishedFrame() {
        byte[] frame = compress(ZstdCompressOptions.builder().build(), NOISE);
        byte[] half = Arrays.copyOf(frame, frame.length / 2);
        ZstdDecompressOptions options = ZstdDecompressOptions.builder().build();

        assertThrows(ZstdIOException.class, () -> readStream(new ZstdInputStream(new ByteArrayInputStream(half), options, false)));
    }

    @Test
    void resetSessionKeepsTheSettingsOfAnInputStream() throws IOException {
        byte[] frame = compress(ZstdCompressOptions.builder().magicless(true).dict(SMALL_DICT).build(), SAMPLE);
        ZstdDecompressOptions options = ZstdDecompressOptions.builder().magicless(true).dict(SMALL_DICT).build();
        try (ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(frame), options)) {
            assertTrue(in.read() >= 0);

            in.resetSession(new ByteArrayInputStream(frame));

            assertArrayEquals(SAMPLE, SeekableFiles.readAll(in));
        }
    }

    /** reset() went to the wrapped stream, which then gave compressed data again. */
    @Test
    void markAndResetAreRefused() throws IOException {
        ByteArrayInputStream source = new ByteArrayInputStream(Zstd.compress(SHORT_JSON));
        for (InputStream in : new InputStream[] {new ZstdInputStream(source), new ZstdInputStreamNoFinalizer(source)}) {
            assertFalse(in.markSupported());
            in.mark(1000);
            assertThrows(IOException.class, in::reset);
        }
        try (InputStream in = new ZstdInputStream(new ByteArrayInputStream(Zstd.compress(SHORT_JSON)))) {
            byte[] start = new byte[100];
            assertEquals(100, in.read(start));
            assertThrows(IOException.class, in::reset);
            assertArrayEquals(SHORT_JSON, join(start, readAll(in)));
        }
    }

    /** available() was 1 after every read that filled its array, so a BufferedInputStream went on to wait for more. */
    @Test
    void availableDoesNotPromiseDataThatIsNotThere() {
        byte[] data = json(8192);
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            PipedOutputStream pipe = new PipedOutputStream();
            PipedInputStream source = new PipedInputStream(pipe, 100_000);
            ZstdOutputStream out = new ZstdOutputStream(pipe);
            out.write(data);
            out.flush();
            InputStream in = new BufferedInputStream(new ZstdInputStream(source));
            byte[] got = new byte[5000];
            assertEquals(5000, in.read(got));
            assertArrayEquals(Arrays.copyOf(data, 5000), got);
            assertEquals(3192, in.read(got));
            assertArrayEquals(slice(data, 5000, 3192), Arrays.copyOf(got, 3192));
            out.close();
            assertEquals(-1, in.read(got));
        });
    }

    @Test
    void anErrorThatAvailableFindsIsForTheNextRead() throws IOException {
        byte[] compressed = join(Zstd.compress(SHORT_JSON), "this is not zstd".getBytes("UTF-8"));
        try (ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(compressed))) {
            byte[] got = new byte[SHORT_JSON.length];
            assertEquals(SHORT_JSON.length, in.read(got));
            assertArrayEquals(SHORT_JSON, got);
            assertEquals(1, in.available());
            for (int i = 0; i < 2; i++) {
                assertEquals(Zstd.errPrefixUnknown(), assertThrows(ZstdIOException.class, in::read).getErrorCode());
            }
        }
    }

    @Test
    void aWholeFrameNeedsNoWindow() throws IOException {
        byte[] same = new byte[2 << 20];
        Arrays.fill(same, (byte) 7); // so that all of the frame is in the buffer of the stream
        ZstdDecompressOptions options = ZstdDecompressOptions.builder().windowLogMax(20).build();
        try (ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(Zstd.compress(same)), options)) {
            byte[] got = new byte[same.length + 5];

            assertEquals(same.length, in.read(got, 3, same.length));

            assertArrayEquals(same, slice(got, 3, same.length));
            assertEquals(0, got[2] + got[same.length + 3]);
        }
    }

    /** The context leaked when the pool failed, and nothing was released when the pool failed to take its buffer back. */
    @Test
    void theSourceIsClosedAlsoWhenThePoolRefusesItsBuffer() throws IOException {
        BufferPool failing = new BufferPool() {
            @Override
            public ByteBuffer get(int capacity) {
                return ByteBuffer.allocate(capacity);
            }

            @Override
            public void release(ByteBuffer buffer) {
                throw new IllegalStateException("not mine");
            }
        };
        boolean[] closed = new boolean[1];
        InputStream source = new FilterInputStream(new ByteArrayInputStream(Zstd.compress(SHORT_JSON))) {
            @Override
            public void close() {
                closed[0] = true;
            }
        };
        ZstdInputStream in = new ZstdInputStream(source, failing);

        assertThrows(IllegalStateException.class, in::close);

        assertTrue(closed[0]);
    }
}
