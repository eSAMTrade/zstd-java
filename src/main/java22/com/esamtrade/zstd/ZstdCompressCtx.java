package com.esamtrade.zstd;

import com.esamtrade.zstd.util.Native;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.Closeable;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.util.Arrays;

public class ZstdCompressCtx implements Closeable {

    static {
        Native.load();
    }

    /** ZSTD_WINDOWLOG_LIMIT_DEFAULT: the largest window that a decompressor accepts by default. */
    private static final int MAX_DEFAULT_WINDOW_LOG = 27;

    private long nativePtr = 0;

    @Nullable
    private ZstdDictCompress compression_dict = null;

    @Nullable
    private SequenceProducer seqprod = null;

    private long seqprod_state = 0;

    /** A compress*Stream call started a frame and none ended it. */
    private boolean inFrame = false;

    /* For compressDirectByteBufferStream0, made at its first call: most contexts never call it. */
    @Nullable
    private ZstdBinding.SizeTRef dstPos = null;

    @Nullable
    private ZstdBinding.SizeTRef srcPos = null;

    private static long init() {
        return ZstdBinding.createCCtx().address();
    }

    private static void free(long ptr) {
        ZstdBinding.freeCCtx(MemorySegment.ofAddress(ptr));
    }

    /**
     * Create a context for faster compress operations
     * One such context is required for each thread - put this in a ThreadLocal.
     */
    public ZstdCompressCtx() {
        nativePtr = Objects.requireCreated(init(), "ZSTD_createCCtx");
    }

    @Override
    public synchronized void close() {
        if (nativePtr != 0) {
            free(nativePtr);
            nativePtr = 0;
            if (seqprod != null) {
                seqprod.freeState(seqprod_state);
                seqprod = null;
            }
        }
        if (compression_dict != null) {
            compression_dict.releaseSharedLock();
            compression_dict = null;
        }
    }

    private void ensureOpen() {
        if (nativePtr == 0) {
            throw new IllegalStateException("Compression context is closed");
        }
    }

    /**
     * Set compression level
     * @param level compression level, default: {@link Zstd#defaultCompressionLevel()}
     */
    @NotNull
    public synchronized ZstdCompressCtx setLevel(int level) {
        ensureOpen();
        setLevel0(nativePtr, level);
        return this;
    }

    private static void setLevel0(long ptr, int level) {
        ZstdBinding.setCCtxParameter(MemorySegment.ofAddress(ptr), ZstdBinding.ZSTD_C_COMPRESSION_LEVEL, level);
    }

    /**
     * Enable or disable magicless frames
     * @param magiclessFlag A 32-bits magic number is written at start of frame, default: false
     */
    @NotNull
    public synchronized ZstdCompressCtx setMagicless(boolean magiclessFlag) {
        ensureOpen();
        ZstdException.check(Zstd.setCompressionMagicless(nativePtr, magiclessFlag));
        return this;
    }

    /**
     * Enable or disable compression checksums
     * @param checksumFlag A 32-bits checksum of content is written at end of frame, default: false
     */
    @NotNull
    public synchronized ZstdCompressCtx setChecksum(boolean checksumFlag) {
        ensureOpen();
        ZstdException.check(setChecksum0(nativePtr, checksumFlag));
        return this;
    }
    private static long setChecksum0(long ptr, boolean checksumFlag) {
        return ZstdBinding.setCCtxParameter(MemorySegment.ofAddress(ptr), ZstdBinding.ZSTD_C_CHECKSUM_FLAG, checksumFlag ? 1 : 0);
    }


    @NotNull
    public synchronized ZstdCompressCtx setWorkers(int workers) {
        ensureOpen();
        ZstdException.check(Zstd.setCompressionWorkers(nativePtr, workers));
        return this;
    }

    @NotNull
    public synchronized ZstdCompressCtx setOverlapLog(int overlapLog) {
        ensureOpen();
        ZstdException.check(Zstd.setCompressionOverlapLog(nativePtr, overlapLog));
        return this;
    }

