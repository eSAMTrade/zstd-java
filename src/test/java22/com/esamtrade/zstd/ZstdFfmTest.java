package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.Arrays;

import static com.esamtrade.zstd.SeekableFiles.json;
import static com.esamtrade.zstd.ZstdRegressionTest.direct;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** What only the classes for JDK 22+ have, which call zstd without JNI. */
class ZstdFfmTest {

    private static final byte[] DATA = json(300_000);

    // ---------------------------------------------------------------- sequence producers in Java

    /** Finds nothing: each block is only literals. Also starts a GC, which moves arrays, and waits for those that JNI holds. */
    private static final class JavaProducer implements SequenceProducer, AutoCloseable {
        private final Arena arena = Arena.ofShared();
        int calls;
        boolean fail;

        @SuppressWarnings("unused")
        long produce(MemorySegment state, MemorySegment sequences, long capacity, MemorySegment src, long srcSize,
                     MemorySegment dict, long dictSize, int level, long windowSize) {
            calls++;
            System.gc();
            assertEquals(42, state.address());
            MemorySegment first = sequences.reinterpret(16);
            first.set(ValueLayout.JAVA_INT, 0, 0); // offset
            first.set(ValueLayout.JAVA_INT, 4, (int) srcSize); // literals
            first.set(ValueLayout.JAVA_INT, 8, 0); // match
            first.set(ValueLayout.JAVA_INT, 12, 0); // repeated offset
            return fail ? -1 : 1;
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
        try (JavaProducer producer = new JavaProducer(); ZstdCompressCtx ctx = new ZstdCompressCtx()) {
            ctx.registerSequenceProducer(producer);
            byte[] compressed = ctx.compress(DATA);
            assertArrayEquals(DATA, Zstd.decompress(compressed));
            assertEquals(3, producer.calls);
            byte[] target = new byte[2 * DATA.length];
            assertEquals(compressed.length, ctx.compressByteArray(target, 5, target.length - 5, DATA, 0, DATA.length));
            assertArrayEquals(compressed, Arrays.copyOfRange(target, 5, 5 + compressed.length));
            assertThrows(ZstdException.class, () -> ctx.compressByteArray(target, 5, 100, DATA, 0, DATA.length));
            ByteBuffer direct = ctx.compress(direct(DATA));
            assertEquals(ByteBuffer.wrap(compressed), direct);

            producer.fail = true;
            assertThrows(ZstdException.class, () -> ctx.compress(DATA));
            byte[] fallback = ctx.setSequenceProducerFallback(true).compress(DATA);
            assertTrue(fallback.length < compressed.length / 2, fallback.length + " and " + compressed.length);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void aSequenceProducerInJavaWithAnyBuffers(int kinds) {
        try (JavaProducer producer = new JavaProducer(); ZstdCompressCtx ctx = new ZstdCompressCtx()) {
            ctx.registerSequenceProducer(producer);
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

    // ---------------------------------------------------------------- ZstdBinding

    /** Scenario: no memory given, to every function that needs some. Expected: the exception about that, not one of ours around it. */
    @Test
    void anErrorOfTheCallerIsNotChanged() throws IllegalAccessException {
        int methods = 0;
        for (Method method : ZstdBinding.class.getDeclaredMethods()) {
            if (method.isSynthetic() || !Arrays.asList(method.getParameterTypes()).contains(MemorySegment.class)) {
                continue;
            }
            Object[] arguments = Arrays.stream(method.getParameterTypes()).map(ZstdFfmTest::nothing).toArray();
            method.setAccessible(true);
            Throwable e = assertThrows(InvocationTargetException.class, () -> method.invoke(null, arguments), method.getName()).getCause();
            assertInstanceOf(NullPointerException.class, e, method.getName());
            methods++;
        }
        assertTrue(methods > 30, methods + " methods");
        // The other trainer.
        assertThrows(NullPointerException.class, () -> ZstdBinding.trainDictionary(Arena.ofAuto(), null, null, null, 0, true, 0));
    }

    private static Object nothing(Class<?> type) {
        if (type == ZstdBinding.SizeTRef.class) {
            return ZstdBinding.SizeTRef.onHeap();
        }
        return type == long.class ? (Object) 0L : type == int.class ? (Object) 0 : type == boolean.class ? (Object) false : null;
    }

    private interface Call {
        void with(MethodHandle handle);
    }

    @Test
    void errorsOfACall() {
        Object[][] calls = {
            {int.class, false, (Call) handle -> ZstdBinding.callInt("f", handle)},
            {int.class, true, (Call) handle -> ZstdBinding.callInt("f", handle, 1)},
            {long.class, false, (Call) handle -> ZstdBinding.callLong("f", handle)},
            {long.class, true, (Call) handle -> ZstdBinding.callLong("f", handle, 1)},
            {MemorySegment.class, false, (Call) handle -> ZstdBinding.callPointer("f", handle)},
            {MemorySegment.class, true, (Call) handle -> ZstdBinding.callPointer("f", handle, 1)},
        };
        Throwable[] errors = {new IllegalStateException("closed"), new OutOfMemoryError("full"), new IOException("not possible")};
        for (Object[] call : calls) {
            for (Throwable error : errors) {
                MethodHandle handle = MethodHandles.throwException((Class<?>) call[0], error.getClass()).bindTo(error);
                if ((boolean) call[1]) {
                    handle = MethodHandles.dropArguments(handle, 0, long.class);
                }
                MethodHandle thrower = handle;
                Throwable thrown = assertThrows(Throwable.class, () -> ((Call) call[2]).with(thrower));
                if (error instanceof IOException) {
                    assertInstanceOf(AssertionError.class, thrown);
                    assertEquals("Call to f failed", thrown.getMessage());
                    thrown = thrown.getCause();
                }
                assertSame(error, thrown);
            }
        }
    }

    /** What this platform has everything of can lack on another. */
    @Test
    void whatAPlatformCanLack() {
        UnsupportedOperationException none = new UnsupportedOperationException("no linker");
        Throwable e = assertThrows(UnsupportedOperationException.class, () -> ZstdBinding.linker(() -> {
            throw none;
        }));
        assertSame(none, e.getCause());
        assertTrue(e.getMessage().contains("-Djdk.util.jar.enableMultiRelease=false"), e.getMessage());
        assertThrows(UnsatisfiedLinkError.class, () -> ZstdBinding.symbol("zstd_java_missing"));
        assertThrows(AssertionError.class, () -> ZstdBinding.publicStatic(Math.class, "missing", long.class, int.class));
        for (MemoryLayout layout : new MemoryLayout[] {ValueLayout.JAVA_SHORT, null}) {
            assertThrows(UnsupportedOperationException.class, () -> ZstdBinding.sizeT(layout));
        }
    }

    /** A size_t has 4 bytes on a 32-bit platform. */
    @Test
    void sizesOf32Bits() {
        assertSame(ValueLayout.JAVA_INT, ZstdBinding.sizeT(ValueLayout.JAVA_INT));
        VarHandle size = ZstdBinding.asLong(ValueLayout.JAVA_INT);
        MemorySegment memory = Arena.ofAuto().allocate(8);
        size.set(memory, 4L, 12L);
        assertEquals(12L, (long) size.get(memory, 4L));
        assertEquals(0, memory.get(ValueLayout.JAVA_INT, 0));
        memory.set(ValueLayout.JAVA_INT, 4, -1);
        assertEquals(0xFFFFFFFFL, (long) size.get(memory, 4L));
        assertThrows(ArithmeticException.class, () -> size.set(memory, 4L, 1L << 32));
    }
}
