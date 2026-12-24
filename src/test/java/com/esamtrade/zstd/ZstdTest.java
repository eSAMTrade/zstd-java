package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static com.esamtrade.zstd.CodecFixtures.FRAME_START;
import static com.esamtrade.zstd.CodecFixtures.ROOM;
import static com.esamtrade.zstd.CodecFixtures.SHORT_JSON;
import static com.esamtrade.zstd.CodecFixtures.SMALL_DICT;
import static com.esamtrade.zstd.CodecFixtures.SMALL_JSON;
import static com.esamtrade.zstd.CodecFixtures.bytes;
import static com.esamtrade.zstd.CodecFixtures.direct;
import static com.esamtrade.zstd.SeekableFiles.join;
import static com.esamtrade.zstd.SeekableFiles.json;
import static com.esamtrade.zstd.SeekableFiles.random;
import static com.esamtrade.zstd.SettingsFixtures.compress;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** The one-shot and the static methods of {@link Zstd}. */
class ZstdTest {

    private static final int MOST_CALLS = 30;

    /** Scenario: all methods that compress and decompress arrays, with offsets where they take them. */
    @Test
    @SuppressWarnings("deprecation")
    void arrays() {
        byte[] src = join(new byte[7], SMALL_JSON);
        byte[] dst = new byte[ROOM];
        byte[] out = new byte[SMALL_JSON.length];
        assertNotNull(new Zstd());

        int size = (int) Zstd.compress(dst, SMALL_JSON, 3);
        assertArrayEquals(SMALL_JSON, Zstd.decompress(java.util.Arrays.copyOf(dst, size)));
        assertEquals(SMALL_JSON.length, Zstd.decompress(out, java.util.Arrays.copyOf(dst, size)));
        assertArrayEquals(SMALL_JSON, out);
        int withoutChecksum = (int) Zstd.compress(dst, SMALL_JSON, 3, false);
        assertEquals(size - 4, withoutChecksum);

        assertEquals(size - 4, Zstd.compressByteArray(dst, 5, ROOM - 5, src, 7, SMALL_JSON.length, 3, false));
        assertEquals(size, Zstd.compressByteArray(dst, 5, ROOM - 5, src, 7, SMALL_JSON.length, 3));
        assertEquals(SMALL_JSON.length, Zstd.decompressByteArray(out, 0, out.length, dst, 5, size));
        assertArrayEquals(SMALL_JSON, out);
        assertArrayEquals(SMALL_JSON, Zstd.decompressFrame(dst, 5));
        assertArrayEquals(SMALL_JSON, Zstd.decompressFrame(Zstd.compress(SMALL_JSON)));
        assertArrayEquals(SMALL_JSON, Zstd.decompressFrame(dst, 5, size, SMALL_JSON.length));
        assertThrows(ZstdException.class, () -> Zstd.decompressFrame(dst, 5, size, -1));
        assertArrayEquals(SMALL_JSON, Zstd.decompress(Zstd.compress(SMALL_JSON), ROOM));

        // With a dictionary as bytes, then loaded once.
        int withDict = (int) Zstd.compressUsingDict(dst, 0, src, 7, SMALL_DICT, 3);
        assertTrue(withDict < size);
        assertEquals(withDict, Zstd.compressUsingDict(dst, 0, src, 7, SMALL_JSON.length, SMALL_DICT, 3));
        assertEquals(SMALL_JSON.length, Zstd.decompressUsingDict(out, 0, dst, 0, withDict, SMALL_DICT));
        assertEquals(withDict, Zstd.compressUsingDict(dst, SMALL_JSON, SMALL_DICT, 3));
        assertEquals(withDict, Zstd.compress(dst, SMALL_JSON, SMALL_DICT, 3));
        byte[] compressed = Zstd.compressUsingDict(SMALL_JSON, SMALL_DICT, 3);
        assertEquals(SMALL_JSON.length, Zstd.decompress(out, compressed, SMALL_DICT));
        assertEquals(SMALL_JSON.length, Zstd.decompressUsingDict(out, compressed, SMALL_DICT));
        assertArrayEquals(SMALL_JSON, Zstd.decompress(compressed, SMALL_DICT, SMALL_JSON.length));
        try (ZstdDictCompress dict = new ZstdDictCompress(SMALL_DICT, 3); ZstdDictDecompress ddict = new ZstdDictDecompress(SMALL_DICT)) {
            int fast = (int) Zstd.compressFastDict(dst, 0, src, 7, dict);
            assertEquals(fast, Zstd.compressFastDict(dst, 0, src, 7, SMALL_JSON.length, dict));
            assertEquals(SMALL_JSON.length, Zstd.decompressFastDict(out, 0, dst, 0, fast, ddict));
            assertArrayEquals(SMALL_JSON, out);
            assertEquals(fast, Zstd.compress(dst, SMALL_JSON, dict));
            assertArrayEquals(SMALL_JSON, Zstd.decompress(Zstd.compress(SMALL_JSON, dict), ddict, SMALL_JSON.length));
        }
    }

