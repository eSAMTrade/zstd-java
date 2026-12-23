package com.esamtrade.zstd;

import com.esamtrade.zstd.util.Native;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;

/**
 * OutputStream filter that compresses the data using Zstd compression.
 *
 */

public class ZstdOutputStreamNoFinalizer extends FilterOutputStream {

    static {
        Native.load();
    }

    /* Opaque pointer to Zstd context object */
    private final long stream;
    // Source and Destination positions
    private long srcPos = 0;
    private long dstPos = 0;
    private final @NotNull BufferPool bufferPool;
    private final @NotNull ByteBuffer dstByteBuffer;
    private final byte @NotNull [] dst;
    private final int dstOffset;
    private final int dstCapacity;
    private boolean isClosed = false;
    private boolean closeFrameOnFlush = false;
    private boolean frameClosed = true;
    private boolean frameStarted = false;
    // keep the active dict from GC
    private @Nullable ZstdDictCompress active_dict;

    /* Arrays are for the JNI functions: see ZstdBinding.MAX_CRITICAL_DECOMPRESS. */
    public static long recommendedCOutSize() {
        return ZstdBinding.cStreamOutSize();
    }
    private static long createCStream() {
        return ZstdBinding.createCStream().address();
    }
    private static long  freeCStream(long ctx) {
        return ZstdBinding.freeCStream(MemorySegment.ofAddress(ctx));
    }
    private native long resetCStream(long ctx);
    private native long compressStream(long ctx, byte @NotNull [] dst, int dst_offset, int dst_size, byte @NotNull [] src, int src_size);
    private native long flushStream(long ctx, byte @NotNull [] dst, int dst_offset, int dst_size);
    private native long endStream(long ctx, byte @NotNull [] dst, int dst_offset, int dst_size);


    /**
     * create a new compressing OutputStream
     * @param outStream the stream to wrap
     * @param level the compression level
     */
    public ZstdOutputStreamNoFinalizer(@NotNull OutputStream outStream, int level) throws IOException {
        this(outStream, NoPool.INSTANCE);
        Zstd.setCompressionLevel(this.stream, level);
    }

    /**
     * create a new compressing OutputStream
     * @param outStream the stream to wrap
     */
    public ZstdOutputStreamNoFinalizer(@NotNull OutputStream outStream) throws IOException {
        this(outStream, NoPool.INSTANCE);
    }

    /**
     * create a new compressing OutputStream
     * @param outStream the stream to wrap
     * @param bufferPool the pool to fetch and return buffers
     */
    public ZstdOutputStreamNoFinalizer(@NotNull OutputStream outStream, @NotNull BufferPool bufferPool, int level) throws IOException {
        this(outStream, bufferPool);
        Zstd.setCompressionLevel(this.stream, level);
    }

    /**
     * create a new compressing OutputStream
     * @param outStream the stream to wrap
     * @param bufferPool the pool to fetch and return buffers
     */
    public ZstdOutputStreamNoFinalizer(@NotNull OutputStream outStream, @NotNull BufferPool bufferPool) throws IOException {
        super(outStream);
        this.bufferPool = bufferPool;
        this.dstByteBuffer = Zstd.getArrayBackedBuffer(bufferPool, (int) recommendedCOutSize());
        // create compression context, after what can fail
        this.stream = Objects.requireCreated(createCStream(), "ZSTD_createCStream");
        this.dst = dstByteBuffer.array();
        this.dstOffset = dstByteBuffer.arrayOffset() + dstByteBuffer.position();
        this.dstCapacity = dstByteBuffer.remaining();
    }

    /**
     * Enable checksums for the compressed stream.
     *
     * Default: false
     */
    public synchronized @NotNull ZstdOutputStreamNoFinalizer setChecksum(boolean useChecksums) throws IOException {
        if (isClosed) {
            throw new IOException("StreamClosed");
        }
        if (!frameClosed) {
            throw new IllegalStateException("Change of parameter on initialized stream");
        }
        ZstdIOException.check(Zstd.setCompressionChecksums(stream, useChecksums));
        return this;
    }

