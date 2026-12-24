package com.esamtrade.zstd;

import com.esamtrade.zstd.util.Native;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.GroupLayout;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.function.Supplier;

/**
 * libzstd downcall bindings shared by the FFM implementations.
 * <p>
 * Package-private on purpose: this type exists only under META-INF/versions/22, so making it public would give a JDK 22+ consumer an API that no other runtime has.
 */
final class ZstdBinding {

    static {
        Native.load();
    }

    private ZstdBinding() {
    }

    /**
     * Most that a critical call is given to read or write, about 0.5 ms of decompression. Such a call can take arrays without a copy, but the JVM cannot stop its thread, and a GC,
     * for example, makes all the other threads wait for that: the call has to be short. For more, on arrays, there are the JNI functions, which do not have this effect. Not
     * several short calls instead: zstd does not do the same when it gets a frame in parts.
     * <p>
     * Compression is never critical: only 128 KiB can take 40 ms at the highest level. Loading a dictionary is not either, as it takes much longer than what JNI adds. Native
     * memory needs no critical calls.
     */
    static final int MAX_CRITICAL_DECOMPRESS = 1024 * 1024;

    static boolean isShort(long dstSize, long srcSize) {
        return Math.max(dstSize, srcSize) <= MAX_CRITICAL_DECOMPRESS;
    }

    private static final @NotNull Linker LINKER = findLinker(Linker::nativeLinker);

    private static final @NotNull SymbolLookup LOOKUP = SymbolLookup.loaderLookup();

    /* libzstd deals in size_t, which FFM has no layout for - the linker knows the platform's. Every specialized ABI linker is 64-bit, but a platform without one falls back to
     * the libffi FallbackLinker, whose size_t is the platform's: 4 bytes on a 32-bit JDK (Debian ships such builds for i386 and armhf). Java has no 32-bit-wide `long`, so the
     * signatures below stay 64-bit and the width difference is absorbed in `adapt` instead. */
    private static final @NotNull ValueLayout C_SIZE_T = requireSizeT(findCanonicalLayout("size_t"));

    /* `unsigned long long` is 8 bytes everywhere, but its ABI alignment is not: the System V i386 ABI aligns it to 4. Taken from the linker rather than written as
     * ValueLayout.JAVA_LONG so the struct below and the pledged-size argument carry the platform's alignment. */
    private static final ValueLayout.@NotNull OfLong C_LONG_LONG = (ValueLayout.OfLong) findCanonicalLayout("long long");

    /* Declared ahead of every downcall handle below: `adapt` reads it while they initialize, and static initializers run in source order. */
    private static final @NotNull MethodHandle INT_TO_UNSIGNED_LONG = findPublicStatic(Integer.class, "toUnsignedLong", long.class, int.class);

    /** Reads and writes a size_t in memory, as a long. */
    private static final @NotNull VarHandle SIZE_T = createLongHandle(C_SIZE_T);

    private static @Nullable MemoryLayout findCanonicalLayout(@NotNull String type) {
        return LINKER.canonicalLayouts().get(type);
    }

    static @NotNull MethodHandle findPublicStatic(@NotNull Class<?> type, @NotNull String name, @NotNull Class<?> result, @NotNull Class<?> argument) {
        try {
            MethodType methodType = MethodType.methodType(result, argument);
            return MethodHandles.publicLookup().findStatic(type, name, methodType);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(type + "." + name + " is missing", e);
        }
    }

    static @NotNull VarHandle createLongHandle(@NotNull ValueLayout layout) {
        VarHandle handle = layout.varHandle();
        if (layout instanceof ValueLayout.OfInt) {
            MethodHandle longToInt = findPublicStatic(Math.class, "toIntExact", int.class, long.class);
            return MethodHandles.filterValue(handle, longToInt, INT_TO_UNSIGNED_LONG);
        }
        return handle;
    }

    static @NotNull Linker findLinker(@NotNull Supplier<Linker> nativeLinker) {
        try {
            return nativeLinker.get();
        } catch (UnsupportedOperationException e) {
            /* Multi-Release dispatch is by JDK feature version alone, so a JDK 22+ platform that cannot do FFM still gets these classes rather than the JNI ones. The property
             * is what puts it back on the JNI implementation; it is read once at startup and applies to every jar in the JVM. Reached on JDKs built without libffi and without a
             * specialized linker - BellSoft's 32-bit builds, for instance. */
            throw new UnsupportedOperationException(
                    "The zstd-java FFM implementation needs an FFM Linker, which this platform does not have. Start the JVM with -Djdk.util.jar.enableMultiRelease=false to use"
                            + " the JNI implementation instead.", e);
        }
    }