    /** Scenario: all methods that compress and decompress direct buffers. */
    @Test
    void directBuffers() {
        ByteBuffer src = direct(SMALL_JSON);
        ByteBuffer dst = ByteBuffer.allocateDirect(ROOM);
        ByteBuffer out = ByteBuffer.allocateDirect(SMALL_JSON.length);
        byte[] outArray = new byte[SMALL_JSON.length];

        int size = (int) Zstd.compressDirectByteBuffer(dst, 0, ROOM, src, 0, SMALL_JSON.length, 3);
        assertEquals(size - 4, Zstd.compressDirectByteBuffer(dst, 0, ROOM, src, 0, SMALL_JSON.length, 3, false));
        assertEquals(size, Zstd.compressDirectByteBuffer(dst, 0, ROOM, src, 0, SMALL_JSON.length, 3, true));
        assertEquals(SMALL_JSON.length, Zstd.decompressDirectByteBuffer(out, 0, SMALL_JSON.length, dst, 0, size));
        assertArrayEquals(SMALL_JSON, bytes(out));
        assertEquals(size, Zstd.findDirectByteBufferFrameCompressedSize(direct(Zstd.compress(SMALL_JSON)), 0, size));

        assertEquals(size, Zstd.compress(dst.duplicate(), src.duplicate()));
        assertEquals(size, Zstd.compress(dst.duplicate(), src.duplicate(), 3));
        assertEquals(size - 4, Zstd.compress(dst.duplicate(), src.duplicate(), 3, false));
        ByteBuffer compressed = Zstd.compress(src.duplicate(), 3);
        assertEquals(size, compressed.remaining());
        assertEquals(SMALL_JSON.length, Zstd.getFrameContentSize(compressed));
        assertEquals(SMALL_JSON.length, Zstd.getDirectByteBufferFrameContentSize(compressed, 0, size));
        assertEquals(size, Zstd.findFrameCompressedSize(compressed));
        assertEquals(SMALL_JSON.length, Zstd.decompress(out.duplicate(), compressed.duplicate()));
        assertEquals(SMALL_JSON.length, Zstd.decompress(out.duplicate(), bytes(compressed)));
        assertEquals(SMALL_JSON.length, Zstd.decompress(outArray, compressed.duplicate()));
        assertArrayEquals(SMALL_JSON, outArray);

        int withDict = (int) Zstd.compressDirectByteBufferUsingDict(dst, 0, ROOM, src, 0, SMALL_JSON.length, SMALL_DICT, 3);
        assertEquals(SMALL_JSON.length, Zstd.decompressDirectByteBufferUsingDict(out, 0, SMALL_JSON.length, dst, 0, withDict, SMALL_DICT));
        assertEquals(withDict, Zstd.compress(dst.duplicate(), src.duplicate(), SMALL_DICT, 3));
        ByteBuffer usingDict = Zstd.compress(src.duplicate(), SMALL_DICT, 3);
        assertEquals(withDict, usingDict.remaining());
        assertEquals(SMALL_JSON.length, Zstd.decompress(out.duplicate(), usingDict.duplicate(), SMALL_DICT));
        assertArrayEquals(SMALL_JSON, bytes(Zstd.decompress(usingDict, SMALL_DICT, ROOM)));
        try (ZstdDictCompress dict = new ZstdDictCompress(SMALL_DICT, 3); ZstdDictDecompress ddict = new ZstdDictDecompress(SMALL_DICT)) {
            int fast = (int) Zstd.compressDirectByteBufferFastDict(dst, 0, ROOM, src, 0, SMALL_JSON.length, dict);
            assertEquals(SMALL_JSON.length, Zstd.decompressDirectByteBufferFastDict(out, 0, SMALL_JSON.length, dst, 0, fast, ddict));
            assertEquals(fast, Zstd.compress(dst.duplicate(), src.duplicate(), dict));
            ByteBuffer fastCompressed = Zstd.compress(src.duplicate(), dict);
            assertEquals(SMALL_JSON.length, Zstd.decompress(out.duplicate(), fastCompressed.duplicate(), ddict));
            assertArrayEquals(SMALL_JSON, bytes(Zstd.decompress(fastCompressed, ddict, ROOM)));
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
        byte[] frame = Zstd.compress(SMALL_JSON);
        byte[] at5 = join(new byte[5], frame);
        assertEquals(frame.length, Zstd.findFrameCompressedSize(at5, 5));
        assertEquals(frame.length, Zstd.findFrameCompressedSize(frame));
        assertEquals(SMALL_JSON.length, Zstd.getFrameContentSize(at5, 5));
        assertEquals(SMALL_JSON.length, Zstd.getFrameContentSize(frame));
        assertEquals(SMALL_JSON.length, Zstd.decompressedSize(at5, 5));
        assertEquals(SMALL_JSON.length, Zstd.decompressedSize(frame));
        assertEquals(SMALL_JSON.length, Zstd.decompressedDirectByteBufferSize(direct(at5), 5, frame.length));
        assertThrows(ZstdException.class, () -> Zstd.findFrameCompressedSize(SMALL_JSON));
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
        byte[] frame = Zstd.compress(SMALL_JSON);
        ByteBuffer direct = direct(frame);
        for (int[] range : new int[][] {{-1, 1}, {0, -1}, {1, frame.length}, {frame.length + 1, 0}, {Integer.MAX_VALUE, 1}}) {
            assertAllAre(-Zstd.errGeneric(), direct, range[0], range[1]);
        }
        assertAllAre(-Zstd.errGeneric(), null, 0, 0);
        assertAllAre(-Zstd.errGeneric(), ByteBuffer.wrap(frame), 0, frame.length);
        assertEquals(SMALL_JSON.length, Zstd.getDirectByteBufferFrameContentSize(direct, 0, frame.length));
        assertEquals(0, Zstd.decompressedDirectByteBufferSize(direct(SMALL_JSON), 0, SMALL_JSON.length));
        assertEquals(0, Zstd.decompressedSize(SMALL_JSON));

        assertEquals(0, Zstd.getDictIdFromFrame(null));
        assertEquals(0, Zstd.getDictIdFromDict((byte[]) null));
    }

    /** Headers made by hand: no real frame claims that much. */
    @Test
    void framesThatClaimTooMuchAreRefused() {
        byte[] huge = frameHeader(1L << 40);
        assertEquals(1L << 40, Zstd.getFrameContentSize(huge));
        ZstdException e = assertThrows(ZstdException.class, () -> Zstd.decompress(huge));
        assertTrue(e.getMessage().contains(String.valueOf(1L << 40)), e.getMessage());
        assertThrows(ZstdException.class, () -> Zstd.decompressFrame(huge));
        // Each is allowed, but not both.
        byte[] half = frameHeader(400L << 20);
        assertThrows(ZstdException.class, () -> Zstd.decompress(join(half, half)));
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

    @Test
    void aWholeFrameCanBeCompressedInMemoryThatIsNotCompressible() throws IOException {
        byte[] data = random(300_000, 21);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.write(Zstd.compress(data));
        assertTrue(bytes.size() > data.length);
        assertArrayEquals(data, Zstd.decompress(bytes.toByteArray()));
    }

    /** It was written to anyway; a read-only mapping of a file crashed the JVM. */
    @Test
    void aReadOnlyDirectDestinationIsRefused() {
        ByteBuffer memory = ByteBuffer.allocateDirect(5000);
        ByteBuffer readOnly = memory.asReadOnlyBuffer();
        ByteBuffer data = direct(SHORT_JSON);
        ByteBuffer compressed = direct(Zstd.compress(SHORT_JSON));

        assertThrows(IllegalArgumentException.class, () -> Zstd.compress(readOnly, data));
        assertThrows(IllegalArgumentException.class, () -> Zstd.decompress(readOnly, compressed));
        assertThrows(IllegalArgumentException.class, () -> Zstd.decompress(readOnly, Zstd.compress(SHORT_JSON)));
        assertThrows(IllegalArgumentException.class, () -> Zstd.trainFromBufferDirect(memory, new int[20], readOnly, false));
        assertEquals(ByteBuffer.allocateDirect(5000), memory);
    }

    /** The limit stayed at the size asked for, so zeros followed the data. */
    @Test
    void aDecompressedBufferEndsWhereTheDataEnds() {
        ByteBuffer result = Zstd.decompress(direct(Zstd.compress(SHORT_JSON)), 5000);
        assertArrayEquals(SHORT_JSON, bytes(result));
    }

    @Test
    void theDictIdOfAFrameNeedsADirectBuffer() {
        assertThrows(NullPointerException.class, () -> Zstd.getDictIdFromFrameBuffer(null)); // crashed the JVM
        assertThrows(IllegalArgumentException.class, () -> Zstd.getDictIdFromFrameBuffer(ByteBuffer.wrap(SHORT_JSON)));
        assertEquals(0, Zstd.getDictIdFromFrameBuffer(direct(Zstd.compress(SHORT_JSON))));
    }

    @Test
    void aFrameOfUnknownSizeIsAnErrorWithACodeOfZstd() throws IOException {
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        try (ZstdOutputStream out = new ZstdOutputStream(stream)) {
            out.write(SHORT_JSON);
        }
        byte[] unknown = stream.toByteArray();

        assertEquals(Zstd.errGeneric(), assertThrows(ZstdException.class, () -> Zstd.decompress(unknown)).getErrorCode());
        assertEquals(Zstd.errGeneric(), assertThrows(ZstdException.class, () -> Zstd.decompressFrame(unknown)).getErrorCode());
    }

    /** The deprecated methods promise 0 for an unknown size, but gave -1 or -2; without magic an error was "unknown". */
    @Test
    @SuppressWarnings("deprecation")
    void sizesThatAreNotKnown() throws IOException {
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        try (ZstdOutputStream out = new ZstdOutputStream(stream)) {
            out.write(SHORT_JSON);
        }
        byte[] unknown = stream.toByteArray();
        byte[] garbage = random(100, 1);
        assertEquals(0, Zstd.decompressedSize(unknown));
        assertEquals(0, Zstd.decompressedSize(garbage));
        assertEquals(0, Zstd.decompressedSize(direct(unknown)));
        assertEquals(0, Zstd.decompressedSize(direct(garbage)));
        assertEquals(-1, Zstd.getFrameContentSize(unknown));
        assertEquals(-2, Zstd.getFrameContentSize(garbage));
        assertEquals(-1, Zstd.getFrameContentSize(direct(unknown)));
        assertEquals(-2, Zstd.getFrameContentSize(direct(garbage)));
        assertEquals(-2, Zstd.getFrameContentSize(new byte[] {(byte) 0xFF}, 0, 1, true));
        assertEquals(-2, Zstd.getDirectByteBufferFrameContentSize(direct(new byte[] {(byte) 0xFF}), 0, 1, true));
        assertEquals(SHORT_JSON.length, Zstd.decompressedSize(Zstd.compress(SHORT_JSON)));
    }

    /** They gave -1, which says that the size is not known, or the error code of a wrong argument. */
    @Test
    @SuppressWarnings("deprecation")
    void theSizesOfAFrameNeedADirectBuffer() {
        ByteBuffer heap = ByteBuffer.wrap(Zstd.compress(SHORT_JSON));
        assertThrows(IllegalArgumentException.class, () -> Zstd.getFrameContentSize(heap));
        assertThrows(IllegalArgumentException.class, () -> Zstd.decompressedSize(heap));
        assertThrows(IllegalArgumentException.class, () -> Zstd.findFrameCompressedSize(heap));
        ByteBuffer direct = direct(bytes(heap));
        assertEquals(SHORT_JSON.length, Zstd.getFrameContentSize(direct));
        assertEquals(SHORT_JSON.length, Zstd.decompressedSize(direct));
        assertEquals(heap.remaining(), Zstd.findFrameCompressedSize(direct));
    }

    /** An empty mapping has the address 0, which was taken for an error. */
    @Test
    void anEmptyMappedFileCanBeCompressed(@TempDir Path dir) throws IOException {
        Path file = Files.createFile(dir.resolve("empty"));
        try (FileChannel channel = FileChannel.open(file)) {
            ByteBuffer empty = channel.map(FileChannel.MapMode.READ_ONLY, 0, 0);

            ByteBuffer compressed = Zstd.compress(empty, 3);

            assertEquals(0, Zstd.decompress(compressed, 0).remaining());
        }
    }

    /**
     * On JDK 22+ the JVM could not stop the thread that compresses, so every GC, for example, made all the threads
     * wait until it was done: 13 seconds for 24 MiB.
     */
    @Test
    @Timeout(120)
    void otherThreadsRunDuringALongCompression() throws Exception {
        byte[] data = json(300_000);
        Zstd.compress(SHORT_JSON); // loads the classes, so that native code is all that takes long
        assertOthersRun(() -> Zstd.compress(data, 19));
        assertOthersRun(() -> new ZstdDictCompress(data, 19).close());
        assertOthersRun(() -> {
            try (ZstdOutputStream out = new ZstdOutputStream(new ByteArrayOutputStream(), 19)) {
                out.write(data);
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        });
        assertOthersRun(() -> {
            try (ZstdCompressCtx ctx = new ZstdCompressCtx(19)) {
                ctx.compressByteBufferStream(ByteBuffer.allocate(data.length), ByteBuffer.wrap(data), EndDirective.END);
            }
        });
    }

    /** The same for calls that only read an array, but a large one. Each test keeps only one: the heap of a test process is 512 MiB. */
    @Test
    @Timeout(120)
    void otherThreadsRunDuringALongSearchForTheEndOfAFrame() throws Exception {
        byte[] blocks = manyEmptyBlocks();
        Zstd.compress(SHORT_JSON);
        assertOthersRun(() -> assertThrows(ZstdException.class, () -> Zstd.findFrameCompressedSize(blocks)));
    }

    @Test
    @Timeout(120)
    void otherThreadsRunWhileALargeDictionaryIsLoadedForCompression() throws Exception {
        ZstdCompressOptions options = ZstdCompressOptions.builder().dict(manyEmptyBlocks(), ZstdDictContentType.RAW_CONTENT).build();
        assertOthersRun(() -> new ZstdCompressCtx(options).close());
    }

    @Test
    @Timeout(120)
    void otherThreadsRunWhileALargeDictionaryIsLoadedForDecompression() throws Exception {
        ZstdDecompressOptions options = ZstdDecompressOptions.builder().dict(manyEmptyBlocks(), ZstdDictContentType.RAW_CONTENT).build();
        assertOthersRun(() -> new ZstdDecompressCtx(options).close());
        assertOthersRun(() -> {
            try {
                new ZstdInputStream(new ByteArrayInputStream(SHORT_JSON), options).close();
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        });
    }

    /** The start of a frame of 150 MB: its blocks are empty, of 3 bytes, and none is the last. */
    private static byte[] manyEmptyBlocks() {
        return Arrays.copyOf(FRAME_START, 150_000_000);
    }

    /**
     * Another thread can stop the one that makes the call, as a GC has to, in the middle of the call: after its first quarter
     * and before its last one. If the JVM cannot stop it, that waits for the end of the call, however long the call takes.
     */
    private static void assertOthersRun(Runnable work) throws Exception {
        StringBuilder results = new StringBuilder();
        int stopped = 0;
        for (int calls = 1; calls <= MOST_CALLS; calls++) {
            long[] times = new long[2];
            CountDownLatch started = new CountDownLatch(1);
            FutureTask<Void> call = new FutureTask<>(() -> {
                times[0] = System.nanoTime();
                started.countDown();
                work.run();
                times[1] = System.nanoTime();
            }, null);
            Thread thread = new Thread(call);
            thread.start();
            assertTrue(started.await(30, TimeUnit.SECONDS));
            List<long[]> stops = new ArrayList<>();
            while (!call.isDone()) {
                long before = System.nanoTime();
                thread.getStackTrace();
                stops.add(new long[] {before, System.nanoTime()});
            }
            call.get(30, TimeUnit.SECONDS);
            thread.join(TimeUnit.SECONDS.toMillis(30));
            assertFalse(thread.isAlive());
            long quarter = (times[1] - times[0]) / 4;
            int inTheMiddle = 0;
            long longest = 0;
            for (long[] stop : stops) {
                inTheMiddle += stop[0] - times[0] > quarter && times[1] - stop[1] > quarter ? 1 : 0;
                longest = Math.max(longest, stop[1] - stop[0]);
            }
            stopped += inTheMiddle > 0 ? 1 : 0;
            // On a busy machine the threads also wait for each other, so it does not have to be every call.
            if (stopped >= 3 && stopped * 3 >= calls) {
                return;
            }
            if (calls <= 10) {
                results.append(String.format("%n  call of %d us: %d stops, %d in the middle, the longest %d us",
                    4 * quarter / 1000, stops.size(), inTheMiddle, longest / 1000));
            }
        }
        // Gradle shows neither the message of a failed test nor what it prints, but it does show what the process itself writes.
        String message = "The others could stop only " + stopped + " calls:" + results;
        new PrintStream(new FileOutputStream(FileDescriptor.out), true).println(message);
        fail(message);
    }

    @SuppressWarnings("deprecation")
    private static void assertAllAre(long expected, ByteBuffer frame, int position, int size) {
        assertEquals(expected, Zstd.findDirectByteBufferFrameCompressedSize(frame, position, size));
        assertEquals(expected, Zstd.getDirectByteBufferFrameContentSize(frame, position, size));
        assertEquals(expected, Zstd.decompressedDirectByteBufferSize(frame, position, size));
    }

    private static byte[] frameHeader(long contentSize) {
        ByteBuffer b = ByteBuffer.allocate(4 + 1 + 1 + 8 + 3).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.putInt(Zstd.magicNumber()).put((byte) 0xC0).put((byte) 0).putLong(contentSize); // 8 bytes of size, a small window
        b.put((byte) 1).put((byte) 0).put((byte) 0); // the last block, empty
        return b.array();
    }
}
