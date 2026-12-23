package com.esamtrade.zstd;

import com.esamtrade.zstd.util.Native;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.Closeable;
import java.io.Flushable;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;

public class ZstdDirectBufferCompressingStreamNoFinalizer implements Closeable, Flushable {

    static {
        Native.load();
    }

    private @Nullable ByteBuffer target;
    private final long stream;

    /**
     * This method should flush the buffer and either return the same buffer (but cleared) or a new buffer
     * that should be used from then on.
     * @param toFlush buffer that has to be flushed (or most cases, you want to call {@link ByteBuffer#flip()} first)
     * @return the new buffer to use, for most cases the same as the one passed in, after a call to {@link ByteBuffer#clear()}.
     */
    protected @NotNull ByteBuffer flushBuffer(@NotNull ByteBuffer toFlush) throws IOException {
        return toFlush;
    }

    public ZstdDirectBufferCompressingStreamNoFinalizer(@NotNull ByteBuffer target, int level) throws IOException {
        this.target = checkTarget(target);
        this.level = level;
        stream = Objects.requireCreated(createCStream(), "ZSTD_createCStream");
    }

    private static @NotNull ByteBuffer checkTarget(@NotNull ByteBuffer target) {
        if (!target.isDirect()) {
            throw new IllegalArgumentException("Target buffer should be a direct buffer");
        }
        if (target.isReadOnly()) {
            throw new IllegalArgumentException("Target buffer should be writable");
        }
        return target;
    }

    public static int recommendedOutputBufferSize() { return (int)recommendedCOutSize(); }

    private int consumed = 0;
    private int produced = 0;
    private boolean closed = false;
    private boolean initialized = false;
    private int level = Zstd.defaultCompressionLevel();
    private byte @Nullable [] dict = null;
    private @Nullable ZstdDictCompress fastDict = null;

    private final @NotNull ZstdBinding.SizeTRef dstPos = ZstdBinding.SizeTRef.offHeap();
    private final @NotNull ZstdBinding.SizeTRef srcPos = ZstdBinding.SizeTRef.offHeap();

    private static long recommendedCOutSize() {
        return ZstdBinding.cStreamOutSize();
    }
    private static long createCStream() {
        return ZstdBinding.createCStream().address();
    }
    private static long  freeCStream(long ctx) {
        return ZstdBinding.freeCStream(MemorySegment.ofAddress(ctx));
    }
    private long initCStream(long ctx, int level) {
        return ZstdBinding.initCStream(MemorySegment.ofAddress(ctx), level);
    }
    private long initCStreamWithDict(long ctx, byte @NotNull [] dict, int dict_size, int level) {
        ZstdBinding.setCCtxParameter(MemorySegment.ofAddress(ctx), ZstdBinding.ZSTD_C_COMPRESSION_LEVEL, level);
        return Zstd.loadDictCompress(ctx, dict, dict_size);
    }
    private long initCStreamWithFastDict(long ctx, @NotNull ZstdDictCompress dict) {
        return Zstd.loadFastDictCompress(ctx, dict);
    }
    private long compressDirectByteBuffer(long ctx, @NotNull ByteBuffer dst, int dstOffset, int dstSize, @NotNull ByteBuffer src, int srcOffset, int srcSize) {
        dstPos.set(dstOffset);
        srcPos.set(srcOffset);
        long result = ZstdBinding.compressStream2(MemorySegment.ofAddress(ctx), ZstdBinding.whole(dst), dstOffset + dstSize, dstPos,
                ZstdBinding.whole(src), srcOffset + srcSize, srcPos, ZstdBinding.ZSTD_E_CONTINUE);
        produced = (int) dstPos.get() - dstOffset;
        consumed = (int) srcPos.get() - srcOffset;
        return result;
    }
    private long flushStream(long ctx, @NotNull ByteBuffer dst, int dstOffset, int dstSize) {
        return drainStream(ctx, dst, dstOffset, dstSize, ZstdBinding.ZSTD_E_FLUSH);
    }
    private long endStream(long ctx, @NotNull ByteBuffer dst, int dstOffset, int dstSize) {
        return drainStream(ctx, dst, dstOffset, dstSize, ZstdBinding.ZSTD_E_END);
    }

