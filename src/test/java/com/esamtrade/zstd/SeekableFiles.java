package com.esamtrade.zstd;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** Data, files and an independent reader of the format for the tests of the seekable streams. */
final class SeekableFiles {

    static final int K = 1024;
    static final int BLOCK_SIZE = 128 * K;
    static final int FRAME_SIZE = 300 * K; // two blocks and a partial one

    private SeekableFiles() {
    }

    /** A JSON array of exactly the given size: order book updates, then padding inside the last string. */
    static byte[] json(int size) {
        Random random = new Random(1);
        StringBuilder text = new StringBuilder("[");
        for (int revision = 1; text.length() < size - 200; revision++) {
            text.append("{\"contractId\":").append(1000 + random.nextInt(50))
                .append(",\"revision\":").append(revision)
                .append(",\"side\":\"BUY\",\"price\":").append(5000 + random.nextInt(300))
                .append(",\"qty\":").append(1 + random.nextInt(200))
                .append(",\"state\":\"ACTIVE\"},\n");
        }
        text.append("{\"end\":\"");
        while (text.length() < size - 3) {
            text.append('x');
        }
        byte[] bytes = text.append("\"}]").toString().getBytes(UTF_8);
        assertEquals(size, bytes.length);
        return bytes;
    }

    static final class Frame {
        final byte[] compressed;
        final int dataSize;
        final Integer checksum;

        Frame(byte[] compressed, int dataSize, Integer checksum) {
            this.compressed = compressed;
            this.dataSize = dataSize;
            this.checksum = checksum;
        }

        byte[] data() throws IOException {
            return decompressAll(compressed, false);
        }

        /** Number of blocks, from the block headers of the zstd frame. */
        int blocks() {
            return blockStarts(compressed).size();
        }
    }

    /** Where the block headers of a whole frame are in it. */
    static List<Integer> blockStarts(byte[] compressed) {
        ByteBuffer b = ByteBuffer.wrap(compressed).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(0xFD2FB528, b.getInt());
        int descriptor = b.get() & 0xFF;
        int singleSegment = (descriptor >> 5) & 1;
        int contentSize = descriptor >> 6 == 0 ? singleSegment : 1 << (descriptor >> 6);
        skip(b, 1 - singleSegment + new int[] {0, 1, 2, 4}[descriptor & 3] + contentSize);
        List<Integer> starts = new ArrayList<>();
        boolean last = false;
        while (!last) {
            starts.add(b.position());
            int header = (b.get() & 0xFF) | (b.get() & 0xFF) << 8 | (b.get() & 0xFF) << 16;
            last = (header & 1) == 1;
            boolean isRle = ((header >> 1) & 3) == 1;
            skip(b, isRle ? 1 : header >> 3);
        }
        if ((descriptor & 4) != 0) {
            skip(b, 4);
        }
        assertFalse(b.hasRemaining(), "the frame ends where the seek table says");
        return starts;
    }

    /** Through Buffer: ByteBuffer has its own position(int) only since Java 9. */
    static void skip(Buffer b, int count) {
        b.position(b.position() + count);
    }

