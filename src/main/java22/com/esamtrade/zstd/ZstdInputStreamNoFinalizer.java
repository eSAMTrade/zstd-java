package com.esamtrade.zstd;

import com.esamtrade.zstd.util.Native;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.util.LinkedList;

/**
 * InputStream filter that decompresses the data provided
 * by the underlying InputStream using Zstd compression.
 *
 * It does not support mark/reset methods. It also does not have finalizer,
 * so if you rely on finalizers to clean the native memory and release
 * buffers use `ZstdInputStream` instead.
 */

public class ZstdInputStreamNoFinalizer extends FilterInputStream {

    static {
        Native.load();
    }

    // Opaque pointer to Zstd context object
    private final long stream;
    private long dstPos = 0;
    private long srcPos = 0;
    private long srcSize = 0;
    private boolean needRead = true;
    private final @NotNull BufferPool bufferPool;
    private final @NotNull ByteBuffer srcByteBuffer;
    private final byte @NotNull [] src;
    private final int srcOffset;
    private final int srcCapacity;

    private boolean isContinuous = false;
    private boolean frameFinished = true;
    private boolean isClosed = false;
    private boolean isMultiDict = false;
    // What available() found: a byte that was already decompressed. Or the error that every read has to give from now on.
    private int nextByte = -1;
    private @Nullable ZstdIOException nextError;
    // Where in the source buffer the frame starts that available() has begun to read ahead, if no read has followed.
    private long nextFrame = -1;
    // Dicts loaded while multi-dict mode was on. Native zstd keeps them in the DCtx's ddictSet, which it
    // drops as a whole: when the mode is switched off, when a dict is loaded as bytes, and with the DCtx.
    private LinkedList<ZstdDictDecompress> active_dicts =  new LinkedList<ZstdDictDecompress>();
    // The dict loaded while in single-dict mode, if any. Native only references it as the current
    // DCtx dict (never in ddictSet), so it can be released as soon as another dict replaces it.
    private ZstdDictDecompress singleDict = null;

    private final @NotNull ZstdBinding.SizeTRef dstPosRef = ZstdBinding.SizeTRef.onHeap();
    private final @NotNull ZstdBinding.SizeTRef srcPosRef = ZstdBinding.SizeTRef.onHeap();

    public static long recommendedDInSize() {
        return ZstdBinding.dStreamInSize();
    }
    public static long recommendedDOutSize() {
        return ZstdBinding.dStreamOutSize();
    }
    private static long createDStream() {
        return ZstdBinding.createDStream().address();
    }
    private static long  freeDStream(long stream) {
        return ZstdBinding.freeDCtx(MemorySegment.ofAddress(stream));
    }
    private static long  resetDStream(long stream) {
        return ZstdBinding.resetDCtx(MemorySegment.ofAddress(stream), ZstdBinding.ZSTD_RESET_SESSION_ONLY);
    }
    private native int  initDStream(long stream);
    private native long  decompressStream(long stream, byte @NotNull [] dst, int dst_size, byte @NotNull [] src, int src_offset, int src_size);
    private long  decompressShort(long stream, byte @NotNull [] dst, int dst_size, byte @NotNull [] src, int src_offset, int src_size) {
        dstPosRef.set(dstPos);
        srcPosRef.set(srcPos);
        long result = ZstdBinding.decompressStreamCritical(MemorySegment.ofAddress(stream), MemorySegment.ofArray(dst), dst_size, dstPosRef,
                MemorySegment.ofArray(src).asSlice(src_offset, src_size), src_size, srcPosRef);
        dstPos = dstPosRef.get();
        srcPos = srcPosRef.get();
        return result;
    }

    /**
     * create a new decompressing InputStream
     * @param inStream the stream to wrap
     */
    public ZstdInputStreamNoFinalizer(@NotNull InputStream inStream) throws IOException {
        this(inStream, NoPool.INSTANCE);
    }

