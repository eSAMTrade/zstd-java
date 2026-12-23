package com.esamtrade.zstd;

import com.esamtrade.zstd.util.Native;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.NonReadableChannelException;
import java.nio.channels.SeekableByteChannel;
import java.nio.channels.WritableByteChannel;

/**
 * Compresses data to the zstd seekable format: independent zstd frames, followed by a seek table
 * that is written on close, by Meta's implementation. Any zstd tool can decompress the result, and
 * {@link ZstdSeekableInputStream} reads it from any position.
 * <p>
 * zstd compresses a frame in blocks, and writes every full block by itself. {@link #flush()} also
 * writes the block that is not full yet, {@link #sync()} also puts the file on the disk. What was
 * written survives a crash, without a seek table: see {@link #repair}.
 * <p>
 * It is both a stream and a channel that only appends: its position is the size of the data written
 * so far, and cannot be moved, because compressed data cannot be written over.
 * <p>
 * After a failed write the stream accepts no more data, and close writes no seek table. Closing is
 * always required, to free native memory.
 */
public final class ZstdSeekableOutputStream extends OutputStream implements SeekableByteChannel {

    static {
        Native.load();
    }

    public static final int DEFAULT_FRAME_SIZE = 16 * 1024 * 1024;
    /** Limit of the seekable format. */
    public static final int MAX_FRAME_SIZE = 1 << 30;
    public static final int MIN_BLOCK_SIZE = 1024;
    /** Limit of zstd, and the default. */
    public static final int MAX_BLOCK_SIZE = 128 * 1024;
    /** Compressed data of a frame: the seek table has 32 bits for it. */
    private static final long MAX_FRAME_COMPRESSED = 0xFFFFFFFFL;

    // One of the two is set.
    private final @Nullable OutputStream stream;
    private final @Nullable WritableByteChannel channel;
    private final int frameSize;
    private final boolean checksum;
    private final boolean endFramesOnFlush;

    private final @NotNull ZstdCompressCtx ctx;
    private long table;
    private final @NotNull ByteBuffer in = ByteBuffer.allocateDirect(MAX_BLOCK_SIZE);
    // Room for a full block that does not compress, so that it never waits inside zstd.
    private final @NotNull ByteBuffer out = ByteBuffer.allocateDirect((int) Zstd.compressBound(MAX_BLOCK_SIZE) + 64);
    private final byte @NotNull [] copy;

    private long dataSize;        // of all the data written
    private int frameData;        // data in the open frame, 0 when none is open
    private long frameCompressed; // bytes written for the open frame
    private boolean broken;
    private boolean closed;

    /** Same, with the {@link Zstd#defaultCompressionLevel() default level} and frames of {@link #DEFAULT_FRAME_SIZE}. */
    public ZstdSeekableOutputStream(@NotNull OutputStream out) throws IOException {
        this(out, Zstd.defaultCompressionLevel());
    }

    /** Same, with frames of {@link #DEFAULT_FRAME_SIZE}. */
    public ZstdSeekableOutputStream(@NotNull OutputStream out, int level) throws IOException {
        this(out, level, DEFAULT_FRAME_SIZE);
    }

    /** Same, with blocks of {@link #MAX_BLOCK_SIZE}, without checksums, and with frames of exactly the frame size. */
    public ZstdSeekableOutputStream(@NotNull OutputStream out, int level, int frameSize) throws IOException {
        this(out, level, frameSize, MAX_BLOCK_SIZE, false, false);
    }

    /**
     * Writes to a stream. If that is a {@link FileOutputStream}, its file must be empty and at position 0; {@link #sync()}
     * works only for one.
     *
     * @param level     compression level, up to {@link Zstd#maxCompressionLevel()}; 0 is the default one, as in the C API
     * @param frameSize data in a frame, before compression; 0 is {@link #MAX_FRAME_SIZE}, as in the C API.
     *                  Smaller frames make seeks faster and compress less.
     * @param blockSize the most data in a block, from {@link #MIN_BLOCK_SIZE} to {@link #MAX_BLOCK_SIZE}; 0 is the maximum,
     *                  as in the C API. zstd may split a block further, where that compresses better.
     * @param checksum  whether the seek table has a checksum of every frame, verified when a frame is read to its end
     * @param endFramesOnFlush if true, a frame ends only at the first {@link #flush()} that finds at least a frame size of
     *                  data in it, or at {@link #MAX_FRAME_SIZE}. A writer that flushes after whole records then never has
     *                  a record cut between two frames. If false, frames have exactly the frame size.
     */
    public ZstdSeekableOutputStream(@NotNull OutputStream out, int level, int frameSize, int blockSize,
                                    boolean checksum, boolean endFramesOnFlush) throws IOException {
        this(java.util.Objects.requireNonNull(out, "out"), null, level, frameSize, blockSize, checksum, endFramesOnFlush);
    }