    @NotNull
    public synchronized ZstdCompressCtx setJobSize(int jobSize) {
        ensureOpen();
        ZstdException.check(Zstd.setCompressionJobSize(nativePtr, jobSize));
        return this;
    }

    @NotNull
    public synchronized ZstdCompressCtx setTargetLength(int targetLength) {
        ensureOpen();
        ZstdException.check(Zstd.setCompressionTargetLength(nativePtr, targetLength));
        return this;
    }

    @NotNull
    public synchronized ZstdCompressCtx setMinMatch(int minMatch) {
        ensureOpen();
        ZstdException.check(Zstd.setCompressionMinMatch(nativePtr, minMatch));
        return this;
    }

    @NotNull
    public synchronized ZstdCompressCtx setSearchLog(int searchLog) {
        ensureOpen();
        ZstdException.check(Zstd.setCompressionSearchLog(nativePtr, searchLog));
        return this;
    }

    @NotNull
    public synchronized ZstdCompressCtx setChainLog(int chainLog) {
        ensureOpen();
        ZstdException.check(Zstd.setCompressionChainLog(nativePtr, chainLog));
        return this;
    }

    @NotNull
    public synchronized ZstdCompressCtx setHashLog(int hashLog) {
        ensureOpen();
        ZstdException.check(Zstd.setCompressionHashLog(nativePtr, hashLog));
        return this;
    }

    @NotNull
    public synchronized ZstdCompressCtx setWindowLog(int windowLog) {
        ensureOpen();
        ZstdException.check(Zstd.setCompressionWindowLog(nativePtr, windowLog));
        return this;
    }

    @NotNull
    public synchronized ZstdCompressCtx setStrategy(int strategy) {
        ensureOpen();
        ZstdException.check(Zstd.setCompressionStrategy(nativePtr, strategy));
        return this;
    }

    /**
     * Enable or disable content size
     * @param contentSizeFlag Content size will be written into frame header _whenever known_, default: true
     */
    @NotNull
    public synchronized ZstdCompressCtx setContentSize(boolean contentSizeFlag) {
        ensureOpen();
        ZstdException.check(setContentSize0(nativePtr, contentSizeFlag));
        return this;
    }
    private static long setContentSize0(long ptr, boolean contentSizeFlag) {
        return ZstdBinding.setCCtxParameter(MemorySegment.ofAddress(ptr), ZstdBinding.ZSTD_C_CONTENT_SIZE_FLAG, contentSizeFlag ? 1 : 0);
    }

    /**
     * Enable or disable dictID
     * @param dictIDFlag When applicable, dictionary's ID is written into frame header, default: true
     */
    @NotNull
    public synchronized ZstdCompressCtx setDictID(boolean dictIDFlag) {
        ensureOpen();
        ZstdException.check(setDictID0(nativePtr, dictIDFlag));
        return this;
    }
    private static long setDictID0(long ptr, boolean dictIDFlag) {
        return ZstdBinding.setCCtxParameter(MemorySegment.ofAddress(ptr), ZstdBinding.ZSTD_C_DICT_ID_FLAG, dictIDFlag ? 1 : 0);
    }

    /**
     * Enable or disable LongDistanceMatching and set the window size
     * @param windowLog Maximum allowed back-reference distance, expressed as power of 2.
     *                  This will set a memory budget for streaming decompression,
     *                  with larger values requiring more memory and typically compressing more.
     *                  From 10 to {@link Zstd#windowLogMax()}. With values greater than 27 a stream needs more memory
     *                  to decompress, and accepts that only if it is told to, for example with
     *                  {@link ZstdDecompressCtx#setLongMax}. Anything below 10 disables LDM.
     * @throws ZstdException if it is greater than {@link Zstd#windowLogMax()}
     */
    @NotNull
    public synchronized ZstdCompressCtx setLong(int windowLog) {
        ensureOpen();
        if (windowLog > MAX_DEFAULT_WINDOW_LOG) { // setCompressionLong is for streams, and disables LDM for these
            setWindowLog(windowLog);
            setEnableLongDistanceMatching(Zstd.ParamSwitch.ENABLE);
        } else {
            ZstdException.check(Zstd.setCompressionLong(nativePtr, windowLog));
        }
        return this;
    }

