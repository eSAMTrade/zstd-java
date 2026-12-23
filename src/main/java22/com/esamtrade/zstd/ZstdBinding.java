package com.esamtrade.zstd;

import com.esamtrade.zstd.util.Native;

import org.jetbrains.annotations.NotNull;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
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
import java.util.function.Supplier;

/**
 * libzstd downcall bindings shared by the FFM implementations.
 * <p>
 * Package-private on purpose: this type exists only under
 * META-INF/versions/22, so making it public would give a JDK 22+ consumer an
 * API that no other runtime has.
 */
final class ZstdBinding {

    static {
        Native.load();
    }

    private ZstdBinding() {
    }

    /**
     * Most that a critical call is given to read or write, about 0.5 ms of decompression. Such a call can take
     * arrays without a copy, but the JVM cannot stop its thread, and a GC, for example, makes all the other
     * threads wait for that: the call has to be short. For more, on arrays, there are the JNI functions, which do
     * not have this effect. Not several short calls instead: zstd does not do the same when it gets a frame in parts.
     * <p>
     * Compression is never critical: only 128 KiB can take 40 ms at the highest level. Loading a dictionary is not
     * either, as it takes much longer than what JNI adds. Native memory needs no critical calls.
     */
    static final int MAX_CRITICAL_DECOMPRESS = 1024 * 1024;

    static boolean isShort(long dstSize, long srcSize) {
        return Math.max(dstSize, srcSize) <= MAX_CRITICAL_DECOMPRESS;
    }

    private static final Linker LINKER = linker(Linker::nativeLinker);

    private static final SymbolLookup LOOKUP = SymbolLookup.loaderLookup();

    /* libzstd deals in size_t, which FFM has no layout for - the linker knows the
     * platform's. Every specialized ABI linker is 64-bit, but a platform without
     * one falls back to the libffi FallbackLinker, whose size_t is the platform's:
     * 4 bytes on a 32-bit JDK (Debian ships such builds for i386 and armhf). Java
     * has no 32-bit-wide `long`, so the signatures below stay 64-bit and the width
     * difference is absorbed in `adapt` instead. */
    private static final ValueLayout C_SIZE_T = sizeT(LINKER.canonicalLayouts().get("size_t"));

    /** The bits a size_t has, and the one that is set only in errors. */
    private static final long SIZE_T_MASK = -1L >>> (64 - 8 * C_SIZE_T.byteSize());
    private static final long SIZE_T_SIGN = SIZE_T_MASK ^ (SIZE_T_MASK >>> 1);

    /* `unsigned long long` is 8 bytes everywhere, but its ABI alignment is not: the
     * System V i386 ABI aligns it to 4. Taken from the linker rather than written as
     * ValueLayout.JAVA_LONG so the struct below and the pledged-size argument carry
     * the platform's alignment. */
    private static final ValueLayout.OfLong C_LONG_LONG =
            (ValueLayout.OfLong) LINKER.canonicalLayouts().get("long long");

    /* Declared ahead of every downcall handle below: `adapt` reads it while they
     * initialize, and static initializers run in source order. */
    private static final MethodHandle INT_TO_UNSIGNED_LONG = publicStatic(Integer.class, "toUnsignedLong", long.class, int.class);

    /** Reads and writes a size_t in memory, as a long. */
    private static final VarHandle SIZE_T = asLong(C_SIZE_T);

    static MethodHandle publicStatic(@NotNull Class<?> type, @NotNull String name, @NotNull Class<?> result, @NotNull Class<?> argument) {
        try {
            return MethodHandles.publicLookup().findStatic(type, name, MethodType.methodType(result, argument));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(type + "." + name + " is missing", e);
        }
    }

    static VarHandle asLong(@NotNull ValueLayout layout) {
        VarHandle handle = layout.varHandle();
        if (layout instanceof ValueLayout.OfInt) {
            handle = MethodHandles.filterValue(handle, publicStatic(Math.class, "toIntExact", int.class, long.class),
                    INT_TO_UNSIGNED_LONG);
        }
        return handle;
    }

    static Linker linker(@NotNull Supplier<Linker> nativeLinker) {
        try {
            return nativeLinker.get();
        } catch (UnsupportedOperationException e) {
            /* Multi-Release dispatch is by JDK feature version alone, so a JDK 22+
             * platform that cannot do FFM still gets these classes rather than the
             * JNI ones. The property is what puts it back on the JNI
             * implementation; it is read once at startup and applies to every jar
             * in the JVM. Reached on JDKs built without libffi and without a
             * specialized linker - BellSoft's 32-bit builds, for instance. */
            throw new UnsupportedOperationException(
                    "The zstd-java FFM implementation needs an FFM Linker, which this platform does not"
                            + " have. Start the JVM with -Djdk.util.jar.enableMultiRelease=false to use"
                            + " the JNI implementation instead.", e);
        }
    }

    static ValueLayout sizeT(MemoryLayout layout) {
        if (layout instanceof ValueLayout.OfLong || layout instanceof ValueLayout.OfInt) {
            return (ValueLayout) layout;
        }
        throw new UnsupportedOperationException("Unexpected size_t layout " + layout);
    }

    /* ---- Calls: one method for each signature without a pointer argument ---- */

    /** What to throw. An error of the caller, such as memory of a closed arena, goes on as it is. */
    private static RuntimeException failed(@NotNull String function, @NotNull Throwable t) {
        if (t instanceof RuntimeException) {
            return (RuntimeException) t;
        }
        if (t instanceof Error) {
            throw (Error) t;
        }
        throw new AssertionError("Call to " + function + " failed", t);
    }

    static int callInt(@NotNull String function, @NotNull MethodHandle handle) {
        try {
            return (int) handle.invokeExact();
        } catch (Throwable t) {
            throw failed(function, t);
        }
    }

    static int callInt(@NotNull String function, @NotNull MethodHandle handle, long argument) {
        try {
            return (int) handle.invokeExact(argument);
        } catch (Throwable t) {
            throw failed(function, t);
        }
    }

    static long callLong(@NotNull String function, @NotNull MethodHandle handle) {
        try {
            return (long) handle.invokeExact();
        } catch (Throwable t) {
            throw failed(function, t);
        }
    }

    static long callLong(@NotNull String function, @NotNull MethodHandle handle, long argument) {
        try {
            return (long) handle.invokeExact(argument);
        } catch (Throwable t) {
            throw failed(function, t);
        }
    }

    static @NotNull MemorySegment callPointer(@NotNull String function, @NotNull MethodHandle handle) {
        try {
            return (MemorySegment) handle.invokeExact();
        } catch (Throwable t) {
            throw failed(function, t);
        }
    }

    static @NotNull MemorySegment callPointer(@NotNull String function, @NotNull MethodHandle handle, long argument) {
        try {
            return (MemorySegment) handle.invokeExact(argument);
        } catch (Throwable t) {
            throw failed(function, t);
        }
    }