    private long drainStream(long ctx, @NotNull ByteBuffer dst, int dstOffset, int dstSize, int endOp) {
        dstPos.set(dstOffset);
        srcPos.set(0);
        long needed = ZstdBinding.compressStream2(MemorySegment.ofAddress(ctx), ZstdBinding.whole(dst), dstOffset + dstSize, dstPos,
                MemorySegment.NULL, 0, srcPos, endOp);
        produced = (int) dstPos.get() - dstOffset;
        return needed;
    }

    public synchronized @NotNull ZstdDirectBufferCompressingStreamNoFinalizer setDict(byte @NotNull [] dict) {
        checkCanSetDict();
        this.dict = dict;
        releaseFastDict();
        return this;
    }

    private void checkCanSetDict() {
        if (closed) {
            throw new IllegalStateException("Stream closed");
        }
        if (initialized) {
            throw new IllegalStateException("Change of parameter on initialized stream");
        }
    }

    private void releaseFastDict() {
        if (fastDict != null) {
            fastDict.releaseSharedLock();
            fastDict = null;
        }
    }

    public synchronized @NotNull ZstdDirectBufferCompressingStreamNoFinalizer setDict(@NotNull ZstdDictCompress dict) {
        checkCanSetDict();
        dict.acquireSharedLock();
        this.dict = null;
        releaseFastDict();
        this.fastDict = dict;
        return this;
    }

    public synchronized void compress(@NotNull ByteBuffer source) throws IOException {
        if (!source.isDirect()) {
            throw new IllegalArgumentException("Source buffer should be a direct buffer");
        }
        if (closed) {
            throw new IOException("Stream closed");
        }
        if (!initialized) {
            long result = 0;
            ZstdDictCompress fastDict = this.fastDict;
            if (fastDict != null) {
                result = initCStreamWithFastDict(stream, fastDict);
            } else if (dict != null) {
                result = initCStreamWithDict(stream, dict, dict.length, level);
            } else {
                result = initCStream(stream, level);
            }
            ZstdIOException.check(result);
            initialized = true;
        }
        while (source.hasRemaining()) {
            if (!target.hasRemaining()) {
                flushTarget(true);
            }
            long result = compressDirectByteBuffer(stream, target, target.position(), target.remaining(), source, source.position(), source.remaining());
            ZstdIOException.check(result);
            target.position(target.position() + produced);
            source.position(source.position() + consumed);
        }
    }

    /** Hands the target over to flushBuffer, which can also close this stream, and takes the next one. */
    private void flushTarget(boolean moreToWrite) throws IOException {
        ByteBuffer next = flushBuffer(target);
        if (closed) {
            if (moreToWrite) {
                throw new IOException("Stream closed");
            }
            return;
        }
        target = checkTarget(next);
        if (moreToWrite && !target.hasRemaining()) {
            throw new IOException("The target buffer has no more space, even after flushing, and there are still bytes to compress");
        }
    }

    @Override
    public synchronized void flush() throws IOException {
        if (closed) {
            throw new IOException("Already closed");
        }
        if (initialized) {
            long needed;
            do {
                needed = flushStream(stream, target, target.position(), target.remaining());
                ZstdIOException.check(needed);
                target.position(target.position() + produced);
                flushTarget(needed > 0);
            }
            while (needed > 0);
        }
    }

    @Override
    public synchronized void close() throws IOException {
        if (!closed) {
            try {
                if (initialized) {
                    long needed;
                    do {
                        needed = endStream(stream, target, target.position(), target.remaining());
                        ZstdIOException.check(needed);
                        target.position(target.position() + produced);
                        flushTarget(needed > 0);
                    } while (needed > 0);
                }
            }
            finally {
                if (!closed) {
                    freeCStream(stream);
                }
                closed = true;
                initialized = false;
                target = null; // help GC with realizing the buffer can be released
                releaseFastDict();
                dict = null;
            }
        }
    }
}