    /**
     * Register an external sequence producer. If that fails, the previous one stays.
     * @param producer the user-defined {@link SequenceProducer} to register, or null for none.
     * @throws ZstdException inside a frame, after a compress*Stream call that did not end it
     */
    @NotNull
    public synchronized ZstdCompressCtx registerSequenceProducer(@Nullable SequenceProducer producer) {
        ensureOpen();
        if (inFrame) {
            // zstd would use the previous one until the end of the frame, but its state is freed here
            throw new ZstdException(Zstd.errStageWrong(), "The sequence producer cannot change inside a frame");
        }
        long state = 0;
        long function = 0;
        if (producer != null) {
            state = producer.createState();
            try {
                function = producer.getFunctionPointer();
            } catch (Throwable e) {
                producer.freeState(state);
                throw e;
            }
        }
        Zstd.registerSequenceProducer(nativePtr, state, function);
        // Only now nothing uses the previous one.
        if (seqprod != null) {
            seqprod.freeState(seqprod_state);
        }
        seqprod = producer;
        seqprod_state = state;
        return this;
    }

    /**
     * Enable or disable sequence producer fallback
     * @param fallbackFlag fall back to the default internal sequence producer if an external
     *                     sequence producer returns an error code, default: false
     */
    @NotNull
    public synchronized ZstdCompressCtx setSequenceProducerFallback(boolean fallbackFlag) {
        ensureOpen();
        ZstdException.check(Zstd.setSequenceProducerFallback(nativePtr, fallbackFlag));
        return this;
    }

    /**
     * Set whether to search external sequences for repeated offsets that can be
     * encoded as repcodes.
     * @param searchRepcodes whether to search for repcodes
     */
    @NotNull
    public synchronized ZstdCompressCtx setSearchForExternalRepcodes(@NotNull Zstd.ParamSwitch searchRepcodes) {
        ensureOpen();
        ZstdException.check(Zstd.setSearchForExternalRepcodes(nativePtr, searchRepcodes.getValue()));
        return this;
    }

    /**
     * Enable or disable sequence validation. Useful for the sequence-level API
     * and with external sequence producers.
     * @param validateSequences whether to enable sequence validation
     */
    @NotNull
    public synchronized ZstdCompressCtx setValidateSequences(@NotNull Zstd.ParamSwitch validateSequences) {
        ensureOpen();
        ZstdException.check(Zstd.setValidateSequences(nativePtr, validateSequences.getValue()));
        return this;
    }

    /**
     * Enable or disable long-distance matching.
     * @param enableLDM whether to enable long-distance matching.
     */
    @NotNull
    public synchronized ZstdCompressCtx setEnableLongDistanceMatching(@NotNull Zstd.ParamSwitch enableLDM) {
        ensureOpen();
        ZstdException.check(Zstd.setEnableLongDistanceMatching(nativePtr, enableLDM.getValue()));
        return this;
    }

    // Used in tests
    long getNativePtr() {
        return nativePtr;
    }