    /**
     * Set the compression level.
     *
     * Default: {@link Zstd#defaultCompressionLevel()}
     */
    public synchronized @NotNull ZstdOutputStreamNoFinalizer setLevel(int level) throws IOException {
        if (isClosed) {
            throw new IOException("StreamClosed");
        }
        if (!frameClosed) {
            throw new IllegalStateException("Change of parameter on initialized stream");
        }
        ZstdIOException.check(Zstd.setCompressionLevel(stream, level));
        return this;
    }

    /**
     * Enable Long Distance Matching and set the Window size Log.
     *
     * Values for windowLog outside the range 10-27 will disable and reset LDM
     */
    public synchronized @NotNull ZstdOutputStreamNoFinalizer setLong(int windowLog) throws IOException {
        if (isClosed) {
            throw new IOException("StreamClosed");
        }
        if (!frameClosed) {
            throw new IllegalStateException("Change of parameter on initialized stream");
        }
        ZstdIOException.check(Zstd.setCompressionLong(stream, windowLog));
        return this;
    }

    /**
     * Enable use of worker threads for parallel compression.
     *
     * Default: no worker threads.
     */
    public synchronized @NotNull ZstdOutputStreamNoFinalizer setWorkers(int n) throws IOException {
        if (isClosed) {
            throw new IOException("StreamClosed");
        }
        if (!frameClosed) {
            throw new IllegalStateException("Change of parameter on initialized stream");
        }
        ZstdIOException.check(Zstd.setCompressionWorkers(stream, n));
        return this;
    }

    /**
     * Advanced Compression Option: Set the amount of data reloaded from the
     * previous job.
     * 
     * See https://facebook.github.io/zstd/zstd_manual.html#Chapter5 for more information.
     */
    public synchronized @NotNull ZstdOutputStreamNoFinalizer setOverlapLog(int overlapLog) throws IOException {
        if (isClosed) {
            throw new IOException("StreamClosed");
        }
        if (!frameClosed) {
            throw new IllegalStateException("Change of parameter on initialized stream");
        }
        ZstdIOException.check(Zstd.setCompressionOverlapLog(stream, overlapLog));
        return this;
    }

    /**
     * Advanced Compression Option: Set the size of each compression job. Only applies when multi
     * threaded compression is enabled. 
     *
     * See https://facebook.github.io/zstd/zstd_manual.html#Chapter5 for more information.
     */
    public synchronized @NotNull ZstdOutputStreamNoFinalizer setJobSize(int jobSize) throws IOException {
        if (isClosed) {
            throw new IOException("StreamClosed");
        }
        if (!frameClosed) {
            throw new IllegalStateException("Change of parameter on initialized stream");
        }
        ZstdIOException.check(Zstd.setCompressionJobSize(stream, jobSize));
        return this;
    }

    /**
     * Advanced Compression Option: Set the target match length.
     *
     * See https://facebook.github.io/zstd/zstd_manual.html#Chapter5 for more information.
     */
    public synchronized @NotNull ZstdOutputStreamNoFinalizer setTargetLength(int targetLength) throws IOException {
        if (isClosed) {
            throw new IOException("StreamClosed");
        }
        if (!frameClosed) {
            throw new IllegalStateException("Change of parameter on initialized stream");
        }
        ZstdIOException.check(Zstd.setCompressionTargetLength(stream, targetLength));
        return this;
    }

    /**
     * Advanced Compression Option: Set the minimum match length. 
     *
     * See https://facebook.github.io/zstd/zstd_manual.html#Chapter5 for more information.
     */
    public synchronized @NotNull ZstdOutputStreamNoFinalizer setMinMatch(int minMatch) throws IOException {
        if (isClosed) {
            throw new IOException("StreamClosed");
        }
        if (!frameClosed) {
            throw new IllegalStateException("Change of parameter on initialized stream");
        }
        ZstdIOException.check(Zstd.setCompressionMinMatch(stream, minMatch));
        return this;
    }

