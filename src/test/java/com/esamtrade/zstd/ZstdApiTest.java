package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.ref.SoftReference;
import java.lang.reflect.Field;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.util.Collection;

import static com.esamtrade.zstd.SeekableFiles.join;
import static com.esamtrade.zstd.SeekableFiles.json;
import static com.esamtrade.zstd.SeekableFiles.random;
import static com.esamtrade.zstd.ZstdRegressionTest.bytes;
import static com.esamtrade.zstd.ZstdRegressionTest.direct;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The one-shot methods of {@link Zstd}, the contexts and the dictionaries: every way to call them, and wrong arguments. */
class ZstdApiTest {

    private static final byte[] DATA = json(3000);
    private static final byte[] DICT = json(2000);
    private static final int ROOM = 5000;

    // ---------------------------------------------------------------- Zstd

    /** Scenario: all methods that compress and decompress arrays, with offsets where they take them. */
    @Test
    @SuppressWarnings("deprecation")
    void arrays() {
        byte[] src = join(new byte[7], DATA);
        byte[] dst = new byte[ROOM];
        byte[] out = new byte[DATA.length];
        assertNotNull(new Zstd());

        int size = (int) Zstd.compress(dst, DATA, 3);
        assertArrayEquals(DATA, Zstd.decompress(java.util.Arrays.copyOf(dst, size)));
        assertEquals(DATA.length, Zstd.decompress(out, java.util.Arrays.copyOf(dst, size)));
        assertArrayEquals(DATA, out);
        int withChecksum = (int) Zstd.compress(dst, DATA, 3, true);
        assertEquals(size + 4, withChecksum);

        assertEquals(size, Zstd.compressByteArray(dst, 5, ROOM - 5, src, 7, DATA.length, 3));
        assertEquals(size + 4, Zstd.compressByteArray(dst, 5, ROOM - 5, src, 7, DATA.length, 3, true));
        assertEquals(DATA.length, Zstd.decompressByteArray(out, 0, out.length, dst, 5, size + 4));
        assertArrayEquals(DATA, out);
        assertArrayEquals(DATA, Zstd.decompressFrame(dst, 5));
        assertArrayEquals(DATA, Zstd.decompressFrame(Zstd.compress(DATA)));
        assertArrayEquals(DATA, Zstd.decompressFrame(dst, 5, size + 4, DATA.length));
        assertThrows(ZstdException.class, () -> Zstd.decompressFrame(dst, 5, size + 4, -1));
        assertArrayEquals(DATA, Zstd.decompress(Zstd.compress(DATA), ROOM));

        // With a dictionary as bytes, then loaded once.
        int withDict = (int) Zstd.compressUsingDict(dst, 0, src, 7, DICT, 3);
        assertTrue(withDict < size);
        assertEquals(withDict, Zstd.compressUsingDict(dst, 0, src, 7, DATA.length, DICT, 3));
        assertEquals(DATA.length, Zstd.decompressUsingDict(out, 0, dst, 0, withDict, DICT));
        assertEquals(withDict, Zstd.compressUsingDict(dst, DATA, DICT, 3));
        assertEquals(withDict, Zstd.compress(dst, DATA, DICT, 3));
        byte[] compressed = Zstd.compressUsingDict(DATA, DICT, 3);
        assertEquals(DATA.length, Zstd.decompress(out, compressed, DICT));
        assertEquals(DATA.length, Zstd.decompressUsingDict(out, compressed, DICT));
        assertArrayEquals(DATA, Zstd.decompress(compressed, DICT, DATA.length));
        try (ZstdDictCompress dict = new ZstdDictCompress(DICT, 3); ZstdDictDecompress ddict = new ZstdDictDecompress(DICT)) {
            int fast = (int) Zstd.compressFastDict(dst, 0, src, 7, dict);
            assertEquals(fast, Zstd.compressFastDict(dst, 0, src, 7, DATA.length, dict));
            assertEquals(DATA.length, Zstd.decompressFastDict(out, 0, dst, 0, fast, ddict));
            assertArrayEquals(DATA, out);
            assertEquals(fast, Zstd.compress(dst, DATA, dict));
            assertArrayEquals(DATA, Zstd.decompress(Zstd.compress(DATA, dict), ddict, DATA.length));
        }
    }