    /**
     * Load compression dictionary to be used for subsequently compressed frames.
     *
     * @param dict the dictionary
     */
    @NotNull
    public synchronized ZstdCompressCtx loadDict(@Nullable ZstdDictCompress dict) {
        ensureOpen();
        if (dict != null) {
            dict.acquireSharedLock();
        }
        long result = loadCDictFast0(nativePtr, dict);
        if (Zstd.isError(result)) {
            if (dict != null) {
                dict.releaseSharedLock();
            }
            throw new ZstdException(result);
        }
        if (compression_dict != null) {
            compression_dict.releaseSharedLock();
        }
        // keep a reference to the dictionary so it's not garbage collected
        compression_dict = dict;
        return this;
    }
    private static long loadCDictFast0(long ptr, @Nullable ZstdDictCompress dict) {
        if (dict == null) { // remove dictionary
            return ZstdBinding.refCDict(MemorySegment.ofAddress(ptr), MemorySegment.NULL);
        }
        return Zstd.loadFastDictCompress(ptr, dict);
    }

    /**
     * Load compression dictionary to be used for subsequently compressed frames.
     *
     * @param dict the dictionary or `null` to remove loaded dictionary
     */
    @NotNull
    public ZstdCompressCtx loadDict(byte @Nullable [] dict) {
        return loadDict(dict, ZstdDictContentType.AUTO);
    }

    /**
     * Load compression dictionary to be used for subsequently compressed frames,
     * interpreting its content as {@code type} says.
     * A {@link ZstdDictContentType#FULL_DICT} that is not a valid dictionary is reported
     * when compressing with it.
     *
     * @param dict the dictionary or `null` to remove loaded dictionary
     * @param type how to interpret the content of the dictionary
     */
    @NotNull
    public synchronized ZstdCompressCtx loadDict(byte @Nullable [] dict, @NotNull ZstdDictContentType type) {
        java.util.Objects.requireNonNull(type, "type");
        ensureOpen();
        long result = loadCDict0(nativePtr, dict, type.value());
        ZstdException.check(result);
        if (compression_dict != null) {
            compression_dict.releaseSharedLock();
            compression_dict = null;
        }
        return this;
    }
    private native long loadCDict0(long ptr, byte @Nullable [] dict, int dictContentType);

    /**
     * Tells how much data has been ingested (read from input),
     * consumed (input actually compressed) and produced (output) for current frame.
     */
    @NotNull
    public synchronized ZstdFrameProgression getFrameProgression() {
        ensureOpen();
        return getFrameProgression0(nativePtr);
    }
    @NotNull
    private static ZstdFrameProgression getFrameProgression0(long ptr) {
        try (Arena arena = Arena.ofConfined()) {
            return ZstdBinding.frameProgression(MemorySegment.ofAddress(ptr), arena);
        }
    }

    /**
     * Clear all state and parameters from the compression context. This leaves the object in a
     * state identical to a newly created compression context.
     */
    public synchronized void reset() {
        ensureOpen();
        long result = reset0(nativePtr);
        ZstdException.check(result);
        if (compression_dict != null) {
            compression_dict.releaseSharedLock();
            compression_dict = null;
        }
        inFrame = false;
    }
    private static long reset0(long ptr) {
        return ZstdBinding.resetCCtx(MemorySegment.ofAddress(ptr), ZstdBinding.ZSTD_RESET_SESSION_AND_PARAMETERS);
    }

    /**
     * Promise to compress a certain number of source bytes. Knowing the number of bytes to compress
     * up front helps to choose proper compression settings and size internal buffers. Additionally,
     * the pledged size is stored in the header of the output stream, allowing decompressors to know
     * how much uncompressed data to expect.
     *
     * Attempting to compress more or less than the pledged size will result in an error, unless all of it is
     * compressed in one call with {@link EndDirective#END}: then the size is known, and the pledged one is ignored.
     */
    public synchronized void setPledgedSrcSize(long srcSize) {
        ensureOpen();
        ZstdException.check(setPledgedSrcSize0(nativePtr, srcSize));
    }
    private static long setPledgedSrcSize0(long ptr, long srcSize) {
        if (srcSize < 0) {
            return -ZstdBinding.ZSTD_ERROR_SRC_SIZE_WRONG;
        }
        return ZstdBinding.setPledgedSrcSize(MemorySegment.ofAddress(ptr), srcSize);
    }

