package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.Closeable;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.function.LongSupplier;

/**
 * Compresses many times with the same settings, which costs less than the methods of {@link Zstd}. A call blocks the calls of other threads, so each thread should have its own.
 */
public class ZstdCompressCtx implements Closeable {

    private long nativePtr;
    /** Its shared lock is held until this is closed. */
    private final @Nullable ZstdDictCompress dict;
    private final @Nullable SequenceProducer sequenceProducer;
    private final long sequenceProducerState;
    /** While zstd compresses, and so can call the sequence producer. */
    private boolean busy;

    public ZstdCompressCtx() {
        this(ZstdCompressOptions.getDefaults());
    }

    /** @param level compression level, up to {@link Zstd#maxCompressionLevel()} */
    public ZstdCompressCtx(int level) {
        this(ZstdCompressOptions.builder().level(level).build());
    }

    /**
     * @throws ZstdException if zstd does not accept one of the settings
     * @throws IllegalStateException if the prepared dictionary is closed
     */
    public ZstdCompressCtx(@NotNull ZstdCompressOptions options) {
        dict = options.getPreparedDict();
        sequenceProducer = options.getSequenceProducer();
        if (dict != null) {
            dict.acquireSharedLock();
        }
        try {
            nativePtr = CompressionNative.createCCtx();
            Checks.requireCreated(nativePtr, "ZSTD_createCCtx");
            options.applyTo(nativePtr);
            sequenceProducerState = sequenceProducer == null ? 0 : registerSequenceProducer(nativePtr, sequenceProducer);
        } catch (Throwable e) {
            CompressionNative.freeCCtx(nativePtr);
            releaseDict();
            throw e;
        }
    }

    /** Returns the state that it creates. */
    private static long registerSequenceProducer(long cctx, @NotNull SequenceProducer producer) {
        long state = producer.createState();
        try {
            long function = producer.getFunctionPointer();
            CompressionNative.registerSequenceProducer(cctx, state, function);
        } catch (Throwable e) {
            producer.freeState(state);
            throw e;
        }
        return state;
    }

    private void releaseDict() {
        if (dict != null) {
            dict.releaseSharedLock();
        }
    }

    /** @throws IllegalStateException if the sequence producer of this context calls it */
    @Override
    public synchronized void close() {
        ensureNotBusy();
        if (nativePtr == 0) {
            return;
        }
        // First of all: it waits for the workers of a frame that did not end, and they use the dictionary and the producer.
        CompressionNative.freeCCtx(nativePtr);
        nativePtr = 0;
        try {
            if (sequenceProducer != null) {
                sequenceProducer.freeState(sequenceProducerState);
            }
        } finally {
            releaseDict();
        }
    }

    private void ensureOpen() {
        ensureNotBusy();
        if (nativePtr == 0) {
            throw new IllegalStateException("Compression context is closed");
        }
    }

    /**
     * Refuses a call from inside the sequence producer: zstd still uses the memory that it would free or change. The lock does not help, as the thread that has it is the one that
     * calls. The streams call this before they change anything.
     */
    void ensureNotBusy() {
        if (busy) {
            throw new IllegalStateException("Used by its own sequence producer, while compressing with it");
        }
    }

    /** Runs a native call during which zstd can call the sequence producer. */
    private long callNative(@NotNull LongSupplier call) {
        busy = true;
        try {
            return call.getAsLong();
        } finally {
            busy = false;
        }
    }

    /**
     * Tells how much data has been ingested (read from input), consumed (input actually compressed) and produced (output) for current frame.
     */
    public synchronized @NotNull ZstdFrameProgression getFrameProgression() {
        ensureOpen();
        return CompressionNative.getFrameProgression(nativePtr);
    }

    /**
     * Forget a frame that did not end, also after an error, and the pledged size. The settings and the dictionary stay.
     */
    public synchronized void reset() {
        ensureOpen();
        ZstdException.check(CompressionNative.resetSession(nativePtr));
    }

    /**
     * Promise to compress a certain number of source bytes. Knowing the number of bytes to compress up front helps to choose proper compression settings and size internal buffers.
     * Additionally, the pledged size is stored in the header of the output stream, allowing decompressors to know how much uncompressed data to expect.
     *
     * Attempting to compress more or less than the pledged size will result in an error, unless all of it is compressed in one call with {@link EndDirective#END}: then the size is
     * known, and the pledged one is ignored.
     */
    public synchronized void setPledgedSrcSize(long srcSize) {
        ensureOpen();
        if (srcSize < 0) {
            throw new ZstdException(-ZstdConstants.ERROR_SRC_SIZE_WRONG);
        }
        ZstdException.check(CompressionNative.setPledgedSrcSize(nativePtr, srcSize));
    }

    /**
     * Compress as much of the <code>src</code> {@link ByteBuffer} into the <code>dst</code> {@link ByteBuffer} as possible. Both buffers may be direct or array-backed heap
     * buffers. The destination buffer must be writable.
     *
     * @param dst destination of compressed data
     * @param src buffer to compress
     * @param endOp directive for handling the end of the stream
     * @return true if all state has been flushed from internal buffers
     * @throws IllegalArgumentException if either buffer is unsupported or the destination is read-only
     */
    public synchronized boolean compressByteBufferStream(@NotNull ByteBuffer dst, @NotNull ByteBuffer src, @NotNull EndDirective endOp) {
        ensureOpen();
        Checks.requireStreamBuffers(dst, src);
        long result = dst.isDirect() && src.isDirect() ? compressDirectStream(dst, src, endOp) : compressArrayStream(dst, src, endOp);
        return finishStreamCall(result, dst, src);
    }