    static @NotNull ValueLayout requireSizeT(@Nullable MemoryLayout layout) {
        if (layout instanceof ValueLayout.OfLong || layout instanceof ValueLayout.OfInt) {
            return (ValueLayout) layout;
        }
        throw new UnsupportedOperationException("Unexpected size_t layout " + layout);
    }

    /** What to throw. An error of the caller, such as memory of a closed arena, goes on as it is. */
    private static @NotNull RuntimeException toUnchecked(@NotNull String function, @NotNull Throwable t) {
        if (t instanceof RuntimeException) {
            return (RuntimeException) t;
        }
        if (t instanceof Error) {
            throw (Error) t;
        }
        throw new AssertionError("Call to " + function + " failed", t);
    }

    /* For calls that need no more speed: in the other methods the handle is a constant, whatever the JIT compiler inlines. */

    static int callInt(@NotNull String function, @NotNull MethodHandle handle, long argument) {
        try {
            return (int) handle.invokeExact(argument);
        } catch (Throwable t) {
            throw toUnchecked(function, t);
        }
    }

    static long callLong(@NotNull String function, @NotNull MethodHandle handle, long argument) {
        try {
            return (long) handle.invokeExact(argument);
        } catch (Throwable t) {
            throw toUnchecked(function, t);
        }
    }

    static @NotNull MemorySegment callPointer(@NotNull String function, @NotNull MethodHandle handle) {
        try {
            return (MemorySegment) handle.invokeExact();
        } catch (Throwable t) {
            throw toUnchecked(function, t);
        }
    }

    static @NotNull MemorySegment callPointer(@NotNull String function, @NotNull MethodHandle handle, long argument) {
        try {
            return (MemorySegment) handle.invokeExact(argument);
        } catch (Throwable t) {
            throw toUnchecked(function, t);
        }
    }

    private static long callLong(@NotNull String function, @NotNull MethodHandle handle, @NotNull MemorySegment pointer) {
        try {
            return (long) handle.invokeExact(pointer);
        } catch (Throwable t) {
            throw toUnchecked(function, t);
        }
    }

    private static long callLong(@NotNull String function, @NotNull MethodHandle handle, @NotNull MemorySegment pointer, @NotNull MemorySegment other) {
        try {
            return (long) handle.invokeExact(pointer, other);
        } catch (Throwable t) {
            throw toUnchecked(function, t);
        }
    }

    private static long callLong(@NotNull String function, @NotNull MethodHandle handle, @NotNull MemorySegment pointer, int parameter, int value) {
        try {
            return (long) handle.invokeExact(pointer, parameter, value);
        } catch (Throwable t) {
            throw toUnchecked(function, t);
        }
    }

    /**
     * Makes a downcall handle match {@code javaType}, which types every size_t as {@code long}. A no-op where size_t is 64-bit. Where it is 32-bit the handle really takes and
     * returns {@code int}, and two steps, in this order, fix that: <ol>
     * <li><b>The return value</b> is widened by {@code filterReturnValue}, using {@code Integer.toUnsignedLong}. Unsigned because that is what the JNI build's
     *     {@code (jlong) size_t} produces, so {@code Zstd.isError} sees the same value in both builds. This has to happen first, because - despite the name -
     *     {@code explicitCastArguments} converts the return value as well, and it would use the plain {@code (long) anInt} widening, which sign-extends.</li>
     * <li><b>The arguments</b> are narrowed to {@code int} by {@code explicitCastArguments}, which by then finds the return type already right and leaves it alone. Narrowing is
     *     safe here because every size_t argument is a length or an offset. It is also why the call is not {@code asType}, which refuses a narrowing primitive cast.</li> </ol>
     */
    private static @NotNull MethodHandle adapt(@NotNull MethodHandle handle, @NotNull MethodType javaType) {
        MethodHandle adapted = handle;
        if (adapted.type().returnType() == int.class && javaType.returnType() == long.class) {
            adapted = MethodHandles.filterReturnValue(adapted, INT_TO_UNSIGNED_LONG);
        }
        return MethodHandles.explicitCastArguments(adapted, javaType);
    }