    /** Scenario: all methods that compress and decompress direct buffers. */
    @Test
    void directBuffers() {
        ByteBuffer src = direct(DATA);
        ByteBuffer dst = ByteBuffer.allocateDirect(ROOM);
        ByteBuffer out = ByteBuffer.allocateDirect(DATA.length);
        byte[] outArray = new byte[DATA.length];

        int size = (int) Zstd.compressDirectByteBuffer(dst, 0, ROOM, src, 0, DATA.length, 3);
        assertEquals(size + 4, Zstd.compressDirectByteBuffer(dst, 0, ROOM, src, 0, DATA.length, 3, true));
        assertEquals(DATA.length, Zstd.decompressDirectByteBuffer(out, 0, DATA.length, dst, 0, size + 4));
        assertArrayEquals(DATA, bytes(out));
        assertEquals(size, Zstd.findDirectByteBufferFrameCompressedSize(direct(Zstd.compress(DATA)), 0, size));

        assertEquals(size, Zstd.compress(dst.duplicate(), src.duplicate()));
        assertEquals(size, Zstd.compress(dst.duplicate(), src.duplicate(), 3));
        assertEquals(size + 4, Zstd.compress(dst.duplicate(), src.duplicate(), 3, true));
        ByteBuffer compressed = Zstd.compress(src.duplicate(), 3);
        assertEquals(size, compressed.remaining());
        assertEquals(DATA.length, Zstd.getFrameContentSize(compressed));
        assertEquals(DATA.length, Zstd.getDirectByteBufferFrameContentSize(compressed, 0, size));
        assertEquals(size, Zstd.findFrameCompressedSize(compressed));
        assertEquals(DATA.length, Zstd.decompress(out.duplicate(), compressed.duplicate()));
        assertEquals(DATA.length, Zstd.decompress(out.duplicate(), bytes(compressed)));
        assertEquals(DATA.length, Zstd.decompress(outArray, compressed.duplicate()));
        assertArrayEquals(DATA, outArray);

        int withDict = (int) Zstd.compressDirectByteBufferUsingDict(dst, 0, ROOM, src, 0, DATA.length, DICT, 3);
        assertEquals(DATA.length, Zstd.decompressDirectByteBufferUsingDict(out, 0, DATA.length, dst, 0, withDict, DICT));
        assertEquals(withDict, Zstd.compress(dst.duplicate(), src.duplicate(), DICT, 3));
        ByteBuffer usingDict = Zstd.compress(src.duplicate(), DICT, 3);
        assertEquals(withDict, usingDict.remaining());
        assertEquals(DATA.length, Zstd.decompress(out.duplicate(), usingDict.duplicate(), DICT));
        assertArrayEquals(DATA, bytes(Zstd.decompress(usingDict, DICT, ROOM)));
        try (ZstdDictCompress dict = new ZstdDictCompress(DICT, 3); ZstdDictDecompress ddict = new ZstdDictDecompress(DICT)) {
            int fast = (int) Zstd.compressDirectByteBufferFastDict(dst, 0, ROOM, src, 0, DATA.length, dict);
            assertEquals(DATA.length, Zstd.decompressDirectByteBufferFastDict(out, 0, DATA.length, dst, 0, fast, ddict));
            assertEquals(fast, Zstd.compress(dst.duplicate(), src.duplicate(), dict));
            ByteBuffer fastCompressed = Zstd.compress(src.duplicate(), dict);
            assertEquals(DATA.length, Zstd.decompress(out.duplicate(), fastCompressed.duplicate(), ddict));
            assertArrayEquals(DATA, bytes(Zstd.decompress(fastCompressed, ddict, ROOM)));
        }
    }

    /** With no memory at all: the arguments are addresses. */
    @Test
    void unsafeMethodsGiveErrorCodes() {
        assertEquals(Zstd.errDstSizeTooSmall(), Zstd.getErrorCode(Zstd.compressUnsafe(0, 0, 0, 0, 3)));
        assertEquals(Zstd.errDstSizeTooSmall(), Zstd.getErrorCode(Zstd.compressUnsafe(0, 0, 0, 0, 3, true)));
        assertEquals(0, Zstd.decompressUnsafe(0, 0, 0, 0));
    }