    /** Splits a file into its frames, by the seek table at its end. */
    static List<Frame> parse(byte[] file) {
        ByteBuffer b = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(0x8F92EAB1, b.getInt(file.length - 4), "seek table end mark");
        boolean hasChecksum = (b.get(file.length - 5) & 0x80) != 0;
        int count = b.getInt(file.length - 9);
        int tableStart = file.length - 9 - count * (hasChecksum ? 12 : 8) - 8;
        assertEquals(0x184D2A5E, b.getInt(tableStart), "seek table start mark");
        assertEquals(file.length - tableStart - 8, b.getInt(tableStart + 4));
        skip(b, tableStart + 8);
        List<Frame> frames = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < count; i++) {
            int compressed = b.getInt();
            int data = b.getInt();
            frames.add(new Frame(slice(file, start, compressed), data, hasChecksum ? b.getInt() : null));
            start += compressed;
        }
        assertEquals(tableStart, start, "the frames fill the file up to the seek table");
        return frames;
    }

    /** Puts frames in one file, with a seek table that has their data sizes and checksums: the reverse of {@link #parse}. */
    static byte[] file(List<Frame> frames, boolean checksum) {
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        int tableSize = 8 + frames.size() * (checksum ? 12 : 8) + 9;
        ByteBuffer table = ByteBuffer.allocate(tableSize).order(ByteOrder.LITTLE_ENDIAN);
        table.putInt(0x184D2A5E).putInt(tableSize - 8);
        for (Frame frame : frames) {
            file.write(frame.compressed, 0, frame.compressed.length);
            table.putInt(frame.compressed.length).putInt(frame.dataSize);
            if (checksum) {
                table.putInt(frame.checksum);
            }
        }
        table.putInt(frames.size()).put((byte) (checksum ? 0x80 : 0)).putInt(0x8F92EAB1);
        file.write(table.array(), 0, tableSize);
        return file.toByteArray();
    }

    /** A copy of a file, with another data size for a frame in its seek table. */
    static byte[] withDataSize(byte[] file, int frame, int dataSize) {
        List<Frame> frames = parse(file);
        Frame old = frames.get(frame);
        frames.set(frame, new Frame(old.compressed, dataSize, old.checksum));
        return file(frames, old.checksum != null);
    }

    /** A copy of a file as it was written before zstd's own checksum was on: only the seek table has checksums. */
    static byte[] withoutFrameChecksums(byte[] file) {
        List<Frame> frames = parse(file);
        for (int i = 0; i < frames.size(); i++) {
            Frame old = frames.get(i);
            byte[] plain = Arrays.copyOf(old.compressed, old.compressed.length - 4);
            plain[4] &= ~4; // the checksum flag of the frame header
            frames.set(i, new Frame(plain, old.dataSize, old.checksum));
        }
        return file(frames, true);
    }

    static int[] dataSizes(List<Frame> frames) {
        return frames.stream().mapToInt(frame -> frame.dataSize).toArray();
    }

    /** The data of the frames, each decompressed alone. */
    static byte[] concat(List<Frame> frames) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Frame frame : frames) {
            out.write(frame.data());
        }
        return out.toByteArray();
    }

    /** With the plain zstd stream, which knows nothing about seek tables. */
    static byte[] decompressAll(byte[] file, boolean continuous) throws IOException {
        ZstdDecompressOptions options = ZstdDecompressOptions.builder().build();
        try (InputStream in = new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(file), options, continuous)) {
            return readAll(in);
        }
    }

    interface Opener {
        ZstdSeekableOutputStream open(OutputStream out) throws IOException;
    }

    static byte[] write(byte[] data, Opener opener) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZstdSeekableOutputStream out = opener.open(bytes)) {
            out.write(data);
        }
        return bytes.toByteArray();
    }

    static byte[] compress(byte[] data, int frameSize, int level) throws IOException {
        return compress(data, frameSize, level, 1000, 0, false);
    }

    static byte[] compress(byte[] data, int frameSize, int level, int writeSize, int blockSize, boolean checksum)
            throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes, level, frameSize, blockSize, checksum, false)) {
            for (int from = 0; from < data.length; from += writeSize) {
                out.write(data, from, Math.min(writeSize, data.length - from));
            }
        }
        return bytes.toByteArray();
    }

    static final class Repaired {
        final ZstdRepairResult result;
        final long size;
        final byte[] file;

        Repaired(ZstdRepairResult result, byte[] file) {
            this.result = result;
            this.size = result.getRecoveredSize();
            this.file = file;
        }
    }

    static Repaired repair(byte[] damaged, boolean checksum) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ZstdRepairResult result;
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes, 3, 0, 0, checksum, false)) {
            result = ZstdSeekableOutputStream.repair(new MemorySource(damaged), out);
        }
        return new Repaired(result, bytes.toByteArray());
    }

    static ZstdSeekableInputStream open(byte[] file) throws IOException {
        return new ZstdSeekableInputStream(new MemorySource(file));
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[10000];
        for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    static byte[] readAt(ZstdSeekableInputStream in, long position, int size) throws IOException {
        in.seek(position);
        byte[] result = new byte[size];
        new DataInputStream(in).readFully(result);
        return result;
    }

    /** Not compressible: zstd stores it as it is, and cannot notice a changed byte. */
    static byte[] random(int size, int seed) {
        byte[] data = new byte[size];
        new Random(seed).nextBytes(data);
        return data;
    }

    static byte[] join(byte[] first, byte[] second) {
        byte[] both = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, both, first.length, second.length);
        return both;
    }

    static byte[] slice(byte[] data, int from, int count) {
        return Arrays.copyOfRange(data, from, from + count);
    }

    static FileChannel openForWrite(Path file) throws IOException {
        return FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    }

    /** Any storage can be a source; this one also counts what is read from it, may give little at a time, or fail. */
    static class MemorySource implements SeekableByteChannel {
        private final byte[] bytes;
        private long at;
        private boolean closed;
        int maxRead = Integer.MAX_VALUE;
        long bytesRead;
        IOException failure;
        int readsBeforeFailure; // then failure is thrown
        Runnable onRead = () -> { };

        MemorySource(byte[] bytes) {
            this.bytes = bytes;
        }

        @Override
        public int read(ByteBuffer dst) throws IOException {
            onRead.run();
            if (failure != null && readsBeforeFailure-- <= 0) {
                throw failure;
            }
            int count = (int) Math.min(Math.min(dst.remaining(), maxRead), bytes.length - at);
            if (count <= 0) {
                return -1;
            }
            dst.put(bytes, (int) at, count);
            at += count;
            bytesRead += count;
            return count;
        }

        @Override
        public long size() {
            return bytes.length;
        }

        @Override
        public long position() {
            return at;
        }

        @Override
        public SeekableByteChannel position(long position) {
            at = position;
            return this;
        }

        @Override
        public boolean isOpen() {
            return !closed;
        }

        @Override
        public void close() {
            closed = true;
        }

        @Override
        public int write(ByteBuffer src) {
            throw new NonWritableChannelException();
        }

        @Override
        public SeekableByteChannel truncate(long size) {
            throw new NonWritableChannelException();
        }
    }

    static final class FailingOutput extends OutputStream {
        final ByteArrayOutputStream written = new ByteArrayOutputStream();
        boolean full;
        boolean closed;

        @Override
        public void write(int b) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void write(byte[] b, int offset, int length) throws IOException {
            if (full) {
                throw new IOException("disk full");
            }
            written.write(b, offset, length);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    interface VoidAction {
        void run() throws IOException;
    }

    static void unchecked(VoidAction action) {
        try {
            action.run();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
