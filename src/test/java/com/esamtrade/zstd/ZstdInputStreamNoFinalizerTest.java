package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static com.esamtrade.zstd.CodecFixtures.FULL_DICT;
import static com.esamtrade.zstd.CodecFixtures.SHORT_JSON;
import static com.esamtrade.zstd.CodecFixtures.SMALL_JSON;
import static com.esamtrade.zstd.CodecFixtures.brokenFrame;
import static com.esamtrade.zstd.CodecFixtures.part;
import static com.esamtrade.zstd.CodecFixtures.source;
import static com.esamtrade.zstd.SeekableFiles.join;
import static com.esamtrade.zstd.SeekableFiles.json;
import static com.esamtrade.zstd.SeekableFiles.random;
import static com.esamtrade.zstd.SeekableFiles.readAll;
import static com.esamtrade.zstd.SeekableFiles.slice;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ZstdInputStreamNoFinalizerTest {

    @Test
    void aSourceCanCloseTheStreamThatReadsIt() throws IOException {
        ZstdInputStreamNoFinalizer[] closing = new ZstdInputStreamNoFinalizer[1];
        closing[0] = new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(Zstd.compress(SMALL_JSON)) {
            @Override
            public synchronized int read(byte[] b, int offset, int length) {
                try {
                    closing[0].close();
                } catch (IOException e) {
                    throw new AssertionError(e);
                }
                return super.read(b, offset, length);
            }
        });

        assertThrows(IOException.class, () -> closing[0].read());
    }

    /** Scenario: ask for the available data before every read, of all sizes. Expected: the same data, in the same order. */
    @Test
    void availableLosesNothing() throws IOException {
        byte[] data = json(300_000);
        byte[] compressed = join(Zstd.compress(slice(data, 0, 200_000)), Zstd.compress(slice(data, 200_000, 100_000)));
        ZstdInputStreamNoFinalizer in = new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(compressed) {
            @Override
            public synchronized int read(byte[] b, int offset, int length) {
                return super.read(b, offset, Math.min(length, 777));
            }
        });
        ByteArrayOutputStream got = new ByteArrayOutputStream();
        int size = 1;
        for (int read = 0; read >= 0; size = size * 3 % 10_007) {
            byte[] buffer = new byte[size];
            in.available();
            in.available();
            read = in.read(buffer);
            got.write(buffer, 0, Math.max(read, 0));
        }
        assertArrayEquals(data, got.toByteArray());
        in.resetSession(new ByteArrayInputStream(Zstd.compress(new byte[] {1, 2, 3})));
        assertEquals(1, in.read());
        assertEquals(1, in.available());
        assertEquals(2, in.read());
        assertEquals(1, in.available());
        assertEquals(1, in.read(new byte[10]), "the last byte, and no wait for more");
        assertEquals(-1, in.read());
        // It also must not survive a reset.
        in.resetSession(new ByteArrayInputStream(Zstd.compress(data)));
        assertEquals(10, in.read(new byte[10]));
        assertEquals(1, in.available());
        in.resetSession(new ByteArrayInputStream(Zstd.compress(SHORT_JSON)));
        assertArrayEquals(SHORT_JSON, readAll(in));
        in.close();
    }

    /** Scenario: available() before the frames, which has begun to read them ahead. Expected: nothing is lost, with a dictionary too. */
    @Test
    void availableBetweenFramesLosesNothing() throws IOException {
        byte[] second = json(3000);
        byte[] third = random(500, 9);
        byte[] frames = join(join(Zstd.compress(SHORT_JSON), Zstd.compress(new byte[0])),
            join(Zstd.compressUsingDict(second, SHORT_JSON, 3), Zstd.compress(third)));
        ZstdDecompressOptions options = ZstdDecompressOptions.builder().windowLogMax(20).dict(SHORT_JSON).build();
        try (ZstdInputStreamNoFinalizer in = new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(frames), options)) {
            byte[] got = new byte[5000];
            assertEquals(SHORT_JSON.length, in.read(got));
            assertEquals(1, in.available());
            assertEquals(second[0], in.read());
            assertEquals(1, in.available());
            assertEquals(second.length - 1, in.read(got));
            assertArrayEquals(slice(second, 1, second.length - 1), Arrays.copyOf(got, second.length - 1));
            assertEquals(1, in.available());
            assertEquals(third.length, in.read(got));
            assertArrayEquals(third, Arrays.copyOf(got, third.length));
            assertEquals(-1, in.read());
        }
    }

    /** Scenario: the stream has got only the start of the next frame, or all of it, which needs the dictionary. */
    @ParameterizedTest
    @ValueSource(ints = {3, 9, 1000})
    void availableSaysWhetherTheNextFrameHasData(int part) throws IOException {
        byte[] first = Zstd.compress(SHORT_JSON);
        byte[] frames = join(first, Zstd.compressUsingDict(SHORT_JSON, FULL_DICT, 3));
        ByteArrayInputStream source = new ByteArrayInputStream(frames) {
            @Override
            public synchronized int read(byte[] b, int offset, int length) {
                return super.read(b, offset, pos == 0 ? first.length + part : length);
            }

            @Override
            public synchronized int available() {
                return 0;
            }
        };
        ZstdDecompressOptions options = ZstdDecompressOptions.builder().dict(FULL_DICT).build();
        try (ZstdInputStreamNoFinalizer in = new ZstdInputStreamNoFinalizer(source, options)) {
            byte[] got = new byte[SHORT_JSON.length];
            assertEquals(SHORT_JSON.length, in.read(got));
            assertArrayEquals(SHORT_JSON, got);
            assertEquals(part < 1000 ? 0 : 1, in.available());
            assertArrayEquals(SHORT_JSON, readAll(in));
        }
    }

    /** When available() had found the last byte of a frame, the read of it went on into the next one, and lost it if that is damaged. */
    @Test
    void aReadOfTheLastByteOfAFrameEndsThere() throws IOException {
        byte[] frames = join(Zstd.compress(SHORT_JSON), "this is not zstd".getBytes(StandardCharsets.US_ASCII));
        try (ZstdInputStreamNoFinalizer in = new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(frames))) {
            assertEquals(SHORT_JSON.length - 1, in.read(new byte[SHORT_JSON.length - 1]));
            assertEquals(1, in.available());
            byte[] got = new byte[100];
            assertEquals(1, in.read(got));
            assertEquals(SHORT_JSON[SHORT_JSON.length - 1], got[0]);
            assertEquals(Zstd.errPrefixUnknown(), assertThrows(ZstdIOException.class, () -> in.read(got)).getErrorCode());
        }
    }

    /** An error left zstd in the middle of its work, and the next read gave data again, of which some was missing. */
    @Test
    void anInputStreamFailsAgainAfterAnError() throws IOException {
        try (ZstdInputStreamNoFinalizer in = new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(brokenFrame()))) {
            assertEquals(3, in.read(new byte[3]));
            for (int size : new int[] {100, 3, 100}) {
                ZstdIOException e = assertThrows(ZstdIOException.class, () -> in.read(new byte[size]), size + " bytes");
                assertEquals(Zstd.errCorruptionDetected(), e.getErrorCode());
            }
            in.resetSession(new ByteArrayInputStream(Zstd.compress(SHORT_JSON)));
            assertArrayEquals(SHORT_JSON, readAll(in));
        }
    }

    /** The native code looked for its fields in the class of the object, so a subclass with a field of the same name got the numbers instead. */
    @Test
    void aSubclassCanHaveFieldsWithTheNamesOfOurs() throws IOException {
        try (InputStream in = new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(Zstd.compress(SHORT_JSON))) {
            long srcPos;
            long dstPos;
        }) {
            assertArrayEquals(SHORT_JSON, readAll(in));
        }
        try (InputStream plain = new ZstdInputStream(new ByteArrayInputStream(Zstd.compress(SHORT_JSON)))) {
            assertArrayEquals(SHORT_JSON, readAll(plain), "a plain stream still works");
        }
    }

    /** Scenario: one read for all the data, of a source that gives single bytes. Expected: it ends when a byte gives no data, that is, at the header of the second block. */
    @Test
    void aReadEndsWhenMoreInputGivesNothing() throws IOException {
        byte[] data = SeekableFiles.random(200_000, 1);
        ByteArrayInputStream single = new ByteArrayInputStream(Zstd.compress(data)) {
            @Override
            public synchronized int read(byte[] dst, int offset, int len) {
                return super.read(dst, offset, Math.min(len, 1));
            }
        };
        try (ZstdInputStreamNoFinalizer in = new ZstdInputStreamNoFinalizer(single)) {
            assertEquals(128 * 1024, in.read(new byte[data.length]));
        }
    }
}
