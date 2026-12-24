package com.esamtrade.zstd;

import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static com.esamtrade.zstd.CodecFixtures.ROOM;
import static com.esamtrade.zstd.CodecFixtures.SHORT_JSON;
import static com.esamtrade.zstd.CodecFixtures.SMALL_DICT;
import static com.esamtrade.zstd.CodecFixtures.SMALL_JSON;
import static com.esamtrade.zstd.CodecFixtures.direct;
import static com.esamtrade.zstd.SeekableFiles.join;
import static com.esamtrade.zstd.SeekableFiles.random;
import static com.esamtrade.zstd.SettingsFixtures.BIG_ROOM;
import static com.esamtrade.zstd.SettingsFixtures.FakeProducer;
import static com.esamtrade.zstd.SettingsFixtures.SAMPLE;
import static com.esamtrade.zstd.SettingsFixtures.compress;
import static com.esamtrade.zstd.SettingsFixtures.flipped;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ZstdCompressCtxTest {

    @Test
    void aCompressionContextCompressesAnArrayIntoAnArray() {
        byte[] dst = new byte[(int) Zstd.compressBound(SMALL_JSON.length)];

        try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
            int size = ctx.compress(dst, SMALL_JSON);

            assertArrayEquals(SMALL_JSON, Zstd.decompress(Arrays.copyOf(dst, size), SMALL_JSON.length));
        }
    }

    /** Scenario: every parameter at once, the frame progression and the promised size. */
    @Test
    void compressionParameters() {
        ZstdCompressOptions options = ZstdCompressOptions.builder().workers(0).overlapLog(5).jobSize(1 << 20).targetLength(100).minMatch(5)
            .searchLog(4).chainLog(15).hashLog(15).windowLog(20).strategy(3).longDistance(21).contentSize(true).dictID(true)
            .sequenceProducerFallback(true).searchForExternalRepcodes(Zstd.ParamSwitch.AUTO).validateSequences(Zstd.ParamSwitch.ENABLE)
            .longDistanceMatching(Zstd.ParamSwitch.DISABLE).build();
        try (ZstdCompressCtx ctx = new ZstdCompressCtx(options)) {
            assertArrayEquals(SMALL_JSON, Zstd.decompress(ctx.compress(SMALL_JSON)));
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
        try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
            assertThrows(IllegalArgumentException.class, () -> ctx.compressDirectByteBuffer(direct, 0, 1, heap, 0, 1));
            assertThrows(IllegalArgumentException.class, () -> ctx.compressDirectByteBuffer(heap, 0, 1, direct, 0, 1));
            assertThrows(IllegalArgumentException.class, () -> ctx.compressByteBufferStream(heap, readOnlyHeap, EndDirective.END));
            assertThrows(IllegalArgumentException.class, () -> ctx.compressByteBufferStream(readOnlyHeap, heap, EndDirective.END));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 5, Integer.MAX_VALUE})
    void rangesOutsideOfTheBuffersAreRefused(int offset) {
        byte[] array = new byte[4];
        ByteBuffer direct = ByteBuffer.allocateDirect(4);
        try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
            assertThrows(IndexOutOfBoundsException.class, () -> ctx.compressByteArray(array, offset, 1, array, 0, 1));
            assertThrows(IndexOutOfBoundsException.class, () -> ctx.compressByteArray(array, 0, 1, array, offset, 1));
            assertThrows(IndexOutOfBoundsException.class, () -> ctx.compressByteArray(array, 0, offset, array, 0, 1));
            assertThrows(IndexOutOfBoundsException.class, () -> ctx.compressDirectByteBuffer(direct, 0, 1, direct, 0, offset));
        }
    }

    @Test
    void aSizeTooLargeHasNoBound() {
        assertThrows(ZstdException.class, () -> ZstdCompressCtx.getMaxCompressedSize(Integer.MAX_VALUE));
    }

    @Test
    void aDestinationThatIsTooSmallIsAnError() {
        ByteBuffer small = ByteBuffer.allocateDirect(4);
        byte[] smallArray = new byte[4];
        try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
            ZstdException direct = assertThrows(ZstdException.class, () -> ctx.compress(small, direct(SMALL_JSON)));
            ZstdException array = assertThrows(ZstdException.class, () -> ctx.compress(smallArray, SMALL_JSON));

            assertEquals(Zstd.errDstSizeTooSmall(), direct.getErrorCode());
            assertEquals(Zstd.errDstSizeTooSmall(), array.getErrorCode());
        }
    }

    @Test
    void aClosedContextRefusesToWork() {
        ZstdCompressCtx ctx = new ZstdCompressCtx();

        ctx.close();
        ctx.close();

        assertThrows(IllegalStateException.class, () -> ctx.compress(SMALL_JSON));
    }

    /** Expected: a prepared dictionary is released when its context is closed. */
    @Test
    void aContextReleasesItsDictionary() {
        ZstdDictCompress dict = new ZstdDictCompress(SMALL_DICT, 3);
        try (ZstdCompressCtx ctx = new ZstdCompressCtx(ZstdCompressOptions.builder().dict(dict).build())) {
            byte[] withDict = ctx.compress(SMALL_JSON);

            assertThrows(IllegalStateException.class, dict::close);
            assertArrayEquals(SMALL_JSON, Zstd.decompress(withDict, SMALL_DICT, ROOM));
        }
        dict.close();
    }

    @Test
    void aDictionaryOfBytesMakesTheFrameSmaller() {
        try (ZstdCompressCtx ctx = new ZstdCompressCtx(ZstdCompressOptions.builder().dict(SMALL_DICT).build())) {
            assertTrue(ctx.compress(SMALL_JSON).length < Zstd.compress(SMALL_JSON).length);
        }
    }

    @Test
    void theLevelConstructorOfAContextIsTheLevelOption() {
        try (ZstdCompressCtx ctx = new ZstdCompressCtx(19)) {
            assertArrayEquals(compress(ZstdCompressOptions.builder().level(19).build(), SMALL_JSON), ctx.compress(SMALL_JSON));
        }
    }

    /** By reflection: before Java 22 no Java code can be the function of a sequence producer. CompressionNativeTest does it really. */
    @Test
    void aContextThatIsWorkingRefusesEveryCall() throws ReflectiveOperationException {
        Field busy = ZstdCompressCtx.class.getDeclaredField("busy");
        busy.setAccessible(true);
        try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
            busy.setBoolean(ctx, true);
            assertThrows(IllegalStateException.class, ctx::close);
            assertThrows(IllegalStateException.class, ctx::reset);
            assertThrows(IllegalStateException.class, () -> ctx.compress(new byte[10]));
            busy.setBoolean(ctx, false);
        }
    }

    static Stream<Arguments> valuesOutOfBounds() {
        return Stream.of(
            badValue("minMatch", b -> b.minMatch(1000)),
            badValue("searchLog", b -> b.searchLog(1000)),
            badValue("chainLog", b -> b.chainLog(1000)),
            badValue("hashLog", b -> b.hashLog(1000)),
            badValue("windowLog too large", b -> b.windowLog(1000)),
            badValue("windowLog too small", b -> b.windowLog(1)),
            badValue("strategy", b -> b.strategy(1000)),
            badValue("longDistance", b -> b.longDistance(1000)));
    }

    @ParameterizedTest
    @MethodSource("valuesOutOfBounds")
    void aContextRefusesAValueOutOfBounds(Consumer<ZstdCompressOptions.Builder> setting) {
        ZstdCompressOptions.Builder builder = ZstdCompressOptions.builder();
        setting.accept(builder);
        ZstdCompressOptions options = builder.build();

        ZstdException e = assertThrowsExactly(ZstdException.class, () -> new ZstdCompressCtx(options));

        assertEquals(Zstd.errParameterOutOfBound(), e.getErrorCode());
    }

    @Test
    void aRefusedContextKeepsNothing() {
        FakeProducer producer = new FakeProducer();
        ZstdDictCompress dict = new ZstdDictCompress(SMALL_DICT, 3);
        ZstdCompressOptions options = ZstdCompressOptions.builder().dict(dict).sequenceProducer(producer).hashLog(1000).build();

        assertThrows(ZstdException.class, () -> new ZstdCompressCtx(options));

        dict.close();
        assertEquals(producer.created, producer.freed);
    }

    @Test
    void resetKeepsTheSequenceProducerAndItsState() {
        FakeProducer producer = new FakeProducer();
        try (ZstdCompressCtx ctx = new ZstdCompressCtx(ZstdCompressOptions.builder().sequenceProducer(producer).build())) {
            ctx.reset();

            assertEquals(1, producer.created);
            assertEquals(0, producer.freed);
        }
        assertEquals(1, producer.freed);
    }

    @Test
    void resetKeepsTheSettingsOfACompressionContext() {
        try (ZstdDictCompress dict = new ZstdDictCompress(SMALL_DICT, 19);
             ZstdCompressCtx ctx = new ZstdCompressCtx(ZstdCompressOptions.builder().magicless(true).checksum(false).dict(dict).build())) {
            byte[] before = ctx.compress(SAMPLE);

            ctx.reset();

            assertArrayEquals(before, ctx.compress(SAMPLE));
            assertThrows(IllegalStateException.class, dict::close);
        }
    }

    @Test
    void resetStartsANewFrameInACompressionContext() {
        try (ZstdCompressCtx ctx = new ZstdCompressCtx(ZstdCompressOptions.builder().magicless(true).build())) {
            ctx.compressDirectByteBufferStream(ByteBuffer.allocateDirect(BIG_ROOM), direct(SMALL_JSON), EndDirective.FLUSH);

            ctx.reset();

            ByteBuffer out = ByteBuffer.allocateDirect(BIG_ROOM);
            ctx.compressDirectByteBufferStream(out, direct(SAMPLE), EndDirective.END);
            assertArrayEquals(compress(ZstdCompressOptions.builder().magicless(true).build(), SAMPLE), flipped(out));
        }
    }

    @Test
    void aPledgedSizeIsForOneFrame() {
        try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
            ctx.setPledgedSrcSize(SAMPLE.length);

            byte[] first = frameInTwoSteps(ctx, SAMPLE);
            byte[] second = frameInTwoSteps(ctx, SAMPLE);

            assertEquals(SAMPLE.length, SettingsFixtures.FrameHeader.parse(first).contentSize);
            assertEquals(-1, SettingsFixtures.FrameHeader.parse(second).contentSize);
        }
    }

    @Test
    void resetDropsThePledgedSize() {
        try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
            ctx.setPledgedSrcSize(5);

            ctx.reset();

            assertEquals(-1, SettingsFixtures.FrameHeader.parse(frameInTwoSteps(ctx, SAMPLE)).contentSize);
        }
    }

    @Test
    void aReadOnlyDirectDestinationIsRefused() {
        ByteBuffer memory = ByteBuffer.allocateDirect(5000);
        ByteBuffer readOnly = memory.asReadOnlyBuffer();
        ByteBuffer data = direct(SHORT_JSON);
        try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
            assertThrows(IllegalArgumentException.class, () -> ctx.compressDirectByteBufferStream(readOnly, data, EndDirective.END));
        }
        assertEquals(ByteBuffer.allocateDirect(5000), memory);
    }

    @Test
    void anEmptyMappedFileCanBeStreamed(@TempDir Path dir) throws IOException {
        Path file = Files.createFile(dir.resolve("empty"));
        try (FileChannel channel = FileChannel.open(file); ZstdCompressCtx ctx = new ZstdCompressCtx()) {
            ByteBuffer empty = channel.map(FileChannel.MapMode.READ_ONLY, 0, 0);
            ByteBuffer out = ByteBuffer.allocateDirect(100);

            assertTrue(ctx.compressDirectByteBufferStream(out, empty, EndDirective.END));

            assertTrue(out.position() > 0);
        }
    }

    /** Above 27 it silently turned long distance matching off instead. */
    @Test
    void longDistanceMatchingWorksWithAnyWindow() {
        byte[] repeated = random(5 << 20, 11);
        byte[] data = join(join(repeated, random(4 << 20, 12)), repeated);
        int without = SettingsFixtures.compress(ZstdCompressOptions.builder().level(1).build(), data).length;
        for (int windowLog : new int[] {27, 28, Zstd.windowLogMax()}) {
            byte[] compressed = SettingsFixtures.compress(ZstdCompressOptions.builder().level(1).longDistance(windowLog).build(), data);
            assertTrue(compressed.length < without - (4 << 20), windowLog + ": " + compressed.length + " and " + without);
            try (ZstdDecompressCtx ctx = new ZstdDecompressCtx(ZstdDecompressOptions.builder().windowLogMax(windowLog).build())) {
                assertArrayEquals(data, ctx.decompress(compressed, data.length));
            }
        }
        ZstdCompressOptions tooLarge = ZstdCompressOptions.builder().longDistance(Zstd.windowLogMax() + 1).build();
        assertThrows(ZstdException.class, () -> new ZstdCompressCtx(tooLarge));
        assertEquals(without, SettingsFixtures.compress(ZstdCompressOptions.builder().level(1).longDistance(0).build(), data).length);
    }

    /** A failed compression left the context inside a frame, so that it could not be used as before. */
    @Test
    void theContextCanBeUsedAfterAFailedCompression() {
        try (ZstdCompressCtx ctx = new ZstdCompressCtx(ZstdCompressOptions.builder().workers(1).build())) {
            byte[] small = new byte[20];
            assertThrows(ZstdException.class, () -> ctx.compress(small, SHORT_JSON));
            byte[] compressed = ctx.compress(SHORT_JSON);
            assertArrayEquals(SHORT_JSON, Zstd.decompress(compressed));
            assertThrows(ZstdException.class, () -> ctx.compress(ByteBuffer.allocateDirect(20), direct(SHORT_JSON)));
            assertArrayEquals(compressed, ctx.compress(SHORT_JSON));
        }
    }

    /** The context took it for the start of a frame. Only between frames can a size be promised. */
    @Test
    void aCallWithWrongBuffersStartsNoFrame() {
        ByteBuffer heap = ByteBuffer.allocate(100);
        ByteBuffer direct = ByteBuffer.allocateDirect(100);
        try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
            ZstdException e = assertThrows(ZstdException.class, () -> ctx.compressDirectByteBufferStream(heap, direct, EndDirective.END));
            assertEquals(Zstd.errDstSizeTooSmall(), e.getErrorCode());
            ctx.setPledgedSrcSize(5);
            e = assertThrows(ZstdException.class, () -> ctx.compressDirectByteBufferStream(direct, heap, EndDirective.END));
            assertEquals(Zstd.errSrcSizeWrong(), e.getErrorCode());
            ctx.setPledgedSrcSize(5);
        }
    }

    @Test
    void aProducerWhoseStateCannotBeCreatedHasNothingToFree() {
        FakeProducer producer = new FakeProducer();
        producer.createError = new UnsatisfiedLinkError("no library");
        ZstdCompressOptions options = ZstdCompressOptions.builder().sequenceProducer(producer).build();

        Error e = assertThrows(Error.class, () -> new ZstdCompressCtx(options));

        assertSame(producer.createError, e);
        assertEquals(0, producer.freed);
    }

    @Test
    void theStateOfAProducerWithoutAFunctionIsFreed() {
        FakeProducer producer = new FakeProducer();
        producer.functionError = new IllegalStateException("no function");
        ZstdCompressOptions options = ZstdCompressOptions.builder().sequenceProducer(producer).build();

        RuntimeException e = assertThrows(RuntimeException.class, () -> new ZstdCompressCtx(options));

        assertSame(producer.functionError, e);
        assertEquals(producer.created, producer.freed);
    }

    @Test
    void theStateOfAProducerIsFreedWithItsContext() {
        FakeProducer producer = new FakeProducer();
        ZstdCompressOptions options = ZstdCompressOptions.builder().sequenceProducer(producer).build();

        try (ZstdCompressCtx ctx = new ZstdCompressCtx(options)) {
            assertEquals(1, producer.created - producer.freed);
        }

        assertEquals(producer.created, producer.freed);
    }

    private static byte[] frameInTwoSteps(ZstdCompressCtx ctx, byte[] data) {
        ByteBuffer out = ByteBuffer.allocateDirect(BIG_ROOM);
        ByteBuffer in = direct(data);
        ((Buffer) in).limit(data.length / 2);
        ctx.compressDirectByteBufferStream(out, in, EndDirective.FLUSH);
        ((Buffer) in).limit(data.length);
        ctx.compressDirectByteBufferStream(out, in, EndDirective.END);
        return flipped(out);
    }

    private static Arguments badValue(String name, Consumer<ZstdCompressOptions.Builder> setting) {
        return Arguments.of(Named.of(name, setting));
    }
}