    /**
     * Advanced Compression Option: Set the maximum number of searches in a hash chain or a binary
     * tree using logarithmic scale. 
     * 
     * See https://facebook.github.io/zstd/zstd_manual.html#Chapter5 for more information.
     */
    public synchronized @NotNull ZstdOutputStreamNoFinalizer setSearchLog(int searchLog) throws IOException {
        if (isClosed) {
            throw new IOException("StreamClosed");
        }
        if (!frameClosed) {
            throw new IllegalStateException("Change of parameter on initialized stream");
        }
        ZstdIOException.check(Zstd.setCompressionSearchLog(stream, searchLog));
        return this;
    }

    /**
     * Advanced Compression Option: Set the maximum number of bits for the secondary search
     * structure.
     * 
     * See https://facebook.github.io/zstd/zstd_manual.html#Chapter5 for more information.
     */
    public synchronized @NotNull ZstdOutputStreamNoFinalizer setChainLog(int chainLog) throws IOException {
        if (isClosed) {
            throw new IOException("StreamClosed");
        }
        if (!frameClosed) {
            throw new IllegalStateException("Change of parameter on initialized stream");
        }
        ZstdIOException.check(Zstd.setCompressionChainLog(stream, chainLog));
        return this;
    }

    /**
     * Advanced Compression Option: Set the maximum number of bits for a hash table. 
     *
     * See https://facebook.github.io/zstd/zstd_manual.html#Chapter5 for more information.
     */
    public synchronized @NotNull ZstdOutputStreamNoFinalizer setHashLog(int hashLog) throws IOException {
        if (isClosed) {
            throw new IOException("StreamClosed");
        }
        if (!frameClosed) {
            throw new IllegalStateException("Change of parameter on initialized stream");
        }
        ZstdIOException.check(Zstd.setCompressionHashLog(stream, hashLog));
        return this;
    }

    /**
     * Advanced Compression Option: Set the maximum number of bits for a match distance.
     *
     * See https://facebook.github.io/zstd/zstd_manual.html#Chapter5 for more information.
     */
    public synchronized @NotNull ZstdOutputStreamNoFinalizer setWindowLog(int windowLog) throws IOException {
        if (isClosed) {
            throw new IOException("StreamClosed");
        }
        if (!frameClosed) {
            throw new IllegalStateException("Change of parameter on initialized stream");
        }
        ZstdIOException.check(Zstd.setCompressionWindowLog(stream, windowLog));
        return this;
    }

    /**
     * Advanced Compression Option: Set the strategy used by a match finder.
     * 
     * See https://facebook.github.io/zstd/zstd_manual.html#Chapter5 for more information.
     */
    public synchronized @NotNull ZstdOutputStreamNoFinalizer setStrategy(int strategy) throws IOException {
        if (isClosed) {
            throw new IOException("StreamClosed");
        }
        if (!frameClosed) {
            throw new IllegalStateException("Change of parameter on initialized stream");
        }
        ZstdIOException.check(Zstd.setCompressionStrategy(stream, strategy));
        return this;
    }

    /**
     * Enable closing the frame on flush.
     *
     * This will guarantee that it can be ready fully if the process crashes
     * before closing the stream. On the downside it will negatively affect
     * the compression ratio.
     *
     * Default: false.
     */
    public synchronized @NotNull ZstdOutputStreamNoFinalizer setCloseFrameOnFlush(boolean closeOnFlush) {
        if (!frameClosed) {
            throw new IllegalStateException("Change of parameter on initialized stream");
        }
        this.closeFrameOnFlush = closeOnFlush;
        return this;
    }

    public synchronized @NotNull ZstdOutputStreamNoFinalizer setDict(byte @NotNull [] dict) throws IOException {
        if (isClosed) {
            throw new IOException("StreamClosed");
        }
        if (!frameClosed) {
            throw new IllegalStateException("Change of parameter on initialized stream");
        }
        ZstdIOException.check(Zstd.loadDictCompress(stream, dict, dict.length));
        if (active_dict != null) {
            active_dict.releaseSharedLock();
            active_dict = null;
        }
        return this;
    }