    /**
     * Compress as much of the <code>src</code> {@link ByteBuffer} into the <code>dst</code> {@link
     * ByteBuffer} as possible. Both buffers may be direct or array-backed heap buffers. The
     * destination buffer must be writable.
     *
     * @param dst destination of compressed data
     * @param src buffer to compress
     * @param endOp directive for handling the end of the stream
     * @return true if all state has been flushed from internal buffers
     * @throws IllegalArgumentException if either buffer is unsupported or the destination is read-only
     */
    public synchronized boolean compressByteBufferStream(@NotNull ByteBuffer dst, @NotNull ByteBuffer src, @NotNull EndDirective endOp) {
        ensureOpen();
        if (dst.isReadOnly()) {
            throw new IllegalArgumentException("dst must be writable");
        }
        if (!src.isDirect() && !src.hasArray()) {
            throw new IllegalArgumentException("src must be a direct or array-backed buffer");
        }
        if (seqprod != null && !(dst.isDirect() && src.isDirect())) {
            return compressCopiesStream(dst, src, endOp);
        }

        final long result;
        if (dst.isDirect()) {
            if (src.isDirect()) {
                result = compressDirectByteBufferStream0(nativePtr, dst, dst.position(), dst.limit(), src,
                        src.position(), src.limit(), endOp.value());
            } else {
                result = compressByteArrayToDirectByteBufferStream0(nativePtr, dst, dst.position(), dst.limit(),
                        src.array(), src.arrayOffset(), src.position(), src.limit(), endOp.value());
            }
        } else if (src.isDirect()) {
            result = compressDirectByteBufferToByteArrayStream0(nativePtr, dst.array(), dst.arrayOffset(),
                    dst.position(), dst.limit(), src, src.position(), src.limit(), endOp.value());
        } else {
            result = compressByteArrayStream0(nativePtr, dst.array(), dst.arrayOffset(), dst.position(), dst.limit(),
                    src.array(), src.arrayOffset(), src.position(), src.limit(), endOp.value());
        }
        return updateStreamPositions(result, dst, src, endOp);
    }

    /**
     * A sequence producer can be an upcall to Java code, which must not run while JNI (or a critical call) holds
     * an array: with one the arrays are copied.
     */
    private boolean compressCopiesStream(@NotNull ByteBuffer dst, @NotNull ByteBuffer src, @NotNull EndDirective endOp) {
        try (Arena arena = Arena.ofConfined()) {
            ByteBuffer dstCopy = arena.allocate(dst.remaining()).asByteBuffer();
            ByteBuffer srcCopy = arena.allocate(src.remaining()).copyFrom(MemorySegment.ofBuffer(src)).asByteBuffer();
            boolean flushed = compressDirectByteBufferStream(dstCopy, srcCopy, endOp);
            dstCopy.flip();
            dst.put(dstCopy);
            src.position(src.position() + srcCopy.position());
            return flushed;
        }
    }

    /* Arrays are for the JNI functions: see ZstdBinding.MAX_CRITICAL_DECOMPRESS. */
    private static native long compressByteArrayToDirectByteBufferStream0(long ptr, @NotNull ByteBuffer dst,
            int dstOffset, int dstSize, byte @NotNull [] src, int srcArrayOffset, int srcOffset, int srcSize, int endOp);

    private static native long compressDirectByteBufferToByteArrayStream0(long ptr, byte @NotNull [] dst,
            int dstArrayOffset, int dstOffset, int dstSize, @NotNull ByteBuffer src, int srcOffset, int srcSize, int endOp);

    private static native long compressByteArrayStream0(long ptr, byte @NotNull [] dst, int dstArrayOffset,
            int dstOffset, int dstSize,
            byte @NotNull [] src, int srcArrayOffset, int srcOffset, int srcSize, int endOp);