    /** Same, with the {@link Zstd#defaultCompressionLevel() default level} and frames of {@link #DEFAULT_FRAME_SIZE}. */
    public ZstdSeekableOutputStream(@NotNull WritableByteChannel channel) throws IOException {
        this(channel, Zstd.defaultCompressionLevel());
    }

    /** Same, with frames of {@link #DEFAULT_FRAME_SIZE}. */
    public ZstdSeekableOutputStream(@NotNull WritableByteChannel channel, int level) throws IOException {
        this(channel, level, DEFAULT_FRAME_SIZE);
    }

    /** Same, with blocks of {@link #MAX_BLOCK_SIZE}, without checksums, and with frames of exactly the frame size. */
    public ZstdSeekableOutputStream(@NotNull WritableByteChannel channel, int level, int frameSize) throws IOException {
        this(channel, level, frameSize, MAX_BLOCK_SIZE, false, false);
    }

    /**
     * Writes to a blocking channel, which must be empty and at position 0 if it has positions. {@link #sync()} works only
     * for a {@link FileChannel}, and close also puts its file on the disk.
     *
     * @param level     compression level, up to {@link Zstd#maxCompressionLevel()}; 0 is the default one, as in the C API
     * @param frameSize data in a frame, before compression; 0 is {@link #MAX_FRAME_SIZE}, as in the C API.
     *                  Smaller frames make seeks faster and compress less.
     * @param blockSize the most data in a block, from {@link #MIN_BLOCK_SIZE} to {@link #MAX_BLOCK_SIZE}; 0 is the maximum,
     *                  as in the C API. zstd may split a block further, where that compresses better.
     * @param checksum  whether the seek table has a checksum of every frame, verified when a frame is read to its end
     * @param endFramesOnFlush if true, a frame ends only at the first {@link #flush()} that finds at least a frame size of
     *                  data in it, or at {@link #MAX_FRAME_SIZE}. A writer that flushes after whole records then never has
     *                  a record cut between two frames. If false, frames have exactly the frame size.
     */
    public ZstdSeekableOutputStream(@NotNull WritableByteChannel channel, int level, int frameSize, int blockSize,
                                    boolean checksum, boolean endFramesOnFlush) throws IOException {
        this(null, java.util.Objects.requireNonNull(channel, "channel"), level, frameSize, blockSize, checksum, endFramesOnFlush);
    }

    private ZstdSeekableOutputStream(@Nullable OutputStream stream, @Nullable WritableByteChannel channel,
                                     int level, int frameSize, int blockSize,
                                     boolean checksum, boolean endFramesOnFlush) throws IOException {
        checkRange("Level", level, Zstd.minCompressionLevel(), Zstd.maxCompressionLevel());
        checkRange("Frame size", frameSize, 0, MAX_FRAME_SIZE);
        if (blockSize != 0) {
            checkRange("Block size", blockSize, MIN_BLOCK_SIZE, MAX_BLOCK_SIZE);
        }
        this.stream = stream;
        this.channel = channel;
        this.frameSize = frameSize == 0 ? MAX_FRAME_SIZE : frameSize;
        this.checksum = checksum;
        this.endFramesOnFlush = endFramesOnFlush;
        copy = new byte[channel == null ? out.capacity() : 0];
        ctx = new ZstdCompressCtx();
        boolean ready = false;
        try {
            checkEmpty(stream, channel);
            table = createTable(checksum); // last of what can fail
            ctx.setLevel(level);
            configure(ctx.getNativePtr(), blockSize, this.frameSize);
            ready = true;
        } finally {
            if (!ready) {
                ctx.close();
            }
        }
    }

