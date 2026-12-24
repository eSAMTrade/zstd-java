package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.Buffer;
import java.nio.ByteBuffer;

import static com.esamtrade.zstd.CodecFixtures.BAD_BLOCK;
import static com.esamtrade.zstd.CodecFixtures.FRAME_START;
import static com.esamtrade.zstd.CodecFixtures.FULL_DICT;
import static com.esamtrade.zstd.CodecFixtures.ROOM;
import static com.esamtrade.zstd.CodecFixtures.SHORT_JSON;
import static com.esamtrade.zstd.CodecFixtures.SMALL_DICT;
import static com.esamtrade.zstd.CodecFixtures.SMALL_JSON;
import static com.esamtrade.zstd.CodecFixtures.block;
import static com.esamtrade.zstd.CodecFixtures.bytes;
import static com.esamtrade.zstd.CodecFixtures.direct;
import static com.esamtrade.zstd.CodecFixtures.source;
import static com.esamtrade.zstd.CodecFixtures.target;
import static com.esamtrade.zstd.SeekableFiles.join;
import static com.esamtrade.zstd.SeekableFiles.json;
import static com.esamtrade.zstd.SeekableFiles.random;
import static com.esamtrade.zstd.SettingsFixtures.BIG_ROOM;
import static com.esamtrade.zstd.SettingsFixtures.SAMPLE;
import static com.esamtrade.zstd.SettingsFixtures.compress;
import static com.esamtrade.zstd.SettingsFixtures.flipped;
import static com.esamtrade.zstd.SettingsFixtures.frameWithWindow;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ZstdDecompressCtxTest {

    @Test
    void aDecompressionContextDecompressesAnArrayIntoAnArray() {
        byte[] dst = new byte[SMALL_JSON.length];

        try (ZstdDecompressCtx ctx = new ZstdDecompressCtx()) {
            int size = ctx.decompress(dst, Zstd.compress(SMALL_JSON));

            assertEquals(SMALL_JSON.length, size);
            assertArrayEquals(SMALL_JSON, dst);
        }
    }

    /** More than what is done at once without the possibility to stop, on JDK 22+. */
    @ParameterizedTest
    @ValueSource(ints = {(1 << 20) - 1, 1 << 20, (1 << 20) + 1, 3_500_000})
    void someMegabytes(int size) {
        for (byte[] data : new byte[][] {random(size, size), new byte[size]}) {
            byte[] frame = Zstd.compress(data);
            byte[] array = new byte[size];
            ByteBuffer direct = ByteBuffer.allocateDirect(size);
            try (ZstdDecompressCtx ctx = new ZstdDecompressCtx()) {
                assertArrayEquals(data, ctx.decompress(frame, size));
                assertEquals(size, ctx.decompress(array, direct(frame)));
                assertArrayEquals(data, array);
                assertEquals(size, ctx.decompress(direct, frame));
                ((Buffer) direct).flip();
                assertEquals(direct(data), direct);
                // Two frames, to see that the call stops at the end of the first.
                byte[] frames = join(frame, frame);
                for (ByteBuffer source : new ByteBuffer[] {ByteBuffer.wrap(frames), direct(frames)}) {
                    for (ByteBuffer target : new ByteBuffer[] {ByteBuffer.allocate(5 * size), ByteBuffer.allocateDirect(5 * size)}) {
                        ByteBuffer from = source.duplicate();
                        assertTrue(ctx.decompressByteBufferStream(target, from));
                        assertEquals(frame.length, from.position());
                        assertEquals(size, target.position());
                        assertTrue(ctx.decompressByteBufferStream(target, from));
                        ((Buffer) target).flip();
                        assertEquals(ByteBuffer.wrap(join(data, data)), target);
                    }
                }
            }
        }
    }

    @Test
    void onlyDirectBuffersWhereTheyAreAsked() {
        ByteBuffer heap = ByteBuffer.allocate(ROOM);
        ByteBuffer direct = ByteBuffer.allocateDirect(ROOM);
        ByteBuffer readOnlyHeap = heap.asReadOnlyBuffer();
        byte[] array = new byte[ROOM];
        try (ZstdDecompressCtx dctx = new ZstdDecompressCtx()) {
            assertThrows(IllegalArgumentException.class, () -> dctx.decompressDirectByteBuffer(direct, 0, 1, heap, 0, 1));
            assertThrows(IllegalArgumentException.class, () -> dctx.decompressDirectByteBuffer(heap, 0, 1, direct, 0, 1));
            assertThrows(IllegalArgumentException.class, () -> dctx.decompressByteArrayToDirectByteBuffer(heap, 0, 1, array, 0, 1));
            assertThrows(IllegalArgumentException.class, () -> dctx.decompressByteArrayToDirectByteBuffer(direct.asReadOnlyBuffer(), 0, 1, array, 0, 1));
            assertThrows(IllegalArgumentException.class, () -> dctx.decompressDirectByteBufferToByteArray(array, 0, 1, heap, 0, 1));
            assertThrows(IllegalArgumentException.class, () -> dctx.decompressByteBufferStream(heap, readOnlyHeap));
            assertThrows(IllegalArgumentException.class, () -> dctx.decompressByteBufferStream(readOnlyHeap, heap));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 5, Integer.MAX_VALUE})
    void rangesOutsideOfTheBuffersAreRefused(int offset) {
        byte[] array = new byte[4];
        ByteBuffer direct = ByteBuffer.allocateDirect(4);
        try (ZstdDecompressCtx dctx = new ZstdDecompressCtx()) {
            assertThrows(IndexOutOfBoundsException.class, () -> dctx.decompressByteArray(array, offset, 1, array, 0, 1));
            assertThrows(IndexOutOfBoundsException.class, () -> dctx.decompressDirectByteBuffer(direct, offset, 1, direct, 0, 1));
        }
    }

    @Test
    void aDestinationThatIsTooSmallIsAnError() {
        ByteBuffer small = ByteBuffer.allocateDirect(4);
        byte[] smallArray = new byte[4];
        byte[] compressed = Zstd.compress(SMALL_JSON);
        try (ZstdDecompressCtx dctx = new ZstdDecompressCtx()) {
            for (Executable call : new Executable[] {() -> dctx.decompress(small, direct(compressed)), () -> dctx.decompress(small, compressed),
                    () -> dctx.decompress(smallArray, compressed), () -> dctx.decompress(smallArray, direct(compressed))}) {
                assertEquals(Zstd.errDstSizeTooSmall(), assertThrows(ZstdException.class, call).getErrorCode());
            }
        }
    }

    @Test
    void afterAFailureTheContextGoesOn() {
        byte[] compressed = Zstd.compress(SMALL_JSON);
        try (ZstdDecompressCtx dctx = new ZstdDecompressCtx()) {
            assertThrows(ZstdException.class, () -> dctx.decompress(new byte[4], compressed));

            assertArrayEquals(SMALL_JSON, dctx.decompress(compressed, ROOM));
        }
    }

    @Test
    void aMagiclessContextRefusesAFrameWithTheMagicNumber() {
        byte[] compressed = Zstd.compress(SMALL_JSON);
        try (ZstdDecompressCtx magicless = new ZstdDecompressCtx(ZstdDecompressOptions.builder().magicless(true).build())) {
            assertThrows(ZstdException.class, () -> magicless.decompress(compressed, ROOM));
        }
    }

    @Test
    void aClosedContextRefusesToWork() {
        byte[] compressed = Zstd.compress(SMALL_JSON);
        ZstdDecompressCtx dctx = new ZstdDecompressCtx();

        dctx.close();
        dctx.close();

        assertThrows(IllegalStateException.class, () -> dctx.decompress(compressed, ROOM));
    }

    /** Expected: a prepared dictionary is released when its context is closed. */
    @Test
    void aContextReleasesItsDictionary() {
        byte[] withDict = Zstd.compressUsingDict(SMALL_JSON, SMALL_DICT, 3);
        ZstdDictDecompress ddict = new ZstdDictDecompress(SMALL_DICT);
        try (ZstdDecompressCtx dctx = new ZstdDecompressCtx(ZstdDecompressOptions.builder().dicts(ddict).build())) {
            assertArrayEquals(SMALL_JSON, dctx.decompress(withDict, ROOM));
            assertThrows(IllegalStateException.class, ddict::close);
        }
        ddict.close();
    }

    @Test
    void aDictionaryOfBytesIsUsed() {
        byte[] withDict = Zstd.compressUsingDict(SMALL_JSON, SMALL_DICT, 3);
        try (ZstdDecompressCtx dctx = new ZstdDecompressCtx(ZstdDecompressOptions.builder().dict(SMALL_DICT).build())) {
            assertArrayEquals(SMALL_JSON, dctx.decompress(withDict, ROOM));
        }
    }

    @Test
    void aDecompressionContextRefusesAValueOutOfBoundsAndKeepsNothing() {
        ZstdDictDecompress dict = new ZstdDictDecompress(SMALL_DICT);
        ZstdDecompressOptions options = ZstdDecompressOptions.builder().dicts(dict).windowLogMax(100).build();

        ZstdException e = assertThrowsExactly(ZstdException.class, () -> new ZstdDecompressCtx(options));

        assertEquals(Zstd.errParameterOutOfBound(), e.getErrorCode());
        dict.close();
    }

    @Test
    void resetKeepsTheSettingsOfADecompressionContext() {
        byte[] frame = compress(ZstdCompressOptions.builder().magicless(true).dict(SMALL_DICT).build(), SAMPLE);
        try (ZstdDecompressCtx ctx = new ZstdDecompressCtx(ZstdDecompressOptions.builder().magicless(true).dict(SMALL_DICT).build())) {
            ctx.reset();

            assertArrayEquals(SAMPLE, ctx.decompress(frame, BIG_ROOM));
        }
    }

    @Test
    void resetKeepsTheLargestWindowOfADecompressionContext() {
        try (ZstdDecompressCtx ctx = new ZstdDecompressCtx(ZstdDecompressOptions.builder().windowLogMax(10).build())) {
            ctx.reset();

            ZstdException e = assertThrows(ZstdException.class,
                () -> ctx.decompressDirectByteBufferStream(ByteBuffer.allocateDirect(2), direct(frameWithWindow(17))));

            assertEquals(Zstd.getErrorName(-Zstd.errFrameParameterWindowTooLarge()), e.getMessage());
        }
    }

    @Test
    void resetStartsANewFrameInADecompressionContext() {
        try (ZstdDictDecompress dict = new ZstdDictDecompress(SMALL_DICT);
             ZstdDecompressCtx ctx = new ZstdDecompressCtx(ZstdDecompressOptions.builder().dicts(dict).build())) {
            byte[] frame = compress(ZstdCompressOptions.builder().dict(SMALL_DICT).build(), SAMPLE);
            ctx.decompressDirectByteBufferStream(ByteBuffer.allocateDirect(1), direct(frame));

            ctx.reset();

            ByteBuffer out = ByteBuffer.allocateDirect(BIG_ROOM);
            assertTrue(ctx.decompressDirectByteBufferStream(out, direct(frame)));
            assertArrayEquals(SAMPLE, flipped(out));
            assertThrows(IllegalStateException.class, dict::close);
        }
    }

    @Test
    void aReadOnlyDirectDestinationIsRefused() {
        ByteBuffer memory = ByteBuffer.allocateDirect(5000);
        ByteBuffer readOnly = memory.asReadOnlyBuffer();
        ByteBuffer compressed = direct(Zstd.compress(SHORT_JSON));
        try (ZstdDecompressCtx dctx = new ZstdDecompressCtx()) {
            assertThrows(IllegalArgumentException.class, () -> dctx.decompressDirectByteBufferStream(readOnly, compressed));
        }
        assertEquals(ByteBuffer.allocateDirect(5000), memory);
    }

    /** The context stayed in the broken frame and took what came next for the rest of it: wrong data, or an exception that says "no error". */
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void aContextStartsANewFrameAfterAnErrorInAStream(int kinds) {
        try (ZstdDecompressCtx ctx = new ZstdDecompressCtx(ZstdDecompressOptions.builder().dict(FULL_DICT).build())) {
            ByteBuffer dst = target(5000, kinds);
            for (int i = 0; i < 2; i++) {
                ((Buffer) dst).clear();
                assertFalse(ctx.decompressByteBufferStream(dst, source(FRAME_START, kinds)));
                ZstdException e = assertThrows(ZstdException.class, () -> ctx.decompressByteBufferStream(dst, source(BAD_BLOCK, kinds)));
                assertEquals(Zstd.errCorruptionDetected(), e.getErrorCode());
                e = assertThrows(ZstdException.class, () -> ctx.decompressByteBufferStream(dst, source(block("the rest", true), kinds)));
                assertEquals(Zstd.errPrefixUnknown(), e.getErrorCode());
                // The dictionary is still there.
                assertTrue(ctx.decompressByteBufferStream(dst, source(Zstd.compressUsingDict(SHORT_JSON, FULL_DICT, 3), kinds)));
                ((Buffer) dst).flip();
                assertArrayEquals(SHORT_JSON, bytes(dst));
            }
        }
    }

    /** The error about calls that had nothing to do must not end the frame, as the ones above do. */
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void aContextGoesOnAfterCallsInVain(int kinds) {
        byte[] compressed = Zstd.compress(SHORT_JSON);
        for (boolean noRoom : new boolean[] {false, true}) {
            ByteBuffer dst = target(5000, kinds);
            ByteBuffer src = source(compressed, kinds);
            ((Buffer) (noRoom ? dst : src)).limit(10);
            try (ZstdDecompressCtx ctx = new ZstdDecompressCtx()) {
                assertThrows(ZstdException.class, () -> {
                    for (int i = 0; i < 20; i++) {
                        ctx.decompressByteBufferStream(dst, src);
                    }
                });
                ((Buffer) dst).limit(5000);
                ((Buffer) src).limit(compressed.length);
                assertTrue(ctx.decompressByteBufferStream(dst, src));
                ((Buffer) dst).flip();
                assertArrayEquals(SHORT_JSON, bytes(dst));
            }
        }
    }

    /**
     * zstd decodes a frame without a window of its own, and so without the check of the window's size, when one call has
     * all of the frame and room for its data. On JDK 22+ such a call was cut into parts of 1 MiB, and then valid frames were refused.
     */
    @Test
    void aWholeFrameNeedsNoWindow() {
        byte[] data = json(2 << 20);
        byte[] compressed = Zstd.compress(data);
        ZstdDecompressOptions options = ZstdDecompressOptions.builder().windowLogMax(20).build();
        for (int kinds = 0; kinds < 4; kinds++) {
            ByteBuffer dst = target(data.length, kinds);
            try (ZstdDecompressCtx ctx = new ZstdDecompressCtx(options)) {
                assertTrue(ctx.decompressByteBufferStream(dst, source(compressed, kinds)), "kinds " + kinds);
            }
            ((Buffer) dst).flip();
            assertArrayEquals(data, bytes(dst));
        }
    }
}