    /**
     * Compress as much of the <code>src</code> {@link ByteBuffer} into the <code>dst</code> {@link
     * ByteBuffer} as possible.
     *
     * @param dst destination of compressed data
     * @param src buffer to compress
     * @param endOp directive for handling the end of the stream
     * @return true if all state has been flushed from internal buffers
     */
    public synchronized boolean compressDirectByteBufferStream(@NotNull ByteBuffer dst, @NotNull ByteBuffer src, @NotNull EndDirective endOp) {
        ensureOpen();
        if (dst.isReadOnly()) {
            throw new IllegalArgumentException("dst must be writable");
        }
        // Here, not in the native code: after a call of that the context can be inside a frame.
        if (!dst.isDirect()) {
            throw streamError(Zstd.errDstSizeTooSmall());
        }
        if (!src.isDirect()) {
            throw streamError(Zstd.errSrcSizeWrong());
        }
        long result = compressDirectByteBufferStream0(nativePtr, dst, dst.position(), dst.limit(), src, src.position(), src.limit(), endOp.value());
        return updateStreamPositions(result, dst, src, endOp);
    }

    /**
     * 4 pieces of information are packed into the return value of this method, which must be
     * treated as an unsigned long. The highest bit is set if all data has been flushed from
     * internal buffers. The next 31 bits are the new position of the destination buffer. The next
     * bit is set if an error occurred. If an error occurred, the lowest 31 bits encode a zstd error
     * code. Otherwise, the lowest 31 bits are the new position of the source buffer.
     */
    private long compressDirectByteBufferStream0(long ptr, @NotNull ByteBuffer dst, int dstOffset, int dstSize,
            @NotNull ByteBuffer src, int srcOffset, int srcSize, int endOp) {
        if (dstPos == null) {
            dstPos = ZstdBinding.SizeTRef.offHeap();
            srcPos = ZstdBinding.SizeTRef.offHeap();
        }
        dstPos.set(dstOffset);
        srcPos.set(srcOffset);
        long result = ZstdBinding.compressStream2(MemorySegment.ofAddress(ptr), ZstdBinding.whole(dst), dstSize, dstPos,
                ZstdBinding.whole(src), srcSize, srcPos, endOp);
        return ZstdBinding.packStreamResult(result, dstPos.get(), srcPos.get());
    }

    private boolean updateStreamPositions(long result, @NotNull ByteBuffer dst, @NotNull ByteBuffer src, @NotNull EndDirective endOp) {
        inFrame = true; // also after an error, until reset
        if ((result & 0x80000000L) != 0) {
            throw streamError(result & 0xFF);
        }
        src.position((int)(result & 0x7FFFFFFF));
        dst.position((int)(result >>> 32) & 0x7FFFFFFF);
        boolean flushed = (result >>> 63) == 1;
        inFrame = !flushed || endOp != EndDirective.END;
        return flushed;
    }

    /** The streaming methods give the code of an error as a negative number. */
    private static @NotNull ZstdException streamError(long code) {
        return new ZstdException(-code, Zstd.getErrorName(-code));
    }

    /**
     * Compresses buffer 'srcBuff' into buffer 'dstBuff' reusing this ZstdCompressCtx.
     *
     * Destination buffer should be sized to handle worst cases situations (input
     * data not compressible). Worst case size evaluation is provided by function
     * ZSTD_compressBound(). This is a low-level function that does not take into
     * account or affect the `limit` or `position` of source or destination buffers.
     *
     * @param dstBuff the destination buffer - must be direct
     * @param dstOffset the start offset of 'dstBuff'
     * @param dstSize the size of 'dstBuff' (after 'dstOffset')
     * @param srcBuff the source buffer - must be direct
     * @param srcOffset the start offset of 'srcBuff'
     * @param srcSize the length of 'srcBuff' (after 'srcOffset')
     * @return  the number of bytes written into buffer 'dstBuff'.
     */
    public synchronized int compressDirectByteBuffer(@NotNull ByteBuffer dstBuff, int dstOffset, int dstSize, @NotNull ByteBuffer srcBuff, int srcOffset, int srcSize) {
        ensureOpen();
        if (!srcBuff.isDirect()) {
            throw new IllegalArgumentException("srcBuff must be a direct buffer");
        }
        if (!dstBuff.isDirect()) {
            throw new IllegalArgumentException("dstBuff must be a direct buffer");
        }
        if (dstBuff.isReadOnly()) {
            throw new IllegalArgumentException("dstBuff must be writable");
        }
        Objects.checkFromIndexSize(srcOffset, srcSize, srcBuff.limit());
        Objects.checkFromIndexSize(dstOffset, dstSize, dstBuff.limit());

        long size = compressDirectByteBuffer0(nativePtr, dstBuff, dstOffset, dstSize, srcBuff, srcOffset, srcSize);
        inFrame = false; // these reset the session
        ZstdException.check(size);
        return (int) size;
    }

