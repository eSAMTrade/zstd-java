package com.esamtrade.zstd;

import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static com.esamtrade.zstd.CodecFixtures.direct;
import static com.esamtrade.zstd.CodecFixtures.target;
import static com.esamtrade.zstd.SeekableFiles.json;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Sequence producers written in Java, which only the classes for JDK 22+ can call. */
class CompressionNativeTest {

    private static final byte[] DATA = json(300_000);

    /**
     * Finds nothing: each block is only literals. Also starts a GC, which moves arrays, and waits for those that JNI holds.
     * With an offset, all of a block is instead one match, that far back.
     */
    private static final class JavaProducer implements SequenceProducer, AutoCloseable {
        private final Arena arena = Arena.ofShared();
        int calls;
        boolean fail;
        int matchOffset;
        /** Called once, from inside the next call of zstd. */
        Call inside;
        /** What that threw: nothing can be thrown through zstd. */
        Throwable refusal;

        @SuppressWarnings("unused")
        long produce(MemorySegment state, MemorySegment sequences, long capacity, MemorySegment src, long srcSize,
                     MemorySegment dict, long dictSize, int level, long windowSize) {
            calls++;
            System.gc();
            callFromInside();
            assertEquals(42, state.address());
            boolean matches = matchOffset != 0;
            MemorySegment out = sequences.reinterpret(32);
            out.fill((byte) 0); // a second sequence of zeros ends a block that has a match
            out.set(ValueLayout.JAVA_INT, 0, matchOffset);
            out.set(ValueLayout.JAVA_INT, 4, matches ? 0 : (int) srcSize); // literals
            out.set(ValueLayout.JAVA_INT, 8, matches ? (int) srcSize : 0); // match
            return fail ? -1 : matches ? 2 : 1;
        }

        private void callFromInside() {
            Call call = inside;
            inside = null;
            if (call != null) {
                try {
                    call.run();
                } catch (Throwable e) {
                    refusal = e;
                }
            }
        }

        @Override
        public long getFunctionPointer() {
            assumeTrue(ValueLayout.ADDRESS.byteSize() == 8, "a size_t is a long here");
            Class<?> pointer = MemorySegment.class;
            try {
                MethodHandle target = MethodHandles.lookup().bind(this, "produce", MethodType.methodType(long.class, pointer,
                    pointer, long.class, pointer, long.class, pointer, long.class, int.class, long.class));
                return Linker.nativeLinker().upcallStub(target, FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS,
                    ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG), arena).address();
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }

        @Override
        public long createState() {
            return 42;
        }

        @Override
        public void freeState(long state) {
        }

        @Override
        public void close() {
            arena.close();
        }
    }

    /** The JVM ended with a fatal error, since the call to zstd was one that must not call Java back. */
    @Test
    void aSequenceProducerCanBeJavaCode() {
        try (JavaProducer producer = new JavaProducer(); ZstdCompressCtx ctx = create(producer)) {
            byte[] compressed = ctx.compress(DATA);

            assertArrayEquals(DATA, Zstd.decompress(compressed));
            assertEquals(3, producer.calls);
        }
    }

    @Test
    void theProducerAlsoWorksWithArraysAtAnOffset() {
        try (JavaProducer producer = new JavaProducer(); ZstdCompressCtx ctx = create(producer)) {
            byte[] compressed = ctx.compress(DATA);
            byte[] target = new byte[2 * DATA.length];

            assertEquals(compressed.length, ctx.compressByteArray(target, 5, target.length - 5, DATA, 0, DATA.length));

            assertArrayEquals(compressed, Arrays.copyOfRange(target, 5, 5 + compressed.length));
        }
    }

    @Test
    void aTargetThatIsTooSmallIsAnError() {
        try (JavaProducer producer = new JavaProducer(); ZstdCompressCtx ctx = create(producer)) {
            byte[] target = new byte[105];

            assertThrows(ZstdException.class, () -> ctx.compressByteArray(target, 5, 100, DATA, 0, DATA.length));
        }
    }

    @Test
    void directBuffersGiveTheSameFrame() {
        try (JavaProducer producer = new JavaProducer(); ZstdCompressCtx ctx = create(producer)) {
            byte[] compressed = ctx.compress(DATA);

            assertEquals(ByteBuffer.wrap(compressed), ctx.compress(direct(DATA)));
        }
    }

    @Test
    void aProducerThatFailsIsAnError() {
        try (JavaProducer producer = new JavaProducer(); ZstdCompressCtx ctx = create(producer)) {
            producer.fail = true;

            assertThrows(ZstdException.class, () -> ctx.compress(DATA));
        }
    }

    @Test
    void zstdTakesOverFromAProducerThatFailsWhenAskedTo() {
        try (JavaProducer producer = new JavaProducer(); ZstdCompressCtx ctx = create(producer)) {
            int literalsOnly = ctx.compress(DATA).length;
            producer.fail = true;
            ZstdCompressOptions withFallback = ZstdCompressOptions.builder().sequenceProducer(producer).sequenceProducerFallback(true).build();

            byte[] fallback = SettingsFixtures.compress(withFallback, DATA);

            assertTrue(fallback.length < literalsOnly / 2, fallback.length + " and " + literalsOnly);
        }
    }