    /**
     * create a new decompressing InputStream
     * @param inStream the stream to wrap
     * @param bufferPool the pool to fetch and return buffers
     */
    public ZstdInputStreamNoFinalizer(@NotNull InputStream inStream, @NotNull BufferPool bufferPool) throws IOException {
        super(inStream);
        this.bufferPool = bufferPool;
        this.srcByteBuffer = Zstd.getArrayBackedBuffer(bufferPool, (int) recommendedDInSize());
        this.src = srcByteBuffer.array();
        this.srcOffset = srcByteBuffer.arrayOffset() + srcByteBuffer.position();
        this.srcCapacity = srcByteBuffer.remaining();
        // memory barrier
        synchronized(this) {
            this.stream = Objects.requireCreated(createDStream(), "ZSTD_createDStream");
            initDStream(stream);
        }
    }

    /**
     * Don't break on unfinished frames
     *
     * Use case: decompressing files that are not yet finished writing and compressing
     */
    public synchronized @NotNull ZstdInputStreamNoFinalizer setContinuous(boolean b) {
        isContinuous = b;
        return this;
    }

    public synchronized boolean getContinuous() {
        return this.isContinuous;
    }

    public synchronized @NotNull ZstdInputStreamNoFinalizer setDict(byte @NotNull [] dict) throws IOException {
        if (isClosed) {
            throw new IOException("Stream closed");
        }
        undoLookAhead();
        ZstdIOException.check(Zstd.loadDictDecompress(stream, dict, dict.length));
        releaseDicts();
        return this;
    }

    public synchronized @NotNull ZstdInputStreamNoFinalizer setDict(@NotNull ZstdDictDecompress dict) throws IOException {
        if (isClosed) {
            throw new IOException("Stream closed");
        }
        undoLookAhead();
        if (dict != null) {
            dict.acquireSharedLock();
        }
        int size = Zstd.loadFastDictDecompress(stream, dict);
        ZstdDictDecompress unused = dict;
        if (!Zstd.isError(size)) {
            // ZSTD_DCtx_refDDict dropped the previous current dict, and added this one to ddictSet in multi-dict mode
            unused = singleDict;
            singleDict = isMultiDict ? null : dict;
            if (isMultiDict) {
                active_dicts.addFirst(dict);
            }
        }
        if (unused != null) {
            unused.releaseSharedLock();
        }
        ZstdIOException.check(size);
        return this;
    }

    public synchronized @NotNull ZstdInputStreamNoFinalizer setLongMax(int windowLogMax) throws IOException {
        if (isClosed) {
            throw new IOException("Stream closed");
        }
        undoLookAhead();
        ZstdIOException.check(Zstd.setDecompressionLongMax(stream, windowLogMax));
        return this;
    }

    public synchronized @NotNull ZstdInputStreamNoFinalizer setRefMultipleDDicts(boolean useMultiple) throws IOException {
        if (isClosed) {
            throw new IOException("Stream closed");
        }
        undoLookAhead();
        int size = Zstd.setRefMultipleDDicts(stream, useMultiple);
        ZstdIOException.check(size);
        isMultiDict = useMultiple;
        if (!useMultiple) {
            releaseDictSet();
        }
        return this;
    }

    private void releaseDictSet() {
        while (active_dicts.size() > 0) {
            active_dicts.removeLast().releaseSharedLock();
        }
    }

    private void releaseDicts() {
        releaseDictSet();
        if (singleDict != null) {
            singleDict.releaseSharedLock();
            singleDict = null;
        }
    }

    /** Settings can change only between two frames. If available() went on from there, this goes back. */
    private void undoLookAhead() throws IOException {
        if (nextFrame >= 0) {
            ZstdIOException.check(resetDStream(stream));
            srcPos = nextFrame;
            needRead = false;
            frameFinished = true;
            nextByte = -1;
            nextError = null;
            nextFrame = -1;
        }
    }