    private static long compressDirectByteBuffer0(long ptr, @NotNull ByteBuffer dst, int dstOffset, int dstSize, @NotNull ByteBuffer src, int srcOffset, int srcSize) {
        MemorySegment cctx = MemorySegment.ofAddress(ptr);
        ZstdBinding.resetCCtx(cctx, ZstdBinding.ZSTD_RESET_SESSION_ONLY);
        long size = ZstdBinding.compress2(cctx, ZstdBinding.whole(dst).asSlice(dstOffset, dstSize), dstSize,
                ZstdBinding.whole(src).asSlice(srcOffset, srcSize), srcSize);
        if (ZstdBinding.isError(size)) {
            // It leaves the context inside a frame, where it refuses most settings.
            ZstdBinding.resetCCtx(cctx, ZstdBinding.ZSTD_RESET_SESSION_ONLY);
        }
        return size;
    }

    /**
     * Compresses byte array 'srcBuff' into byte array 'dstBuff' reusing this ZstdCompressCtx.
     *
     * Destination buffer should be sized to handle worst cases situations (input
     * data not compressible). Worst case size evaluation is provided by function
     * ZSTD_compressBound().
     *
     * @param dstBuff the destination buffer (byte array)
     * @param dstOffset the start offset of 'dstBuff'
     * @param dstSize the size of 'dstBuff' (after 'dstOffset')
     * @param srcBuff the source buffer (byte array)
     * @param srcOffset the start offset of 'srcBuff'
     * @param srcSize the length of 'srcBuff' (after 'srcOffset')
     * @return  the number of bytes written into buffer 'dstBuff'.
     */
    public synchronized int compressByteArray(byte @NotNull [] dstBuff, int dstOffset, int dstSize, byte @NotNull [] srcBuff, int srcOffset, int srcSize) {
        Objects.checkFromIndexSize(srcOffset, srcSize, srcBuff.length);
        Objects.checkFromIndexSize(dstOffset, dstSize, dstBuff.length);

        ensureOpen();
        if (seqprod != null) {
            return compressCopies(dstBuff, dstOffset, dstSize, srcBuff, srcOffset, srcSize);
        }
        long size = compressByteArray0(nativePtr, dstBuff, dstOffset, dstSize, srcBuff, srcOffset, srcSize);
        inFrame = false; // these reset the session
        ZstdException.check(size);
        return (int) size;
    }