    /**
     * Makes a downcall handle match {@code javaType}, which types every size_t as
     * {@code long}. A no-op where size_t is 64-bit. Where it is 32-bit the handle
     * really takes and returns {@code int}, and two steps, in this order, fix that:
     * <ol>
     * <li><b>The return value</b> is widened by {@code filterReturnValue}, using
     *     {@code Integer.toUnsignedLong}. Unsigned because that is what the JNI
     *     build's {@code (jlong) size_t} produces, so {@code Zstd.isError} sees the
     *     same value in both builds. This has to happen first, because - despite
     *     the name - {@code explicitCastArguments} converts the return value as
     *     well, and it would use the plain {@code (long) anInt} widening, which
     *     sign-extends.</li>
     * <li><b>The arguments</b> are narrowed to {@code int} by
     *     {@code explicitCastArguments}, which by then finds the return type
     *     already right and leaves it alone. Narrowing is safe here because every
     *     size_t argument is a length or an offset. It is also why the call is not
     *     {@code asType}, which refuses a narrowing primitive cast.</li>
     * </ol>
     */
    private static MethodHandle adapt(@NotNull MethodHandle handle, @NotNull MethodType javaType) {
        MethodHandle adapted = handle;
        if (adapted.type().returnType() == int.class && javaType.returnType() == long.class) {
            adapted = MethodHandles.filterReturnValue(adapted, INT_TO_UNSIGNED_LONG);
        }
        return MethodHandles.explicitCastArguments(adapted, javaType);
    }

    /* Read the native header constants once during class initialization, after
     * loading the library and initializing LINKER, LOOKUP and the handle adapter.
     * C getters keep these values in sync with the bundled zstd and its ABI;
     * callers use the cached fields without further native calls. */
    private static int readConstant(@NotNull String name) {
        String symbolName = "zstd_java_" + name;
        return callInt(symbolName, downcall(symbolName,
                FunctionDescriptor.of(ValueLayout.JAVA_INT), MethodType.methodType(int.class)));
    }

    /* ZSTD_EndDirective */
    static final int ZSTD_E_CONTINUE = readConstant("e_continue");
    static final int ZSTD_E_FLUSH = readConstant("e_flush");
    static final int ZSTD_E_END = readConstant("e_end");

    /* ZSTD_ResetDirective */
    static final int ZSTD_RESET_SESSION_ONLY = readConstant("reset_session_only");
    static final int ZSTD_RESET_SESSION_AND_PARAMETERS = readConstant("reset_session_and_parameters");

    /* ZSTD_cParameter */
    static final int ZSTD_C_COMPRESSION_LEVEL = readConstant("c_compressionLevel");
    static final int ZSTD_C_CONTENT_SIZE_FLAG = readConstant("c_contentSizeFlag");
    static final int ZSTD_C_CHECKSUM_FLAG = readConstant("c_checksumFlag");
    static final int ZSTD_C_DICT_ID_FLAG = readConstant("c_dictIDFlag");

    /* ZSTD_ErrorCode */
    static final int ZSTD_ERROR_DICTIONARY_WRONG = readConstant("error_dictionary_wrong");
    static final int ZSTD_ERROR_DST_SIZE_TOO_SMALL = readConstant("error_dstSize_tooSmall");
    static final int ZSTD_ERROR_SRC_SIZE_WRONG = readConstant("error_srcSize_wrong");

    static final int ZSTD_ERROR_NO_ERROR = readConstant("error_no_error");
    static final int ZSTD_ERROR_GENERIC = readConstant("error_GENERIC");
    static final int ZSTD_ERROR_PREFIX_UNKNOWN = readConstant("error_prefix_unknown");
    static final int ZSTD_ERROR_VERSION_UNSUPPORTED = readConstant("error_version_unsupported");
    static final int ZSTD_ERROR_FRAME_PARAMETER_UNSUPPORTED = readConstant("error_frameParameter_unsupported");
    static final int ZSTD_ERROR_FRAME_PARAMETER_WINDOW_TOO_LARGE = readConstant("error_frameParameter_windowTooLarge");
    static final int ZSTD_ERROR_CORRUPTION_DETECTED = readConstant("error_corruption_detected");
    static final int ZSTD_ERROR_CHECKSUM_WRONG = readConstant("error_checksum_wrong");
    static final int ZSTD_ERROR_DICTIONARY_CORRUPTED = readConstant("error_dictionary_corrupted");
    static final int ZSTD_ERROR_DICTIONARY_CREATION_FAILED = readConstant("error_dictionaryCreation_failed");
    static final int ZSTD_ERROR_PARAMETER_UNSUPPORTED = readConstant("error_parameter_unsupported");
    static final int ZSTD_ERROR_PARAMETER_OUT_OF_BOUND = readConstant("error_parameter_outOfBound");
    static final int ZSTD_ERROR_TABLE_LOG_TOO_LARGE = readConstant("error_tableLog_tooLarge");
    static final int ZSTD_ERROR_MAX_SYMBOL_VALUE_TOO_LARGE = readConstant("error_maxSymbolValue_tooLarge");
    static final int ZSTD_ERROR_MAX_SYMBOL_VALUE_TOO_SMALL = readConstant("error_maxSymbolValue_tooSmall");
    static final int ZSTD_ERROR_STAGE_WRONG = readConstant("error_stage_wrong");
    static final int ZSTD_ERROR_INIT_MISSING = readConstant("error_init_missing");
    static final int ZSTD_ERROR_MEMORY_ALLOCATION = readConstant("error_memory_allocation");
    static final int ZSTD_ERROR_WORK_SPACE_TOO_SMALL = readConstant("error_workSpace_tooSmall");
    static final int ZSTD_ERROR_DST_BUFFER_NULL = readConstant("error_dstBuffer_null");

    /* zstd.h macros, evaluated by the native compiler for the target ABI. */
    static final int ZSTD_MAGICNUMBER = readConstant("MAGICNUMBER");
    static final int ZSTD_WINDOWLOG_MIN = readConstant("WINDOWLOG_MIN");
    static final int ZSTD_WINDOWLOG_MAX = readConstant("WINDOWLOG_MAX");
    static final int ZSTD_HASHLOG_MIN = readConstant("HASHLOG_MIN");
    static final int ZSTD_HASHLOG_MAX = readConstant("HASHLOG_MAX");
    static final int ZSTD_CHAINLOG_MIN = readConstant("CHAINLOG_MIN");
    static final int ZSTD_CHAINLOG_MAX = readConstant("CHAINLOG_MAX");
    static final int ZSTD_SEARCHLOG_MIN = readConstant("SEARCHLOG_MIN");
    static final int ZSTD_SEARCHLOG_MAX = readConstant("SEARCHLOG_MAX");
    static final int ZSTD_MINMATCH_MIN = readConstant("MINMATCH_MIN");
    static final int ZSTD_MINMATCH_MAX = readConstant("MINMATCH_MAX");
    static final int ZSTD_BLOCKSIZE_MAX = readConstant("BLOCKSIZE_MAX");
    static final int ZSTD_CLEVEL_DEFAULT = readConstant("CLEVEL_DEFAULT");
    static final int ZSTD_MIN_CLEVEL = readConstant("minCLevel");
    static final int ZSTD_MAX_CLEVEL = readConstant("maxCLevel");