    private static boolean finishStreamCall(long result, @NotNull ByteBuffer dst, @NotNull ByteBuffer src) {
        StreamResult.checkForContext(result);
        StreamResult.movePositions(result, dst, src);
        return StreamResult.isComplete(result);
    }

    /** For buffers of which at least one has an array. */
    private long compressArrayStream(@NotNull ByteBuffer dst, @NotNull ByteBuffer src, @NotNull EndDirective endOp) {
        int directive = endOp.getValue();
        return callNative(() -> JniArrays.compressStream(nativePtr, dst, src, directive, sequenceProducer));
    }

    /**
     * For the streams, which check their arguments and that they are open.
     *
     * @return a {@link StreamResult}
     */
    long compressDirectStream(@NotNull ByteBuffer dst, @NotNull ByteBuffer src, @NotNull EndDirective endOp) {
        int directive = endOp.getValue();
        return callNative(() -> CompressionNative.compressDirectStream(nativePtr, dst, src, directive));
    }

    /**
     * For the streams, which check their arguments and that they are open.
     *
     * @param src null if there is nothing more to compress
     * @return a {@link StreamResult}
     */
    long compressArrayStream(byte @NotNull [] dst, int dstOffset, int dstSize, byte @Nullable [] src, int srcOffset, int srcSize, @NotNull EndDirective endOp) {
        int directive = endOp.getValue();
        return callNative(() -> JniArrays.compressStream(nativePtr, dst, dstOffset, dstSize, src, srcOffset, srcSize, directive, sequenceProducer));
    }

    /**
     * Compress as much of the <code>src</code> {@link ByteBuffer} into the <code>dst</code> {@link ByteBuffer} as possible.
     *
     * @param dst destination of compressed data
     * @param src buffer to compress
     * @param endOp directive for handling the end of the stream
     * @return true if all state has been flushed from internal buffers
     */
    public synchronized boolean compressDirectByteBufferStream(@NotNull ByteBuffer dst, @NotNull ByteBuffer src, @NotNull EndDirective endOp) {
        ensureOpen();
        Checks.requireDirectStreamBuffers(dst, src);
        long result = compressDirectStream(dst, src, endOp);
        return finishStreamCall(result, dst, src);
    }

    /**
     * Compresses a range of a direct buffer into a range of another, as one frame. It ignores the positions of the buffers and does not change them, but the ranges must be before
     * their limits. {@link Zstd#compressBound} tells the size that the destination needs for data that does not compress.
     *
     * @return the size of the frame
     */
    public synchronized int compressDirectByteBuffer(@NotNull ByteBuffer dstBuff, int dstOffset, int dstSize, @NotNull ByteBuffer srcBuff, int srcOffset, int srcSize) {
        ensureOpen();
        Checks.requireDirectRanges(dstBuff, dstOffset, dstSize, srcBuff, srcOffset, srcSize);
        long size = callNative(() -> CompressionNative.compressDirect(nativePtr, dstBuff, dstOffset, dstSize, srcBuff, srcOffset, srcSize));
        return (int) ZstdException.check(size);
    }

    /**
     * Compresses a part of an array into a part of another, as one frame. {@link Zstd#compressBound} tells the size that the destination needs for data that does not compress.
     *
     * @return the size of the frame
     */
    public synchronized int compressByteArray(byte @NotNull [] dstBuff, int dstOffset, int dstSize, byte @NotNull [] srcBuff, int srcOffset, int srcSize) {
        Checks.requireRange(srcOffset, srcSize, srcBuff.length);
        Checks.requireRange(dstOffset, dstSize, dstBuff.length);
        ensureOpen();
        long size = callNative(() -> JniArrays.compress(nativePtr, dstBuff, dstOffset, dstSize, srcBuff, srcOffset, srcSize, sequenceProducer));
        return (int) ZstdException.check(size);
    }

    /**
     * Compresses what remains in a direct buffer into what remains in another, as one frame, and moves the positions past what was read and written.
     *
     * @return the size of the frame
     */
    public int compress(@NotNull ByteBuffer dstBuf, @NotNull ByteBuffer srcBuf) {
        int dstPosition = dstBuf.position();
        int dstSize = dstBuf.remaining();
        int srcPosition = srcBuf.position();
        int srcSize = srcBuf.remaining();
        int size = compressDirectByteBuffer(dstBuf, dstPosition, dstSize, srcBuf, srcPosition, srcSize);
        srcBuf.position(srcPosition + srcSize);
        dstBuf.position(dstPosition + size);
        return size;
    }

    /**
     * Compresses what remains in a direct buffer, as one frame, and moves its position to its limit.
     *
     * @return a new direct buffer, ready to be read
     */
    public @NotNull ByteBuffer compress(@NotNull ByteBuffer srcBuf) throws ZstdException {
        int capacity = getMaxCompressedSize(srcBuf.remaining());
        ByteBuffer dstBuf = ByteBuffer.allocateDirect(capacity);
        compress(dstBuf, srcBuf);
        dstBuf.flip();
        return dstBuf;
    }

    public int compress(byte @NotNull [] dst, byte @NotNull [] src) {
        return compressByteArray(dst, 0, dst.length, src, 0, src.length);
    }

    public byte @NotNull [] compress(byte @NotNull [] src) {
        int capacity = getMaxCompressedSize(src.length);
        byte[] dst = new byte[capacity];
        int size = compress(dst, src);
        return Arrays.copyOf(dst, size);
    }

    static int getMaxCompressedSize(int size) {
        long max = Zstd.compressBound(size);
        if (max > Integer.MAX_VALUE) {
            throw new ZstdException(ZstdConstants.ERROR_GENERIC, "Max output size is greater than MAX_INT");
        }
        return (int) max;
    }
}