    @Test
    @SuppressWarnings("deprecation")
    void sizesOfFrames() {
        byte[] frame = Zstd.compress(DATA);
        byte[] at5 = join(new byte[5], frame);
        assertEquals(frame.length, Zstd.findFrameCompressedSize(at5, 5));
        assertEquals(frame.length, Zstd.findFrameCompressedSize(frame));
        assertEquals(DATA.length, Zstd.getFrameContentSize(at5, 5));
        assertEquals(DATA.length, Zstd.getFrameContentSize(frame));
        assertEquals(DATA.length, Zstd.decompressedSize(at5, 5));
        assertEquals(DATA.length, Zstd.decompressedSize(frame));
        assertEquals(DATA.length, Zstd.decompressedDirectByteBufferSize(direct(at5), 5, frame.length));
        assertThrows(ZstdException.class, () -> Zstd.findFrameCompressedSize(DATA));
        for (int[] range : new int[][] {{-1, 1}, {frame.length, 0}, {0, -1}, {0, frame.length + 1}, {1, frame.length}}) {
            assertThrows(ArrayIndexOutOfBoundsException.class, () -> Zstd.findFrameCompressedSize(frame, range[0], range[1]));
            assertThrows(ArrayIndexOutOfBoundsException.class, () -> Zstd.getFrameContentSize(frame, range[0], range[1]));
            assertThrows(ArrayIndexOutOfBoundsException.class, () -> Zstd.decompressedSize(frame, range[0], range[1]));
        }
    }