    /* Parameters and enum values used by Zstd configuration methods. */
    static final int ZSTD_F_ZSTD1_MAGICLESS = readConstant("f_zstd1_magicless");
    static final int ZSTD_F_ZSTD1 = readConstant("f_zstd1");
    static final int ZSTD_C_FORMAT = readConstant("c_format");
    static final int ZSTD_C_NB_WORKERS = readConstant("c_nbWorkers");
    static final int ZSTD_C_OVERLAP_LOG = readConstant("c_overlapLog");
    static final int ZSTD_C_JOB_SIZE = readConstant("c_jobSize");
    static final int ZSTD_C_TARGET_LENGTH = readConstant("c_targetLength");
    static final int ZSTD_C_MIN_MATCH = readConstant("c_minMatch");
    static final int ZSTD_C_SEARCH_LOG = readConstant("c_searchLog");
    static final int ZSTD_C_CHAIN_LOG = readConstant("c_chainLog");
    static final int ZSTD_C_HASH_LOG = readConstant("c_hashLog");
    static final int ZSTD_C_WINDOW_LOG = readConstant("c_windowLog");
    static final int ZSTD_C_STRATEGY = readConstant("c_strategy");
    static final int ZSTD_D_WINDOW_LOG_MAX = readConstant("d_windowLogMax");
    static final int ZSTD_D_FORMAT = readConstant("d_format");
    static final int ZSTD_RMD_REF_MULTIPLE_DDICTS = readConstant("rmd_refMultipleDDicts");
    static final int ZSTD_RMD_REF_SINGLE_DDICT = readConstant("rmd_refSingleDDict");
    static final int ZSTD_D_REF_MULTIPLE_DDICTS = readConstant("d_refMultipleDDicts");
    static final int ZSTD_C_VALIDATE_SEQUENCES = readConstant("c_validateSequences");
    static final int ZSTD_C_ENABLE_SEQ_PRODUCER_FALLBACK = readConstant("c_enableSeqProducerFallback");
    static final int ZSTD_C_SEARCH_FOR_EXTERNAL_REPCODES = readConstant("c_searchForExternalRepcodes");
    static final int ZSTD_C_ENABLE_LONG_DISTANCE_MATCHING = readConstant("c_enableLongDistanceMatching");
    static final int ZSTD_WINDOWLOG_LIMIT_DEFAULT = readConstant("WINDOWLOG_LIMIT_DEFAULT");
    static final int ZSTD_PS_ENABLE = readConstant("ps_enable");
    static final int ZSTD_PS_DISABLE = readConstant("ps_disable");

