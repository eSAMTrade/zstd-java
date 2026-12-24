package com.esamtrade.zstd;

import com.esamtrade.zstd.CodecFixtures.CompressorMaker;
import com.esamtrade.zstd.CodecFixtures.CountingPool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;

import static com.esamtrade.zstd.CodecFixtures.ROOM;
import static com.esamtrade.zstd.CodecFixtures.SHORT_JSON;
import static com.esamtrade.zstd.CodecFixtures.SMALL_DICT;
import static com.esamtrade.zstd.CodecFixtures.SMALL_JSON;
import static com.esamtrade.zstd.CodecFixtures.compressor;
import static com.esamtrade.zstd.CodecFixtures.direct;
import static com.esamtrade.zstd.SeekableFiles.join;
import static com.esamtrade.zstd.SeekableFiles.random;
import static com.esamtrade.zstd.SettingsFixtures.compress;
import static com.esamtrade.zstd.SettingsFixtures.write;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ZstdDictCompressTest {

    /** Scenario: every constructor, from arrays and direct buffers, copied and by reference. */
    @Test
    void waysToMakeADictionary() {
        byte[] at5 = join(new byte[5], SMALL_DICT);
        ByteBuffer direct = direct(SMALL_DICT);
        ZstdDictCompress[] dicts = {new ZstdDictCompress(SMALL_DICT, 3), new ZstdDictCompress(SMALL_DICT, 3, ZstdDictContentType.RAW_CONTENT),
            new ZstdDictCompress(at5, 5, SMALL_DICT.length, 3), new ZstdDictCompress(direct, 3), new ZstdDictCompress(direct, 3, true)};
        for (int i = 0; i < dicts.length; i++) {
            assertArrayEquals(SMALL_JSON, Zstd.decompress(Zstd.compress(SMALL_JSON, dicts[i]), SMALL_DICT, ROOM));
            assertSame(i == 4 ? direct : null, dicts[i].getByReferenceBuffer());
            dicts[i].close();
            dicts[i].close();
            assertNull(dicts[i].getByReferenceBuffer());
        }
    }

    @Test
    void whatIsNotAZstdDictionaryIsRefusedAsOne() {
        ByteBuffer direct = direct(SMALL_DICT);

        assertThrows(IllegalStateException.class, () -> new ZstdDictCompress(SMALL_DICT, 3, ZstdDictContentType.FULL_DICT));
        assertThrows(IllegalStateException.class, () -> new ZstdDictCompress(direct, 3, false, ZstdDictContentType.FULL_DICT));
    }

    @Test
    void wrongArgumentsAreRefused() {
        for (int[] range : new int[][] {{-1, 1}, {0, -1}, {0, SMALL_DICT.length + 1}, {SMALL_DICT.length + 1, 0}, {1, SMALL_DICT.length}}) {
            assertThrows(IllegalArgumentException.class, () -> new ZstdDictCompress(SMALL_DICT, range[0], range[1], 3));
        }
        assertThrows(IllegalArgumentException.class, () -> new ZstdDictCompress(ByteBuffer.wrap(SMALL_DICT), 3));
        assertThrows(IllegalArgumentException.class, () -> new ZstdDictCompress(ByteBuffer.allocateDirect(0), 3));
    }

    @ParameterizedTest
    @MethodSource("com.esamtrade.zstd.CodecFixtures#compressors")
    void aCompressorHoldsItsDictionaryUntilItIsClosed(CompressorMaker maker) throws IOException {
        ZstdDictCompress dict = new ZstdDictCompress(SMALL_DICT, 3);
        Closeable compressor = maker.make(ZstdCompressOptions.builder().dict(dict).build(), NoPool.INSTANCE);

        assertThrows(IllegalStateException.class, dict::close);

        compressor.close();
        compressor.close();
        dict.close();
    }

    @ParameterizedTest
    @MethodSource("com.esamtrade.zstd.CodecFixtures#compressors")
    void aClosedDictionaryIsRefusedByACompressor(CompressorMaker maker) {
        CountingPool pool = new CountingPool();
        ZstdDictCompress dict = new ZstdDictCompress(SMALL_DICT, 3);
        ZstdCompressOptions options = ZstdCompressOptions.builder().dict(dict).build();
        dict.close();

        assertThrows(IllegalStateException.class, () -> maker.make(options, pool));

        assertEquals(pool.taken, pool.returned);
    }

    /** Finalizers run in any order, and once: a dictionary finalized first, while in use, was never freed. */
    @Test
    void aDictionaryFinalizedWhileInUseIsFreedWithItsLastStream() throws IOException {
        ZstdDictCompress dict = new ZstdDictCompress(SHORT_JSON, 3);
        ZstdCompressOptions options = ZstdCompressOptions.builder().dict(dict).build();
        ZstdOutputStream first = new ZstdOutputStream(new ByteArrayOutputStream(), options);
        ZstdOutputStream second = new ZstdOutputStream(new ByteArrayOutputStream(), options);

        dict.finalize();
        first.close();
        assertNotEquals(0, dict.getNativePtr());
        second.close();

        assertEquals(0, dict.getNativePtr());
        dict.close();
    }

    @Test
    void aSubclassCanHaveFieldsWithTheNamesOfOurs() {
        try (ZstdDictCompress dict = new ZstdDictCompress(SHORT_JSON, 3) {
            long nativePtr = 1;
        }) {
            assertArrayEquals(SHORT_JSON, Zstd.decompress(Zstd.compress(SHORT_JSON, dict), SHORT_JSON, SHORT_JSON.length));
        }
    }

    /** It was freed as soon as the stream released it, while the threads that compress with it still ran: the JVM crashed. */
    @Test
    void aDictionaryIsFreedAfterTheThreadsThatUseItEnd() throws IOException {
        OutputStream full = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("disk full");
            }
        };
        byte[] data = random(4 << 20, 1); // does not compress, so that zstd searches the dictionary all the time
        ZstdDictCompress dict = new ZstdDictCompress(random(1 << 20, 2), 19);
        ZstdCompressOptions options = ZstdCompressOptions.builder().level(19).workers(2).jobSize(data.length).dict(dict).build();
        ZstdOutputStreamNoFinalizer out = new ZstdOutputStreamNoFinalizer(full, options);
        dict.closeWhenUnused(); // as its finalizer does
        assertThrows(IOException.class, () -> {
            out.write(data);
            out.write(data, 0, 1000); // more than one job, so that the first one starts
            out.flush();
        });
        assertNotEquals(0, dict.getNativePtr());
        assertThrows(IOException.class, out::close);
        assertEquals(0, dict.getNativePtr());
    }
}