    /** @param layout of the C type, or null for void */
    private record CType(@Nullable MemoryLayout layout, @NotNull Class<?> javaType) {
    }

    private static final @NotNull CType VOID = new CType(null, void.class);
    private static final @NotNull CType POINTER = new CType(ValueLayout.ADDRESS, MemorySegment.class);
    private static final @NotNull CType INT = new CType(ValueLayout.JAVA_INT, int.class);
    private static final @NotNull CType UNSIGNED = new CType(ValueLayout.JAVA_INT, long.class);
    private static final @NotNull CType LONG_LONG = new CType(C_LONG_LONG, long.class);
    private static final @NotNull CType SIZE = new CType(C_SIZE_T, long.class);

    private static @NotNull MethodHandle createDowncall(@NotNull String name, @NotNull CType result, @NotNull CType @NotNull ... arguments) {
        Linker.Option[] options = {};
        return link(name, options, result, arguments);
    }

    /** See {@link #MAX_CRITICAL_DECOMPRESS}. */
    private static @NotNull MethodHandle createCriticalDowncall(@NotNull String name, @NotNull CType result, @NotNull CType @NotNull ... arguments) {
        Linker.Option[] options = {Linker.Option.critical(true)};
        return link(name, options, result, arguments);
    }

    private static @NotNull MethodHandle link(@NotNull String name, Linker.Option @NotNull [] options, @NotNull CType result, @NotNull CType @NotNull [] arguments) {
        MemoryLayout[] layouts = Arrays.stream(arguments).map(CType::layout).toArray(MemoryLayout[]::new);
        Class<?>[] javaTypes = Arrays.stream(arguments).map(CType::javaType).toArray(Class<?>[]::new);
        MethodType javaType = MethodType.methodType(result.javaType, javaTypes);
        if (result.layout instanceof GroupLayout) { // the handle also takes where to put the struct
            javaType = javaType.insertParameterTypes(0, SegmentAllocator.class);
        }
        FunctionDescriptor descriptor = result.layout == null ? FunctionDescriptor.ofVoid(layouts) : FunctionDescriptor.of(result.layout, layouts);
        MemorySegment symbol = findSymbol(name);
        MethodHandle handle = LINKER.downcallHandle(symbol, descriptor, options);
        return adapt(handle, javaType);
    }

    static @NotNull MemorySegment findSymbol(@NotNull String name) {
        return LOOKUP.find(name).orElseThrow(() -> new UnsatisfiedLinkError("Cannot find the symbol " + name));
    }

    private static final @NotNull MethodHandle zstd_java_compressBound = createDowncall("zstd_java_compressBound", SIZE, SIZE);
    private static final @NotNull MethodHandle zstd_java_isError = createDowncall("zstd_java_isError", INT, SIZE);
    private static final @NotNull MethodHandle zstd_java_getErrorName = createDowncall("zstd_java_getErrorName", POINTER, SIZE);
    private static final @NotNull MethodHandle zstd_java_getErrorCode = createDowncall("zstd_java_getErrorCode", INT, SIZE);

    private static final @NotNull MethodHandle zstd_java_createCCtx = createDowncall("zstd_java_createCCtx", POINTER);
    private static final @NotNull MethodHandle zstd_java_freeCCtx = createDowncall("zstd_java_freeCCtx", SIZE, POINTER);
    private static final @NotNull MethodHandle zstd_java_CCtx_resetSession = createDowncall("zstd_java_CCtx_resetSession", SIZE, POINTER);
    private static final @NotNull MethodHandle zstd_java_CCtx_setParameter = createDowncall("zstd_java_CCtx_setParameter", SIZE, POINTER, INT, INT);
    private static final @NotNull MethodHandle zstd_java_CCtx_refCDict = createDowncall("zstd_java_CCtx_refCDict", SIZE, POINTER, POINTER);
    private static final @NotNull MethodHandle zstd_java_CCtx_setPledgedSrcSize = createDowncall("zstd_java_CCtx_setPledgedSrcSize", SIZE, POINTER, LONG_LONG);
    private static final @NotNull MethodHandle zstd_java_registerSequenceProducer = createDowncall("zstd_java_registerSequenceProducer", VOID, POINTER, POINTER, POINTER);

