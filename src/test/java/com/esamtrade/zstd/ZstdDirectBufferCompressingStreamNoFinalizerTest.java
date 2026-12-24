package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.util.Arrays;

import static com.esamtrade.zstd.CodecFixtures.ROOM;
import static com.esamtrade.zstd.CodecFixtures.SHORT_JSON;
import static com.esamtrade.zstd.CodecFixtures.SMALL_DICT;
import static com.esamtrade.zstd.CodecFixtures.SMALL_JSON;
import static com.esamtrade.zstd.CodecFixtures.bytes;
import static com.esamtrade.zstd.CodecFixtures.direct;
import static com.esamtrade.zstd.CodecFixtures.target;
import static com.esamtrade.zstd.SeekableFiles.random;
import static com.esamtrade.zstd.SeekableFiles.readAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ZstdDirectBufferCompressingStreamNoFinalizerTest {

    @Test
    void aTargetThatIsNotEmptiedIsAnError() throws IOException {
        ZstdDirectBufferCompressingStreamNoFinalizer full = new ZstdDirectBufferCompressingStreamNoFinalizer(ByteBuffer.allocateDirect(10), 3);

        assertThrows(IOException.class, () -> full.compress(direct(random(1_000_000, 4))));

        assertThrows(IOException.class, full::flush);
        assertThrows(IOException.class, full::close);
        full.close();
    }

    /** Scenario: flushBuffer closes the stream. Expected: an error, unless everything was written. */
    @ParameterizedTest
    @ValueSource(ints = {10, ROOM})
    void flushBufferCanCloseTheStream(int size) throws IOException {
        ZstdDirectBufferCompressingStreamNoFinalizer out = closedByFlushBuffer(ByteBuffer.allocateDirect(size), true);
        out.compress(direct(SMALL_JSON));

        if (size == ROOM) {
            out.flush();
        } else {
            assertThrows(IOException.class, out::flush);
        }

        assertThrows(IOException.class, out::flush);
    }

    @Test
    void closingFromFlushBufferDuringCloseWritesEverything() throws IOException {
        ByteBuffer last = ByteBuffer.allocateDirect(ROOM);
        ZstdDirectBufferCompressingStreamNoFinalizer closing = closedByFlushBuffer(last, false);
        closing.compress(direct(SMALL_JSON));

        closing.close();

        ((Buffer) last).flip();
        byte[] result = readAll(new ZstdInputStream(new ByteArrayInputStream(bytes(last))));
        assertArrayEquals(SMALL_JSON, Arrays.copyOf(result, SMALL_JSON.length));
    }

    @Test
    void aReadOnlyTargetIsRefused() {
        ByteBuffer memory = ByteBuffer.allocateDirect(5000);
        ByteBuffer readOnly = memory.asReadOnlyBuffer();

        assertThrows(IllegalArgumentException.class, () -> new ZstdDirectBufferCompressingStreamNoFinalizer(readOnly, 3));

        assertEquals(ByteBuffer.allocateDirect(5000), memory);
    }

    /** The stream holds its dictionary until it is closed, and leaves it as it was. */
    @Test
    void theDictionaryOfTheDirectCompressingStream() throws IOException {
        ZstdDictCompress dict = new ZstdDictCompress(SMALL_DICT, 3);
        ZstdCompressOptions options = ZstdCompressOptions.builder().dict(dict).build();
        ZstdDirectBufferCompressingStreamNoFinalizer out = new ZstdDirectBufferCompressingStreamNoFinalizer(ByteBuffer.allocateDirect(ROOM), options);
        out.compress(direct(SMALL_JSON));
        assertThrows(IllegalStateException.class, dict::close);
        out.close();
        dict.close();
        assertSame(null, dict.getByReferenceBuffer());
    }

    @Test
    void aDictionaryOfBytesIsUsed() throws IOException {
        ByteBuffer whole = ByteBuffer.allocateDirect(ROOM);

        try (ZstdDirectBufferCompressingStreamNoFinalizer out = new ZstdDirectBufferCompressingStreamNoFinalizer(whole,
                 ZstdCompressOptions.builder().dict(SMALL_DICT).build())) {
            out.compress(direct(SMALL_JSON));
        }

        ((Buffer) whole).flip();
        assertArrayEquals(SMALL_JSON, Zstd.decompress(bytes(whole), SMALL_DICT, ROOM));
    }

    /** The native code looked for its fields in the class of the object, so a subclass with a field of the same name got the numbers instead. */
    @Test
    void aSubclassCanHaveFieldsWithTheNamesOfOurs() throws IOException {
        ByteBuffer target = ByteBuffer.allocateDirect(5000);

        try (ZstdDirectBufferCompressingStreamNoFinalizer out = new ZstdDirectBufferCompressingStreamNoFinalizer(target, 3) {
            int consumed;
            int produced;
        }) {
            out.compress(direct(SHORT_JSON));
        }

        ((Buffer) target).flip();
        assertArrayEquals(SHORT_JSON, Zstd.decompress(bytes(target), 5000));
    }

    private static ZstdDirectBufferCompressingStreamNoFinalizer closedByFlushBuffer(ByteBuffer target, boolean emptied) throws IOException {
        boolean[] closed = new boolean[1];
        return new ZstdDirectBufferCompressingStreamNoFinalizer(target, 3) {
            @Override
            protected ByteBuffer flushBuffer(ByteBuffer toFlush) throws IOException {
                if (emptied) {
                    ((Buffer) toFlush).clear();
                }
                if (!closed[0]) {
                    closed[0] = true;
                    close();
                }
                return toFlush;
            }
        };
    }
}