    public synchronized int read(byte @NotNull [] dst, int offset, int len) throws IOException {
        // guard agains buffer overflows
        if (offset < 0 || len < 0 || len > dst.length - offset) {
            throw new IndexOutOfBoundsException("Requested length " + len
                    + " from offset " + offset + " in buffer of size " + dst.length);
        }
        if (len == 0) {
            return 0;
        }
        if (isClosed) {
            throw new IOException("Stream closed");
        }
        if (nextError != null) {
            throw nextError;
        }
        nextFrame = -1;
        if (nextByte >= 0) {
            dst[offset] = (byte) nextByte;
            nextByte = -1;
            // and what else the frame has that can be had without reading the wrapped stream: no read goes on into the next frame
            return len == 1 || needRead || frameFinished ? 1 : 1 + readInternal(dst, offset + 1, len - 1, false);
        }
        int result = 0;
        while (result == 0) {
            result = readInternal(dst, offset, len, true);
        }
        return result;
    }

    /** Without canRead it only takes what is already in this stream, and gives 0 if that is nothing. */
    private int readInternal(byte @NotNull [] dst, int offset, int len, boolean canRead) throws IOException {
        int dstSize = offset + len;
        dstPos = offset;
        long lastDstPos = -1;

        while (dstPos < dstSize && lastDstPos < dstPos) {
            // we will read only if data from the upstream is available OR
            // we have not yet produced any output
            if (needRead && !canRead) {
                break;
            }
            if (needRead && (in.available() > 0 || dstPos == offset)) {
                srcSize = in.read(src, srcOffset, srcCapacity);
                // The count is handed to native code as the source length: a wrapped stream
                // that breaks the InputStream contract must not widen it past the buffer.
                if (srcSize > srcCapacity) {
                    throw new IOException("Underlying stream returned " + srcSize
                            + " bytes, more than the " + srcCapacity + " requested");
                }
                srcPos = 0;
                if (srcSize < 0) {
                    srcSize = 0;
                    if (frameFinished) {
                        return -1;
                    } else if (isContinuous) {
                        srcSize = (int)(dstPos - offset);
                        if (srcSize > 0) {
                            return (int) srcSize;
                        }
                        return -1;
                    } else {
                        throw new ZstdIOException(Zstd.errCorruptionDetected(), "Truncated source");
                    }
                } else if (srcSize == 0) {
                    continue;
                } else {
                    frameFinished = false;
                }
            }

            if (isClosed) {
                throw new IOException("Stream closed");
            }

            // Input left over after a finished frame is the start of the next one.
            if (srcPos < srcSize) {
                frameFinished = false;
            }

            lastDstPos = dstPos;
            long size = ZstdBinding.isShort(dstSize - dstPos, srcSize)
                    ? decompressShort(stream, dst, dstSize, src, srcOffset, (int) srcSize)
                    : decompressStream(stream, dst, dstSize, src, srcOffset, (int) srcSize);

            if (Zstd.isError(size)) {
                // For good: the positions are those from before the call, but what zstd did since then is lost.
                nextError = new ZstdIOException(size);
                throw nextError;
            }

            // we have completed a frame
            if (size == 0) {
                frameFinished = true;
                // we need to read from the upstream only if we have consumed
                // fully the source buffer
                needRead = srcPos == srcSize;
                return (int)(dstPos - offset);
            } else {
                // size > 0, so more input is required but there is data left in
                // the decompressor buffers if we have not filled the dst buffer
                needRead = dstPos < dstSize;
            }
        }
        return (int)(dstPos - offset);
    }

    public synchronized int read() throws IOException {
        byte[] oneByte = new byte[1];
        return read(oneByte, 0, 1) == 1 ? oneByte[0] & 0xff : -1;
    }