    /** The producer starts a GC: the stream must not hold an array of Java during the call that runs it. */
    @Test
    void theProducerOfAnOutputStreamCanBeJavaCode() throws IOException {
        try (JavaProducer producer = new JavaProducer()) {
            byte[] compressed = SettingsFixtures.writeStream(ZstdCompressOptions.builder().sequenceProducer(producer).build(), DATA);

            assertTrue(producer.calls > 0);
            assertArrayEquals(DATA, Zstd.decompress(compressed, DATA.length));
        }
    }

    @Test
    void validateSequencesRefusesWhatTheProducerGetsWrong() {
        try (JavaProducer producer = new JavaProducer()) {
            producer.matchOffset = 1 << 30; // farther back than any window
            ZstdCompressOptions options = ZstdCompressOptions.builder().sequenceProducer(producer)
                .validateSequences(Zstd.ParamSwitch.ENABLE).build();

            assertThrows(ZstdException.class, () -> SettingsFixtures.compress(options, DATA));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void aSequenceProducerInJavaWithAnyBuffers(int kinds) {
        try (JavaProducer producer = new JavaProducer();
             ZstdCompressCtx ctx = new ZstdCompressCtx(ZstdCompressOptions.builder().sequenceProducer(producer).build())) {
            int room = 400_000;
            ByteBuffer src = (kinds & 1) == 0 ? ByteBuffer.wrap(DATA) : direct(DATA);
            ByteBuffer dst = (kinds & 2) == 0 ? ByteBuffer.allocate(room) : ByteBuffer.allocateDirect(room);
            dst.position(3);
            for (int end = 100_000; end < DATA.length; end += 100_000) {
                src.limit(end);
                ctx.compressByteBufferStream(dst, src, EndDirective.CONTINUE);
                assertEquals(end, src.position());
            }
            src.limit(DATA.length);
            int full = dst.limit();
            dst.limit(dst.position() + 10);
            assertEquals(false, ctx.compressByteBufferStream(dst, src, EndDirective.END));
            dst.limit(full);
            assertEquals(true, ctx.compressByteBufferStream(dst, src, EndDirective.END));
            assertTrue(producer.calls > 0);
            dst.flip().position(3);
            byte[] compressed = new byte[dst.remaining()];
            dst.get(compressed);
            assertArrayEquals(DATA, Zstd.decompress(compressed, DATA.length));
        }
    }

    static Stream<Arguments> callsOfAContext() {
        return Stream.of(
            call("close", ZstdCompressCtx::close),
            call("reset", ZstdCompressCtx::reset),
            call("compress", ctx -> ctx.compress(DATA)),
            call("compressByteArray", ctx -> ctx.compressByteArray(new byte[2 * DATA.length], 0, 2 * DATA.length, DATA, 0, DATA.length)),
            call("compressByteBufferStream",
                ctx -> ctx.compressByteBufferStream(ByteBuffer.allocate(DATA.length), ByteBuffer.wrap(DATA), EndDirective.END)),
            call("setPledgedSrcSize", ctx -> ctx.setPledgedSrcSize(1)),
            call("getFrameProgression", ZstdCompressCtx::getFrameProgression));
    }

    /** A close from there freed the context that zstd was working with, and the JVM crashed. */
    @ParameterizedTest
    @MethodSource("callsOfAContext")
    void aContextRefusesACallFromInsideItsProducer(Consumer<ZstdCompressCtx> call) {
        try (JavaProducer producer = new JavaProducer(); ZstdCompressCtx ctx = create(producer)) {
            producer.inside = () -> call.accept(ctx);

            byte[] compressed = ctx.compress(DATA);

            assertInstanceOf(IllegalStateException.class, producer.refusal);
            assertArrayEquals(DATA, Zstd.decompress(compressed, DATA.length));
        }
    }

    static Stream<Arguments> callsOfAStream() {
        return Stream.of(
            streamCall("close", ZstdOutputStream::close),
            streamCall("write", out -> out.write(DATA)),
            streamCall("flush", ZstdOutputStream::flush));
    }

    @ParameterizedTest
    @MethodSource("callsOfAStream")
    void anOutputStreamRefusesACallFromInsideItsProducer(StreamCall call) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (JavaProducer producer = new JavaProducer()) {
            try (ZstdOutputStream out = new ZstdOutputStream(bytes, ZstdCompressOptions.builder().sequenceProducer(producer).build())) {
                producer.inside = () -> call.run(out);

                out.write(DATA);
            }

            assertInstanceOf(IllegalStateException.class, producer.refusal);
            assertArrayEquals(DATA, Zstd.decompress(bytes.toByteArray(), DATA.length));
        }
    }

    private interface Call {
        void run() throws Exception;
    }

    private interface StreamCall {
        void run(ZstdOutputStream out) throws IOException;
    }

    private static Arguments call(String name, Consumer<ZstdCompressCtx> call) {
        return Arguments.of(Named.of(name, call));
    }

    private static Arguments streamCall(String name, StreamCall call) {
        return Arguments.of(Named.of(name, call));
    }

    private static ZstdCompressCtx create(JavaProducer producer) {
        return new ZstdCompressCtx(ZstdCompressOptions.builder().sequenceProducer(producer).build());
    }
}