    private static final @NotNull MethodHandle zstd_java_createDCtx = createDowncall("zstd_java_createDCtx", POINTER);
    private static final @NotNull MethodHandle zstd_java_freeDCtx = createDowncall("zstd_java_freeDCtx", SIZE, POINTER);
    private static final @NotNull MethodHandle zstd_java_DCtx_resetSession = createDowncall("zstd_java_DCtx_resetSession", SIZE, POINTER);
    private static final @NotNull MethodHandle zstd_java_DCtx_setParameter = createDowncall("zstd_java_DCtx_setParameter", SIZE, POINTER, INT, INT);
    private static final @NotNull MethodHandle zstd_java_DCtx_refDDict = createDowncall("zstd_java_DCtx_refDDict", SIZE, POINTER, POINTER);

    /* Not critical: making a dictionary for compression takes long at high levels, and one made by reference keeps the pointer after the call. */
    private static final @NotNull MethodHandle zstd_java_createCDict = createDowncall("zstd_java_createCDict", POINTER, POINTER, SIZE, INT, INT, INT);
    private static final @NotNull MethodHandle zstd_java_freeCDict = createDowncall("zstd_java_freeCDict", SIZE, POINTER);
    private static final @NotNull MethodHandle zstd_java_createDDict = createDowncall("zstd_java_createDDict", POINTER, POINTER, SIZE, INT, INT);
    private static final @NotNull MethodHandle zstd_java_freeDDict = createDowncall("zstd_java_freeDDict", SIZE, POINTER);

    /* Not critical, so only for native memory. A sequence producer can also call back into Java, which a critical call must not do. */
    private static final @NotNull MethodHandle zstd_java_compress = createDowncall("zstd_java_compress", SIZE, POINTER, SIZE, POINTER, SIZE, INT, INT);
    private static final @NotNull MethodHandle zstd_java_compressCCtx = createDowncall("zstd_java_compressCCtx", SIZE, POINTER, POINTER, SIZE, POINTER, SIZE);
    private static final @NotNull MethodHandle zstd_java_compressStream = createDowncall("zstd_java_compressStream", LONG_LONG, POINTER, POINTER, INT, POINTER, INT, INT);

    private static final @NotNull MethodHandle zstd_java_decompress = createDowncall("zstd_java_decompress", SIZE, POINTER, SIZE, POINTER, SIZE);
    private static final @NotNull MethodHandle zstd_java_decompressDCtx = createDowncall("zstd_java_decompressDCtx", SIZE, POINTER, POINTER, SIZE, POINTER, SIZE);
    private static final @NotNull MethodHandle zstd_java_decompressDCtx_critical = createCriticalDowncall("zstd_java_decompressDCtx", SIZE, POINTER, POINTER, SIZE, POINTER, SIZE);
    private static final @NotNull MethodHandle zstd_java_decompressStream = createDowncall("zstd_java_decompressStream", LONG_LONG, POINTER, POINTER, INT, POINTER, INT);
    private static final @NotNull MethodHandle zstd_java_decompressStream_critical =
            createCriticalDowncall("zstd_java_decompressStream", LONG_LONG, POINTER, POINTER, INT, POINTER, INT);
    private static final @NotNull MethodHandle zstd_java_findFrameCompressedSize = createDowncall("zstd_java_findFrameCompressedSize", SIZE, POINTER, SIZE);
    private static final @NotNull MethodHandle zstd_java_findFrameCompressedSize_critical = createCriticalDowncall("zstd_java_findFrameCompressedSize", SIZE, POINTER, SIZE);

    /* These read only headers, so all are critical. */
    private static final @NotNull MethodHandle zstd_java_decompressedSize = createCriticalDowncall("zstd_java_decompressedSize", LONG_LONG, POINTER, SIZE, INT);
    private static final @NotNull MethodHandle zstd_java_getDictID_fromFrame = createCriticalDowncall("zstd_java_getDictID_fromFrame", UNSIGNED, POINTER, SIZE);
    private static final @NotNull MethodHandle zstd_java_getDictID_fromDict = createCriticalDowncall("zstd_java_getDictID_fromDict", UNSIGNED, POINTER, SIZE);