    public synchronized int available() throws IOException {
        if (isClosed) {
            throw new IOException("Stream closed");
        }
        // There can be data in the decompressor or in the source buffer, or only input that gives none: the only way
        // to know is to try. A wrong 1 would make a caller wait in read for the wrapped stream.
        byte[] oneByte = new byte[1];
        while (!needRead && nextByte < 0 && nextError == null) {
            if (frameFinished) {
                nextFrame = srcPos;
            }
            try {
                if (readInternal(oneByte, 0, 1, false) == 1) {
                    nextByte = oneByte[0] & 0xff;
                }
            } catch (ZstdIOException e) {
                // It is in nextError.
            }
        }
        return nextByte >= 0 || nextError != null ? 1 : in.available();
    }

    /* we don't support mark/reset */
    public boolean markSupported() {
        return false;
    }

    /** Does nothing: {@link #reset()} is not supported. */
    @Override
    public void mark(int readLimit) {
    }

    /** Always fails. It must not reach the wrapped stream, which would silently go back in the compressed data. */
    @Override
    public void reset() throws IOException {
        throw new IOException("mark/reset not supported");
    }

    /* we can skip forward */
    public synchronized long skip(long numBytes) throws IOException {
        if (isClosed) {
            throw new IOException("Stream closed");
        }
        if (numBytes <= 0) {
            return 0;
        }
        int bufferLen = (int) recommendedDOutSize();
        if (bufferLen > numBytes) {
            bufferLen = (int) numBytes;
        }
        ByteBuffer buf = Zstd.getArrayBackedBuffer(bufferPool, bufferLen);
        long toSkip = numBytes;
        try {
            byte[] bufArray = buf.array();
            int bufOffset = buf.arrayOffset() + buf.position();
            int bufLength = buf.remaining();
            while (toSkip > 0) {
                int read = read(bufArray, bufOffset, (int) Math.min((long) bufLength, toSkip));
                if (read < 0) {
                    break;
                }
                toSkip -= read;
            }
        } finally {
            bufferPool.release(buf);
        }
        return numBytes - toSkip;
    }

    /**
     * Reset the decompression stream to read from a new {@link InputStream}.
     *
     * This reuses the existing native {@code ZSTD_DStream} context, including its
     * internal window buffer and any previously loaded dictionary. The native context
     * is reset via {@code ZSTD_DCtx_reset} with {@code ZSTD_reset_session_only},
     * which resets the session state without freeing or reallocating the window buffer
     * and without clearing loaded dictionaries or parameters.
     * If the next frame's window size fits within the existing buffer, no native memory
     * allocation occurs at all.
     *
     * Previously configured settings such as {@link #setContinuous(boolean)} and
     * loaded dictionaries are preserved across the reset.
     *
     * The previous {@link InputStream} is not closed; the caller is responsible
     * for its lifecycle.
     *
     * This is intended for pooling: instead of creating a new
     * {@code ZstdInputStreamNoFinalizer} (which calls {@code ZSTD_createDStream} +
     * {@code malloc}) for each compressed stream and then closing it (which calls
     * {@code ZSTD_freeDStream} + {@code free}), callers can keep a single instance
     * and call {@link #resetSession(InputStream)} with each new input stream.
     *
     * @param newInput the new compressed input stream to decompress
     * @return the old input stream
     * @throws IOException if the stream has been closed or the native reset fails
     */
    public synchronized InputStream resetSession(@NotNull InputStream newInput) throws IOException {
        if (isClosed) {
            throw new IOException("Stream closed");
        }
        // Reset the native context first so that on error the stream object
        // remains bound to the previous InputStream and is still usable.
        long size = resetDStream(stream);
        ZstdIOException.check(size);
        InputStream oldInputStream = this.in;
        this.in = newInput;
        this.dstPos = 0;
        this.srcPos = 0;
        this.srcSize = 0;
        this.needRead = true;
        this.frameFinished = true;
        this.nextByte = -1;
        this.nextError = null;
        this.nextFrame = -1;
        return oldInputStream;
    }

    public synchronized void close() throws IOException {
        if (isClosed) {
            return;
        }
        isClosed = true;
        try {
            freeDStream(stream); // before the dictionaries, as it refers to them
            releaseDicts();
            bufferPool.release(srcByteBuffer);
        } finally {
            in.close();
        }
    }
}