    /** The seek table counts from the start of the file, and must be its end. */
    private static void checkEmpty(@Nullable OutputStream stream, @Nullable WritableByteChannel channel) throws IOException {
        long existing = 0;
        if (channel instanceof SeekableByteChannel) {
            existing = Math.max(((SeekableByteChannel) channel).size(), ((SeekableByteChannel) channel).position());
        } else if (stream instanceof FileOutputStream) {
            FileChannel file = ((FileOutputStream) stream).getChannel();
            existing = file.size();
            try {
                existing = Math.max(existing, file.position());
            } catch (IOException e) {
                // A pipe has no position.
            }
        }
        if (existing != 0) {
            throw new IllegalArgumentException("The output is not empty: a seekable file can be neither appended to nor written over");
        }
    }

    private static void checkRange(String what, int value, int min, int max) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(what + " " + value + " is outside of " + min + ".." + max);
        }
    }

    @Override
    public synchronized void write(int b) throws IOException {
        write(new byte[] {(byte) b}, 0, 1);
    }

    @Override
    public synchronized void write(byte @NotNull [] src, int offset, int length) throws IOException {
        write(ByteBuffer.wrap(src, offset, length));
    }

    /** Takes all of the data. */
    @Override
    public synchronized int write(@NotNull ByteBuffer src) throws IOException {
        ensureUsable();
        int length = src.remaining();
        int end = src.limit();
        int frameLimit = endFramesOnFlush ? MAX_FRAME_SIZE : frameSize;
        while (src.hasRemaining()) {
            int count = Math.min(Math.min(src.remaining(), in.capacity()), frameLimit - frameData);
            in.clear();
            src.limit(src.position() + count);
            in.put(src);
            src.limit(end);
            in.flip();
            if (checksum) {
                hash(table, in, count);
            }
            // Counted first: a frame that fails halfway is still an open one.
            frameData += count;
            compress(EndDirective.CONTINUE);
            dataSize += count;
            // Very frequent flushes can make a frame larger than its data.
            if (frameData == frameLimit || frameCompressed > MAX_FRAME_COMPRESSED - 4L * MAX_BLOCK_SIZE) {
                finishFrame();
            }
        }
        return length;
    }

    /** Size of the data written so far, before compression. */
    @Override
    public synchronized long position() throws IOException {
        if (closed) {
            throw new ClosedChannelException();
        }
        return dataSize;
    }

    /** Same as {@link #position()}. */
    @Override
    public long size() throws IOException {
        return position();
    }

    /**
     * Accepts only the current position.
     *
     * @throws UnsupportedOperationException for any other one: compressed data can only be appended
     */
    @Override
    public synchronized @NotNull ZstdSeekableOutputStream position(long position) throws IOException {
        if (position != position()) {
            throw new UnsupportedOperationException("Compressed data can only be appended");
        }
        return this;
    }

    /**
     * Does nothing if there is no data after the given size.
     *
     * @throws UnsupportedOperationException if there is: compressed data can only be appended
     */
    @Override
    public synchronized @NotNull ZstdSeekableOutputStream truncate(long size) throws IOException {
        if (size < 0) {
            throw new IllegalArgumentException("Negative size: " + size);
        }
        if (size < position()) {
            throw new UnsupportedOperationException("Compressed data can only be appended");
        }
        return this;
    }

    /** Always fails: this is a write-only channel. */
    @Override
    public int read(@NotNull ByteBuffer dst) {
        throw new NonReadableChannelException();
    }

    @Override
    public synchronized boolean isOpen() {
        return !closed;
    }

    /**
     * Writes everything received so far, so that it can be read from the output. The frame goes on,
     * but its current block ends, which costs some compression if there is little data between flushes.
     * Writes nothing if there is no new data.
     */
    @Override
    public synchronized void flush() throws IOException {
        ensureUsable();
        if (endFramesOnFlush && frameData >= frameSize) {
            finishFrame();
        } else if (frameData > 0) {
            in.clear();
            in.limit(0);
            compress(EndDirective.FLUSH);
        }
        if (stream != null) {
            broken = true; // unless it works
            stream.flush();
            broken = false;
        }
    }

    /**
     * Flushes, then waits until the file is on the disk, so that the data also survives a power loss.
     *
     * @throws UnsupportedOperationException if the output is neither a {@link FileChannel} nor a {@link FileOutputStream}
     */
    public synchronized void sync() throws IOException {
        if (!(channel instanceof FileChannel) && !(stream instanceof FileOutputStream)) {
            throw new UnsupportedOperationException("Only a file can be synced");
        }
        flush();
        broken = true; // unless it works
        if (channel != null) {
            ((FileChannel) channel).force(true);
        } else {
            ((FileOutputStream) stream).getFD().sync();
        }
        broken = false;
    }

    /** Ends the current frame before it is full. The next write starts a new one. Does nothing if the frame has no data. */
    public synchronized void endFrame() throws IOException {
        ensureUsable();
        finishFrame();
    }

    private void finishFrame() throws IOException {
        if (frameData > 0) {
            in.clear();
            in.limit(0);
            compress(EndDirective.END);
            logFrame();
        }
    }

    /** Data in the current frame so far. */
    public synchronized int getFrameData() {
        return frameData;
    }

    /** Ends the last frame, writes the seek table and closes the output. */
    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true; // first, in case the output closes this stream when it is closed or fails
        try (OutputStream s = stream; WritableByteChannel c = channel) {
            if (!broken) {
                finishFrame();
                long size;
                do {
                    out.clear();
                    size = ZstdIOException.check(writeTable(table, out, out.capacity()));
                    out.limit((int) size);
                    emit(out);
                } while (size > 0);
                if (channel instanceof FileChannel) {
                    ((FileChannel) channel).force(true);
                }
            }
        } finally {
            ctx.close();
            freeTable(table);
            table = 0;
        }
    }

    private void ensureUsable() throws IOException {
        if (closed) {
            throw new ClosedChannelException();
        }
        if (broken) {
            throw new IOException("An earlier write failed");
        }
    }

    /** Compresses the data of the in buffer. */
    private void compress(EndDirective directive) throws IOException {
        boolean done;
        do {
            out.clear();
            try {
                done = ctx.compressDirectByteBufferStream(out, in, directive);
            } catch (ZstdException e) {
                broken = true;
                throw ioException(e, "");
            }
            out.flip();
            frameCompressed += out.remaining();
            emit(out);
        } while (directive == EndDirective.CONTINUE ? in.hasRemaining() : !done);
    }

    private void logFrame() throws IOException {
        broken = true; // unless it works
        if (frameCompressed > MAX_FRAME_COMPRESSED) { // only repair can bring one in: write ends frames before that
            throw new IOException("A frame has more than 4 GiB after compression");
        }
        ZstdIOException.check(logFrame(table, (int) frameCompressed, frameData));
        broken = false;
        frameData = 0;
        frameCompressed = 0;
    }

    /** The contexts give negative error codes, unlike the Zstd.err*() methods. */
    private static ZstdIOException ioException(ZstdException e, String prefix) {
        return new ZstdIOException(-e.getErrorCode(), prefix + e.getMessage());
    }

    private void emit(ByteBuffer data) throws IOException {
        broken = true; // unless it works
        if (channel != null) {
            while (data.hasRemaining()) {
                channel.write(data);
            }
        } else if (data.hasRemaining()) {
            int size = data.remaining();
            data.get(copy, 0, size);
            stream.write(copy, 0, size);
        }
        ensureNotFreed();
        broken = false;
    }

    /** After every call to the outside: if that closed this stream, its native memory is gone. */
    private void ensureNotFreed() throws IOException {
        if (table == 0) {
            throw new AsynchronousCloseException();
        }
    }

    // ---------------------------------------------------------------- repair

    /**
     * Copies what can be read from zstd data that was cut, by a crash for example, and so has no valid
     * seek table. Complete frames are copied as they are; what is readable of the first incomplete or
     * corrupted one is compressed again. Nothing after that one is read.
     * The source is read from its position 0, wherever it is now.
     * Both the source and the destination stay open: closing the destination writes the seek table.
     * If the source fails after a part of a frame was copied, the destination accepts no more data.
     *
     * @return the size of the recovered data, before compression
     * @throws ZstdIOException if the source has data, but its first frame is not zstd or is corrupted from its start
     */
    public static long repair(@NotNull SeekableByteChannel source, @NotNull ZstdSeekableOutputStream destination) throws IOException {
        synchronized (destination) {
            destination.endFrame();
            try (ZstdDecompressCtx decompressor = new ZstdDecompressCtx()) {
                return new Repair(source, destination, decompressor).run();
            } finally {
                if (destination.table != 0) { // not closed by the source
                    resetHash(destination.table);
                }
            }
        }
    }

    private static final class Repair {
        private final SeekableByteChannel source;
        private final ZstdSeekableOutputStream to;
        private final ZstdDecompressCtx decompressor;
        private final ByteBuffer in = ByteBuffer.allocateDirect(MAX_BLOCK_SIZE);
        private final ByteBuffer data = ByteBuffer.allocateDirect(MAX_BLOCK_SIZE);

        // Of the last frame decoded:
        private boolean complete;
        private long compressedSize; // taken in without an error
        private long dataSize;
        private @Nullable ZstdException error;

        Repair(SeekableByteChannel source, ZstdSeekableOutputStream to, ZstdDecompressCtx decompressor) {
            this.source = source;
            this.to = to;
            this.decompressor = decompressor;
        }

        long run() throws IOException {
            long recovered = 0;
            long start = 0;
            long end = source.size();
            to.ensureNotFreed();
            while (start < end) {
                resetHash(to.table);
                decode(start, Long.MAX_VALUE, false);
                if (complete && dataSize <= MAX_FRAME_SIZE) {
                    // No data: the seek table of the source, or an empty frame.
                    if (dataSize > 0) {
                        copyFrame(start);
                    }
                    recovered += dataSize;
                    start += compressedSize;
                    continue;
                }
                resetHash(to.table);
                boolean last = !complete;
                ZstdException cause = error;
                decode(start, compressedSize, true);
                recovered += dataSize;
                start += compressedSize;
                to.endFrame();
                if (last) {
                    if (cause != null && recovered == 0) {
                        throw ioException(cause, "Nothing to recover: ");
                    }
                    break;
                }
            }
            return recovered;
        }

        /**
         * Decodes the frame at start, until its end, the end of the source or an error. The first pass
         * only measures it. The second one also writes its data; it takes in what follows the known good
         * bytes one by one, because zstd does not tell what it decoded in a call that fails.
         */
        private void decode(long start, long knownGood, boolean write) throws IOException {
            decompressor.reset();
            source.position(start);
            to.ensureNotFreed();
            complete = false;
            compressedSize = 0;
            dataSize = 0;
            error = null;
            in.clear();
            in.limit(0);
            int loaded = 0;
            boolean pending = false; // zstd may have more output than fitted
            while (!complete) {
                if (in.position() == loaded && !pending) {
                    in.clear();
                    loaded = source.read(in);
                    to.ensureNotFreed();
                    if (loaded <= 0) {
                        return;
                    }
                    in.position(0);
                }
                int from = in.position();
                long good = knownGood - compressedSize;
                in.limit(good > 0 ? (int) Math.min(loaded, from + Math.min(good, loaded)) : Math.min(loaded, from + 1));
                data.clear();
                try {
                    complete = decompressor.decompressDirectByteBufferStream(data, in);
                } catch (ZstdException e) {
                    error = e;
                    return;
                }
                compressedSize += in.position() - from;
                pending = !data.hasRemaining();
                data.flip();
                int size = data.remaining();
                dataSize += size;
                if (write) {
                    to.write(data);
                } else if (size > 0) {
                    hash(to.table, data, size);
                }
            }
        }

        private void copyFrame(long start) throws IOException {
            source.position(start);
            to.ensureNotFreed();
            for (long left = compressedSize; left > 0; ) {
                in.clear();
                in.limit((int) Math.min(in.capacity(), left));
                int read = source.read(in);
                to.ensureNotFreed();
                if (read <= 0) {
                    throw new IOException("The source became shorter while it was read");
                }
                in.flip();
                to.emit(in);
                to.broken = true; // until the frame is complete: nothing could be read after a part of it
                left -= read;
            }
            to.dataSize += dataSize;
            to.frameData = (int) dataSize;
            to.frameCompressed = compressedSize;
            to.logFrame();
        }
    }

    private static native long createTable(boolean checksum);
    private static native void freeTable(long table);
    private static native void configure(long ctx, int blockSize, int frameSize);
    private static native void hash(long table, @NotNull ByteBuffer data, int size);
    private static native void resetHash(long table);
    private static native long logFrame(long table, int compressedSize, int dataSize);
    private static native long writeTable(long table, @NotNull ByteBuffer dst, int capacity);
}
