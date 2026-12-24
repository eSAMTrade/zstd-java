package com.esamtrade.zstd;

import com.esamtrade.zstd.CodecFixtures.CountingPool;
import com.esamtrade.zstd.CodecFixtures.DecompressorMaker;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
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
import java.util.stream.Stream;

import static com.esamtrade.zstd.CodecFixtures.NOISE;
import static com.esamtrade.zstd.CodecFixtures.SMALL_DICT;
import static com.esamtrade.zstd.CodecFixtures.bytes;
import static com.esamtrade.zstd.CodecFixtures.checked;
import static com.esamtrade.zstd.CodecFixtures.direct;
import static com.esamtrade.zstd.SeekableFiles.join;
import static com.esamtrade.zstd.SettingsFixtures.BIG_ROOM;
import static com.esamtrade.zstd.SettingsFixtures.DATA;
import static com.esamtrade.zstd.SettingsFixtures.OTHER_DICT;
import static com.esamtrade.zstd.SettingsFixtures.Reader;
import static com.esamtrade.zstd.SettingsFixtures.SAMPLE;
import static com.esamtrade.zstd.SettingsFixtures.TRAINED_DICT;
import static com.esamtrade.zstd.SettingsFixtures.assertImmutableClass;
import static com.esamtrade.zstd.SettingsFixtures.compress;
import static com.esamtrade.zstd.SettingsFixtures.decompress;
import static com.esamtrade.zstd.SettingsFixtures.flipped;
import static com.esamtrade.zstd.SettingsFixtures.frameWithWindow;
import static com.esamtrade.zstd.SettingsFixtures.readStream;
import static com.esamtrade.zstd.SettingsFixtures.reader;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ZstdDecompressOptionsTest {

    static Stream<Arguments> dictionariesWithTheSameId() {
        byte[] sameIdAsTrained = TRAINED_DICT.clone();
        sameIdAsTrained[sameIdAsTrained.length - 1] ^= 1;
        return Stream.of(
            Arguments.of(Named.of("two raw ones, which have the ID 0", ABC), Named.of("raw", OTHER_RAW)),
            Arguments.of(Named.of("trained", TRAINED_DICT), Named.of("another with its ID", sameIdAsTrained)));
    }

    /** The ID in a frame chooses the dictionary: of two with the same one, the last was always used. */
    @ParameterizedTest
    @MethodSource("dictionariesWithTheSameId")
    void dictionariesThatCannotBeToldApartAreRefused(byte[] first, byte[] second) {
        try (ZstdDictDecompress one = new ZstdDictDecompress(first); ZstdDictDecompress other = new ZstdDictDecompress(second)) {
            ZstdDecompressOptions.Builder builder = ZstdDecompressOptions.builder();

            assertThrows(IllegalArgumentException.class, () -> builder.dicts(one, other).build());
        }
    }

    @Test
    void oneRawDictionaryCanGoWithATrainedOne() throws IOException {
        try (ZstdDictDecompress raw = new ZstdDictDecompress(ABC); ZstdDictDecompress trained = new ZstdDictDecompress(TRAINED_DICT)) {
            ZstdDecompressOptions options = ZstdDecompressOptions.builder().dicts(raw, trained).build();

            assertArrayEquals(SAMPLE, decompress(options, frameOf(TRAINED_DICT)));
        }
    }

    private static final byte[] ABC = {'a', 'b', 'c'};
    private static final byte[] OTHER_RAW = {'x', 'y', 'z'};

    @Test
    void theClassIsAnImmutableValue() {
        assertImmutableClass(ZstdDecompressOptions.class);
    }

    @Test
    void byDefaultAWindowOf27IsAccepted() throws IOException {
        byte[] result = decompress(ZstdDecompressOptions.builder().build(), frameWithWindow(27));

        assertArrayEquals(ABC, result);
    }

    @Test
    void byDefaultAWindowOf28IsRefused() {
        ZstdDecompressOptions options = ZstdDecompressOptions.builder().build();

        ZstdIOException e = assertThrows(ZstdIOException.class, () -> decompress(options, frameWithWindow(28)));

        assertEquals(Zstd.errFrameParameterWindowTooLarge(), e.getErrorCode());
    }

    @Test
    void byDefaultMagiclessFramesAreRefused() {
        byte[] frame = compress(ZstdCompressOptions.builder().magicless(true).build(), DATA);
        ZstdDecompressOptions options = ZstdDecompressOptions.builder().build();

        ZstdIOException e = assertThrows(ZstdIOException.class, () -> decompress(options, frame));

        assertEquals(Zstd.errPrefixUnknown(), e.getErrorCode());
    }

    @Test
    void magiclessCanBeTurnedOff() throws IOException {
        ZstdDecompressOptions options = ZstdDecompressOptions.builder().magicless(false).build();

        byte[] result = decompress(options, compress(ZstdCompressOptions.builder().build(), DATA));

        assertArrayEquals(DATA, result);
    }

    @Test
    void magiclessReachesTheContext() {
        byte[] frame = compress(ZstdCompressOptions.builder().magicless(true).build(), DATA);

        try (ZstdDecompressCtx ctx = new ZstdDecompressCtx(ZstdDecompressOptions.builder().magicless(true).build())) {
            assertArrayEquals(DATA, ctx.decompress(frame, DATA.length));
        }
    }

    @Test
    void aLargerWindowCanBeAllowed() throws IOException {
        byte[] result = decompress(ZstdDecompressOptions.builder().windowLogMax(28).build(), frameWithWindow(28));

        assertArrayEquals(ABC, result);
    }

    @Test
    void aSmallerWindowCanBeRequired() {
        ZstdDecompressOptions options = ZstdDecompressOptions.builder().windowLogMax(10).build();

        ZstdIOException e = assertThrows(ZstdIOException.class, () -> decompress(options, frameWithWindow(17)));

        assertEquals(Zstd.errFrameParameterWindowTooLarge(), e.getErrorCode());
    }

    static Stream<Arguments> dictionariesOfBytes() {
        return Stream.of(
            setting("bytes", b -> b.dict(TRAINED_DICT)),
            setting("bytes with their type", b -> b.dict(TRAINED_DICT, ZstdDictContentType.FULL_DICT)));
    }

    @ParameterizedTest
    @MethodSource("dictionariesOfBytes")
    void aDictionaryOfBytesIsUsed(Consumer<ZstdDecompressOptions.Builder> dictionary) throws IOException {
        ZstdDecompressOptions.Builder builder = ZstdDecompressOptions.builder();
        dictionary.accept(builder);

        byte[] result = decompress(builder.build(), frameOf(TRAINED_DICT));

        assertArrayEquals(SAMPLE, result);
    }

    @Test
    void aRawContentDictionaryReadsWhatWasWrittenWithIt() throws IOException {
        byte[] frame = compress(ZstdCompressOptions.builder().dict(TRAINED_DICT, ZstdDictContentType.RAW_CONTENT).build(), SAMPLE);

        byte[] result = decompress(ZstdDecompressOptions.builder().dict(TRAINED_DICT, ZstdDictContentType.RAW_CONTENT).build(), frame);

        assertArrayEquals(SAMPLE, result);
    }

    /** Whether the constructor or the first read reports it. */
    @Test
    void theContentTypeOfADictionaryIsUsed() {
        ZstdDecompressOptions options = ZstdDecompressOptions.builder().dict(DATA, ZstdDictContentType.FULL_DICT).build();

        assertThrows(ZstdException.class, () -> {
            try (ZstdDecompressCtx ctx = new ZstdDecompressCtx(options)) {
                ctx.decompress(compress(ZstdCompressOptions.builder().build(), DATA), DATA.length);
            }
        });
    }

    @Test
    void onePreparedDictionaryIsUsed() throws IOException {
        try (ZstdDictDecompress dict = new ZstdDictDecompress(TRAINED_DICT)) {
            byte[] result = decompress(ZstdDecompressOptions.builder().dicts(dict).build(), frameOf(TRAINED_DICT));

            assertArrayEquals(SAMPLE, result);
        }
    }

    @Test
    void onePreparedDictionaryDoesNotReadTheFramesOfAnother() {
        try (ZstdDictDecompress dict = new ZstdDictDecompress(TRAINED_DICT)) {
            ZstdDecompressOptions options = ZstdDecompressOptions.builder().dicts(dict).build();

            ZstdIOException e = assertThrows(ZstdIOException.class, () -> decompress(options, frameOf(OTHER_DICT)));

            assertEquals(Zstd.errDictionaryWrong(), e.getErrorCode());
        }
    }

    @Test
    void ofSeveralDictionariesTheFrameChooses() throws IOException {
        assertNotEquals(Zstd.getDictIdFromDict(TRAINED_DICT), Zstd.getDictIdFromDict(OTHER_DICT));
        byte[] frames = join(join(frameOf(TRAINED_DICT), frameOf(OTHER_DICT)), frameOf(TRAINED_DICT));
        try (ZstdDictDecompress first = new ZstdDictDecompress(TRAINED_DICT); ZstdDictDecompress second = new ZstdDictDecompress(OTHER_DICT)) {
            byte[] result = decompress(ZstdDecompressOptions.builder().dicts(first, second).build(), frames);

            assertArrayEquals(join(join(SAMPLE, SAMPLE), SAMPLE), result);
        }
    }

    @Test
    void severalDictionariesAlsoWorkForAContext() {
        try (ZstdDictDecompress first = new ZstdDictDecompress(TRAINED_DICT); ZstdDictDecompress second = new ZstdDictDecompress(OTHER_DICT);
             ZstdDecompressCtx ctx = new ZstdDecompressCtx(ZstdDecompressOptions.builder().dicts(first, second).build())) {
            assertArrayEquals(SAMPLE, ctx.decompress(frameOf(OTHER_DICT), BIG_ROOM));
            assertArrayEquals(SAMPLE, ctx.decompress(frameOf(TRAINED_DICT), BIG_ROOM));
        }
    }

    @Test
    void severalDictionariesAlsoWorkForABufferStream() throws IOException {
        byte[] frames = join(frameOf(OTHER_DICT), frameOf(TRAINED_DICT));
        try (ZstdDictDecompress first = new ZstdDictDecompress(TRAINED_DICT); ZstdDictDecompress second = new ZstdDictDecompress(OTHER_DICT);
             ZstdBufferDecompressingStreamNoFinalizer in = new ZstdBufferDecompressingStreamNoFinalizer(ByteBuffer.wrap(frames),
                 ZstdDecompressOptions.builder().dicts(first, second).build())) {
            ByteBuffer out = ByteBuffer.allocate(BIG_ROOM);

            while (in.hasRemaining()) {
                in.read(out);
            }

            assertArrayEquals(join(SAMPLE, SAMPLE), Arrays.copyOf(out.array(), out.position()));
        }
    }

    @Test
    void theBytesOfADictionaryAreCopiedByTheBuilder() throws IOException {
        byte[] dict = TRAINED_DICT.clone();
        ZstdDecompressOptions.Builder builder = ZstdDecompressOptions.builder().dict(dict);
        Arrays.fill(dict, (byte) 0);

        byte[] result = decompress(builder.build(), frameOf(TRAINED_DICT));

        assertArrayEquals(SAMPLE, result);
    }

    @Test
    void theBuilderDoesNotChangeWhatItHasBuilt() throws IOException {
        ZstdDecompressOptions.Builder builder = ZstdDecompressOptions.builder().dict(TRAINED_DICT);
        ZstdDecompressOptions options = builder.build();

        builder.magicless(true).windowLogMax(10).dict(OTHER_DICT);

        assertArrayEquals(SAMPLE, decompress(options, frameOf(TRAINED_DICT)));
    }

    static Stream<Arguments> nulls() {
        return Stream.of(
            setting("dict(byte[])", b -> b.dict((byte[]) null)),
            setting("dict(byte[], type)", b -> b.dict((byte[]) null, ZstdDictContentType.AUTO)),
            setting("dict(byte[], null)", b -> b.dict(TRAINED_DICT, null)),
            setting("dicts(null array)", b -> b.dicts((ZstdDictDecompress[]) null)),
            setting("dicts(null)", b -> b.dicts((ZstdDictDecompress) null)));
    }

    @ParameterizedTest
    @MethodSource("nulls")
    void nullIsNotAWayToSayNone(Consumer<ZstdDecompressOptions.Builder> setting) {
        ZstdDecompressOptions.Builder builder = ZstdDecompressOptions.builder();

        assertThrows(NullPointerException.class, () -> setting.accept(builder));
    }

    @Test
    void dictsNeedsADictionary() {
        ZstdDecompressOptions.Builder builder = ZstdDecompressOptions.builder();

        assertThrows(IllegalArgumentException.class, builder::dicts);
    }

    @Test
    void theLastValueOfASettingIsKept() throws IOException {
        ZstdDecompressOptions options = ZstdDecompressOptions.builder().windowLogMax(10).windowLogMax(28).build();

        assertArrayEquals(ABC, decompress(options, frameWithWindow(28)));
    }

    static Stream<Arguments> twoKindsOfDictionary() {
        return Stream.of(
            conflict("bytes, then prepared", (b, prepared) -> b.dict(TRAINED_DICT).dicts(prepared)),
            conflict("prepared, then bytes", (b, prepared) -> b.dicts(prepared).dict(TRAINED_DICT)),
            conflict("typed bytes and prepared", (b, prepared) -> b.dict(TRAINED_DICT, ZstdDictContentType.AUTO).dicts(prepared)));
    }

    @ParameterizedTest
    @MethodSource("twoKindsOfDictionary")
    void buildRefusesBytesTogetherWithAPreparedDictionary(Conflict conflict) {
        try (ZstdDictDecompress prepared = new ZstdDictDecompress(TRAINED_DICT)) {
            ZstdDecompressOptions.Builder builder = ZstdDecompressOptions.builder();
            conflict.apply(builder, prepared);

            assertThrows(IllegalStateException.class, builder::build);
        }
    }

    @Test
    void oneOptionsObjectServesTwoThreadsAtOnce() throws Exception {
        byte[] first = frameOf(TRAINED_DICT);
        byte[] second = frameOf(OTHER_DICT);
        try (ZstdDictDecompress dict = new ZstdDictDecompress(TRAINED_DICT); ZstdDictDecompress other = new ZstdDictDecompress(OTHER_DICT)) {
            ZstdDecompressOptions options = ZstdDecompressOptions.builder().dicts(dict, other).build();
            Callable<Void> task = () -> {
                for (int i = 0; i < 100; i++) {
                    assertArrayEquals(SAMPLE, decompress(options, first));
                    try (ZstdDecompressCtx ctx = new ZstdDecompressCtx(options)) {
                        assertArrayEquals(SAMPLE, ctx.decompress(second, BIG_ROOM));
                    }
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
    void aContextWithOptionsAlsoStreams() {
        try (ZstdDecompressCtx ctx = new ZstdDecompressCtx(ZstdDecompressOptions.builder().dict(TRAINED_DICT).build())) {
            ByteBuffer out = ByteBuffer.allocateDirect(BIG_ROOM);

            ctx.decompressDirectByteBufferStream(out, CodecFixtures.direct(frameOf(TRAINED_DICT)));

            ((java.nio.Buffer) out).flip();
            assertArrayEquals(SAMPLE, CodecFixtures.bytes(out));
        }
    }

    private static byte[] frameOf(byte[] dict) {
        return compress(ZstdCompressOptions.builder().dict(dict).build(), SAMPLE);
    }

    interface Conflict {
        void apply(ZstdDecompressOptions.Builder builder, ZstdDictDecompress prepared);
    }

    private static Arguments conflict(String name, Conflict conflict) {
        return Arguments.of(Named.of(name, conflict));
    }

    private static Arguments setting(String name, Consumer<ZstdDecompressOptions.Builder> setting) {
        return Arguments.of(Named.of(name, setting));
    }

    static Stream<Arguments> contextAndOneShotReaders() {
        ZstdDecompressOptions defaults = ZstdDecompressOptions.builder().build();
        return Stream.of(
            reader("ZstdDecompressCtx", f -> {
                try (ZstdDecompressCtx ctx = new ZstdDecompressCtx()) {
                    return ctx.decompress(f, NOISE.length);
                }
            }),
            reader("ZstdDecompressCtx(options), direct", f -> {
                try (ZstdDecompressCtx ctx = new ZstdDecompressCtx(defaults)) {
                    return bytes(ctx.decompress(direct(f), NOISE.length));
                }
            }),
            reader("ZstdDecompressCtx stream", f -> {
                try (ZstdDecompressCtx ctx = new ZstdDecompressCtx()) {
                    ByteBuffer out = ByteBuffer.allocateDirect(BIG_ROOM);
                    ctx.decompressDirectByteBufferStream(out, direct(f));
                    return flipped(out);
                }
            }),
            reader("Zstd.decompress(src)", Zstd::decompress),
            reader("Zstd.decompress(src, size)", f -> Zstd.decompress(f, NOISE.length)),
            reader("Zstd.decompressFrame", Zstd::decompressFrame),
            reader("Zstd.decompress(ByteBuffer, size)", f -> bytes(Zstd.decompress(direct(f), NOISE.length))),
            reader("Zstd.decompressByteArray", f -> {
                byte[] out = new byte[NOISE.length];
                checked(Zstd.decompressByteArray(out, 0, out.length, f, 0, f.length));
                return out;
            }),
            reader("Zstd.decompressDirectByteBuffer", f -> {
                ByteBuffer out = ByteBuffer.allocateDirect(NOISE.length);
                checked(Zstd.decompressDirectByteBuffer(out, 0, NOISE.length, direct(f), 0, f.length));
                return bytes(out);
            }),
            reader("Zstd.decompressUsingDict", f -> {
                byte[] out = new byte[NOISE.length];
                checked(Zstd.decompressUsingDict(out, 0, f, 0, f.length, SMALL_DICT));
                return out;
            }),
            reader("Zstd.decompressFastDict", f -> {
                byte[] out = new byte[NOISE.length];
                try (ZstdDictDecompress dict = new ZstdDictDecompress(SMALL_DICT)) {
                    checked(Zstd.decompressFastDict(out, 0, f, 0, f.length, dict));
                }
                return out;
            }));
    }

    static Stream<Arguments> streamReaders() {
        ZstdDecompressOptions defaults = ZstdDecompressOptions.builder().build();
        return Stream.of(
            reader("ZstdInputStream", f -> readStream(new ZstdInputStream(new ByteArrayInputStream(f)))),
            reader("ZstdInputStream(in, options)", f -> readStream(new ZstdInputStream(new ByteArrayInputStream(f), defaults))),
            reader("ZstdInputStreamNoFinalizer", f -> readStream(new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(f)))),
            reader("ZstdBufferDecompressingStream", f -> {
                try (ZstdBufferDecompressingStream in = new ZstdBufferDecompressingStream(ByteBuffer.wrap(f))) {
                    ByteBuffer out = ByteBuffer.allocate(BIG_ROOM);
                    while (in.hasRemaining()) {
                        in.read(out);
                    }
                    return flipped(out);
                }
            }),
            reader("ZstdBufferDecompressingStreamNoFinalizer(source, options)", f -> {
                try (ZstdBufferDecompressingStreamNoFinalizer in = new ZstdBufferDecompressingStreamNoFinalizer(ByteBuffer.wrap(f), defaults)) {
                    ByteBuffer out = ByteBuffer.allocate(BIG_ROOM);
                    while (in.hasRemaining()) {
                        in.read(out);
                    }
                    return flipped(out);
                }
            }),
            reader("ZstdDirectBufferDecompressingStream", f -> {
                try (ZstdDirectBufferDecompressingStream in = new ZstdDirectBufferDecompressingStream(direct(f))) {
                    ByteBuffer out = ByteBuffer.allocateDirect(BIG_ROOM);
                    while (in.hasRemaining()) {
                        in.read(out);
                    }
                    return flipped(out);
                }
            }),
            reader("ZstdDirectBufferDecompressingStreamNoFinalizer(source, options)", f -> {
                try (ZstdDirectBufferDecompressingStreamNoFinalizer in = new ZstdDirectBufferDecompressingStreamNoFinalizer(direct(f), defaults)) {
                    ByteBuffer out = ByteBuffer.allocateDirect(BIG_ROOM);
                    while (in.hasRemaining()) {
                        in.read(out);
                    }
                    return flipped(out);
                }
            }));
    }

    @ParameterizedTest
    @MethodSource({"contextAndOneShotReaders", "streamReaders"})
    void everyReaderReportsAChangedByte(Reader reader) throws Exception {
        byte[] frame = compress(ZstdCompressOptions.builder().build(), NOISE);
        assertArrayEquals(NOISE, reader.read(frame));
        frame[frame.length / 2] ^= 1;

        Exception e = assertThrows(Exception.class, () -> reader.read(frame));

        assertEquals(Zstd.getErrorName(-Zstd.errChecksumWrong()), e.getMessage());
    }

    @ParameterizedTest
    @MethodSource("com.esamtrade.zstd.CodecFixtures#decompressingStreams")
    void aStreamRefusesAValueOutOfBoundsAndKeepsNothing(DecompressorMaker maker) {
        CountingPool pool = new CountingPool();
        try (ZstdDictDecompress dict = new ZstdDictDecompress(SMALL_DICT)) {
            ZstdDecompressOptions options = ZstdDecompressOptions.builder().dicts(dict).windowLogMax(100).build();

            ZstdIOException e = assertThrowsExactly(ZstdIOException.class, () -> maker.make(options, pool));

            assertEquals(Zstd.errParameterOutOfBound(), e.getErrorCode());
        }
        assertEquals(pool.taken, pool.returned);
    }
}