    /* Training can take long, so not critical. */
    private static final @NotNull MethodHandle zstd_java_trainFromBuffer = createDowncall("zstd_java_trainFromBuffer", SIZE, POINTER, SIZE, POINTER, POINTER, INT, INT, INT);

    /* ZSTD_frameProgression, returned by value. C_LONG_LONG rather than ValueLayout.JAVA_LONG for the reason C_SIZE_T exists: a descriptor has to describe the platform's C
     * type, and while `long long` is 8 bytes everywhere, the i386 ABI aligns it to 4 where JAVA_LONG would claim 8. JAVA_INT needs no such care - `int` is 4 bytes, 4-aligned,
     * everywhere. Offsets come out 0/8/16/24/32/36 and the size 40 either way. */
    private static final @NotNull GroupLayout ZSTD_frameProgression = createProgressionLayout();

    private static @NotNull GroupLayout createProgressionLayout() {
        MemoryLayout ingested = C_LONG_LONG.withName("ingested");
        MemoryLayout consumed = C_LONG_LONG.withName("consumed");
        MemoryLayout produced = C_LONG_LONG.withName("produced");
        MemoryLayout flushed = C_LONG_LONG.withName("flushed");
        MemoryLayout currentJobID = ValueLayout.JAVA_INT.withName("currentJobID");
        MemoryLayout activeWorkers = ValueLayout.JAVA_INT.withName("nbActiveWorkers");
        return MemoryLayout.structLayout(ingested, consumed, produced, flushed, currentJobID, activeWorkers);
    }

    private static long getProgressionOffset(@NotNull String field) {
        MemoryLayout.PathElement element = MemoryLayout.PathElement.groupElement(field);
        return ZSTD_frameProgression.byteOffset(element);
    }

    private static final long FP_INGESTED = getProgressionOffset("ingested");
    private static final long FP_CONSUMED = getProgressionOffset("consumed");
    private static final long FP_PRODUCED = getProgressionOffset("produced");
    private static final long FP_FLUSHED = getProgressionOffset("flushed");
    private static final long FP_CURRENT_JOB_ID = getProgressionOffset("currentJobID");
    private static final long FP_NB_ACTIVE_WORKERS = getProgressionOffset("nbActiveWorkers");

    /* Deliberately not critical(true), which would let the result buffer below be a heap array: Linker.Option.critical only promises that heap segments may be passed "as
     * addresses", i.e. as pointer arguments. A struct returned by value goes to a buffer the linker takes from a SegmentAllocator, and nothing says that may be on the heap. It
     * happens to work on linux/x86-64 and does not elsewhere - macos/aarch64 throws, and the i386 FallbackLinker silently writes the struct somewhere else and leaves the array
     * zeroed. */
    private static final @NotNull CType FRAME_PROGRESSION = new CType(ZSTD_frameProgression, MemorySegment.class);
    private static final @NotNull MethodHandle zstd_java_getFrameProgression = createDowncall("zstd_java_getFrameProgression", FRAME_PROGRESSION, POINTER);

    static long findFrameCompressedSize(@NotNull MemorySegment src) {
        try {
            long size = src.byteSize();
            return (long) zstd_java_findFrameCompressedSize.invokeExact(src, size);
        } catch (Throwable t) {
            throw toUnchecked("zstd_java_findFrameCompressedSize", t);
        }
    }

    /** {@link #findFrameCompressedSize} for an array too, but only a short one: see {@link #MAX_CRITICAL_DECOMPRESS}. */
    static long findFrameCompressedSizeCritical(@NotNull MemorySegment src) {
        try {
            long size = src.byteSize();
            return (long) zstd_java_findFrameCompressedSize_critical.invokeExact(src, size);
        } catch (Throwable t) {
            throw toUnchecked("zstd_java_findFrameCompressedSize", t);
        }
    }

    static long getDictIDFromFrame(@NotNull MemorySegment src) {
        try {
            long size = src.byteSize();
            return (long) zstd_java_getDictID_fromFrame.invokeExact(src, size);
        } catch (Throwable t) {
            throw toUnchecked("zstd_java_getDictID_fromFrame", t);
        }
    }

    static long getDictIDFromDict(@NotNull MemorySegment src) {
        try {
            long size = src.byteSize();
            return (long) zstd_java_getDictID_fromDict.invokeExact(src, size);
        } catch (Throwable t) {
            throw toUnchecked("zstd_java_getDictID_fromDict", t);
        }
    }

