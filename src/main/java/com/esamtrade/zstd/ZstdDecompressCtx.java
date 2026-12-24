package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.io.Closeable;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Decompresses many times with the same settings, which costs less than the methods of {@link Zstd}. A call blocks the calls of other threads, so each thread should have its own.
 */
public class ZstdDecompressCtx implements Closeable {

    private long nativePtr;
    /** Their shared locks are held until this is closed. */
    private final @NotNull List<ZstdDictDecompress> lockedDicts = new ArrayList<>();

    public ZstdDecompressCtx() {
        this(ZstdDecompressOptions.getDefaults());
    }

    /**
     * @throws ZstdException if zstd does not accept one of the settings
     * @throws IllegalStateException if a prepared dictionary is closed
     */
    public ZstdDecompressCtx(@NotNull ZstdDecompressOptions options) {
        try {
            for (ZstdDictDecompress dict : options.getPreparedDicts()) {
                dict.acquireSharedLock();
                lockedDicts.add(dict);
            }
            nativePtr = DecompressionNative.createDCtx();
            Checks.requireCreated(nativePtr, "ZSTD_createDCtx");
            options.applyTo(nativePtr);
        } catch (Throwable e) {
            release();
            throw e;
        }
    }

    @Override
    public synchronized void close() {
        release();
    }

    private void release() {
        DecompressionNative.freeDCtx(nativePtr); // before the dictionaries, as it refers to them; does nothing for 0
        nativePtr = 0;
        lockedDicts.forEach(ZstdDictDecompress::releaseSharedLock);
        lockedDicts.clear();
    }

    /**
     * Forget a frame that did not end. The settings and the dictionaries stay.
     */
    public synchronized void reset() {
        ensureOpen();
        ZstdException.check(DecompressionNative.resetSession(nativePtr));
    }

    private void ensureOpen() {
        if (nativePtr == 0) {
            throw new IllegalStateException("Decompression context is closed");
        }
    }

    /**
     * Decompress as much of the <code>src</code> {@link ByteBuffer} into the <code>dst</code> {@link ByteBuffer} as possible. Both buffers may be direct or array-backed heap
     * buffers. The destination buffer must be writable.
     *
     * @param dst destination of uncompressed data
     * @param src buffer to decompress
     * @return true if all state has been flushed from internal buffers
     * @throws IllegalArgumentException if either buffer is unsupported or the destination is read-only
     */
    public synchronized boolean decompressByteBufferStream(@NotNull ByteBuffer dst, @NotNull ByteBuffer src) {
        ensureOpen();
        Checks.requireStreamBuffers(dst, src);
        return decompressOnce(dst, src);
    }

    private boolean decompressOnce(@NotNull ByteBuffer dst, @NotNull ByteBuffer src) {
        long result = StreamResult.checkForContext(decompressStream(dst, src));
        StreamResult.movePositions(result, dst, src);
        return StreamResult.isComplete(result);
    }

    /**
     * Also for the streams, which check their arguments and that they are open.
     *
     * @return a {@link StreamResult}
     */
    long decompressStream(@NotNull ByteBuffer dst, @NotNull ByteBuffer src) {
        return DecompressionNative.decompressStream(nativePtr, dst, src);
    }

    /**
     * For the streams, which check their arguments and that they are open.
     *
     * @return a {@link StreamResult}
     */
    long decompressArrayStream(byte @NotNull [] dst, int dstOffset, int dstSize, byte @NotNull [] src, int srcOffset, int srcSize) {
        return DecompressionNative.decompressStream(nativePtr, dst, dstOffset, dstSize, src, srcOffset, srcSize);
    }

    /**
     * Decompress as much of the <code>src</code> {@link ByteBuffer} into the <code>dst</code> {@link ByteBuffer} as possible.
     *
     * @param dst destination of uncompressed data
     * @param src buffer to decompress
     * @return true if all state has been flushed from internal buffers
     */
    public synchronized boolean decompressDirectByteBufferStream(@NotNull ByteBuffer dst, @NotNull ByteBuffer src) {
        ensureOpen();
        Checks.requireDirectStreamBuffers(dst, src);
        return decompressOnce(dst, src);
    }

    /**
     * Decompresses the frames in a range of a direct buffer into a range of another. It ignores the positions of the buffers and does not change them, but the ranges must be
     * before their limits.
     *
     * @return the size of the data
     */
    public synchronized int decompressDirectByteBuffer(@NotNull ByteBuffer dstBuff, int dstOffset, int dstSize, @NotNull ByteBuffer srcBuff, int srcOffset, int srcSize) {
        ensureOpen();
        Checks.requireDirectRanges(dstBuff, dstOffset, dstSize, srcBuff, srcOffset, srcSize);
        long size = DecompressionNative.decompressDirect(nativePtr, dstBuff, dstOffset, dstSize, srcBuff, srcOffset, srcSize);
        return (int) ZstdException.check(size);
    }