    private static final MethodHandle zstd_java_DCtx_setParameter =
            downcall("zstd_java_DCtx_setParameter",
                    FunctionDescriptor.of(C_SIZE_T, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT),
                    MethodType.methodType(long.class, MemorySegment.class, int.class, int.class));
    private static final MethodHandle zstd_java_registerSequenceProducer =
            downcall("zstd_java_registerSequenceProducer",
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
                    MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class, MemorySegment.class));

    private static final MethodHandle zstd_java_compressBound =
            downcall(
                    "zstd_java_compressBound",
                    FunctionDescriptor.of(C_SIZE_T, C_SIZE_T),
                    MethodType.methodType(long.class, long.class));
    private static final MethodHandle zstd_java_isError =
            downcall(
                    "zstd_java_isError",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, C_SIZE_T),
                    MethodType.methodType(int.class, long.class));
    private static final MethodHandle zstd_java_getErrorName =
            downcall(
                    "zstd_java_getErrorName",
                    FunctionDescriptor.of(ValueLayout.ADDRESS, C_SIZE_T),
                    MethodType.methodType(MemorySegment.class, long.class));
    private static final MethodHandle zstd_java_getErrorCode =
            downcall(
                    "zstd_java_getErrorCode",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, C_SIZE_T),
                    MethodType.methodType(int.class, long.class));

    private static final MethodHandle zstd_java_freeCDict =
            downcall(
                    "zstd_java_freeCDict",
                    FunctionDescriptor.of(C_SIZE_T, ValueLayout.ADDRESS),
                    MethodType.methodType(long.class, MemorySegment.class));
    /* Dictionary creation goes through ffm_zstd.c helpers, shared with the JNI code,
     * which take a ZSTD_dictContentType_e. Not critical: making a dictionary for compression
     * takes long at high levels, and one made by reference keeps the pointer after the call. */
    private static final MethodHandle zstd_java_createCDict =
            downcall(
                    "zstd_java_createCDict",
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, C_SIZE_T,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT),
                    MethodType.methodType(MemorySegment.class, MemorySegment.class, long.class,
                            int.class, int.class, int.class));
    private static final MethodHandle zstd_java_createDDict =
            downcall(
                    "zstd_java_createDDict",
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, C_SIZE_T,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT),
                    MethodType.methodType(MemorySegment.class, MemorySegment.class, long.class,
                            int.class, int.class));
    private static final MethodHandle zstd_java_freeDDict =
            downcall(
                    "zstd_java_freeDDict",
                    FunctionDescriptor.of(C_SIZE_T, ValueLayout.ADDRESS),
                    MethodType.methodType(long.class, MemorySegment.class));

    private static final MethodHandle zstd_java_CStreamOutSize =
            downcall(
                    "zstd_java_CStreamOutSize",
                    FunctionDescriptor.of(C_SIZE_T),
                    MethodType.methodType(long.class));
    private static final MethodHandle zstd_java_createCStream =
            downcall(
                    "zstd_java_createCStream",
                    FunctionDescriptor.of(ValueLayout.ADDRESS),
                    MethodType.methodType(MemorySegment.class));
    private static final MethodHandle zstd_java_freeCStream =
            downcall(
                    "zstd_java_freeCStream",
                    FunctionDescriptor.of(C_SIZE_T, ValueLayout.ADDRESS),
                    MethodType.methodType(long.class, MemorySegment.class));
    private static final MethodHandle zstd_java_CCtx_reset =
            downcall(
                    "zstd_java_CCtx_reset",
                    FunctionDescriptor.of(C_SIZE_T, ValueLayout.ADDRESS, ValueLayout.JAVA_INT),
                    MethodType.methodType(long.class, MemorySegment.class, int.class));
    private static final MethodHandle zstd_java_initCStream =
            downcall(
                    "zstd_java_initCStream",
                    FunctionDescriptor.of(C_SIZE_T, ValueLayout.ADDRESS, ValueLayout.JAVA_INT),
                    MethodType.methodType(long.class, MemorySegment.class, int.class));
    private static final MethodHandle zstd_java_CCtx_setParameter =
            downcall(
                    "zstd_java_CCtx_setParameter",
                    FunctionDescriptor.of(
                            C_SIZE_T,
                            ValueLayout.ADDRESS,                                       // ZSTD_CCtx* cctx
                            ValueLayout.JAVA_INT,                                      // ZSTD_cParameter param
                            ValueLayout.JAVA_INT),                                     // int value
                    MethodType.methodType(long.class, MemorySegment.class, int.class, int.class));
    private static final MethodHandle zstd_java_CCtx_refCDict =
            downcall(
                    "zstd_java_CCtx_refCDict",
                    FunctionDescriptor.of(C_SIZE_T, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
                    MethodType.methodType(long.class, MemorySegment.class, MemorySegment.class));
    private static final MethodHandle zstd_java_createCCtx =
            downcall(
                    "zstd_java_createCCtx",
                    FunctionDescriptor.of(ValueLayout.ADDRESS),
                    MethodType.methodType(MemorySegment.class));
    private static final MethodHandle zstd_java_freeCCtx =
            downcall(
                    "zstd_java_freeCCtx",
                    FunctionDescriptor.of(C_SIZE_T, ValueLayout.ADDRESS),
                    MethodType.methodType(long.class, MemorySegment.class));
    private static final MethodHandle zstd_java_CCtx_setPledgedSrcSize =
            downcall(
                    "zstd_java_CCtx_setPledgedSrcSize",
                    FunctionDescriptor.of(C_SIZE_T, ValueLayout.ADDRESS, C_LONG_LONG),
                    MethodType.methodType(long.class, MemorySegment.class, long.class));
    /* Not critical, so only for native memory: see MAX_CRITICAL_DECOMPRESS. */
    private static final MethodHandle zstd_java_compress2 =
            downcall(
                    "zstd_java_compress2",
                    FunctionDescriptor.of(
                            C_SIZE_T,
                            ValueLayout.ADDRESS,                                       // ZSTD_CCtx* cctx
                            ValueLayout.ADDRESS, C_SIZE_T,                             // dst, dstCapacity
                            ValueLayout.ADDRESS, C_SIZE_T),                            // src, srcSize
                    MethodType.methodType(long.class,
                            MemorySegment.class,
                            MemorySegment.class, long.class,
                            MemorySegment.class, long.class));

    /* ZSTD_frameProgression, returned by value. C_LONG_LONG rather than
     * ValueLayout.JAVA_LONG for the reason C_SIZE_T exists: a descriptor has to describe
     * the platform's C type, and while `long long` is 8 bytes everywhere, the i386 ABI
     * aligns it to 4 where JAVA_LONG would claim 8. JAVA_INT needs no such care - `int`
     * is 4 bytes, 4-aligned, everywhere. Offsets come out 0/8/16/24/32/36 and the size
     * 40 either way. */
    private static final MemoryLayout ZSTD_frameProgression = MemoryLayout.structLayout(
            C_LONG_LONG.withName("ingested"),
            C_LONG_LONG.withName("consumed"),
            C_LONG_LONG.withName("produced"),
            C_LONG_LONG.withName("flushed"),
            ValueLayout.JAVA_INT.withName("currentJobID"),
            ValueLayout.JAVA_INT.withName("nbActiveWorkers"));

    private static long offsetIn(@NotNull MemoryLayout layout, @NotNull String field) {
        return layout.byteOffset(MemoryLayout.PathElement.groupElement(field));
    }

    private static final long FP_INGESTED          = offsetIn(ZSTD_frameProgression, "ingested");
    private static final long FP_CONSUMED          = offsetIn(ZSTD_frameProgression, "consumed");
    private static final long FP_PRODUCED          = offsetIn(ZSTD_frameProgression, "produced");
    private static final long FP_FLUSHED           = offsetIn(ZSTD_frameProgression, "flushed");
    private static final long FP_CURRENT_JOB_ID    = offsetIn(ZSTD_frameProgression, "currentJobID");
    private static final long FP_NB_ACTIVE_WORKERS = offsetIn(ZSTD_frameProgression, "nbActiveWorkers");

    /* Deliberately not critical(true), which would let the result buffer below be a heap
     * array: Linker.Option.critical only promises that heap segments may be passed "as
     * addresses", i.e. as pointer arguments. A struct returned by value goes to a buffer
     * the linker takes from a SegmentAllocator, and nothing says that may be on the heap.
     * It happens to work on linux/x86-64 and does not elsewhere - macos/aarch64 throws,
     * and the i386 FallbackLinker silently writes the struct somewhere else and leaves
     * the array zeroed.
     */
    private static final MethodHandle zstd_java_getFrameProgression =
            downcall(
                    "zstd_java_getFrameProgression",
                    FunctionDescriptor.of(ZSTD_frameProgression, ValueLayout.ADDRESS),
                    MethodType.methodType(MemorySegment.class, SegmentAllocator.class, MemorySegment.class));

    /* Not plain ZSTD_compressStream2, which takes ZSTD_inBuffer / ZSTD_outBuffer: zstd offers
     * this variant to "binders from dynamic languages which have troubles handling structures
     * containing memory pointers". Not critical, because compressing one block can take long,
     * and because a sequence producer can call back into Java: so only for direct buffers.
     */
    private static final MethodHandle zstd_java_compressStream2_simpleArgs =
            downcall(
                    "zstd_java_compressStream2_simpleArgs",
                    FunctionDescriptor.of(
                            C_SIZE_T,
                            ValueLayout.ADDRESS,                                       // ZSTD_CCtx* cctx
                            ValueLayout.ADDRESS, C_SIZE_T, ValueLayout.ADDRESS,        // dst, dstCapacity, dstPos
                            ValueLayout.ADDRESS, C_SIZE_T, ValueLayout.ADDRESS,        // src, srcSize, srcPos
                            ValueLayout.JAVA_INT),                                     // ZSTD_EndDirective endOp
                    MethodType.methodType(long.class,
                            MemorySegment.class,
                            MemorySegment.class, long.class, MemorySegment.class,
                            MemorySegment.class, long.class, MemorySegment.class,
                            int.class));

    private static final MethodHandle zstd_java_DStreamInSize =
            downcall(
                    "zstd_java_DStreamInSize",
                    FunctionDescriptor.of(C_SIZE_T),
                    MethodType.methodType(long.class));
    private static final MethodHandle zstd_java_DStreamOutSize =
            downcall(
                    "zstd_java_DStreamOutSize",
                    FunctionDescriptor.of(C_SIZE_T),
                    MethodType.methodType(long.class));
    private static final MethodHandle zstd_java_createDStream =
            downcall(
                    "zstd_java_createDStream",
                    FunctionDescriptor.of(ValueLayout.ADDRESS),
                    MethodType.methodType(MemorySegment.class));
    private static final MethodHandle zstd_java_initDStream =
            downcall(
                    "zstd_java_initDStream",
                    FunctionDescriptor.of(C_SIZE_T, ValueLayout.ADDRESS),
                    MethodType.methodType(long.class, MemorySegment.class));
    /* ZSTD_freeDStream's counterpart, and the one the JNI implementation calls:
     * a ZSTD_DStream is a ZSTD_DCtx, and both functions free it the same way. */
    private static final MethodHandle zstd_java_freeDCtx =
            downcall(
                    "zstd_java_freeDCtx",
                    FunctionDescriptor.of(C_SIZE_T, ValueLayout.ADDRESS),
                    MethodType.methodType(long.class, MemorySegment.class));

    /* In ffm_zstd.c, shared with the JNI code. Like zstd_java_compressStream2_simpleArgs it has no
     * ZSTD_inBuffer / ZSTD_outBuffer, so in a critical call every pointer argument can be a heap array. */
    private static final FunctionDescriptor DECOMPRESS_STREAM = FunctionDescriptor.of(
            C_SIZE_T,
            ValueLayout.ADDRESS,                                       // ZSTD_DCtx* dctx
            ValueLayout.ADDRESS, C_SIZE_T, ValueLayout.ADDRESS,        // dst, dstCapacity, dstPos
            ValueLayout.ADDRESS, C_SIZE_T, ValueLayout.ADDRESS);       // src, srcSize, srcPos
    private static final MethodType DECOMPRESS_STREAM_TYPE = MethodType.methodType(long.class,
            MemorySegment.class,
            MemorySegment.class, long.class, MemorySegment.class,
            MemorySegment.class, long.class, MemorySegment.class);
    private static final MethodHandle zstd_java_decompressStream =
            downcall("zstd_java_decompressStream", DECOMPRESS_STREAM, DECOMPRESS_STREAM_TYPE);
    private static final MethodHandle zstd_java_decompressStream_critical =
            downcallCritical("zstd_java_decompressStream", DECOMPRESS_STREAM, DECOMPRESS_STREAM_TYPE);

    private static final MethodHandle zstd_java_createDCtx =
            downcall(
                    "zstd_java_createDCtx",
                    FunctionDescriptor.of(ValueLayout.ADDRESS),
                    MethodType.methodType(MemorySegment.class));
    private static final MethodHandle zstd_java_DCtx_reset =
            downcall(
                    "zstd_java_DCtx_reset",
                    FunctionDescriptor.of(C_SIZE_T, ValueLayout.ADDRESS, ValueLayout.JAVA_INT),
                    MethodType.methodType(long.class, MemorySegment.class, int.class));
    private static final MethodHandle zstd_java_DCtx_refDDict =
            downcall(
                    "zstd_java_DCtx_refDDict",
                    FunctionDescriptor.of(C_SIZE_T, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
                    MethodType.methodType(long.class, MemorySegment.class, MemorySegment.class));
    /* critical: dst and src may both be heap byte[]s, passed as plain pointer
     * arguments - the decompression twin of zstd_java_compress2. */
    private static final MethodHandle zstd_java_decompressDCtx =
            downcallCritical(
                    "zstd_java_decompressDCtx",
                    FunctionDescriptor.of(
                            C_SIZE_T,
                            ValueLayout.ADDRESS,                                       // ZSTD_DCtx* dctx
                            ValueLayout.ADDRESS, C_SIZE_T,                             // dst, dstCapacity
                            ValueLayout.ADDRESS, C_SIZE_T),                            // src, srcSize
                    MethodType.methodType(long.class,
                            MemorySegment.class,
                            MemorySegment.class, long.class,
                            MemorySegment.class, long.class));
    /* Not critical: for ZstdDecompressCtx.decompressDirectByteBuffer0, whose JNI
     * counterpart passes direct-buffer addresses and pins nothing. */
    private static final MethodHandle zstd_java_decompressDCtx_native =
            downcall(
                    "zstd_java_decompressDCtx",
                    FunctionDescriptor.of(
                            C_SIZE_T,
                            ValueLayout.ADDRESS,                                       // ZSTD_DCtx* dctx
                            ValueLayout.ADDRESS, C_SIZE_T,                             // dst, dstCapacity
                            ValueLayout.ADDRESS, C_SIZE_T),                            // src, srcSize
                    MethodType.methodType(long.class,
                            MemorySegment.class,
                            MemorySegment.class, long.class,
                            MemorySegment.class, long.class));

    /* Verified against jextract and the vendored zdict.h, including the nested
     * struct passed by value to the legacy trainer. */
    private static final MemoryLayout ZDICT_PARAMS = MemoryLayout.structLayout(
            ValueLayout.JAVA_INT.withName("compressionLevel"),
            ValueLayout.JAVA_INT.withName("notificationLevel"),
            ValueLayout.JAVA_INT.withName("dictID"));
    private static final MemoryLayout ZDICT_LEGACY_PARAMS = MemoryLayout.structLayout(
            ValueLayout.JAVA_INT.withName("selectivityLevel"),
            ZDICT_PARAMS.withName("zParams"));
    private static final long LEGACY_COMPRESSION_LEVEL = ZDICT_LEGACY_PARAMS.byteOffset(
            MemoryLayout.PathElement.groupElement("zParams"),
            MemoryLayout.PathElement.groupElement("compressionLevel"));

    private static final MethodHandle zstd_java_findFrameCompressedSize =
            downcall("zstd_java_findFrameCompressedSize",
                    FunctionDescriptor.of(C_SIZE_T, ValueLayout.ADDRESS, C_SIZE_T),
                    MethodType.methodType(long.class, MemorySegment.class, long.class));
    private static final MethodHandle zstd_java_findFrameCompressedSize_critical =
            downcallCritical("zstd_java_findFrameCompressedSize",
                    FunctionDescriptor.of(C_SIZE_T, ValueLayout.ADDRESS, C_SIZE_T),
                    MethodType.methodType(long.class, MemorySegment.class, long.class));
    /* These read only headers, so all are critical. This one is in ffm_zstd.c, shared with the JNI code. */
    private static final MethodHandle zstd_java_decompressedSize =
            downcallCritical("zstd_java_decompressedSize",
                    FunctionDescriptor.of(C_LONG_LONG, ValueLayout.ADDRESS, C_SIZE_T, ValueLayout.JAVA_INT),
                    MethodType.methodType(long.class, MemorySegment.class, long.class, int.class));
    private static final MethodHandle zstd_java_getDictID_fromFrame =
            downcallCritical("zstd_java_getDictID_fromFrame",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, C_SIZE_T),
                    MethodType.methodType(long.class, MemorySegment.class, long.class));
    private static final MethodHandle zstd_java_getDictID_fromDict =
            downcallCritical("zstd_java_getDictID_fromDict",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, C_SIZE_T),
                    MethodType.methodType(long.class, MemorySegment.class, long.class));
    /* In ffm_zstd.c, shared with the JNI code: ZSTD_compress2 with a context made for one call. */
    private static final MethodHandle zstd_java_compress =
            downcall("zstd_java_compress",
                    FunctionDescriptor.of(C_SIZE_T, ValueLayout.ADDRESS, C_SIZE_T, ValueLayout.ADDRESS, C_SIZE_T,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT),
                    MethodType.methodType(long.class, MemorySegment.class, long.class, MemorySegment.class, long.class,
                            int.class, int.class));
    private static final MethodHandle zstd_java_decompress =
            downcall("zstd_java_decompress",
                    FunctionDescriptor.of(C_SIZE_T, ValueLayout.ADDRESS, C_SIZE_T, ValueLayout.ADDRESS, C_SIZE_T),
                    MethodType.methodType(long.class, MemorySegment.class, long.class, MemorySegment.class, long.class));
    // Training may run for a long time: use ordinary calls with native buffers.
    // zstd_java_trainFromBuffer has a sixth argument, compressionLevel (see ffm_zstd.c).
    private static final MethodHandle zstd_java_trainFromBuffer =
            downcall("zstd_java_trainFromBuffer",
                    FunctionDescriptor.of(C_SIZE_T, ValueLayout.ADDRESS, C_SIZE_T,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT),
                    MethodType.methodType(long.class, MemorySegment.class, long.class,
                            MemorySegment.class, MemorySegment.class, int.class, int.class));
    private static final MethodHandle zstd_java_trainFromBuffer_legacy =
            downcall("zstd_java_trainFromBuffer_legacy",
                    FunctionDescriptor.of(C_SIZE_T, ValueLayout.ADDRESS, C_SIZE_T,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ZDICT_LEGACY_PARAMS),
                    MethodType.methodType(long.class, MemorySegment.class, long.class,
                            MemorySegment.class, MemorySegment.class, int.class, MemorySegment.class));

    static long findFrameCompressedSize(MemorySegment src, long size) {
        try {
            return (long) zstd_java_findFrameCompressedSize.invokeExact(src, size);
        } catch (Throwable t) {
            throw failed("zstd_java_findFrameCompressedSize", t);
        }
    }

    /** {@link #findFrameCompressedSize} for an array, which has to be short: see {@link #MAX_CRITICAL_DECOMPRESS}. */
    static long findFrameCompressedSizeCritical(MemorySegment src, long size) {
        try {
            return (long) zstd_java_findFrameCompressedSize_critical.invokeExact(src, size);
        } catch (Throwable t) {
            throw failed("zstd_java_findFrameCompressedSize", t);
        }
    }

    static long getDictIDFromFrame(MemorySegment src, long size) {
        try {
            return (long) zstd_java_getDictID_fromFrame.invokeExact(src, size);
        } catch (Throwable t) {
            throw failed("zstd_java_getDictID_fromFrame", t);
        }
    }

    static long getDictIDFromDict(MemorySegment src, long size) {
        try {
            return (long) zstd_java_getDictID_fromDict.invokeExact(src, size);
        } catch (Throwable t) {
            throw failed("zstd_java_getDictID_fromDict", t);
        }
    }

    static long compress(MemorySegment dst, long capacity, MemorySegment src, long size, int level, boolean checksum) {
        try {
            return (long) zstd_java_compress.invokeExact(dst, capacity, src, size, level, checksum ? 1 : 0);
        } catch (Throwable t) {
            throw failed("zstd_java_compress", t);
        }
    }

    static long decompress(MemorySegment dst, long capacity, MemorySegment src, long size) {
        try {
            return (long) zstd_java_decompress.invokeExact(dst, capacity, src, size);
        } catch (Throwable t) {
            throw failed("zstd_java_decompress", t);
        }
    }

    // A negative error code stored into a C size_t: on 32-bit it zero-extends
    // when widened to jlong. Preserve that narrowing.
    static long asSizeT(long value) {
        return value & SIZE_T_MASK;
    }

    static long frameContentSize(MemorySegment src, long size, boolean magicless) {
        try {
            return (long) zstd_java_decompressedSize.invokeExact(src, size, magicless ? 1 : 0);
        } catch (Throwable t) {
            throw failed("zstd_java_decompressedSize", t);
        }
    }

    static MemorySegment allocateSampleSizes(Arena arena, int count) {
        return arena.allocate(C_SIZE_T, count);
    }

    static void setSampleSize(MemorySegment sizes, int index, int size) {
        SIZE_T.set(sizes, index * C_SIZE_T.byteSize(), (long) size);
    }

    static long trainDictionary(Arena arena, MemorySegment dst, MemorySegment samples,
                                MemorySegment sizes, int count, boolean legacy, int level) {
        MemorySegment params = MemorySegment.NULL;
        if (legacy) {
            params = arena.allocate(ZDICT_LEGACY_PARAMS); // Zero initialized, as in JNI.
            params.set(ValueLayout.JAVA_INT, LEGACY_COMPRESSION_LEVEL, level);
        }
        try {
            if (legacy) {
                return (long) zstd_java_trainFromBuffer_legacy.invokeExact(
                        dst, dst.byteSize(), samples, sizes, count, params);
            }
            return (long) zstd_java_trainFromBuffer.invokeExact(
                    dst, dst.byteSize(), samples, sizes, count, level);
        } catch (Throwable t) {
            throw failed("dictionary trainer", t);
        }
    }

    private static MethodHandle downcall(@NotNull String name,
                                         @NotNull FunctionDescriptor descriptor,
                                         @NotNull MethodType javaType) {
        return adapt(LINKER.downcallHandle(symbol(name), descriptor), javaType);
    }

    private static MethodHandle downcallCritical(@NotNull String name,
                                                 @NotNull FunctionDescriptor descriptor,
                                                 @NotNull MethodType javaType) {
        return adapt(LINKER.downcallHandle(symbol(name), descriptor, Linker.Option.critical(true)), javaType);
    }

    static @NotNull MemorySegment symbol(@NotNull String name) {
        return LOOKUP.find(name)
                .orElseThrow(() -> new UnsatisfiedLinkError("Cannot find the symbol " + name));
    }

    /**
     * A {@code size_t*} in/out parameter. The width of the platform's size_t stays here:
     * callers only ever see {@code long}.
     */
    static final class SizeTRef {

        final @NotNull MemorySegment segment;

        private SizeTRef(@NotNull MemorySegment segment) {
            this.segment = segment;
        }

        /** For critical calls only. */
        static @NotNull SizeTRef onHeap() {
            return new SizeTRef(MemorySegment.ofArray(new long[1])); // aligned for any size_t
        }

        /** For any call. Its memory is freed after this object is garbage collected. */
        static @NotNull SizeTRef offHeap() {
            return new SizeTRef(Arena.ofAuto().allocate(C_SIZE_T));
        }

        long get() {
            return (long) SIZE_T.get(segment, 0L);
        }

        void set(long value) {
            SIZE_T.set(segment, 0L, value);
        }
    }

    /** All of a direct buffer, whatever its position and limit are. Does not change them. */
    static @NotNull MemorySegment whole(@NotNull ByteBuffer buffer) {
        return MemorySegment.ofBuffer(buffer.duplicate().clear());
    }

    /**
     * The result of a compress*Stream or decompress*Stream call of a context, packed as the JNI functions
     * return it: see {@code ZstdCompressCtx.compressDirectByteBufferStream0}.
     */
    static long packStreamResult(long result, long dstPosition, long srcPosition) {
        if (isError(result)) {
            return packStreamError(getErrorCode(result));
        }
        return (result == 0 ? 1L << 63 : 0) | dstPosition << 32 | srcPosition;
    }

    static long packStreamError(long code) {
        return 1L << 31 | code;
    }

    /**
     * Checks native results in Java, avoiding an extra downcall to {@link Zstd#isError}.
     * These checks replace error checks previously performed inside the JNI C code.
     * <p>
     * Tests the sign bit of the native {@code size_t}: zstd errors set it, while the
     * successful results handled here do not. This is broader than {@code zstd_java_isError},
     * but avoids hard-coding its version-dependent error-code limit.
     * <p>
     * On 32-bit platforms that is bit 31, because {@code adapt} zero-extends
     * native results to {@code long}. Use only for checks introduced by the FFM port;
     * existing calls to {@link Zstd#isError} stay unchanged.
     */
    static boolean isError(long result) {
        return (result & SIZE_T_SIGN) != 0;
    }

    static long compressBound(long srcSize) {
        return callLong("zstd_java_compressBound", zstd_java_compressBound, srcSize);
    }

    static boolean isErrorCode(long code) {
        return callInt("zstd_java_isError", zstd_java_isError, code) != 0;
    }

    static @NotNull String getErrorName(long code) {
        // libzstd owns this NUL-terminated static string. The pointer result has
        // zero extent; allow scanning through its terminator, without owning or
        // freeing the library's storage. The Java String copies the bytes.
        return callPointer("zstd_java_getErrorName", zstd_java_getErrorName, code).reinterpret(Long.MAX_VALUE).getString(0);
    }

    static long getErrorCode(long code) {
        return callInt("zstd_java_getErrorCode", zstd_java_getErrorCode, code);
    }

    static long cStreamOutSize() {
        return callLong("zstd_java_CStreamOutSize", zstd_java_CStreamOutSize);
    }

    static @NotNull MemorySegment createCStream() {
        return callPointer("zstd_java_createCStream", zstd_java_createCStream);
    }

    static long freeCStream(@NotNull MemorySegment cctx) {
        try {
            return (long) zstd_java_freeCStream.invokeExact(cctx);
        } catch (Throwable t) {
            throw failed("zstd_java_freeCStream", t);
        }
    }

    /** @param directive one of the ZSTD_RESET_* values */
    static long resetCCtx(@NotNull MemorySegment cctx, int directive) {
        try {
            return (long) zstd_java_CCtx_reset.invokeExact(cctx, directive);
        } catch (Throwable t) {
            throw failed("zstd_java_CCtx_reset", t);
        }
    }

    static long initCStream(@NotNull MemorySegment cctx, int level) {
        try {
            return (long) zstd_java_initCStream.invokeExact(cctx, level);
        } catch (Throwable t) {
            throw failed("zstd_java_initCStream", t);
        }
    }

    static long setDCtxParameter(@NotNull MemorySegment dctx, int param, int value) {
        try {
            return (long) zstd_java_DCtx_setParameter.invokeExact(dctx, param, value);
        } catch (Throwable t) {
            throw failed("zstd_java_DCtx_setParameter", t);
        }
    }

    static void registerSequenceProducer(@NotNull MemorySegment cctx, @NotNull MemorySegment state,
                                         @NotNull MemorySegment function) {
        try {
            zstd_java_registerSequenceProducer.invokeExact(cctx, state, function);
        } catch (Throwable t) {
            throw failed("zstd_java_registerSequenceProducer", t);
        }
    }

    /** @param param one of the ZSTD_C_* values */
    static long setCCtxParameter(@NotNull MemorySegment cctx, int param, int value) {
        try {
            return (long) zstd_java_CCtx_setParameter.invokeExact(cctx, param, value);
        } catch (Throwable t) {
            throw failed("zstd_java_CCtx_setParameter", t);
        }
    }

    static long refCDict(@NotNull MemorySegment cctx, @NotNull MemorySegment cdict) {
        try {
            return (long) zstd_java_CCtx_refCDict.invokeExact(cctx, cdict);
        } catch (Throwable t) {
            throw failed("zstd_java_CCtx_refCDict", t);
        }
    }

    static @NotNull MemorySegment createCCtx() {
        return callPointer("zstd_java_createCCtx", zstd_java_createCCtx);
    }

    static long freeCCtx(@NotNull MemorySegment cctx) {
        try {
            return (long) zstd_java_freeCCtx.invokeExact(cctx);
        } catch (Throwable t) {
            throw failed("zstd_java_freeCCtx", t);
        }
    }

    static long setPledgedSrcSize(@NotNull MemorySegment cctx, long pledgedSrcSize) {
        try {
            return (long) zstd_java_CCtx_setPledgedSrcSize.invokeExact(cctx, pledgedSrcSize);
        } catch (Throwable t) {
            throw failed("zstd_java_CCtx_setPledgedSrcSize", t);
        }
    }

    /**
     * The one-shot counterpart of {@link #compressStream2}: no position slots, so
     * `dstCapacity` and `srcSize` are plain lengths and each segment starts where
     * libzstd does. `dst` and `src` must be native segments.
     */
    static long compress2(@NotNull MemorySegment cctx,
                          @NotNull MemorySegment dst, long dstCapacity,
                          @NotNull MemorySegment src, long srcSize) {
        try {
            return (long) zstd_java_compress2.invokeExact(cctx, dst, dstCapacity, src, srcSize);
        } catch (Throwable t) {
            throw failed("zstd_java_compress2", t);
        }
    }

    /**
     * Builds the {@link ZstdFrameProgression} here rather than returning the struct,
     * which is what the JNI implementation's {@code NewObject} does at the same point -
     * minus its {@code FindClass} and {@code GetMethodID}, which the C repeats on every
     * call. The fields are read through the layout, which carries the platform's byte
     * order: the two {@code unsigned} members share one slot, so separating them by hand
     * would be right only on a little-endian machine.
     *
     * @param arena where the struct goes; off-heap, see the comment on the handle
     */
    static @NotNull ZstdFrameProgression frameProgression(@NotNull MemorySegment cctx, @NotNull Arena arena) {
        MemorySegment progression;
        try {
            progression = (MemorySegment) zstd_java_getFrameProgression.invokeExact((SegmentAllocator) arena, cctx);
        } catch (Throwable t) {
            throw failed("zstd_java_getFrameProgression", t);
        }
        return new ZstdFrameProgression(
                progression.get(C_LONG_LONG, FP_INGESTED),
                progression.get(C_LONG_LONG, FP_CONSUMED),
                progression.get(C_LONG_LONG, FP_PRODUCED),
                progression.get(C_LONG_LONG, FP_FLUSHED),
                progression.get(ValueLayout.JAVA_INT, FP_CURRENT_JOB_ID),
                progression.get(ValueLayout.JAVA_INT, FP_NB_ACTIVE_WORKERS));
    }

    /**
     * `dstCapacity` and `srcSize` are measured from the start of the segments handed
     * over, not from where libzstd begins at `dstPos` / `srcPos` - so a caller that
     * passes a whole array with a non-zero start position passes an absolute end
     * offset rather than a length, as the JNI implementation does. Both positions
     * are in/out. Everything must be in native memory.
     *
     * @param endOp one of the ZSTD_E_* values
     */
    static long compressStream2(@NotNull MemorySegment cctx,
                                @NotNull MemorySegment dst, long dstCapacity, @NotNull SizeTRef dstPos,
                                @NotNull MemorySegment src, long srcSize, @NotNull SizeTRef srcPos,
                                int endOp) {
        try {
            return (long) zstd_java_compressStream2_simpleArgs.invokeExact(
                    cctx,
                    dst, dstCapacity, dstPos.segment,
                    src, srcSize, srcPos.segment,
                    endOp);
        } catch (Throwable t) {
            throw failed("zstd_java_compressStream2_simpleArgs", t);
        }
    }

    static long dStreamInSize() {
        return callLong("zstd_java_DStreamInSize", zstd_java_DStreamInSize);
    }

    static long dStreamOutSize() {
        return callLong("zstd_java_DStreamOutSize", zstd_java_DStreamOutSize);
    }

    static @NotNull MemorySegment createDStream() {
        return callPointer("zstd_java_createDStream", zstd_java_createDStream);
    }

    static long initDStream(@NotNull MemorySegment dctx) {
        try {
            return (long) zstd_java_initDStream.invokeExact(dctx);
        } catch (Throwable t) {
            throw failed("zstd_java_initDStream", t);
        }
    }

    static long freeDCtx(@NotNull MemorySegment dctx) {
        try {
            return (long) zstd_java_freeDCtx.invokeExact(dctx);
        } catch (Throwable t) {
            throw failed("zstd_java_freeDCtx", t);
        }
    }

    /**
     * `dstCapacity` and `srcSize` bound the segment from its start, not from where
     * libzstd begins at `dstPos`/`srcPos`, so every caller hands over a whole array or
     * buffer and an absolute end offset - a length only when the position starts at 0.
     * Both positions are in/out. The names are libzstd's. Everything must be in native memory.
     * An error ends the frame: the next call starts a new one.
     */
    static long decompressStream(@NotNull MemorySegment dctx,
                                 @NotNull MemorySegment dst, long dstCapacity, @NotNull SizeTRef dstPos,
                                 @NotNull MemorySegment src, long srcSize, @NotNull SizeTRef srcPos) {
        try {
            return (long) zstd_java_decompressStream.invokeExact(
                    dctx,
                    dst, dstCapacity, dstPos.segment,
                    src, srcSize, srcPos.segment);
        } catch (Throwable t) {
            throw failed("zstd_java_decompressStream", t);
        }
    }

    /** {@link #decompressStream} for arrays too, but only if {@link #isShort} is true for what remains in them. */
    static long decompressStreamCritical(@NotNull MemorySegment dctx,
                                         @NotNull MemorySegment dst, long dstCapacity, @NotNull SizeTRef dstPos,
                                         @NotNull MemorySegment src, long srcSize, @NotNull SizeTRef srcPos) {
        try {
            return (long) zstd_java_decompressStream_critical.invokeExact(
                    dctx,
                    dst, dstCapacity, dstPos.segment,
                    src, srcSize, srcPos.segment);
        } catch (Throwable t) {
            throw failed("zstd_java_decompressStream", t);
        }
    }

    static @NotNull MemorySegment createDCtx() {
        return callPointer("zstd_java_createDCtx", zstd_java_createDCtx);
    }

    /** @param directive one of the ZSTD_RESET_* values */
    static long resetDCtx(@NotNull MemorySegment dctx, int directive) {
        try {
            return (long) zstd_java_DCtx_reset.invokeExact(dctx, directive);
        } catch (Throwable t) {
            throw failed("zstd_java_DCtx_reset", t);
        }
    }

    static long refDDict(@NotNull MemorySegment dctx, @NotNull MemorySegment ddict) {
        try {
            return (long) zstd_java_DCtx_refDDict.invokeExact(dctx, ddict);
        } catch (Throwable t) {
            throw failed("zstd_java_DCtx_refDDict", t);
        }
    }

    /**
     * The one-shot counterpart of {@link #decompressStream}: no position slots, so
     * `dstCapacity` and `srcSize` are plain lengths and each segment starts where
     * libzstd does.
     */
    static long decompressDCtx(@NotNull MemorySegment dctx,
                               @NotNull MemorySegment dst, long dstCapacity,
                               @NotNull MemorySegment src, long srcSize) {
        try {
            return (long) zstd_java_decompressDCtx.invokeExact(dctx, dst, dstCapacity, src, srcSize);
        } catch (Throwable t) {
            throw failed("zstd_java_decompressDCtx", t);
        }
    }

    /** {@link #decompressDCtx} without critical mode; `dst` and `src` must be native segments. */
    static long decompressDCtxNative(@NotNull MemorySegment dctx,
                                     @NotNull MemorySegment dst, long dstCapacity,
                                     @NotNull MemorySegment src, long srcSize) {
        try {
            return (long) zstd_java_decompressDCtx_native.invokeExact(dctx, dst, dstCapacity, src, srcSize);
        } catch (Throwable t) {
            throw failed("zstd_java_decompressDCtx", t);
        }
    }

    /** zstd_java_createCDict (ffm_zstd.c); `dict` must be a native segment. */
    static @NotNull MemorySegment createCDict(@NotNull MemorySegment dict, long dictSize, boolean byReference,
                                              int dictContentType, int level) {
        try {
            return (MemorySegment) zstd_java_createCDict.invokeExact(
                    dict, dictSize, byReference ? 1 : 0, dictContentType, level);
        } catch (Throwable t) {
            throw failed("zstd_java_createCDict", t);
        }
    }

    static long freeCDict(@NotNull MemorySegment dict) {
        try {
            return (long) zstd_java_freeCDict.invokeExact(dict);
        } catch (Throwable t) {
            throw failed("zstd_java_freeCDict", t);
        }
    }

    /** zstd_java_createDDict (ffm_zstd.c); `dict` must be a native segment. */
    static @NotNull MemorySegment createDDict(@NotNull MemorySegment dict, long dictSize, boolean byReference,
                                              int dictContentType) {
        try {
            return (MemorySegment) zstd_java_createDDict.invokeExact(dict, dictSize, byReference ? 1 : 0, dictContentType);
        } catch (Throwable t) {
            throw failed("zstd_java_createDDict", t);
        }
    }

    static long freeDDict(@NotNull MemorySegment dict) {
        try {
            return (long) zstd_java_freeDDict.invokeExact(dict);
        } catch (Throwable t) {
            throw failed("zstd_java_freeDDict", t);
        }
    }
}
