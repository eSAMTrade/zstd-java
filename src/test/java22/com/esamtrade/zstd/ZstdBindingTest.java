package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ZstdBindingTest {

    /** Scenario: no memory given, to every function that needs some. Expected: the exception about that, not one of ours around it. */
    @Test
    void anErrorOfTheCallerIsNotChanged() throws IllegalAccessException {
        int methods = 0;
        for (Method method : ZstdBinding.class.getDeclaredMethods()) {
            if (method.isSynthetic() || !Arrays.asList(method.getParameterTypes()).contains(MemorySegment.class)) {
                continue;
            }
            Object[] arguments = Arrays.stream(method.getParameterTypes()).map(ZstdBindingTest::nothing).toArray();
            method.setAccessible(true);
            Throwable e = assertThrows(InvocationTargetException.class, () -> method.invoke(null, arguments), method.getName()).getCause();
            assertInstanceOf(NullPointerException.class, e, method.getName());
            methods++;
        }
        assertEquals(33, methods);
        // The other trainer.
        assertThrows(NullPointerException.class, () -> ZstdBinding.trainDictionary(null, null, null, 0, true, 0));
    }

    @Test
    void errorsOfACall() {
        Object[][] calls = {
            {int.class, true, (Call) handle -> ZstdBinding.callInt("f", handle, 1)},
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

    /** What this platform has can lack on another. */
    @Test
    void aPlatformWithoutALinkerIsToldWhatToDo() {
        UnsupportedOperationException none = new UnsupportedOperationException("no linker");

        Throwable e = assertThrows(UnsupportedOperationException.class, () -> ZstdBinding.findLinker(() -> {
            throw none;
        }));

        assertSame(none, e.getCause());
        assertTrue(e.getMessage().contains("-Djdk.util.jar.enableMultiRelease=false"), e.getMessage());
    }

    @Test
    void aMissingSymbolIsAnError() {
        assertThrows(UnsatisfiedLinkError.class, () -> ZstdBinding.findSymbol("zstd_java_missing"));
    }

    @Test
    void aMissingStaticMethodIsAnError() {
        assertThrows(AssertionError.class, () -> ZstdBinding.findPublicStatic(Math.class, "missing", long.class, int.class));
    }

    @Test
    void anUnexpectedSizeTIsRefused() {
        for (MemoryLayout layout : new MemoryLayout[] {ValueLayout.JAVA_SHORT, null}) {
            assertThrows(UnsupportedOperationException.class, () -> ZstdBinding.requireSizeT(layout));
        }
    }

    /** A size_t has 4 bytes on a 32-bit platform. */
    @Test
    void sizesOf32Bits() {
        assertSame(ValueLayout.JAVA_INT, ZstdBinding.requireSizeT(ValueLayout.JAVA_INT));
        VarHandle size = ZstdBinding.createLongHandle(ValueLayout.JAVA_INT);
        MemorySegment memory = Arena.ofAuto().allocate(8);
        size.set(memory, 4L, 12L);
        assertEquals(12L, (long) size.get(memory, 4L));
        assertEquals(0, memory.get(ValueLayout.JAVA_INT, 0));
        memory.set(ValueLayout.JAVA_INT, 4, -1);
        assertEquals(0xFFFFFFFFL, (long) size.get(memory, 4L));
        assertThrows(ArithmeticException.class, () -> size.set(memory, 4L, 1L << 32));
    }

    private static Object nothing(Class<?> type) {
        return type == long.class ? (Object) 0L : type == int.class ? (Object) 0 : type == boolean.class ? (Object) false : null;
    }

    private interface Call {
        void with(MethodHandle handle);
    }
}