    /**
     * Decompresses the frames in a part of an array into a part of another.
     *
     * @return the size of the data
     */
    public synchronized int decompressByteArray(byte @NotNull [] dstBuff, int dstOffset, int dstSize, byte @NotNull [] srcBuff, int srcOffset, int srcSize) {
        Checks.requireRange(srcOffset, srcSize, srcBuff.length);
        Checks.requireRange(dstOffset, dstSize, dstBuff.length);
        ensureOpen();
        long size = DecompressionNative.decompress(nativePtr, dstBuff, dstOffset, dstSize, srcBuff, srcOffset, srcSize);
        return (int) ZstdException.check(size);
    }

    public synchronized int decompressByteArrayToDirectByteBuffer(@NotNull ByteBuffer dstBuff, int dstOffset, int dstSize, byte @NotNull [] srcBuff, int srcOffset, int srcSize) {
        Checks.requireDirect(dstBuff, "dstBuff");
        Checks.requireWritable(dstBuff, "dstBuff");
        Checks.requireRange(srcOffset, srcSize, srcBuff.length);
        Checks.requireRange(dstBuff, dstOffset, dstSize);
        ensureOpen();
        long size = JniArrays.decompressArrayToDirect(nativePtr, dstBuff, dstOffset, dstSize, srcBuff, srcOffset, srcSize);
        return (int) ZstdException.check(size);
    }

    public synchronized int decompressDirectByteBufferToByteArray(byte @NotNull [] dstBuff, int dstOffset, int dstSize, @NotNull ByteBuffer srcBuff, int srcOffset, int srcSize) {
        Checks.requireDirect(srcBuff, "srcBuff");
        Checks.requireRange(srcBuff, srcOffset, srcSize);
        Checks.requireRange(dstOffset, dstSize, dstBuff.length);
        ensureOpen();
        long size = JniArrays.decompressDirectToArray(nativePtr, dstBuff, dstOffset, dstSize, srcBuff, srcOffset, srcSize);
        return (int) ZstdException.check(size);
    }

    /**
     * Decompresses the frames that remain in a direct buffer into what remains in another, and moves the positions past what was read and written.
     *
     * @return the size of the data
     */
    public int decompress(@NotNull ByteBuffer dstBuf, @NotNull ByteBuffer srcBuf) throws ZstdException {
        int dstPosition = dstBuf.position();
        int dstSize = dstBuf.remaining();
        int srcPosition = srcBuf.position();
        int srcSize = srcBuf.remaining();
        int size = decompressDirectByteBuffer(dstBuf, dstPosition, dstSize, srcBuf, srcPosition, srcSize);
        srcBuf.position(srcPosition + srcSize);
        dstBuf.position(dstPosition + size);
        return size;
    }

    /** Decompresses all of an array into what remains in a direct buffer, and moves its position. */
    public int decompress(@NotNull ByteBuffer dstBuf, byte @NotNull [] src) throws ZstdException {
        int dstPosition = dstBuf.position();
        int dstSize = dstBuf.remaining();
        int size = decompressByteArrayToDirectByteBuffer(dstBuf, dstPosition, dstSize, src, 0, src.length);
        dstBuf.position(dstPosition + size);
        return size;
    }

    /** Decompresses the frames that remain in a direct buffer, and moves its position to its limit. */
    public int decompress(byte @NotNull [] dst, @NotNull ByteBuffer srcBuf) throws ZstdException {
        int srcPosition = srcBuf.position();
        int srcSize = srcBuf.remaining();
        int size = decompressDirectByteBufferToByteArray(dst, 0, dst.length, srcBuf, srcPosition, srcSize);
        srcBuf.position(srcPosition + srcSize);
        return size;
    }

    /**
     * Decompresses the frames that remain in a direct buffer, and moves its position to its limit.
     *
     * @param originalSize the most bytes that the data can have
     * @return a new direct buffer, ready to be read
     */
    public @NotNull ByteBuffer decompress(@NotNull ByteBuffer srcBuf, int originalSize) throws ZstdException {
        ByteBuffer dstBuf = ByteBuffer.allocateDirect(originalSize);
        decompress(dstBuf, srcBuf);
        dstBuf.flip();
        return dstBuf;
    }

    public int decompress(byte @NotNull [] dst, byte @NotNull [] src) {
        return decompressByteArray(dst, 0, dst.length, src, 0, src.length);
    }

    /** @param originalSize the most bytes that the data can have. If it has fewer, the result is copied to a smaller array. */
    public byte @NotNull [] decompress(byte @NotNull [] src, int originalSize) throws ZstdException {
        return decompress(src, 0, src.length, originalSize);
    }

    /** @param originalSize the most bytes that the data can have. If it has fewer, the result is copied to a smaller array. */
    public byte @NotNull [] decompress(byte @NotNull [] src, int srcOffset, int srcSize, int originalSize) throws ZstdException {
        if (originalSize < 0) {
            throw new ZstdException(ZstdConstants.ERROR_GENERIC, "Original size should not be negative");
        }
        byte[] dst = new byte[originalSize];
        int size = decompressByteArray(dst, 0, dst.length, src, srcOffset, srcSize);
        return size == originalSize ? dst : Arrays.copyOf(dst, size);
    }
}