    public synchronized @NotNull ZstdOutputStreamNoFinalizer setDict(@NotNull ZstdDictCompress dict) throws IOException {
        if (isClosed) {
            throw new IOException("StreamClosed");
        }
        if (!frameClosed) {
            throw new IllegalStateException("Change of parameter on initialized stream");
        }
        if (dict != null) {
            dict.acquireSharedLock();
        }
        int size = Zstd.loadFastDictCompress(stream, dict);
        // Of the two dicts only one is used from now on. A reference to it keeps it from being garbage collected.
        ZstdDictCompress unused = dict;
        if (!Zstd.isError(size)) {
            unused = active_dict;
            active_dict = dict;
        }
        if (unused != null) {
            unused.releaseSharedLock();
        }
        ZstdIOException.check(size);
        return this;
    }

    public synchronized void write(byte @NotNull [] src, int offset, int len) throws IOException {
        if (offset < 0 || len < 0 || len > src.length - offset) {
           throw new IndexOutOfBoundsException("Requested length " + len
                      + " from offset " + offset + " in buffer of size " + src.length);
        }
        if (isClosed) {
            throw new IOException("StreamClosed");
        }
        if (frameClosed) {
            long size = resetCStream(this.stream);
            ZstdIOException.check(size);
            frameClosed = false;
            frameStarted = true;
        }
        int srcSize = offset + len;
        srcPos = offset;
        while (srcPos < srcSize && !isClosed) {
            long size = compressStream(stream, dst, dstOffset, dstCapacity, src, srcSize);
            ZstdIOException.check(size);
            if (dstPos > 0) {
                out.write(dst, dstOffset, (int) dstPos);
            }
        }
    }

    public void write(int i) throws IOException {
        byte[] oneByte = new byte[1];
        oneByte[0] = (byte) i;
        write(oneByte, 0, 1);
    }

    /**
     * Flushes the output
     */
    public synchronized void flush() throws IOException {
        if (isClosed) {
            throw new IOException("StreamClosed");
        }
        if (!frameClosed) {
            if (closeFrameOnFlush) {
                // compress the remaining output and close the frame
                long size;
                do {
                    size = endStream(stream, dst, dstOffset, dstCapacity);
                    ZstdIOException.check(size);
                    out.write(dst, dstOffset, (int) dstPos);
                } while (size > 0 && !isClosed);
                frameClosed = true;
            } else {
                // compress the remaining input
                long size;
                do {
                    size = flushStream(stream, dst, dstOffset, dstCapacity);
                    ZstdIOException.check(size);
                    out.write(dst, dstOffset, (int) dstPos);
                } while (size > 0 && !isClosed);
            }
        }
        out.flush(); // also when there is nothing to compress: it can have data of its own
    }


    public synchronized void close() throws IOException {
        close(true);
    }

    public synchronized void closeWithoutClosingParentStream() throws IOException {
        close(false);
    }


    private void close(boolean closeParentStream) throws IOException {
        if (isClosed) {
            return;
        }
        // The parent is closed also when writing to it fails, but before the finally below, as always.
        try (OutputStream parent = closeParentStream ? out : null) {
            long size;
            // Closing the stream withouth before writing anything
            // should still produce valid zstd frame. So reset the
            // stream to start a frame if no frame was ever started.
            if (!frameStarted) {
                size = resetCStream(this.stream);
                ZstdIOException.check(size);
                frameClosed = false;
            }
            // compress the remaining input and close the frame
            if (!frameClosed) {
                do {
                    size = endStream(stream, dst, dstOffset, dstCapacity);
                    ZstdIOException.check(size);
                    out.write(dst, dstOffset, (int) dstPos);
                } while (size > 0 && !isClosed);
            }
        } finally {
            if (!isClosed) {
                // release the resources even if underlying stream throw an exception
                isClosed = true;
                // First of all: it waits for the workers of a frame that did not end, and they use the dictionary.
                freeCStream(stream);
                if (active_dict != null) {
                    active_dict.releaseSharedLock();
                    active_dict = null;
                }
                bufferPool.release(dstByteBuffer);
            }
        }
    }
}
