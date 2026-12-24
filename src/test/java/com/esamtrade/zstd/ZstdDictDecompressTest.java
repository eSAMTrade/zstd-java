package com.esamtrade.zstd;

import com.esamtrade.zstd.CodecFixtures.CountingPool;
import com.esamtrade.zstd.CodecFixtures.DecompressorMaker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;

import static com.esamtrade.zstd.CodecFixtures.ROOM;
import static com.esamtrade.zstd.CodecFixtures.SHORT_JSON;
import static com.esamtrade.zstd.CodecFixtures.SMALL_DICT;
import static com.esamtrade.zstd.CodecFixtures.SMALL_JSON;
import static com.esamtrade.zstd.CodecFixtures.decompressor;
import static com.esamtrade.zstd.CodecFixtures.direct;
import static com.esamtrade.zstd.SeekableFiles.join;
import static com.esamtrade.zstd.SeekableFiles.open;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ZstdDictDecompressTest {

    /** Scenario: every constructor, from arrays and direct buffers, copied and by reference. */
    @Test
    void waysToMakeADictionary() {
        byte[] at5 = join(new byte[5], SMALL_DICT);
        ByteBuffer direct = direct(SMALL_DICT);
        byte[] compressed = Zstd.compressUsingDict(SMALL_JSON, SMALL_DICT, 3);
        ZstdDictDecompress[] ddicts = {new ZstdDictDecompress(SMALL_DICT), new ZstdDictDecompress(SMALL_DICT, ZstdDictContentType.RAW_CONTENT),
            new ZstdDictDecompress(at5, 5, SMALL_DICT.length), new ZstdDictDecompress(direct), new ZstdDictDecompress(direct, true)};
        for (int i = 0; i < ddicts.length; i++) {
            assertArrayEquals(SMALL_JSON, Zstd.decompress(compressed, ddicts[i], ROOM));
            assertSame(i == 4 ? direct : null, ddicts[i].getByReferenceBuffer());
            ddicts[i].close();
            assertNull(ddicts[i].getByReferenceBuffer());
        }
    }

    @Test
    void whatIsNotAZstdDictionaryIsRefusedAsOne() {
        ByteBuffer direct = direct(SMALL_DICT);

        assertThrows(IllegalStateException.class, () -> new ZstdDictDecompress(SMALL_DICT, ZstdDictContentType.FULL_DICT));
        assertThrows(IllegalStateException.class, () -> new ZstdDictDecompress(direct, false, ZstdDictContentType.FULL_DICT));
    }

    @Test
    void wrongArgumentsAreRefused() {
        for (int[] range : new int[][] {{-1, 1}, {0, -1}, {0, SMALL_DICT.length + 1}, {SMALL_DICT.length + 1, 0}, {1, SMALL_DICT.length}}) {
            assertThrows(IllegalArgumentException.class, () -> new ZstdDictDecompress(SMALL_DICT, range[0], range[1]));
        }
        assertThrows(IllegalArgumentException.class, () -> new ZstdDictDecompress(ByteBuffer.wrap(SMALL_DICT)));
        assertThrows(IllegalArgumentException.class, () -> new ZstdDictDecompress(ByteBuffer.allocateDirect(0)));
    }

    @ParameterizedTest
    @MethodSource("com.esamtrade.zstd.CodecFixtures#decompressors")
    void aDecompressorHoldsItsDictionariesUntilItIsClosed(DecompressorMaker maker) throws IOException {
        ZstdDictDecompress first = new ZstdDictDecompress(SMALL_DICT);
        ZstdDictDecompress second = new ZstdDictDecompress(SettingsFixtures.OTHER_DICT);
        Closeable decompressor = maker.make(ZstdDecompressOptions.builder().dicts(first, second).build(), NoPool.INSTANCE);

        assertThrows(IllegalStateException.class, first::close);
        assertThrows(IllegalStateException.class, second::close);

        decompressor.close();
        decompressor.close();
        first.close();
        second.close();
    }

    @ParameterizedTest
    @MethodSource("com.esamtrade.zstd.CodecFixtures#decompressors")
    void aClosedDictionaryIsRefusedByADecompressor(DecompressorMaker maker) {
        CountingPool pool = new CountingPool();
        ZstdDictDecompress open = new ZstdDictDecompress(SMALL_DICT);
        ZstdDictDecompress closed = new ZstdDictDecompress(SettingsFixtures.OTHER_DICT);
        ZstdDecompressOptions options = ZstdDecompressOptions.builder().dicts(open, closed).build();
        closed.close();

        assertThrows(IllegalStateException.class, () -> maker.make(options, pool));

        open.close(); // the one that was taken before the failure is free again
        assertEquals(pool.taken, pool.returned);
    }

    @Test
    void aFinalizedUnusedDictionaryIsFreed() {
        ZstdDictDecompress unused = new ZstdDictDecompress(SHORT_JSON);

        unused.finalize();

        assertEquals(0, unused.getNativePtr());
        unused.finalize();
    }

    @Test
    void aSubclassCanHaveFieldsWithTheNamesOfOurs() {
        byte[] compressed = Zstd.compressUsingDict(SHORT_JSON, SHORT_JSON, 3);
        try (ZstdDictDecompress ddict = new ZstdDictDecompress(SHORT_JSON) {
            long nativePtr = 1;
        }) {
            assertArrayEquals(SHORT_JSON, Zstd.decompress(compressed, ddict, SHORT_JSON.length));
        }
    }
}
