package com.esamtrade.zstd;

import com.esamtrade.zstd.util.Native;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.EOFException;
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
import java.util.Objects;

/**
 * Compresses data to the zstd seekable format: independent zstd frames, followed by a seek table that is written on close, by Meta's implementation. Any zstd tool can decompress
 * the result, and {@link ZstdSeekableInputStream} reads it from any position.
 * <p>
 * zstd compresses a frame in blocks, and writes every full block by itself. {@link #flush()} also writes the block that is not full yet, {@link #sync()} also puts the file on the
 * disk. What was written survives a crash, without a seek table: see {@link #repair}.
 * <p>
 * It is both a stream and a channel that only appends: its position is the size of the data written so far, and cannot be moved, because compressed data cannot be written over.
 * <p>
 * After a failed write the stream accepts no more data, and close writes no seek table. Closing is always required, to free native memory.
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
    private final boolean waitForFlushToCloseFrame;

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

    /** Uses the {@link Zstd#defaultCompressionLevel() default level} and frames of {@link #DEFAULT_FRAME_SIZE}. */
    public ZstdSeekableOutputStream(@NotNull OutputStream out) throws IOException {
        this(out, Zstd.defaultCompressionLevel());
    }

    /** Uses frames of {@link #DEFAULT_FRAME_SIZE}. */
    public ZstdSeekableOutputStream(@NotNull OutputStream out, int level) throws IOException {
        this(out, level, DEFAULT_FRAME_SIZE);
    }

    /** Closes a frame at exactly the frame size: a record can be cut between two frames. */
    public ZstdSeekableOutputStream(@NotNull OutputStream out, int level, int frameSize) throws IOException {
        this(out, level, frameSize, false);
    }

    /** Uses blocks of {@link #MAX_BLOCK_SIZE}, and checksums. */
    public ZstdSeekableOutputStream(@NotNull OutputStream out, int level, int frameSize, boolean waitForFlushToCloseFrame) throws IOException {
        this(out, level, frameSize, MAX_BLOCK_SIZE, true, waitForFlushToCloseFrame);
    }

    /**
     * Writes to a stream. If that is a {@link FileOutputStream}, its file must be empty and at position 0; {@link #sync()} works only for one.
     *
     * @param level compression level, from {@link Zstd#minCompressionLevel()} to {@link Zstd#maxCompressionLevel()}; 0 is the default one, as in the C API
     * @param frameSize data in a frame, before compression; 0 is {@link #MAX_FRAME_SIZE}, as in the C API. Smaller frames make seeks faster and compress less.
     * @param blockSize the most data in a block, from {@link #MIN_BLOCK_SIZE} to {@link #MAX_BLOCK_SIZE}; 0 is the maximum, as in the C API. zstd may split a block further, where
     *                  that compresses better.
     * @param checksum whether every frame has a checksum of its data, both in the seek table and at its own end. Both are verified when a frame is read to its end. The second one
     *                 is there also if a crash leaves the file without a table, and every zstd tool verifies it.
     * @param waitForFlushToCloseFrame if true, a frame is closed by the first {@link #flush()} that finds at least a frame size of data in it. A flush that finds less leaves it
     *                                 open. So a writer that flushes only after whole records never has one cut between two frames, unless a frame reaches {@link #MAX_FRAME_SIZE},
     *                                 which closes it at once. If false, a frame is closed at exactly the frame size, also in the middle of a record, whose rest is then in the
     *                                 next frame.
     */
    public ZstdSeekableOutputStream(@NotNull OutputStream out, int level, int frameSize, int blockSize, boolean checksum, boolean waitForFlushToCloseFrame) throws IOException {
        this(Objects.requireNonNull(out, "out"), null, level, frameSize, blockSize, checksum, waitForFlushToCloseFrame);
    }

    /** Uses the {@link Zstd#defaultCompressionLevel() default level} and frames of {@link #DEFAULT_FRAME_SIZE}. */
    public ZstdSeekableOutputStream(@NotNull WritableByteChannel channel) throws IOException {
        this(channel, Zstd.defaultCompressionLevel());
    }

    /** Uses frames of {@link #DEFAULT_FRAME_SIZE}. */
    public ZstdSeekableOutputStream(@NotNull WritableByteChannel channel, int level) throws IOException {
        this(channel, level, DEFAULT_FRAME_SIZE);
    }

    /** Closes a frame at exactly the frame size: a record can be cut between two frames. */
    public ZstdSeekableOutputStream(@NotNull WritableByteChannel channel, int level, int frameSize) throws IOException {
        this(channel, level, frameSize, false);
    }

    /** Uses blocks of {@link #MAX_BLOCK_SIZE}, and checksums. */
    public ZstdSeekableOutputStream(@NotNull WritableByteChannel channel, int level, int frameSize, boolean waitForFlushToCloseFrame) throws IOException {
        this(channel, level, frameSize, MAX_BLOCK_SIZE, true, waitForFlushToCloseFrame);
    }

    /**
     * Writes to a blocking channel, which must be empty and at position 0 if it has positions. {@link #sync()} works only for a {@link FileChannel}, and close also puts its file
     * on the disk.
     *
     * @param level compression level, from {@link Zstd#minCompressionLevel()} to {@link Zstd#maxCompressionLevel()}; 0 is the default one, as in the C API
     * @param frameSize data in a frame, before compression; 0 is {@link #MAX_FRAME_SIZE}, as in the C API. Smaller frames make seeks faster and compress less.
     * @param blockSize the most data in a block, from {@link #MIN_BLOCK_SIZE} to {@link #MAX_BLOCK_SIZE}; 0 is the maximum, as in the C API. zstd may split a block further, where
     *                  that compresses better.
     * @param checksum whether every frame has a checksum of its data, both in the seek table and at its own end. Both are verified when a frame is read to its end. The second one
     *                 is there also if a crash leaves the file without a table, and every zstd tool verifies it.
     * @param waitForFlushToCloseFrame if true, a frame is closed by the first {@link #flush()} that finds at least a frame size of data in it. A flush that finds less leaves it
     *                                 open. So a writer that flushes only after whole records never has one cut between two frames, unless a frame reaches {@link #MAX_FRAME_SIZE},
     *                                 which closes it at once. If false, a frame is closed at exactly the frame size, also in the middle of a record, whose rest is then in the
     *                                 next frame.
     */
    public ZstdSeekableOutputStream(@NotNull WritableByteChannel channel, int level, int frameSize, int blockSize, boolean checksum, boolean waitForFlushToCloseFrame)
            throws IOException {
        this(null, Objects.requireNonNull(channel, "channel"), level, frameSize, blockSize, checksum, waitForFlushToCloseFrame);
    }

    private ZstdSeekableOutputStream(@Nullable OutputStream stream, @Nullable WritableByteChannel channel, int level, int frameSize, int blockSize, boolean checksum,
            boolean waitForFlushToCloseFrame) throws IOException {
        int minLevel = Zstd.minCompressionLevel();
        int maxLevel = Zstd.maxCompressionLevel();
        requireInRange("Level", level, minLevel, maxLevel);
        requireInRange("Frame size", frameSize, 0, MAX_FRAME_SIZE);
        if (blockSize != 0) {
            requireInRange("Block size", blockSize, MIN_BLOCK_SIZE, MAX_BLOCK_SIZE);
        }
        this.stream = stream;
        this.channel = channel;
        this.frameSize = frameSize == 0 ? MAX_FRAME_SIZE : frameSize;
        this.checksum = checksum;
        this.waitForFlushToCloseFrame = waitForFlushToCloseFrame;
        copy = new byte[channel == null ? out.capacity() : 0];
        // As Meta's seekable compressor does, the size hint is the frame size: no window larger than a frame.
        ZstdCompressOptions options = ZstdCompressOptions.builder().level(level).checksum(checksum).maxBlockSize(blockSize).srcSizeHint(this.frameSize).build();
        ctx = ZstdIOException.convertFailure(() -> new ZstdCompressCtx(options));
        try {
            requireEmptyOutput();
            table = createTable(checksum); // last of what can fail
        } catch (Throwable e) {
            ctx.close();
            throw e;
        }
    }

    /** The seek table counts from the start of the file, and must be its end. */
    private void requireEmptyOutput() throws IOException {
        boolean isEmpty = true;
        if (channel instanceof SeekableByteChannel) {
            SeekableByteChannel file = (SeekableByteChannel) channel;
            isEmpty = file.size() == 0 && file.position() == 0;
        } else if (stream instanceof FileOutputStream) {
            FileChannel file = ((FileOutputStream) stream).getChannel();
            isEmpty = file.size() == 0 && isAtStart(file);
        }
        if (!isEmpty) {
            throw new IllegalArgumentException("The output is not empty: a seekable file can be neither appended to nor written over");
        }
    }

    private static boolean isAtStart(@NotNull FileChannel file) {
        try {
            return file.position() == 0;
        } catch (IOException e) {
            return true; // a pipe has no position
        }
    }

    private static void requireInRange(@NotNull String name, int value, int min, int max) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(name + " " + value + " is outside of " + min + ".." + max);
        }
    }

    @Override
    public void write(int b) throws IOException {
        byte[] oneByte = {(byte) b};
        write(oneByte, 0, 1);
    }

    @Override
    public void write(byte @NotNull [] src, int offset, int length) throws IOException {
        write(ByteBuffer.wrap(src, offset, length));
    }

    /** Takes all of the data. */
    @Override
    public synchronized int write(@NotNull ByteBuffer src) throws IOException {
        ensureUsable();
        int length = src.remaining();
        int frameLimit = waitForFlushToCloseFrame ? MAX_FRAME_SIZE : frameSize;
        while (src.hasRemaining()) {
            int count = fillInput(src, frameLimit - frameData);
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

    /** Moves up to a block of the source to the in buffer. Returns how much it was. */
    private int fillInput(@NotNull ByteBuffer src, int maxSize) {
        int size = src.remaining();
        int maxCount = Math.min(maxSize, MAX_BLOCK_SIZE);
        int count = Math.min(size, maxCount);
        int end = src.limit();
        in.clear();
        src.limit(src.position() + count);
        in.put(src);
        src.limit(end);
        in.flip();
        return count;
    }

    /** Size of the data written so far, before compression. */
    @Override
    public synchronized long position() throws IOException {
        if (closed) {
            throw new ClosedChannelException();
        }
        return dataSize;
    }

    /** The same as {@link #position()}. */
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
    public @NotNull ZstdSeekableOutputStream position(long position) throws IOException {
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
    public @NotNull ZstdSeekableOutputStream truncate(long size) throws IOException {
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
     * Writes everything received so far, so that it can be read from the output. The frame goes on, but its current block ends, which costs some compression if there is little
     * data between flushes. Writes nothing if there is no new data.
     */
    @Override
    public synchronized void flush() throws IOException {
        ensureUsable();
        if (waitForFlushToCloseFrame && frameData >= frameSize) {
            finishFrame();
        } else if (frameData > 0) {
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
            in.limit(0);
            compress(EndDirective.END);
            logFrame();
        }
    }

    /** Data in the current frame so far. */
    public synchronized int getFrameData() {
        return frameData;
    }

    /** Ends the last frame, writes the seek table and closes the output, also if writing to it fails. */
    @Override
    public synchronized void close() throws IOException {
        if (!closed) {
            closed = true; // first, in case the output closes this stream when it is closed or fails
            Closeables.closeBoth(this::finishAndCloseOutput, this::free);
        }
    }

    private void finishAndCloseOutput() throws IOException {
        Closeables.closeBoth(this::finish, channel == null ? stream : channel);
    }

    private void finish() throws IOException {
        if (broken) {
            return;
        }
        finishFrame();
        emitTable();
        if (channel instanceof FileChannel) {
            ((FileChannel) channel).force(true);
        }
    }

    private void emitTable() throws IOException {
        int capacity = out.capacity();
        int size;
        do {
            out.clear();
            long result = writeTable(table, out, capacity);
            size = (int) ZstdIOException.check(result);
            out.limit(size);
            emit(out);
        } while (size > 0);
    }

    private void free() {
        ctx.close();
        freeTable(table);
        table = 0;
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
    private void compress(@NotNull EndDirective directive) throws IOException {
        boolean isDone;
        do {
            isDone = fillOutput(directive);
            frameCompressed += out.remaining();
            emit(out);
        } while (directive == EndDirective.CONTINUE ? in.hasRemaining() : !isDone);
    }

    /** Puts compressed data in the out buffer. Returns whether zstd has nothing left to write. */
    private boolean fillOutput(@NotNull EndDirective directive) throws ZstdIOException {
        out.clear();
        try {
            return ctx.compressDirectByteBufferStream(out, in, directive);
        } catch (ZstdException e) {
            broken = true;
            throw new ZstdIOException("", e);
        } finally {
            out.flip();
        }
    }

    private void logFrame() throws IOException {
        broken = true; // unless it works
        if (frameCompressed > MAX_FRAME_COMPRESSED) { // only repair can bring one in: write ends frames before that
            throw new IOException("A frame has more than 4 GiB after compression");
        }
        long result = logFrame(table, (int) frameCompressed, frameData);
        ZstdIOException.check(result);
        broken = false;
        frameData = 0;
        frameCompressed = 0;
    }

    private void emit(@NotNull ByteBuffer data) throws IOException {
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
    void ensureNotFreed() throws IOException {
        if (table == 0) {
            throw new AsynchronousCloseException();
        }
    }

    /** Repairs with {@link ZstdRepairMode#SKIP_DAMAGED}. */
    public static @NotNull ZstdRepairResult repair(@NotNull SeekableByteChannel source, @NotNull ZstdSeekableOutputStream destination) throws IOException {
        return repair(source, destination, ZstdRepairMode.SKIP_DAMAGED);
    }

    /**
     * Copies what can be read from zstd data that was cut, by a crash for example, or damaged, and so has no valid seek table or cannot be read to its end. Good frames are copied
     * as they are, after their checksum is verified if they have one.
     * <p>
     * It only reads the source, from its position 0, wherever it is now. Both the source and the destination stay open: closing the destination writes the seek table. If the
     * source fails after a part of a frame was copied, the destination accepts no more data.
     *
     * <p>
     * If damage hides where the next frame starts, that is searched for. A source with a good seek table needs no search. Without one, if a header is damaged:
     * <ul>
     * <li>Good frames after it can fall in the same damaged range. After many damaged headers, they are found again only by a checksum, or where more than 128 KiB of frames
     *     have no damaged header. Close to the end of the source they can even seem to be the data of a cut frame, and then no range is reported.</li>
     * <li>In rare cases, a zstd frame that is a part of the data can be taken for one of the source, after the damaged range.</li>
     * <li>The search ends after work of some hundred times the size of the source, and the rest is one damaged range. This takes a source made for it, or thousands of damaged
     *     places in frames of a few bytes.</li>
     * </ul>
     * If bytes are missing or were added, or more was appended after a cut frame, one such place is enough: the good frames after it are found again only by a checksum, or if more
     * than 128 KiB of them follow. Otherwise they are all in the damaged range, also if the source has a seek table.
     * <p>
     * If only the seek table is damaged, all the data is recovered. The table is then reported as one damaged range at the end of the source, as a cut frame, or not at all.
     * <p>
     * Data that is made to look like the end of a source, with a seek table that fits its position, can deceive this method: it then takes frames of that data for those of the
     * source, also if nothing is damaged.
     *
     * @param mode what to do with damaged frames
     * @return how much was recovered, and where the source is damaged. Look at it in every mode: damage is not an exception.
     * @throws ZstdIOException if the source has data, but no frame of zstd
     */
    public static @NotNull ZstdRepairResult repair(@NotNull SeekableByteChannel source, @NotNull ZstdSeekableOutputStream destination, @NotNull ZstdRepairMode mode)
            throws IOException {
        Objects.requireNonNull(mode, "mode");
        synchronized (destination) {
            destination.endFrame();
            try (ZstdDecompressCtx decompressor = new ZstdDecompressCtx()) {
                SeekableRepair repair = new SeekableRepair(source, destination, decompressor, mode);
                return repair.run();
            } finally {
                if (destination.table != 0) { // not closed by the source
                    resetHash(destination.table);
                }
            }
        }
    }

    /** For {@link SeekableRepair}: forgets the data given to {@link #hashFrameData}. */
    void resetFrameHash() throws IOException {
        ensureNotFreed();
        resetHash(table);
    }

    /** For {@link SeekableRepair}: adds the data of a frame that will be copied to the checksum for the seek table. */
    void hashFrameData(@NotNull ByteBuffer data) throws IOException {
        ensureNotFreed();
        int size = data.remaining();
        hash(table, data, size);
    }

    /** For {@link SeekableRepair}: writes a frame as it is in the source. Its data was given to {@link #hashFrameData}. */
    void copyFrame(@NotNull SeekableByteChannel source, long position, long compressedSize, int size) throws IOException {
        source.position(position);
        long left = compressedSize;
        while (left > 0) {
            in.clear();
            in.limit((int) Math.min(MAX_BLOCK_SIZE, left));
            int read = source.read(in);
            ensureNotFreed();
            if (read <= 0) {
                throw new EOFException("The source became shorter while it was read");
            }
            in.flip();
            emit(in);
            broken = true; // until the frame is complete: nothing could be read after a part of it
            left -= read;
        }
        dataSize += size;
        frameData = size;
        frameCompressed = compressedSize;
        logFrame();
    }

    private static native long createTable(boolean checksum);
    private static native void freeTable(long table);
    private static native void hash(long table, @NotNull ByteBuffer data, int size);
    private static native void resetHash(long table);
    private static native long logFrame(long table, int compressedSize, int dataSize);
    private static native long writeTable(long table, @NotNull ByteBuffer dst, int capacity);
}