    /** These give error codes, they do not throw. */
    @Test
    @SuppressWarnings("deprecation")
    void badArgumentsOfTheLowLevelMethods() {
        byte[] frame = Zstd.compress(DATA);
        ByteBuffer direct = direct(frame);
        for (int[] range : new int[][] {{-1, 1}, {0, -1}, {1, frame.length}, {frame.length + 1, 0}, {Integer.MAX_VALUE, 1}}) {
            assertAllAre(-Zstd.errGeneric(), direct, range[0], range[1]);
        }
        assertAllAre(-Zstd.errGeneric(), null, 0, 0);
        assertAllAre(-Zstd.errGeneric(), ByteBuffer.wrap(frame), 0, frame.length);
        assertEquals(DATA.length, Zstd.getDirectByteBufferFrameContentSize(direct, 0, frame.length));
        assertEquals(0, Zstd.decompressedDirectByteBufferSize(direct(DATA), 0, DATA.length));
        assertEquals(0, Zstd.decompressedSize(DATA));

        assertEquals(0, Zstd.getDictIdFromFrame(null));
        assertEquals(0, Zstd.getDictIdFromDict((byte[]) null));
        ZstdDictCompress dict = new ZstdDictCompress(DATA, 3);
        ZstdDictDecompress ddict = new ZstdDictDecompress(DATA);
        dict.close();
        ddict.close();
        try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
            long pointer = ctx.getNativePtr(); // none of these gets as far as using it
            for (int error : new int[] {Zstd.loadDictCompress(pointer, null, 0), Zstd.loadDictDecompress(pointer, null, 0),
                Zstd.loadFastDictCompress(pointer, null), Zstd.loadFastDictDecompress(pointer, null),
                Zstd.loadFastDictCompress(pointer, dict), Zstd.loadFastDictDecompress(pointer, ddict)}) {
                assertEquals(-Zstd.errDictionaryWrong(), error);
            }
            assertEquals(1, Zstd.setCompressionChecksums(pointer, true));
            assertEquals(0, Zstd.setCompressionChecksums(pointer, false));
            assertEquals(20, Zstd.setCompressionLong(pointer, 20));
            assertEquals(0, Zstd.setCompressionLong(pointer, 9)); // off, as above what every decompressor accepts
            assertEquals(0, Zstd.setCompressionLong(pointer, 28));
            assertEquals(DATA.length, Zstd.decompress(ctx.compress(DATA)).length);
        }
    }

    @SuppressWarnings("deprecation")
    private static void assertAllAre(long expected, ByteBuffer frame, int position, int size) {
        assertEquals(expected, Zstd.findDirectByteBufferFrameCompressedSize(frame, position, size));
        assertEquals(expected, Zstd.getDirectByteBufferFrameContentSize(frame, position, size));
        assertEquals(expected, Zstd.decompressedDirectByteBufferSize(frame, position, size));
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

    /** Headers made by hand: no real frame claims that much. */
    @Test
    void framesThatClaimTooMuchAreRefused() {
        byte[] huge = frameHeader(1L << 40);
        assertEquals(1L << 40, Zstd.getFrameContentSize(huge));
        assertThrows(RuntimeException.class, () -> Zstd.decompress(huge));
        assertThrows(RuntimeException.class, () -> Zstd.decompressFrame(huge));
        // Each is allowed, but not both.
        byte[] half = frameHeader(400L << 20);
        assertThrows(RuntimeException.class, () -> Zstd.decompress(join(half, half)));
    }

    private static byte[] frameHeader(long contentSize) {
        ByteBuffer b = ByteBuffer.allocate(4 + 1 + 1 + 8 + 3).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.putInt(Zstd.magicNumber()).put((byte) 0xC0).put((byte) 0).putLong(contentSize); // 8 bytes of size, a small window
        b.put((byte) 1).put((byte) 0).put((byte) 0); // the last block, empty
        return b.array();
    }

    @Test
    void trainingChecksItsSamples() {
        byte[] dictBuffer = new byte[1000];
        byte[][] few = new byte[10][100];
        byte[][] empty = new byte[20][0];
        assertThrows(ZstdException.class, () -> Zstd.trainFromBuffer(few, dictBuffer));
        assertThrows(ZstdException.class, () -> Zstd.trainFromBuffer(empty, dictBuffer));
        ByteBuffer directDict = ByteBuffer.allocateDirect(1000);
        ByteBuffer samples = ByteBuffer.allocateDirect(100_000);
        assertThrows(ZstdException.class, () -> Zstd.trainFromBufferDirect(samples, new int[10], directDict));
        assertThrows(ZstdException.class, () -> Zstd.trainFromBufferDirect(samples, new int[20], directDict, false));

        byte[][] real = new byte[200][];
        int[] sizes = new int[real.length];
        for (int i = 0; i < real.length; i++) {
            real[i] = java.util.Arrays.copyOf(json(300 + i), 200);
            sizes[i] = 200;
            samples.put(real[i]);
        }
        assertFalse(Zstd.isError(Zstd.trainFromBuffer(real, dictBuffer)));
        assertFalse(Zstd.isError(Zstd.trainFromBuffer(real, dictBuffer, true)));
        assertFalse(Zstd.isError(Zstd.trainFromBufferDirect(samples, sizes, directDict, true)));
        assertFalse(Zstd.isError(Zstd.trainFromBufferDirect(samples, sizes, directDict)));
        sizes[0] = 100_000;
        assertTrue(Zstd.isError(Zstd.trainFromBufferDirect(samples, sizes, directDict)), "more than there is");
        sizes[0] = -1;
        assertTrue(Zstd.isError(Zstd.trainFromBufferDirect(samples, sizes, directDict)), "a negative size");
        sizes[0] = 200;
        assertTrue(Zstd.isError(Zstd.trainFromBufferDirect(ByteBuffer.allocate(100_000), sizes, directDict)), "not direct");
        assertTrue(Zstd.isError(Zstd.trainFromBufferDirect(samples, sizes, ByteBuffer.allocate(1000))), "not direct");
        assertTrue(Zstd.isError(Zstd.trainFromBuffer(real, new byte[10])), "no dictionary is that small");
    }

    @Test
    void theTrainerTakesSamplesWhileTheyFit() {
        ZstdDictTrainer trainer = new ZstdDictTrainer(100_000, 1000, 5);
        int count = 0;
        while (trainer.addSample(java.util.Arrays.copyOf(json(300 + count), 200))) {
            count++;
        }
        assertEquals(500, count);
        byte[] dict = trainer.trainSamples();
        assertTrue(dict.length > 100);
        assertNotEquals(0, Zstd.getDictIdFromDict(dict));
        assertEquals(Zstd.getDictIdFromDict(dict), Zstd.getDictIdFromDictDirect(direct(dict)));
        assertThrows(IllegalArgumentException.class, () -> Zstd.getDictIdFromDictDirect(ByteBuffer.wrap(dict)));
        assertTrue(trainer.trainSamplesDirect().remaining() > 100);
        // A dictionary smaller than the least that zstd makes.
        assertThrows(ZstdException.class, () -> smallTrainer().trainSamples());
    }

    private static ZstdDictTrainer smallTrainer() {
        ZstdDictTrainer trainer = new ZstdDictTrainer(100_000, 10);
        for (int i = 0; i < 100; i++) {
            trainer.addSample(json(300 + i));
        }
        return trainer;
    }

    @Test
    void constants() {
        assertEquals(0xFD2FB528, Zstd.magicNumber());
        assertTrue(Zstd.windowLogMin() < Zstd.windowLogMax());
        assertTrue(Zstd.chainLogMin() < Zstd.chainLogMax());
        assertTrue(Zstd.hashLogMin() < Zstd.hashLogMax());
        assertTrue(Zstd.searchLogMin() < Zstd.searchLogMax());
        assertTrue(Zstd.searchLengthMin() < Zstd.searchLengthMax());
        assertEquals(128 << 10, Zstd.blockSizeMax());
        assertTrue(Zstd.minCompressionLevel() < Zstd.defaultCompressionLevel());
        assertTrue(Zstd.maxCompressionLevel() > Zstd.defaultCompressionLevel());
        long[] errors = {Zstd.errNoError(), Zstd.errGeneric(), Zstd.errPrefixUnknown(), Zstd.errVersionUnsupported(),
            Zstd.errFrameParameterUnsupported(), Zstd.errFrameParameterWindowTooLarge(), Zstd.errCorruptionDetected(),
            Zstd.errChecksumWrong(), Zstd.errDictionaryCorrupted(), Zstd.errDictionaryWrong(), Zstd.errDictionaryCreationFailed(),
            Zstd.errParameterUnsupported(), Zstd.errParameterOutOfBound(), Zstd.errTableLogTooLarge(), Zstd.errMaxSymbolValueTooLarge(),
            Zstd.errMaxSymbolValueTooSmall(), Zstd.errStageWrong(), Zstd.errInitMissing(), Zstd.errMemoryAllocation(),
            Zstd.errWorkSpaceTooSmall(), Zstd.errDstSizeTooSmall(), Zstd.errSrcSizeWrong(), Zstd.errDstBufferNull()};
        assertArrayEquals(new long[] {0, 1, 10, 12, 14, 16, 20, 22, 30, 32, 34, 40, 42, 44, 46, 48, 60, 62, 64, 66, 70, 72, 74}, errors);
        for (Zstd.ParamSwitch value : Zstd.ParamSwitch.values()) {
            assertSame(value, Zstd.ParamSwitch.valueOf(value.name()));
        }
    }

    // ---------------------------------------------------------------- contexts

    private interface Setter {
        void set(ZstdCompressCtx ctx, int value);
    }

    /** Scenario: every parameter, with a value in range and one far out of it. */
    @Test
    void compressionParameters() {
        Setter[] setters = {ZstdCompressCtx::setWorkers, ZstdCompressCtx::setOverlapLog, ZstdCompressCtx::setJobSize,
            ZstdCompressCtx::setTargetLength, ZstdCompressCtx::setMinMatch, ZstdCompressCtx::setSearchLog, ZstdCompressCtx::setChainLog,
            ZstdCompressCtx::setHashLog, ZstdCompressCtx::setWindowLog, ZstdCompressCtx::setStrategy, ZstdCompressCtx::setLong};
        int[] good = {1, 5, 1 << 20, 100, 5, 4, 15, 15, 20, 3, 21};
        try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
            for (int i = 0; i < setters.length; i++) {
                Setter setter = setters[i];
                setter.set(ctx, good[i]);
                if (i > 3) { // zstd limits these itself
                    assertThrows(ZstdException.class, () -> setter.set(ctx, 1000), "setter " + i);
                }
            }
            ctx.setContentSize(false).setContentSize(true).setDictID(false).setDictID(true);
            ctx.setSequenceProducerFallback(false).setSequenceProducerFallback(true).setSearchForExternalRepcodes(Zstd.ParamSwitch.AUTO)
                .setValidateSequences(Zstd.ParamSwitch.ENABLE).setEnableLongDistanceMatching(Zstd.ParamSwitch.DISABLE);
            assertArrayEquals(DATA, Zstd.decompress(ctx.setWorkers(0).compress(DATA)));
            ZstdFrameProgression progression = ctx.getFrameProgression();
            assertTrue(progression.getIngested() >= progression.getConsumed());
            assertTrue(progression.getProduced() >= progression.getFlushed());
            assertEquals(0, progression.getCurrentJobID());
            assertEquals(0, progression.getNbActiveWorkers());
            ctx.setPledgedSrcSize(100);
            assertThrows(ZstdException.class, () -> ctx.setPledgedSrcSize(-1));
        }
    }

    @Test
    void onlyDirectBuffersWhereTheyAreAsked() {
        ByteBuffer heap = ByteBuffer.allocate(ROOM);
        ByteBuffer direct = ByteBuffer.allocateDirect(ROOM);
        ByteBuffer readOnlyHeap = heap.asReadOnlyBuffer();
        byte[] array = new byte[ROOM];
        try (ZstdCompressCtx ctx = new ZstdCompressCtx(); ZstdDecompressCtx dctx = new ZstdDecompressCtx()) {
            assertThrows(IllegalArgumentException.class, () -> ctx.compressDirectByteBuffer(direct, 0, 1, heap, 0, 1));
            assertThrows(IllegalArgumentException.class, () -> ctx.compressDirectByteBuffer(heap, 0, 1, direct, 0, 1));
            assertThrows(IllegalArgumentException.class, () -> dctx.decompressDirectByteBuffer(direct, 0, 1, heap, 0, 1));
            assertThrows(IllegalArgumentException.class, () -> dctx.decompressDirectByteBuffer(heap, 0, 1, direct, 0, 1));
            assertThrows(IllegalArgumentException.class, () -> dctx.decompressByteArrayToDirectByteBuffer(heap, 0, 1, array, 0, 1));
            assertThrows(IllegalArgumentException.class, () -> dctx.decompressByteArrayToDirectByteBuffer(direct.asReadOnlyBuffer(), 0, 1, array, 0, 1));
            assertThrows(IllegalArgumentException.class, () -> dctx.decompressDirectByteBufferToByteArray(array, 0, 1, heap, 0, 1));
            assertThrows(IllegalArgumentException.class, () -> ctx.compressByteBufferStream(heap, readOnlyHeap, EndDirective.END));
            assertThrows(IllegalArgumentException.class, () -> ctx.compressByteBufferStream(readOnlyHeap, heap, EndDirective.END));
            assertThrows(IllegalArgumentException.class, () -> dctx.decompressByteBufferStream(heap, readOnlyHeap));
            assertThrows(IllegalArgumentException.class, () -> dctx.decompressByteBufferStream(readOnlyHeap, heap));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 5, Integer.MAX_VALUE})
    void rangesOutsideOfTheBuffersAreRefused(int offset) {
        byte[] array = new byte[4];
        ByteBuffer direct = ByteBuffer.allocateDirect(4);
        try (ZstdCompressCtx ctx = new ZstdCompressCtx(); ZstdDecompressCtx dctx = new ZstdDecompressCtx()) {
            assertThrows(IndexOutOfBoundsException.class, () -> ctx.compressByteArray(array, offset, 1, array, 0, 1));
            assertThrows(IndexOutOfBoundsException.class, () -> ctx.compressByteArray(array, 0, 1, array, offset, 1));
            assertThrows(IndexOutOfBoundsException.class, () -> ctx.compressByteArray(array, 0, offset, array, 0, 1));
            assertThrows(IndexOutOfBoundsException.class, () -> ctx.compressDirectByteBuffer(direct, 0, 1, direct, 0, offset));
            assertThrows(IndexOutOfBoundsException.class, () -> dctx.decompressByteArray(array, offset, 1, array, 0, 1));
            assertThrows(IndexOutOfBoundsException.class, () -> dctx.decompressDirectByteBuffer(direct, offset, 1, direct, 0, 1));
        }
    }

    @Test
    void failuresAndClosedContexts() {
        assertThrows(ZstdException.class, () -> ZstdCompressCtx.maxCompressedSize(Integer.MAX_VALUE));
        ZstdCompressCtx ctx = new ZstdCompressCtx();
        ZstdDecompressCtx dctx = new ZstdDecompressCtx();
        ByteBuffer small = ByteBuffer.allocateDirect(4);
        byte[] smallArray = new byte[4];
        byte[] compressed = ctx.compress(DATA);
        assertTooSmall(() -> ctx.compress(small, direct(DATA)));
        assertTooSmall(() -> ctx.compress(smallArray, DATA));
        assertTooSmall(() -> dctx.decompress(small, direct(compressed)));
        assertTooSmall(() -> dctx.decompress(small, compressed));
        assertTooSmall(() -> dctx.decompress(smallArray, compressed));
        assertTooSmall(() -> dctx.decompress(smallArray, direct(compressed)));
        assertThrows(ZstdException.class, () -> dctx.setLongMax(100));
        assertThrows(ZstdException.class, () -> dctx.setMagicless(true).decompress(compressed, ROOM));
        assertArrayEquals(DATA, dctx.setMagicless(false).decompress(compressed, ROOM));
        ctx.close();
        ctx.close();
        dctx.close();
        dctx.close();
        assertThrows(IllegalStateException.class, () -> ctx.compress(DATA));
        assertThrows(IllegalStateException.class, () -> dctx.decompress(compressed, ROOM));
        assertThrows(IllegalStateException.class, () -> Objects.requireCreated(0, "malloc"));
    }

    private static void assertTooSmall(Runnable action) {
        assertEquals(Zstd.errDstSizeTooSmall(), assertThrows(ZstdException.class, action::run).getErrorCode());
    }

    // ---------------------------------------------------------------- dictionaries

    /** Scenario: load, replace and remove dictionaries of both kinds. Expected: each is released when it is not used any more. */
    @Test
    void contextsReleaseTheirDictionaries() {
        ZstdDictCompress dict = new ZstdDictCompress(DICT, 3);
        ZstdDictDecompress ddict = new ZstdDictDecompress(DICT);
        try (ZstdCompressCtx ctx = new ZstdCompressCtx(); ZstdDecompressCtx dctx = new ZstdDecompressCtx()) {
            byte[] withDict = ctx.loadDict(dict).compress(DATA);
            assertThrows(IllegalStateException.class, dict::close);
            assertArrayEquals(withDict, ctx.loadDict(dict).compress(DATA));
            assertArrayEquals(DATA, dctx.loadDict(ddict).loadDict(ddict).decompress(withDict, ROOM));
            assertThrows(IllegalStateException.class, ddict::close);
            assertArrayEquals(DATA, dctx.loadDict(DICT).decompress(withDict, ROOM));
            ctx.loadDict(DICT);
            assertTrue(ctx.compress(DATA).length < Zstd.compress(DATA).length);
            ctx.loadDict(dict).loadDict((byte[]) null);
            assertEquals(Zstd.compress(DATA).length, ctx.compress(DATA).length);
            ctx.loadDict(dict).loadDict((ZstdDictCompress) null);
            assertEquals(Zstd.compress(DATA).length, ctx.compress(DATA).length);
            dctx.loadDict(ddict).loadDict((ZstdDictDecompress) null);
            assertThrows(ZstdException.class, () -> dctx.decompress(withDict, ROOM));
            dctx.loadDict(ddict).loadDict((byte[]) null);
            ctx.loadDict(dict).reset();
            ctx.reset();
            dctx.loadDict(ddict).reset();
            dctx.reset();
            dict.close();
            ddict.close();
            assertThrows(IllegalStateException.class, () -> ctx.loadDict(dict));
            assertThrows(IllegalStateException.class, () -> dctx.loadDict(ddict));
        }
    }

    @Test
    void aDictionaryCannotChangeInsideAFrame() {
        ByteBuffer out = ByteBuffer.allocateDirect(ROOM);
        try (ZstdCompressCtx ctx = new ZstdCompressCtx(); ZstdDecompressCtx dctx = new ZstdDecompressCtx();
             ZstdDictCompress dict = new ZstdDictCompress(DICT, 3); ZstdDictDecompress ddict = new ZstdDictDecompress(DICT)) {
            ctx.compressDirectByteBufferStream(out, direct(DATA), EndDirective.FLUSH);
            assertThrows(ZstdException.class, () -> ctx.loadDict(dict));
            assertThrows(ZstdException.class, () -> ctx.loadDict((ZstdDictCompress) null));
            assertThrows(ZstdException.class, () -> ctx.loadDict(DICT));
            dctx.decompressDirectByteBufferStream(ByteBuffer.allocateDirect(1), direct(Zstd.compress(DATA)));
            assertThrows(ZstdException.class, () -> dctx.loadDict(ddict));
            assertThrows(ZstdException.class, () -> dctx.loadDict((ZstdDictDecompress) null));
            assertThrows(ZstdException.class, () -> dctx.loadDict(DICT));
        } // neither is in use
    }

    /** Scenario: every constructor of the dictionaries, from arrays and direct buffers, copied and by reference. */
    @Test
    void waysToMakeADictionary() {
        byte[] at5 = join(new byte[5], DICT);
        ByteBuffer direct = direct(DICT);
        ZstdDictCompress[] dicts = {new ZstdDictCompress(DICT, 3), new ZstdDictCompress(DICT, 3, ZstdDictContentType.RAW_CONTENT),
            new ZstdDictCompress(at5, 5, DICT.length, 3), new ZstdDictCompress(direct, 3), new ZstdDictCompress(direct, 3, true)};
        ZstdDictDecompress[] ddicts = {new ZstdDictDecompress(DICT), new ZstdDictDecompress(DICT, ZstdDictContentType.RAW_CONTENT),
            new ZstdDictDecompress(at5, 5, DICT.length), new ZstdDictDecompress(direct), new ZstdDictDecompress(direct, true)};
        for (int i = 0; i < dicts.length; i++) {
            assertArrayEquals(DATA, Zstd.decompress(Zstd.compress(DATA, dicts[i]), ddicts[i], ROOM));
            assertSame(i == 4 ? direct : null, dicts[i].getByReferenceBuffer());
            assertSame(i == 4 ? direct : null, ddicts[i].getByReferenceBuffer());
            dicts[i].close();
            ddicts[i].close();
            dicts[i].close();
            assertNull(dicts[i].getByReferenceBuffer());
            assertNull(ddicts[i].getByReferenceBuffer());
        }
        // Not a dictionary of zstd, which this type asks for.
        assertThrows(IllegalStateException.class, () -> new ZstdDictCompress(DICT, 3, ZstdDictContentType.FULL_DICT));
        assertThrows(IllegalStateException.class, () -> new ZstdDictDecompress(DICT, ZstdDictContentType.FULL_DICT));
        assertThrows(IllegalStateException.class, () -> new ZstdDictCompress(direct, 3, false, ZstdDictContentType.FULL_DICT));
        assertThrows(IllegalStateException.class, () -> new ZstdDictDecompress(direct, false, ZstdDictContentType.FULL_DICT));
    }

    @Test
    void dictionariesCheckTheirArguments() {
        for (int[] range : new int[][] {{-1, 1}, {0, -1}, {0, DICT.length + 1}, {DICT.length + 1, 0}, {1, DICT.length}}) {
            assertThrows(IllegalArgumentException.class, () -> new ZstdDictCompress(DICT, range[0], range[1], 3));
            assertThrows(IllegalArgumentException.class, () -> new ZstdDictDecompress(DICT, range[0], range[1]));
        }
        ByteBuffer empty = ByteBuffer.allocateDirect(0);
        assertThrows(IllegalArgumentException.class, () -> new ZstdDictCompress(ByteBuffer.wrap(DICT), 3));
        assertThrows(IllegalArgumentException.class, () -> new ZstdDictDecompress(ByteBuffer.wrap(DICT)));
        assertThrows(IllegalArgumentException.class, () -> new ZstdDictCompress(empty, 3));
        assertThrows(IllegalArgumentException.class, () -> new ZstdDictDecompress(empty));
    }

    @Test
    void theLockOfADictionaryHasLimits() throws Exception {
        ZstdDictDecompress dict = new ZstdDictDecompress(DICT);
        assertThrows(IllegalStateException.class, dict::releaseSharedLock);
        Field lock = AutoCloseBase.class.getDeclaredField("sharedLock");
        lock.setAccessible(true);
        lock.setInt(dict, Integer.MAX_VALUE);
        assertThrows(IllegalStateException.class, dict::acquireSharedLock);
        lock.setInt(dict, 0);
        dict.close();
        assertThrows(IllegalStateException.class, dict::releaseSharedLock);
    }

    // ---------------------------------------------------------------- buffer pools

    @Test
    void theRecyclingPoolDropsWhatItCannotUse() throws Exception {
        BufferPool pool = RecyclingBufferPool.INSTANCE;
        assertThrows(RuntimeException.class, () -> pool.get(1 << 30));
        Field field = RecyclingBufferPool.class.getDeclaredField("pool");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Collection<SoftReference<ByteBuffer>> buffers = (Collection<SoftReference<ByteBuffer>>) field.get(pool);
        buffers.clear();
        pool.release(ByteBuffer.allocate(10));
        assertTrue(buffers.isEmpty(), "too small to be used again");
        SoftReference<ByteBuffer> collected = new SoftReference<>(ByteBuffer.allocate(1));
        collected.clear();
        buffers.add(collected);
        ByteBuffer buffer = pool.get(1000);
        assertTrue(buffer.capacity() >= 1000);
        pool.release(buffer);
        assertSame(buffer, pool.get(1000));
    }

    @Test
    void aWholeFrameCanBeCompressedInMemoryThatIsNotCompressible() throws IOException {
        byte[] data = random(300_000, 21);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.write(Zstd.compress(data));
        assertTrue(bytes.size() > data.length);
        assertArrayEquals(data, Zstd.decompress(bytes.toByteArray()));
    }
}