    static long compress(@NotNull MemorySegment dst, long capacity, @NotNull MemorySegment src, long size, int level, boolean checksum) {
        try {
            return (long) zstd_java_compress.invokeExact(dst, capacity, src, size, level, checksum ? 1 : 0);
        } catch (Throwable t) {
            throw toUnchecked("zstd_java_compress", t);
        }
    }

    static long decompress(@NotNull MemorySegment dst, long capacity, @NotNull MemorySegment src, long size) {
        try {
            return (long) zstd_java_decompress.invokeExact(dst, capacity, src, size);
        } catch (Throwable t) {
            throw toUnchecked("zstd_java_decompress", t);
        }
    }

    static long getFrameContentSize(@NotNull MemorySegment src, boolean magicless) {
        try {
            long size = src.byteSize();
            return (long) zstd_java_decompressedSize.invokeExact(src, size, magicless ? 1 : 0);
        } catch (Throwable t) {
            throw toUnchecked("zstd_java_decompressedSize", t);
        }
    }

    static @NotNull MemorySegment allocateSampleSizes(@NotNull Arena arena, int count) {
        return arena.allocate(C_SIZE_T, count);
    }

    static void setSampleSize(@NotNull MemorySegment sizes, int index, int size) {
        long offset = index * C_SIZE_T.byteSize();
        SIZE_T.set(sizes, offset, (long) size);
    }

    /** The segments must be native, and the samples have at least as many bytes as their sizes say. */
    static long trainDictionary(@NotNull MemorySegment dst, @NotNull MemorySegment samples, @NotNull MemorySegment sizes, int count, boolean legacy, int level) {
        try {
            long capacity = dst.byteSize();
            return (long) zstd_java_trainFromBuffer.invokeExact(dst, capacity, samples, sizes, count, legacy ? 1 : 0, level);
        } catch (Throwable t) {
            throw toUnchecked("zstd_java_trainFromBuffer", t);
        }
    }

    /** All of a direct buffer, whatever its position and limit are. Does not change them. */
    static @NotNull MemorySegment getWhole(@NotNull ByteBuffer buffer) {
        ByteBuffer whole = buffer.duplicate();
        whole.clear();
        return MemorySegment.ofBuffer(whole);
    }

    /** A part of a direct buffer, whatever its position and limit are. */
    static @NotNull MemorySegment getPart(@NotNull ByteBuffer buffer, int offset, int size) {
        return getWhole(buffer).asSlice(offset, size);
    }

    /** What remains in a direct buffer or, only for critical calls, in one with an array. */
    static @NotNull MemorySegment getRemaining(@NotNull ByteBuffer buffer) {
        // ofBuffer accepts both. But if it gets both, the JIT compiler can fail to remove its allocations, for direct buffers too.
        if (buffer.isDirect()) {
            return MemorySegment.ofBuffer(buffer);
        }
        byte[] array = buffer.array();
        int offset = buffer.arrayOffset() + buffer.position();
        int size = buffer.remaining();
        return getPart(array, offset, size);
    }

    /** Only for critical calls. */
    static @NotNull MemorySegment getPart(byte @NotNull [] array, int offset, int size) {
        return MemorySegment.ofArray(array).asSlice(offset, size);
    }

    static long compressBound(long srcSize) {
        return callLong("zstd_java_compressBound", zstd_java_compressBound, srcSize);
    }

    static boolean isErrorCode(long code) {
        return callInt("zstd_java_isError", zstd_java_isError, code) != 0;
    }

    static @NotNull String getErrorName(long code) {
        // libzstd owns this NUL-terminated static string. The pointer result has zero extent; allow scanning through its terminator, without owning or freeing the library's
        // storage. The Java String copies the bytes.
        return callPointer("zstd_java_getErrorName", zstd_java_getErrorName, code).reinterpret(Long.MAX_VALUE).getString(0);
    }

    static long getErrorCode(long code) {
        return callInt("zstd_java_getErrorCode", zstd_java_getErrorCode, code);
    }

    static @NotNull MemorySegment createCCtx() {
        return callPointer("zstd_java_createCCtx", zstd_java_createCCtx);
    }