    /** See {@link #compressCopiesStream}. */
    private int compressCopies(byte @NotNull [] dst, int dstOffset, int dstSize, byte @NotNull [] src, int srcOffset, int srcSize) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment dstCopy = arena.allocate(dstSize);
            MemorySegment srcCopy = arena.allocate(srcSize).copyFrom(MemorySegment.ofArray(src).asSlice(srcOffset, srcSize));
            int size = compressDirectByteBuffer(dstCopy.asByteBuffer(), 0, dstSize, srcCopy.asByteBuffer(), 0, srcSize);
            MemorySegment.copy(dstCopy, 0, MemorySegment.ofArray(dst), dstOffset, size);
            return size;
        }
    }

    private static native long compressByteArray0(long ptr, byte @NotNull [] dst, int dstOffset, int dstSize, byte @NotNull [] src, int srcOffset, int srcSize);

    /* Convenience methods */

    /**
     * Compresses the data in buffer 'srcBuf'
     *
     * @param dstBuf the destination buffer - must be direct. It is assumed that the `position()` of this buffer marks the offset
     *               at which the compressed data are to be written, and that the `limit()` of this buffer is the maximum
     *               compressed data size to allow.
     *               <p>
     *               When this method returns successfully, its `position()` will be set to its current `position()` plus the
     *               compressed size of the data.
     *               </p>
     * @param srcBuf the source buffer - must be direct. It is assumed that the `position()` of this buffer marks the beginning of the
     *               uncompressed data to be compressed, and that the `limit()` of this buffer marks its end.
     *               <p>
     *               When this method returns successfully, its `position()` will be set to the initial `limit()`.
     *               </p>
     * @return the size of the compressed data
     */
    public int compress(@NotNull ByteBuffer dstBuf, @NotNull ByteBuffer srcBuf) {
        int size = compressDirectByteBuffer(dstBuf, // compress into dstBuf
                dstBuf.position(),                   // write compressed data starting at offset position()
                dstBuf.limit() - dstBuf.position(),  // write no more than limit() - position() bytes
                srcBuf,                              // read data to compress from srcBuf
                srcBuf.position(),                   // start reading at position()
                srcBuf.limit() - srcBuf.position()   // read limit() - position() bytes
            );
        srcBuf.position(srcBuf.limit());
        dstBuf.position(dstBuf.position() + size);
        return size;
    }

    /**
     * Compresses the data in buffer 'srcBuf'
     *
     * @param srcBuf the source buffer - must be direct. It is assumed that the `position()` of the
     *               buffer marks the beginning of the uncompressed data to be compressed, and that
     *               the `limit()` of this buffer marks its end.
     *               <p>
     *               When this method returns successfully, its `position()` will be set to its initial `limit()`.
     *               </p>
     * @return A newly allocated direct ByteBuffer containing the compressed data.
     */
    @NotNull
    public ByteBuffer compress(@NotNull ByteBuffer srcBuf) throws ZstdException {
        int maxDstSize = maxCompressedSize(srcBuf.remaining());
        ByteBuffer dstBuf = ByteBuffer.allocateDirect(maxDstSize);
        int size = compressDirectByteBuffer(dstBuf,    // compress into dstBuf
                  0,                                   // starting at offset 0
                  maxDstSize,                          // writing no more than maxDstSize
                  srcBuf,                              // read data to be compressed from srcBuf
                  srcBuf.position(),                   // start reading at offset position()
                  srcBuf.limit() - srcBuf.position()   // read limit() - position() bytes
            );
        srcBuf.position(srcBuf.limit());

        dstBuf.limit(size);
        // Since we allocated the buffer ourselves, we know it cannot be used to hold any further compressed data,
        // so leave the position at zero where the caller surely wants it, ready to read

        return dstBuf;
    }

    public int compress(byte @NotNull [] dst, byte @NotNull [] src) {
        return compressByteArray(dst, 0, dst.length, src, 0, src.length);
    }

    public byte @NotNull [] compress(byte @NotNull [] src) {
        byte[] dst = new byte[maxCompressedSize(src.length)];
        int size = compressByteArray(dst, 0, dst.length, src, 0, src.length);
        return Arrays.copyOfRange(dst, 0, size);
    }

    static int maxCompressedSize(int size) {
        long max = Zstd.compressBound(size);
        if (max > Integer.MAX_VALUE) {
            throw new ZstdException(Zstd.errGeneric(), "Max output size is greater than MAX_INT");
        }
        return (int) max;
    }
}
