package com.esamtrade.zstd;

import com.esamtrade.zstd.CodecFixtures.CompressorMaker;
import com.esamtrade.zstd.CodecFixtures.CountingPool;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static com.esamtrade.zstd.CodecFixtures.SMALL_DICT;
import static com.esamtrade.zstd.CodecFixtures.bytes;
import static com.esamtrade.zstd.CodecFixtures.checked;
import static com.esamtrade.zstd.CodecFixtures.direct;
import static com.esamtrade.zstd.SeekableFiles.join;
import static com.esamtrade.zstd.SeekableFiles.json;
import static com.esamtrade.zstd.SeekableFiles.random;
import static com.esamtrade.zstd.SettingsFixtures.BIG_ROOM;
import static com.esamtrade.zstd.SettingsFixtures.DATA;
import static com.esamtrade.zstd.SettingsFixtures.FakeProducer;
import static com.esamtrade.zstd.SettingsFixtures.SAMPLE;
import static com.esamtrade.zstd.SettingsFixtures.TRAINED_DICT;
import static com.esamtrade.zstd.SettingsFixtures.Writer;
import static com.esamtrade.zstd.SettingsFixtures.assertImmutableClass;
import static com.esamtrade.zstd.SettingsFixtures.compress;
import static com.esamtrade.zstd.SettingsFixtures.decompress;
import static com.esamtrade.zstd.SettingsFixtures.flipped;
import static com.esamtrade.zstd.SettingsFixtures.write;
import static com.esamtrade.zstd.SettingsFixtures.writeDirect;
import static com.esamtrade.zstd.SettingsFixtures.writeStream;
import static com.esamtrade.zstd.SettingsFixtures.writer;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ZstdCompressOptionsTest {

    /** Text with matches near and far: what every way of searching has something to do with. */
    private static final byte[] TEXT = json(300_000);
    /** More than one job of a multithreaded compression. */
    private static final byte[] LARGE = json(3 << 20);
    /** The second half repeats the first one, from farther than the window of a low level. */
    private static final byte[] REPEATED = join(random(1 << 20, 5), random(1 << 20, 5));

    @Test
    void theClassIsAnImmutableValue() {
        assertImmutableClass(ZstdCompressOptions.class);
    }

    @Test
    void theDefaultsAreAsDocumented() {
        ZstdCompressOptions explicit = ZstdCompressOptions.builder()
            .level(Zstd.defaultCompressionLevel()).checksum(true).contentSize(true).dictID(true).magicless(false)
            .workers(0).strategy(0).longDistanceMatching(Zstd.ParamSwitch.AUTO).sequenceProducerFallback(false)
            .searchForExternalRepcodes(Zstd.ParamSwitch.AUTO).build();

        byte[] frame = compress(ZstdCompressOptions.builder().build(), DATA);

        assertArrayEquals(compress(explicit, DATA), frame);
        SettingsFixtures.FrameHeader header = SettingsFixtures.FrameHeader.parse(frame);
        assertTrue(header.magic);
        assertTrue(header.checksum);
        assertEquals(DATA.length, header.contentSize);
    }

    @Test
    void checksumCanBeTurnedOff() {
        byte[] frame = compress(ZstdCompressOptions.builder().checksum(false).build(), DATA);

        assertFalse(SettingsFixtures.FrameHeader.parse(frame).checksum);
        assertEquals(compress(ZstdCompressOptions.builder().build(), DATA).length - 4, frame.length);
    }

    @Test
    void contentSizeCanBeTurnedOff() {
        byte[] frame = compress(ZstdCompressOptions.builder().contentSize(false).build(), DATA);

        assertEquals(-1, SettingsFixtures.FrameHeader.parse(frame).contentSize);
    }

    @Test
    void theDictionaryIdIsWrittenByDefault() {
        byte[] frame = compress(ZstdCompressOptions.builder().dict(TRAINED_DICT).build(), SAMPLE);

        assertEquals(Zstd.getDictIdFromDict(TRAINED_DICT), SettingsFixtures.FrameHeader.parse(frame).dictId);
    }

    @Test
    void theDictionaryIdCanBeTurnedOff() {
        byte[] frame = compress(ZstdCompressOptions.builder().dict(TRAINED_DICT).dictID(false).build(), SAMPLE);

        assertEquals(0, SettingsFixtures.FrameHeader.parse(frame).dictId);
    }

    @Test
    void magiclessFramesHaveNoMagicNumber() throws IOException {
        byte[] frame = compress(ZstdCompressOptions.builder().magicless(true).build(), DATA);

        assertFalse(SettingsFixtures.FrameHeader.parse(frame).magic);
        assertEquals(compress(ZstdCompressOptions.builder().build(), DATA).length - 4, frame.length);
        assertArrayEquals(DATA, decompress(ZstdDecompressOptions.builder().magicless(true).build(), frame));
    }

    /** The size of the data of a stream is not known, so the header has the window as it was asked for. */
    @Test
    void windowLogIsTheWindowOfAStream() throws IOException {
        byte[] frame = writeStream(ZstdCompressOptions.builder().windowLog(17).build(), TEXT);

        assertEquals(1 << 17, SettingsFixtures.FrameHeader.parse(frame).windowSize);
    }

    static Stream<Arguments> longDistanceWindows() {
        return Stream.of(21, 27, 28).map(Arguments::of);
    }

    @ParameterizedTest
    @MethodSource("longDistanceWindows")
    void longDistanceSetsTheWindow(int windowLog) throws IOException {
        byte[] frame = writeStream(ZstdCompressOptions.builder().longDistance(windowLog).build(), DATA);

        assertEquals(1L << windowLog, SettingsFixtures.FrameHeader.parse(frame).windowSize);
    }

    static Stream<Arguments> waysToAskForLongDistanceMatching() {
        return Stream.of(
            tweak("longDistance(21)", builder -> builder.longDistance(21)),
            tweak("longDistance(28)", builder -> builder.longDistance(28)),
            tweak("windowLog and longDistanceMatching", builder -> builder.windowLog(21).longDistanceMatching(Zstd.ParamSwitch.ENABLE)));
    }

    @ParameterizedTest
    @MethodSource("waysToAskForLongDistanceMatching")
    void longDistanceMatchingFindsAFarRepetition(Consumer<ZstdCompressOptions.Builder> setting) throws IOException {
        ZstdCompressOptions.Builder builder = ZstdCompressOptions.builder().level(1);
        setting.accept(builder);

        byte[] frame = writeStream(builder.build(), REPEATED);

        assertTrue(frame.length < REPEATED.length * 3 / 4, "size " + frame.length);
    }

    @Test
    void aHigherLevelCompressesBetter() {
        int fast = compress(ZstdCompressOptions.builder().level(1).build(), TEXT).length;

        int strong = compress(ZstdCompressOptions.builder().level(19).build(), TEXT).length;

        assertTrue(strong < fast, strong + " and " + fast);
    }

    static Stream<Arguments> tuningParameters() {
        return Stream.of(
            tuning("strategy", TEXT, b -> b.strategy(1), b -> b.strategy(7)),
            tuning("targetLength", TEXT, b -> b.strategy(1), b -> b.strategy(1).targetLength(64)),
            tuning("minMatch", TEXT, b -> b.strategy(1), b -> b.strategy(1).minMatch(7)),
            tuning("searchLog", TEXT, b -> b.strategy(5).searchLog(1), b -> b.strategy(5).searchLog(8)),
            tuning("chainLog", TEXT, b -> b.strategy(2), b -> b.strategy(2).chainLog(6)),
            tuning("hashLog", TEXT, b -> b.strategy(1), b -> b.strategy(1).hashLog(6)),
            tuning("workers", LARGE, b -> b.level(1), b -> b.level(1).workers(1)),
            tuning("jobSize", LARGE, b -> b.level(1).workers(2), b -> b.level(1).workers(2).jobSize(1 << 20)),
            tuning("overlapLog", LARGE, b -> b.level(1).workers(2).jobSize(1 << 20),
                b -> b.level(1).workers(2).jobSize(1 << 20).overlapLog(9)));
    }

    /** Seen only in the output: the same data gives other bytes, which are still the same data. */
    @ParameterizedTest
    @MethodSource("tuningParameters")
    void tuningParametersReachZstd(byte[] data, Consumer<ZstdCompressOptions.Builder> baseline,
                                   Consumer<ZstdCompressOptions.Builder> changed) {
        ZstdCompressOptions.Builder before = ZstdCompressOptions.builder();
        baseline.accept(before);
        ZstdCompressOptions.Builder after = ZstdCompressOptions.builder();
        changed.accept(after);

        byte[] frame = compress(after.build(), data);

        assertFalse(Arrays.equals(compress(before.build(), data), frame));
        assertArrayEquals(data, Zstd.decompress(frame, data.length));
    }

    static Stream<Arguments> settingsOfExternalSequences() {
        return Stream.of(
            tweak("sequenceProducerFallback", b -> b.sequenceProducerFallback(true)),
            tweak("searchForExternalRepcodes", b -> b.searchForExternalRepcodes(Zstd.ParamSwitch.ENABLE)),
            tweak("validateSequences", b -> b.validateSequences(Zstd.ParamSwitch.ENABLE)),
            tweak("longDistanceMatching off", b -> b.longDistanceMatching(Zstd.ParamSwitch.DISABLE)));
    }

    /** Without a producer they change nothing that can be seen: only that zstd takes them. */
    @ParameterizedTest
    @MethodSource("settingsOfExternalSequences")
    void settingsForExternalSequencesAreAccepted(Consumer<ZstdCompressOptions.Builder> setting) {
        ZstdCompressOptions.Builder builder = ZstdCompressOptions.builder();
        setting.accept(builder);

        byte[] frame = compress(builder.build(), DATA);

        assertArrayEquals(DATA, Zstd.decompress(frame, DATA.length));
    }

    static Stream<Arguments> dictionaries() {
        return Stream.of(
            tweak("bytes", b -> b.dict(TRAINED_DICT)),
            tweak("bytes with their type", b -> b.dict(TRAINED_DICT, ZstdDictContentType.FULL_DICT)));
    }

    @ParameterizedTest
    @MethodSource("dictionaries")
    void aDictionaryOfBytesIsUsed(Consumer<ZstdCompressOptions.Builder> setting) {
        ZstdCompressOptions.Builder builder = ZstdCompressOptions.builder();
        setting.accept(builder);

        byte[] frame = compress(builder.build(), SAMPLE);

        assertTrue(frame.length < compress(ZstdCompressOptions.builder().build(), SAMPLE).length);
        assertArrayEquals(SAMPLE, Zstd.decompress(frame, TRAINED_DICT, BIG_ROOM));
    }

    @Test
    void aPreparedDictionaryIsUsed() {
        try (ZstdDictCompress dict = new ZstdDictCompress(TRAINED_DICT, 3)) {
            byte[] frame = compress(ZstdCompressOptions.builder().dict(dict).build(), SAMPLE);

            assertTrue(frame.length < compress(ZstdCompressOptions.builder().build(), SAMPLE).length);
            assertArrayEquals(SAMPLE, Zstd.decompress(frame, TRAINED_DICT, BIG_ROOM));
        }
    }

    /** As raw content, a dictionary has no ID. */
    @Test
    void theContentTypeOfADictionaryIsUsed() {
        byte[] frame = compress(ZstdCompressOptions.builder().dict(TRAINED_DICT, ZstdDictContentType.RAW_CONTENT).build(), SAMPLE);

        assertEquals(0, SettingsFixtures.FrameHeader.parse(frame).dictId);
    }

    @Test
    void theBytesOfADictionaryAreCopiedByTheBuilder() {
        byte[] dict = TRAINED_DICT.clone();
        ZstdCompressOptions.Builder builder = ZstdCompressOptions.builder().dict(dict);
        Arrays.fill(dict, (byte) 0);
        ZstdCompressOptions options = builder.build();

        byte[] frame = compress(options, SAMPLE);

        assertArrayEquals(compress(ZstdCompressOptions.builder().dict(TRAINED_DICT).build(), SAMPLE), frame);
    }

    @Test
    void theBuilderDoesNotChangeWhatItHasBuilt() {
        ZstdCompressOptions.Builder builder = ZstdCompressOptions.builder().dict(TRAINED_DICT);
        ZstdCompressOptions options = builder.build();
        byte[] before = compress(options, SAMPLE);

        builder.level(19).checksum(false).magicless(true).contentSize(false).dict(SettingsFixtures.OTHER_DICT);

        assertArrayEquals(before, compress(options, SAMPLE));
    }

    static Stream<Arguments> nulls() {
        return Stream.of(
            tweak("dict(byte[])", b -> b.dict((byte[]) null)),
            tweak("dict(byte[], type)", b -> b.dict((byte[]) null, ZstdDictContentType.AUTO)),
            tweak("dict(byte[], null)", b -> b.dict(TRAINED_DICT, null)),
            tweak("dict(prepared)", b -> b.dict((ZstdDictCompress) null)),
            tweak("sequenceProducer", b -> b.sequenceProducer(null)),
            tweak("longDistanceMatching", b -> b.longDistanceMatching(null)),
            tweak("searchForExternalRepcodes", b -> b.searchForExternalRepcodes(null)),
            tweak("validateSequences", b -> b.validateSequences(null)));
    }

    @ParameterizedTest
    @MethodSource("nulls")
    void nullIsNotAWayToSayNone(Consumer<ZstdCompressOptions.Builder> setting) {
        ZstdCompressOptions.Builder builder = ZstdCompressOptions.builder();

        assertThrows(NullPointerException.class, () -> setting.accept(builder));
    }

    @Test
    void theLastValueOfASettingIsKept() {
        byte[] frame = compress(ZstdCompressOptions.builder().checksum(false).checksum(true).level(1).level(19).build(), TEXT);

        assertArrayEquals(compress(ZstdCompressOptions.builder().level(19).build(), TEXT), frame);
    }

    static Stream<Arguments> twoKindsOfDictionary() {
        return Stream.of(
            conflict("bytes, then prepared", (b, prepared) -> b.dict(TRAINED_DICT).dict(prepared)),
            conflict("prepared, then bytes", (b, prepared) -> b.dict(prepared).dict(TRAINED_DICT)),
            conflict("typed bytes and prepared", (b, prepared) -> b.dict(TRAINED_DICT, ZstdDictContentType.AUTO).dict(prepared)));
    }

    @ParameterizedTest
    @MethodSource("twoKindsOfDictionary")
    void buildRefusesBytesTogetherWithAPreparedDictionary(Conflict conflict) {
        try (ZstdDictCompress prepared = new ZstdDictCompress(TRAINED_DICT, 3)) {
            ZstdCompressOptions.Builder builder = ZstdCompressOptions.builder();
            conflict.apply(builder, prepared);

            assertThrows(IllegalStateException.class, builder::build);
        }
    }

    static Stream<Arguments> sharedDictionaries() {
        return Stream.of(Arguments.of(Named.of("bytes", false)), Arguments.of(Named.of("prepared", true)));
    }

    @ParameterizedTest
    @MethodSource("sharedDictionaries")
    void oneOptionsObjectServesTwoThreadsAtOnce(boolean isPrepared) throws Exception {
        try (ZstdDictCompress prepared = new ZstdDictCompress(TRAINED_DICT, 3)) {
            ZstdCompressOptions.Builder builder = ZstdCompressOptions.builder();
            ZstdCompressOptions options = (isPrepared ? builder.dict(prepared) : builder.dict(TRAINED_DICT)).build();
            byte[] expectedFrame = compress(options, SAMPLE);
            byte[] expectedStream = writeStream(options, SAMPLE);
            Callable<Void> task = () -> {
                for (int i = 0; i < 100; i++) {
                    assertArrayEquals(expectedFrame, compress(options, SAMPLE));
                    assertArrayEquals(expectedStream, writeStream(options, SAMPLE));
                    assertArrayEquals(SAMPLE, Zstd.decompress(writeDirect(options, SAMPLE), TRAINED_DICT, BIG_ROOM));
                }
                return null;
            };
            ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                List<Future<Void>> results = new ArrayList<>();
                results.add(executor.submit(task));
                results.add(executor.submit(task));
                for (Future<Void> result : results) {
                    result.get(30, TimeUnit.SECONDS);
                }
            } finally {
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void aContextWithOptionsAlsoStreamsAndUsesDirectBuffers() {
        try (ZstdCompressCtx ctx = new ZstdCompressCtx(ZstdCompressOptions.builder().magicless(true).build())) {
            ByteBuffer compressed = ctx.compress(direct(DATA));
            ByteBuffer streamed = ByteBuffer.allocateDirect(BIG_ROOM);
            ctx.compressDirectByteBufferStream(streamed, direct(DATA), EndDirective.END);

            assertFalse(SettingsFixtures.FrameHeader.parse(bytes(compressed)).magic);
            ((Buffer) streamed).flip();
            assertFalse(SettingsFixtures.FrameHeader.parse(bytes(streamed)).magic);
        }
    }

    interface Conflict {
        void apply(ZstdCompressOptions.Builder builder, ZstdDictCompress prepared);
    }

    private static Arguments conflict(String name, Conflict conflict) {
        return Arguments.of(Named.of(name, conflict));
    }

    private static Arguments tweak(String name, Consumer<ZstdCompressOptions.Builder> setting) {
        return Arguments.of(Named.of(name, setting));
    }

    private static Arguments tuning(String name, byte[] data, Consumer<ZstdCompressOptions.Builder> baseline,
                                    Consumer<ZstdCompressOptions.Builder> changed) {
        return Arguments.of(Named.of(name, data), baseline, changed);
    }

    static Stream<Arguments> streamsWithoutAChecksumParameter() {
        BufferPool pool = RecyclingBufferPool.INSTANCE;
        ZstdCompressOptions defaults = ZstdCompressOptions.builder().build();
        return Stream.of(
            writer("ZstdOutputStream(out)", d -> write(d, ZstdOutputStream::new)),
            writer("ZstdOutputStream(out, level)", d -> write(d, out -> new ZstdOutputStream(out, 3))),
            writer("ZstdOutputStream(out, level, closeFrameOnFlush)", d -> write(d, out -> deprecatedStream(out, false))),
            writer("ZstdOutputStream(out, pool)", d -> write(d, out -> new ZstdOutputStream(out, pool))),
            writer("ZstdOutputStream(out, pool, level)", d -> write(d, out -> new ZstdOutputStream(out, pool, 3))),
            writer("ZstdOutputStream(out, options)", d -> write(d, out -> new ZstdOutputStream(out, defaults))),
            writer("ZstdOutputStream(out, options, closeFrameOnFlush)", d -> write(d, out -> new ZstdOutputStream(out, defaults, false))),
            writer("ZstdOutputStream(out, options, closeFrameOnFlush, pool)",
                d -> write(d, out -> new ZstdOutputStream(out, defaults, false, pool))),
            writer("ZstdOutputStreamNoFinalizer(out)", d -> write(d, ZstdOutputStreamNoFinalizer::new)),
            writer("ZstdOutputStreamNoFinalizer(out, level)", d -> write(d, out -> new ZstdOutputStreamNoFinalizer(out, 3))),
            writer("ZstdOutputStreamNoFinalizer(out, pool)", d -> write(d, out -> new ZstdOutputStreamNoFinalizer(out, pool))),
            writer("ZstdOutputStreamNoFinalizer(out, pool, level)", d -> write(d, out -> new ZstdOutputStreamNoFinalizer(out, pool, 3))),
            writer("ZstdOutputStreamNoFinalizer(out, options, closeFrameOnFlush, pool)",
                d -> write(d, out -> new ZstdOutputStreamNoFinalizer(out, defaults, false, pool))),
            writer("ZstdDirectBufferCompressingStream", d -> {
                ByteBuffer out = ByteBuffer.allocateDirect(BIG_ROOM);
                try (ZstdDirectBufferCompressingStream stream = new ZstdDirectBufferCompressingStream(out, 3)) {
                    stream.compress(direct(d));
                }
                return flipped(out);
            }),
            writer("ZstdDirectBufferCompressingStreamNoFinalizer", d -> {
                ByteBuffer out = ByteBuffer.allocateDirect(BIG_ROOM);
                try (ZstdDirectBufferCompressingStreamNoFinalizer stream = new ZstdDirectBufferCompressingStreamNoFinalizer(out, 3)) {
                    stream.compress(direct(d));
                }
                return flipped(out);
            }),
            writer("ZstdDirectBufferCompressingStreamNoFinalizer(target, options)", d -> writeDirect(defaults, d)));
    }

    static Stream<Arguments> contextsWithoutAChecksumParameter() {
        return Stream.of(
            writer("ZstdCompressCtx()", d -> {
                try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
                    return ctx.compress(d);
                }
            }),
            writer("ZstdCompressCtx(level)", d -> {
                try (ZstdCompressCtx ctx = new ZstdCompressCtx(5)) {
                    return ctx.compress(d);
                }
            }),
            writer("ZstdCompressCtx stream", d -> {
                try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
                    ByteBuffer out = ByteBuffer.allocateDirect(BIG_ROOM);
                    ctx.compressDirectByteBufferStream(out, direct(d), EndDirective.END);
                    return flipped(out);
                }
            }));
    }

    @SuppressWarnings("deprecation")
    static Stream<Arguments> oneShotMethods() {
        return Stream.of(
            writer("compress(dst, src, level)", d -> head(out -> Zstd.compress(out, d, 3))),
            writer("compressByteArray", d -> head(out -> Zstd.compressByteArray(out, 0, out.length, d, 0, d.length, 3))),
            writer("compressDirectByteBuffer", d -> directHead(out -> Zstd.compressDirectByteBuffer(out, 0, BIG_ROOM, direct(d), 0, d.length, 3))),
            writer("compressUnsafe", ZstdCompressOptionsTest::compressUnsafe),
            writer("compress(src)", Zstd::compress),
            writer("compress(src, level)", d -> Zstd.compress(d, 3)),
            writer("compress(ByteBuffer dst, src)", d -> directHead(out -> Zstd.compress(out, direct(d)))),
            writer("compress(ByteBuffer dst, src, level)", d -> directHead(out -> Zstd.compress(out, direct(d), 3))),
            writer("compress(ByteBuffer, level)", d -> bytes(Zstd.compress(direct(d), 3))),
            writer("compressUsingDict(dst, dstOffset, src, srcOffset, length, dict, level)",
                d -> head(out -> Zstd.compressUsingDict(out, 0, d, 0, d.length, SMALL_DICT, 3))),
            writer("compressUsingDict(dst, dstOffset, src, srcOffset, dict, level)",
                d -> head(out -> Zstd.compressUsingDict(out, 0, d, 0, SMALL_DICT, 3))),
            writer("compressUsingDict(dst, src, dict, level)", d -> head(out -> Zstd.compressUsingDict(out, d, SMALL_DICT, 3))),
            writer("compressUsingDict(src, dict, level)", d -> Zstd.compressUsingDict(d, SMALL_DICT, 3)),
            writer("compress(dst, src, dict, level)", d -> head(out -> Zstd.compress(out, d, SMALL_DICT, 3))),
            writer("compress(ByteBuffer dst, src, dict, level)", d -> directHead(out -> Zstd.compress(out, direct(d), SMALL_DICT, 3))),
            writer("compress(ByteBuffer, dict, level)", d -> bytes(Zstd.compress(direct(d), SMALL_DICT, 3))),
            writer("compressDirectByteBufferUsingDict",
                d -> directHead(out -> Zstd.compressDirectByteBufferUsingDict(out, 0, BIG_ROOM, direct(d), 0, d.length, SMALL_DICT, 3))),
            prepared("compressFastDict with length", (d, dict) -> head(out -> Zstd.compressFastDict(out, 0, d, 0, d.length, dict))),
            prepared("compressFastDict", (d, dict) -> head(out -> Zstd.compressFastDict(out, 0, d, 0, dict))),
            prepared("compress(dst, src, ZstdDictCompress)", (d, dict) -> head(out -> Zstd.compress(out, d, dict))),
            prepared("compress(src, ZstdDictCompress)", (d, dict) -> Zstd.compress(d, dict)),
            prepared("compress(ByteBuffer dst, src, ZstdDictCompress)", (d, dict) -> directHead(out -> Zstd.compress(out, direct(d), dict))),
            prepared("compress(ByteBuffer, ZstdDictCompress)", (d, dict) -> bytes(Zstd.compress(direct(d), dict))),
            prepared("compressDirectByteBufferFastDict",
                (d, dict) -> directHead(out -> Zstd.compressDirectByteBufferFastDict(out, 0, BIG_ROOM, direct(d), 0, d.length, dict))));
    }

    @ParameterizedTest
    @MethodSource({"streamsWithoutAChecksumParameter", "contextsWithoutAChecksumParameter", "oneShotMethods"})
    void everyWriterAddsAChecksumByDefault(Writer writer) throws Exception {
        byte[] frame = writer.write(SAMPLE);

        assertTrue(SettingsFixtures.FrameHeader.parse(frame).checksum);
    }

    static Stream<Arguments> writersAskedForNoChecksum() {
        ZstdCompressOptions off = ZstdCompressOptions.builder().checksum(false).build();
        return Stream.of(
            writer("ZstdOutputStream(out, options)", d -> write(d, out -> new ZstdOutputStream(out, off))),
            writer("ZstdOutputStreamNoFinalizer(out, options)", d -> writeStream(off, d)),
            writer("ZstdOutputStream(out, level, closeFrameOnFlush, false)", d -> write(d, out -> deprecatedStreamWithoutChecksum(out))),
            writer("ZstdDirectBufferCompressingStreamNoFinalizer(target, options)", d -> writeDirect(off, d)),
            writer("ZstdCompressCtx(options)", d -> compress(off, d)),
            writer("compress(dst, src, level, false)", d -> head(out -> Zstd.compress(out, d, 3, false))),
            writer("compressByteArray(..., false)", d -> head(out -> Zstd.compressByteArray(out, 0, out.length, d, 0, d.length, 3, false))),
            writer("compressDirectByteBuffer(..., false)",
                d -> directHead(out -> Zstd.compressDirectByteBuffer(out, 0, BIG_ROOM, direct(d), 0, d.length, 3, false))),
            writer("compress(ByteBuffer dst, src, level, false)", d -> directHead(out -> Zstd.compress(out, direct(d), 3, false))));
    }

    @ParameterizedTest
    @MethodSource("writersAskedForNoChecksum")
    void noChecksumWhenAskedSo(Writer writer) throws Exception {
        byte[] frame = writer.write(SAMPLE);

        assertFalse(SettingsFixtures.FrameHeader.parse(frame).checksum);
    }

    static Stream<Arguments> streamWriters() {
        return Stream.of(
            streamWriter("ZstdOutputStreamNoFinalizer", SettingsFixtures::writeStream),
            streamWriter("ZstdDirectBufferCompressingStreamNoFinalizer", SettingsFixtures::writeDirect));
    }

    interface OptionsWriter {
        byte[] write(ZstdCompressOptions options, byte[] data) throws IOException;
    }

    @ParameterizedTest
    @MethodSource("streamWriters")
    void aStreamUsesTheHeaderSettings(OptionsWriter writer) throws IOException {
        ZstdCompressOptions options = ZstdCompressOptions.builder().magicless(true).windowLog(17).dict(TRAINED_DICT).dictID(false).build();

        byte[] frame = writer.write(options, json(300_000));

        SettingsFixtures.FrameHeader header = SettingsFixtures.FrameHeader.parse(frame);
        assertFalse(header.magic);
        assertEquals(1 << 17, header.windowSize);
        assertEquals(0, header.dictId);
    }

    @ParameterizedTest
    @MethodSource("streamWriters")
    void aStreamUsesADictionaryOfBytes(OptionsWriter writer) throws IOException {
        ZstdCompressOptions options = ZstdCompressOptions.builder().dict(SettingsFixtures.TRAINED_DICT).build();

        byte[] frame = writer.write(options, SettingsFixtures.SAMPLE);

        assertEquals(Zstd.getDictIdFromDict(SettingsFixtures.TRAINED_DICT), SettingsFixtures.FrameHeader.parse(frame).dictId);
    }

    static Stream<Arguments> tuningOfStreams() {
        return streamWriters().flatMap(writer -> Stream.of(
            tuning("level", b -> b.level(19)),
            tuning("strategy", b -> b.strategy(7)),
            tuning("hashLog", b -> b.hashLog(6)),
            tuning("workers", b -> b.workers(1))
        ).map(change -> Arguments.of(writer.get()[0], change)));
    }

    private static Named<Consumer<ZstdCompressOptions.Builder>> tuning(String name, Consumer<ZstdCompressOptions.Builder> change) {
        return Named.of(name, change);
    }

    @ParameterizedTest
    @MethodSource("tuningOfStreams")
    void aStreamUsesTheTuningSettings(OptionsWriter writer, Consumer<ZstdCompressOptions.Builder> change) throws IOException {
        byte[] data = json(3 << 20);
        ZstdCompressOptions.Builder changed = ZstdCompressOptions.builder().level(1);
        change.accept(changed);

        byte[] frame = writer.write(changed.build(), data);

        assertFalse(Arrays.equals(writer.write(ZstdCompressOptions.builder().level(1).build(), data), frame));
        assertArrayEquals(data, Zstd.decompress(frame, data.length));
    }

    @ParameterizedTest
    @MethodSource("com.esamtrade.zstd.CodecFixtures#compressingStreams")
    void aStreamRefusesAValueOutOfBoundsAndKeepsNothing(CompressorMaker maker) {
        CountingPool pool = new CountingPool();
        FakeProducer producer = new FakeProducer();
        try (ZstdDictCompress dict = new ZstdDictCompress(SMALL_DICT, 3)) {
            ZstdCompressOptions options = ZstdCompressOptions.builder().dict(dict).sequenceProducer(producer).hashLog(1000).build();

            ZstdIOException e = assertThrowsExactly(ZstdIOException.class, () -> maker.make(options, pool));

            assertEquals(Zstd.errParameterOutOfBound(), e.getErrorCode());
        } // the close of the dictionary throws if it is still held
        assertEquals(pool.taken, pool.returned);
        assertEquals(producer.created, producer.freed);
    }

    @ParameterizedTest
    @MethodSource("com.esamtrade.zstd.CodecFixtures#compressors")
    void aProducerThatFailsLeavesNothingBehind(CompressorMaker maker) {
        CountingPool pool = new CountingPool();
        FakeProducer producer = new FakeProducer();
        producer.functionError = new IllegalStateException("no function");
        ZstdDictCompress dict = new ZstdDictCompress(SMALL_DICT, 3);
        ZstdCompressOptions options = ZstdCompressOptions.builder().dict(dict).sequenceProducer(producer).build();

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> maker.make(options, pool));

        assertSame(producer.functionError, e);
        dict.close();
        assertEquals(pool.taken, pool.returned);
        assertEquals(producer.created, producer.freed);
    }

    @ParameterizedTest
    @MethodSource("com.esamtrade.zstd.CodecFixtures#compressors")
    void everyCompressorHasItsOwnProducerStateUntilItIsClosed(CompressorMaker maker) throws IOException {
        FakeProducer producer = new FakeProducer();
        ZstdCompressOptions options = ZstdCompressOptions.builder().sequenceProducer(producer).build();

        Closeable first = maker.make(options, NoPool.INSTANCE);
        Closeable second = maker.make(options, NoPool.INSTANCE);

        assertEquals(2, producer.created);
        assertEquals(0, producer.freed);
        first.close();
        first.close();
        assertEquals(1, producer.freed);
        second.close();
        assertEquals(2, producer.freed);
    }

    static Stream<Class<?>> classesWithSettings() {
        return Stream.of(ZstdCompressCtx.class, ZstdDecompressCtx.class, ZstdOutputStream.class, ZstdOutputStreamNoFinalizer.class,
            ZstdInputStream.class, ZstdInputStreamNoFinalizer.class, ZstdDirectBufferCompressingStream.class,
            ZstdDirectBufferCompressingStreamNoFinalizer.class, ZstdDirectBufferDecompressingStream.class,
            ZstdDirectBufferDecompressingStreamNoFinalizer.class, ZstdBufferDecompressingStream.class,
            ZstdBufferDecompressingStreamNoFinalizer.class, Zstd.class);
    }

    @ParameterizedTest
    @MethodSource("classesWithSettings")
    void noSettingCanBeChangedAfterConstruction(Class<?> type) {
        Pattern setting = Pattern.compile("set(?!PledgedSrcSize$).*|loadDict.*|loadFastDict.*|registerSequenceProducer");
        List<String> setters = new ArrayList<>();
        for (Class<?> owner = type; owner != Object.class; owner = owner.getSuperclass()) {
            for (Method method : owner.getDeclaredMethods()) {
                boolean isVisible = (method.getModifiers() & (Modifier.PUBLIC | Modifier.PROTECTED)) != 0;
                if (isVisible && !method.isSynthetic() && setting.matcher(method.getName()).matches()) {
                    setters.add(owner.getSimpleName() + "." + method.getName());
                }
            }
        }

        assertEquals(new ArrayList<String>(), setters);
    }

    @SuppressWarnings("deprecation")
    private static OutputStream deprecatedStream(OutputStream out, boolean closeFrameOnFlush) throws IOException {
        return new ZstdOutputStream(out, 3, closeFrameOnFlush);
    }

    @SuppressWarnings("deprecation")
    private static OutputStream deprecatedStreamWithoutChecksum(OutputStream out) throws IOException {
        return new ZstdOutputStream(out, 3, false, false);
    }

    private static Arguments streamWriter(String name, OptionsWriter writer) {
        return Arguments.of(Named.of(name, writer));
    }

    private interface ArrayCall {
        long compress(byte[] dst);
    }

    private static byte[] head(ArrayCall call) {
        byte[] dst = new byte[BIG_ROOM];
        long size = checked(call.compress(dst));
        return Arrays.copyOf(dst, (int) size);
    }

    private interface BufferCall {
        long compress(ByteBuffer dst);
    }

    private static byte[] directHead(BufferCall call) {
        ByteBuffer dst = ByteBuffer.allocateDirect(BIG_ROOM);
        long size = checked(call.compress(dst));
        byte[] result = new byte[(int) size];
        ByteBuffer view = dst.duplicate();
        ((Buffer) view).position(0);
        view.get(result);
        return result;
    }

    /** Addresses of direct buffers, through reflection: Java 8 and later have no common supported way. */
    private static byte[] compressUnsafe(byte[] data) throws ReflectiveOperationException {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field instance = unsafeClass.getDeclaredField("theUnsafe");
        instance.setAccessible(true);
        Object unsafe = instance.get(null);
        Object offset = unsafeClass.getMethod("objectFieldOffset", Field.class).invoke(unsafe, Buffer.class.getDeclaredField("address"));
        Method getLong = unsafeClass.getMethod("getLong", Object.class, long.class);
        ByteBuffer src = direct(data);
        ByteBuffer dst = ByteBuffer.allocateDirect(BIG_ROOM);
        long srcAddress = (Long) getLong.invoke(unsafe, src, offset);
        long dstAddress = (Long) getLong.invoke(unsafe, dst, offset);
        long size = checked(Zstd.compressUnsafe(dstAddress, BIG_ROOM, srcAddress, data.length, 3));
        ((Buffer) dst).limit((int) size);
        return bytes(dst);
    }

    private interface PreparedCall {
        byte[] compress(byte[] data, ZstdDictCompress dict);
    }

    private static Arguments prepared(String name, PreparedCall call) {
        return writer(name, data -> {
            try (ZstdDictCompress dict = new ZstdDictCompress(SMALL_DICT, 3)) {
                return call.compress(data, dict);
            }
        });
    }
}