    static long freeCCtx(@NotNull MemorySegment cctx) {
        return callLong("zstd_java_freeCCtx", zstd_java_freeCCtx, cctx);
    }

    static long resetCCtxSession(@NotNull MemorySegment cctx) {
        return callLong("zstd_java_CCtx_resetSession", zstd_java_CCtx_resetSession, cctx);
    }

    /** @param parameter one of the C_* values of {@link ZstdConstants} */
    static long setCCtxParameter(@NotNull MemorySegment cctx, int parameter, int value) {
        return callLong("zstd_java_CCtx_setParameter", zstd_java_CCtx_setParameter, cctx, parameter, value);
    }

    static long refCDict(@NotNull MemorySegment cctx, @NotNull MemorySegment cdict) {
        return callLong("zstd_java_CCtx_refCDict", zstd_java_CCtx_refCDict, cctx, cdict);
    }

    /** {@code dict} must be a native segment. */
    static @NotNull MemorySegment createCDict(@NotNull MemorySegment dict, boolean byReference, int contentType, int level) {
        try {
            long size = dict.byteSize();
            return (MemorySegment) zstd_java_createCDict.invokeExact(dict, size, byReference ? 1 : 0, contentType, level);
        } catch (Throwable t) {
            throw toUnchecked("zstd_java_createCDict", t);
        }
    }

    static long freeCDict(@NotNull MemorySegment cdict) {
        return callLong("zstd_java_freeCDict", zstd_java_freeCDict, cdict);
    }

    static @NotNull MemorySegment createDCtx() {
        return callPointer("zstd_java_createDCtx", zstd_java_createDCtx);
    }

    static long freeDCtx(@NotNull MemorySegment dctx) {
        return callLong("zstd_java_freeDCtx", zstd_java_freeDCtx, dctx);
    }

    static long resetDCtxSession(@NotNull MemorySegment dctx) {
        return callLong("zstd_java_DCtx_resetSession", zstd_java_DCtx_resetSession, dctx);
    }

    /** @param parameter one of the D_* values of {@link ZstdConstants} */
    static long setDCtxParameter(@NotNull MemorySegment dctx, int parameter, int value) {
        return callLong("zstd_java_DCtx_setParameter", zstd_java_DCtx_setParameter, dctx, parameter, value);
    }

    static long refDDict(@NotNull MemorySegment dctx, @NotNull MemorySegment ddict) {
        return callLong("zstd_java_DCtx_refDDict", zstd_java_DCtx_refDDict, dctx, ddict);
    }

    /** {@code dict} must be a native segment. */
    static @NotNull MemorySegment createDDict(@NotNull MemorySegment dict, boolean byReference, int contentType) {
        try {
            long size = dict.byteSize();
            return (MemorySegment) zstd_java_createDDict.invokeExact(dict, size, byReference ? 1 : 0, contentType);
        } catch (Throwable t) {
            throw toUnchecked("zstd_java_createDDict", t);
        }
    }

    static long freeDDict(@NotNull MemorySegment ddict) {
        return callLong("zstd_java_freeDDict", zstd_java_freeDDict, ddict);
    }

    static void registerSequenceProducer(@NotNull MemorySegment cctx, @NotNull MemorySegment state, @NotNull MemorySegment function) {
        try {
            zstd_java_registerSequenceProducer.invokeExact(cctx, state, function);
        } catch (Throwable t) {
            throw toUnchecked("zstd_java_registerSequenceProducer", t);
        }
    }

    static long setPledgedSrcSize(@NotNull MemorySegment cctx, long pledgedSrcSize) {
        try {
            return (long) zstd_java_CCtx_setPledgedSrcSize.invokeExact(cctx, pledgedSrcSize);
        } catch (Throwable t) {
            throw toUnchecked("zstd_java_CCtx_setPledgedSrcSize", t);
        }
    }

    /**
     * Builds the {@link ZstdFrameProgression} here rather than returning the struct, which is what the JNI implementation's {@code NewObject} does at the same point - minus its
     * {@code FindClass} and {@code GetMethodID}, which the C repeats on every call. The fields are read through the layout, which carries the platform's byte order: the two
     * {@code unsigned} members share one slot, so separating them by hand would be right only on a little-endian machine.
     *
     * @param arena where the struct goes; off-heap, see the comment on the handle
     */
    static @NotNull ZstdFrameProgression readFrameProgression(@NotNull MemorySegment cctx, @NotNull Arena arena) {
        MemorySegment progression;
        try {
            progression = (MemorySegment) zstd_java_getFrameProgression.invokeExact((SegmentAllocator) arena, cctx);
        } catch (Throwable t) {
            throw toUnchecked("zstd_java_getFrameProgression", t);
        }
        long ingested = progression.get(C_LONG_LONG, FP_INGESTED);
        long consumed = progression.get(C_LONG_LONG, FP_CONSUMED);
        long produced = progression.get(C_LONG_LONG, FP_PRODUCED);
        long flushed = progression.get(C_LONG_LONG, FP_FLUSHED);
        int currentJobID = progression.get(ValueLayout.JAVA_INT, FP_CURRENT_JOB_ID);
        int activeWorkers = progression.get(ValueLayout.JAVA_INT, FP_NB_ACTIVE_WORKERS);
        return new ZstdFrameProgression(ingested, consumed, produced, flushed, currentJobID, activeWorkers);
    }

    /** Compresses to a whole frame. {@code dst} and {@code src} must be native segments. */
    static long compressCCtx(@NotNull MemorySegment cctx, @NotNull MemorySegment dst, @NotNull MemorySegment src) {
        try {
            long capacity = dst.byteSize();
            long size = src.byteSize();
            return (long) zstd_java_compressCCtx.invokeExact(cctx, dst, capacity, src, size);
        } catch (Throwable t) {
            throw toUnchecked("zstd_java_compressCCtx", t);
        }
    }

    /**
     * {@code dst} and {@code src} must be native segments.
     *
     * @return a {@link StreamResult}
     */
    static long compressStream(@NotNull MemorySegment cctx, @NotNull MemorySegment dst, @NotNull MemorySegment src, int endOp) {
        try {
            int capacity = (int) dst.byteSize();
            int size = (int) src.byteSize();
            return (long) zstd_java_compressStream.invokeExact(cctx, dst, capacity, src, size, endOp);
        } catch (Throwable t) {
            throw toUnchecked("zstd_java_compressStream", t);
        }
    }

    /** Decompresses whole frames. {@code dst} and {@code src} must be native segments. */
    static long decompressDCtx(@NotNull MemorySegment dctx, @NotNull MemorySegment dst, @NotNull MemorySegment src) {
        try {
            long capacity = dst.byteSize();
            long size = src.byteSize();
            return (long) zstd_java_decompressDCtx.invokeExact(dctx, dst, capacity, src, size);
        } catch (Throwable t) {
            throw toUnchecked("zstd_java_decompressDCtx", t);
        }
    }

    /**
     * {@code dst} and {@code src} must be native segments. An error ends the frame: the next call starts a new one.
     *
     * @return a {@link StreamResult}
     */
    static long decompressStream(@NotNull MemorySegment dctx, @NotNull MemorySegment dst, @NotNull MemorySegment src) {
        try {
            int capacity = (int) dst.byteSize();
            int size = (int) src.byteSize();
            return (long) zstd_java_decompressStream.invokeExact(dctx, dst, capacity, src, size);
        } catch (Throwable t) {
            throw toUnchecked("zstd_java_decompressStream", t);
        }
    }

    /** {@link #decompressDCtx} for arrays too, but only if {@link #isShort} is true for them. */
    static long decompressDCtxCritical(@NotNull MemorySegment dctx, @NotNull MemorySegment dst, @NotNull MemorySegment src) {
        try {
            long capacity = dst.byteSize();
            long size = src.byteSize();
            return (long) zstd_java_decompressDCtx_critical.invokeExact(dctx, dst, capacity, src, size);
        } catch (Throwable t) {
            throw toUnchecked("zstd_java_decompressDCtx", t);
        }
    }

    /** {@link #decompressStream} for arrays too, but only if {@link #isShort} is true for them. */
    static long decompressStreamCritical(@NotNull MemorySegment dctx, @NotNull MemorySegment dst, @NotNull MemorySegment src) {
        try {
            int capacity = (int) dst.byteSize();
            int size = (int) src.byteSize();
            return (long) zstd_java_decompressStream_critical.invokeExact(dctx, dst, capacity, src, size);
        } catch (Throwable t) {
            throw toUnchecked("zstd_java_decompressStream", t);
        }
    }
}
