package com.esamtrade.zstd;

import com.esamtrade.zstd.SeekableFiles.FailingOutput;
import com.esamtrade.zstd.SeekableFiles.Frame;
import com.esamtrade.zstd.SeekableFiles.MemorySource;
import com.esamtrade.zstd.SeekableFiles.Repaired;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.NonReadableChannelException;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import static com.esamtrade.zstd.SeekableFiles.BLOCK_SIZE;
import static com.esamtrade.zstd.SeekableFiles.FRAME_SIZE;
import static com.esamtrade.zstd.SeekableFiles.K;
import static com.esamtrade.zstd.SeekableFiles.compress;
import static com.esamtrade.zstd.SeekableFiles.concat;
import static com.esamtrade.zstd.SeekableFiles.dataSizes;
import static com.esamtrade.zstd.SeekableFiles.decompressAll;
import static com.esamtrade.zstd.SeekableFiles.json;
import static com.esamtrade.zstd.SeekableFiles.open;
import static com.esamtrade.zstd.SeekableFiles.openForWrite;
import static com.esamtrade.zstd.SeekableFiles.parse;
import static com.esamtrade.zstd.SeekableFiles.readAll;
import static com.esamtrade.zstd.SeekableFiles.readAt;
import static com.esamtrade.zstd.SeekableFiles.repair;
import static com.esamtrade.zstd.SeekableFiles.slice;
import static com.esamtrade.zstd.SeekableFiles.write;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Black box tests of the seekable format: JSON generated in memory goes in through the public API, and what comes
 * out is checked as bytes, with a reader of the format written here, and read back through the public API.
 */
class ZstdSeekableTest {

    private static final int DEFAULT_FRAME_SIZE = 16 * 1024 * K;

    // ---------------------------------------------------------------- frames and blocks

    /** Level, name, size of the JSON, expected data in each frame. */
    static Stream<Arguments> layouts() {
        return Stream.of(1, Zstd.maxCompressionLevel()).flatMap(level -> Stream.of(
            Arguments.of(level, "smaller than a block, one frame", 50 * K, new int[] {50 * K}),
            Arguments.of(level, "4 blocks: a frame of 300 KiB and the rest", 4 * BLOCK_SIZE, new int[] {300 * K, 212 * K}),
            Arguments.of(level, "3 frames of 2 full blocks and a partial one", 900 * K, new int[] {300 * K, 300 * K, 300 * K}),
            Arguments.of(level, "3 frames, the last smaller than a block", 650 * K, new int[] {300 * K, 300 * K, 50 * K})));
    }

    /**
     * Scenario: compress a JSON at the lowest tested and at the highest level, with frames of 300 KiB.
     * Expected: the frames and blocks of the layout; the whole file and every frame alone decompress to the JSON;
     * reads at any position give its bytes.
     */
    @ParameterizedTest(name = "level {0}: {1}")
    @MethodSource("layouts")
    void writesAndReadsBack(int level, String name, int size, int[] frameSizes) throws IOException {
        byte[] data = json(size);
        byte[] file = compress(data, FRAME_SIZE, level);
        List<Frame> frames = parse(file);

        assertTrue(file.length < data.length / 5, "the JSON is compressed");
        assertArrayEquals(frameSizes, dataSizes(frames));
        for (int i = 0; i < frames.size(); i++) {
            // At least one block per 128 KiB started; zstd may split them further, which it does at high levels.
            int fullBlocks = (frameSizes[i] + BLOCK_SIZE - 1) / BLOCK_SIZE;
            int blocks = frames.get(i).blocks();
            assertTrue(level == 1 ? blocks == fullBlocks : blocks >= fullBlocks, "blocks in frame " + i + ": " + blocks);
        }
        assertArrayEquals(data, concat(frames));
        assertArrayEquals(data, decompressAll(file, false));

        try (ZstdSeekableInputStream in = open(file)) {
            assertEquals(size, in.size());
            assertEquals(frameSizes.length, in.getFrameCount());
            int start = 0;
            List<Integer> borders = new ArrayList<>();
            for (int i = 0; i < frameSizes.length; i++) {
                assertEquals(frameSizes[i], in.getFrameSize(i));
                assertEquals(start, in.getFrameStart(i));
                borders.add(start);
                start += frameSizes[i];
            }
            assertArrayEquals(data, readAll(in));
            assertEquals(-1, in.read());
            // Around every frame and block border, last to first so that every read goes back, then at random.
            for (int border = 0; border <= size; border += BLOCK_SIZE) {
                borders.add(border);
            }
            borders.sort((a, b) -> b - a);
            List<Integer> starts = new ArrayList<>();
            borders.forEach(border -> starts.add(border - 50));
            Random random = new Random(2);
            for (int i = 0; i < 50; i++) {
                starts.add(random.nextInt(size));
            }
            for (int position : starts) {
                int from = Math.max(0, Math.min(position, size - 1));
                int count = Math.min(100, size - from);
                assertArrayEquals(slice(data, from, count), readAt(in, from, count), "read at " + from);
            }
        }
    }

    @Test
    void sameContentWhateverTheSizeOfTheWrites() throws IOException {
        byte[] data = json(650 * K);
        for (int writeSize : new int[] {1, 7919, data.length}) {
            byte[] file = compress(data, FRAME_SIZE, 3, writeSize, 0, false);
            assertArrayEquals(new int[] {300 * K, 300 * K, 50 * K}, dataSizes(parse(file)));
            assertArrayEquals(data, decompressAll(file, false));
        }
    }

    @Test
    void blockSizeIsConfigurable() throws IOException {
        byte[] data = json(300 * K);
        int[] sizes = {128, 64, 32, 1};
        // When the last block is full, zstd ends the frame with an empty one: 300 + 1.
        int[] expectedBlocks = {3, 5, 10, 301};
        for (int i = 0; i < sizes.length; i++) {
            byte[] file = compress(data, FRAME_SIZE, 1, 1000, sizes[i] * K, false);
            try (ZstdSeekableInputStream in = open(file)) {
                assertArrayEquals(data, readAll(in));
            }
            List<Frame> frames = parse(file);
            assertEquals(1, frames.size());
            assertEquals(expectedBlocks[i], frames.get(0).blocks(), "blocks of " + sizes[i] + " KiB");
        }
    }

    @Test
    void settingsOutOfRangeAreRefused() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        assertThrows(IllegalArgumentException.class, () -> new ZstdSeekableOutputStream(bytes, Zstd.maxCompressionLevel() + 1));
        assertThrows(IllegalArgumentException.class, () -> new ZstdSeekableOutputStream(bytes, 3, -1));
        assertThrows(IllegalArgumentException.class, () -> new ZstdSeekableOutputStream(bytes, 3, (1 << 30) + 1));
        assertThrows(IllegalArgumentException.class, () -> new ZstdSeekableOutputStream(bytes, 3, 0, 1023, false, false));
        assertThrows(IllegalArgumentException.class, () -> new ZstdSeekableOutputStream(bytes, 3, 0, BLOCK_SIZE + 1, false, false));
    }

    /** Scenario: the constructors with fewer settings. Expected: level 3, frames of 16 MiB, no checksums; 0 as in C. */
    @Test
    void defaults() throws IOException {
        byte[] data = json(17 * 1024 * K);
        byte[] file = write(data, ZstdSeekableOutputStream::new);
        List<Frame> frames = parse(file);
        assertArrayEquals(new int[] {DEFAULT_FRAME_SIZE, 1024 * K}, dataSizes(frames));
        assertTrue(frames.stream().allMatch(frame -> frame.checksum == null));

        assertArrayEquals(file, write(data, out -> new ZstdSeekableOutputStream(out, 3)));
        assertArrayEquals(file, write(data, out -> new ZstdSeekableOutputStream(out, 0, DEFAULT_FRAME_SIZE)));
        assertArrayEquals(file, write(data, out -> new ZstdSeekableOutputStream(Channels.newChannel(out))));
        assertArrayEquals(file, write(data, out -> new ZstdSeekableOutputStream(Channels.newChannel(out), 3)));
        assertArrayEquals(file, write(data, out -> new ZstdSeekableOutputStream(out, 3, DEFAULT_FRAME_SIZE, 0, false, false)));
        assertArrayEquals(file, write(data,
            out -> new ZstdSeekableOutputStream(Channels.newChannel(out), 3, DEFAULT_FRAME_SIZE, BLOCK_SIZE, false, false)));
        // Frame size 0 is the largest frame, so everything is in one.
        assertArrayEquals(new int[] {data.length}, dataSizes(parse(write(data, out -> new ZstdSeekableOutputStream(out, 3, 0)))));
    }

    // ---------------------------------------------------------------- flush, endFrame, sync

    @Test
    void fullBlockIsWrittenWithoutFlushAndTheRestOnlyByFlush() throws IOException {
        byte[] data = json(BLOCK_SIZE + 1000);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes)) {
            out.write(data, 0, BLOCK_SIZE - 1);
            assertEquals(0, decompressAll(bytes.toByteArray(), true).length);
            out.write(data, BLOCK_SIZE - 1, 1001);
            assertEquals(BLOCK_SIZE, decompressAll(bytes.toByteArray(), true).length);
            out.flush();
            assertEquals(data.length, decompressAll(bytes.toByteArray(), true).length);
        }
        assertArrayEquals(data, decompressAll(bytes.toByteArray(), false));
    }

    /** Scenario: flush after every write. Expected: all of it is readable after each flush; the frames stay the same. */
    @Test
    void flushMakesEveryWriteReadableAndLeavesTheFrames() throws IOException {
        byte[] data = json(650 * K);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes, 3, FRAME_SIZE)) {
            for (int from = 0; from < data.length; from += 20000) {
                int count = Math.min(20000, data.length - from);
                out.write(data, from, count);
                out.flush();
                assertArrayEquals(Arrays.copyOf(data, from + count), decompressAll(bytes.toByteArray(), true));
            }
        }
        List<Frame> frames = parse(bytes.toByteArray());
        assertArrayEquals(new int[] {300 * K, 300 * K, 50 * K}, dataSizes(frames));
        assertArrayEquals(data, concat(frames));
    }

    @Test
    void flushWithoutNewDataWritesNothing() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes)) {
            out.flush();
            assertEquals(0, bytes.size());
            out.write(json(1000));
            out.flush();
            int size = bytes.size();
            for (int i = 0; i < 1000; i++) {
                out.flush();
            }
            assertEquals(size, bytes.size());
        }
    }

    @Test
    void endFramesOnFlushNeverCutsARecord() throws IOException {
        StringBuilder written = new StringBuilder();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes, 3, FRAME_SIZE, 0, false, true)) {
            for (int i = 1; i <= 20000; i++) {
                String line = "{\"contractId\":" + (1000 + i % 50) + ",\"revision\":" + i + ",\"price\":" + (5000 + i * 7919 % 300) + "}\n";
                written.append(line);
                out.write(line.getBytes(UTF_8));
                if (i % 100 == 0) {
                    out.flush();
                }
            }
        }
        List<Frame> frames = parse(bytes.toByteArray());
        assertTrue(frames.size() > 2);
        for (Frame frame : frames.subList(0, frames.size() - 1)) {
            assertTrue(frame.dataSize >= FRAME_SIZE && frame.dataSize < FRAME_SIZE + 100 * 60);
        }
        for (Frame frame : frames) {
            byte[] data = frame.data();
            assertEquals('{', data[0]);
            assertEquals('\n', data[data.length - 1]);
        }
        assertArrayEquals(written.toString().getBytes(UTF_8), concat(frames));
    }

    @Test
    void closeRightAfterFrameClosingFlushAddsNoEmptyFrame() throws IOException {
        byte[] data = json(FRAME_SIZE);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes, 3, FRAME_SIZE, 0, true, true)) {
            out.write(data);
            out.flush();
            assertEquals(0, out.getFrameData());
        }
        List<Frame> frames = parse(bytes.toByteArray());
        assertArrayEquals(new int[] {FRAME_SIZE}, dataSizes(frames));
        assertArrayEquals(data, concat(frames));
    }

    @Test
    void endFrameEndsAFrameEarlyOnce() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes)) {
            out.endFrame();
            out.write(json(1000));
            out.endFrame();
            out.endFrame();
            out.write(json(2000));
        }
        assertArrayEquals(new int[] {1000, 2000}, dataSizes(parse(bytes.toByteArray())));
    }

    /** Scenario: sync, to a channel and to a FileOutputStream. Expected: the data is in the file before close. */
    @Test
    void syncPutsTheDataInTheFile(@TempDir Path dir) throws IOException {
        byte[] data = json(200 * K);
        Path channelFile = dir.resolve("channel.zst");
        checkSync(new ZstdSeekableOutputStream(openForWrite(channelFile)), channelFile, data);
        Path streamFile = dir.resolve("stream.zst");
        checkSync(new ZstdSeekableOutputStream(new FileOutputStream(streamFile.toFile())), streamFile, data);
    }

    private void checkSync(ZstdSeekableOutputStream stream, Path file, byte[] data) throws IOException {
        try (ZstdSeekableOutputStream out = stream) {
            out.write(data);
            out.sync();
            assertArrayEquals(data, decompressAll(Files.readAllBytes(file), true));
            out.sync();
        }
        try (ZstdSeekableInputStream in = new ZstdSeekableInputStream(FileChannel.open(file))) {
            assertArrayEquals(data, readAll(in));
        }
    }

    @Test
    void syncIsRefusedWhenTheOutputIsNotAFile() throws IOException {
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(new ByteArrayOutputStream())) {
            assertThrows(UnsupportedOperationException.class, out::sync);
        }
    }

    // ---------------------------------------------------------------- channels

    @Test
    void streamsWorkAsChannels() throws IOException {
        byte[] data = json(650 * K);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        SeekableByteChannel out = new ZstdSeekableOutputStream(Channels.newChannel(bytes), 3, FRAME_SIZE);
        ByteBuffer direct = ByteBuffer.allocateDirect(400 * K);
        direct.put(data, 0, 400 * K);
        ((Buffer) direct).flip();
        assertEquals(400 * K, out.write(direct));
        assertFalse(direct.hasRemaining());
        assertEquals(250 * K, out.write(ByteBuffer.wrap(data, 400 * K, 250 * K)));
        assertEquals(data.length, out.position());
        assertEquals(data.length, out.size());
        assertSame(out, out.position(data.length));
        assertThrows(UnsupportedOperationException.class, () -> out.position(0));
        assertThrows(UnsupportedOperationException.class, () -> out.truncate(10));
        assertThrows(NonReadableChannelException.class, () -> out.read(ByteBuffer.allocate(1)));
        assertTrue(out.isOpen());
        out.close();
        assertFalse(out.isOpen());
        assertThrows(ClosedChannelException.class, out::position);
        assertThrows(ClosedChannelException.class, () -> out.write(ByteBuffer.allocate(1)));
        assertArrayEquals(new int[] {300 * K, 300 * K, 50 * K}, dataSizes(parse(bytes.toByteArray())));

        SeekableByteChannel in = open(bytes.toByteArray());
        assertEquals(data.length, in.size());
        assertSame(in, in.position(500 * K));
        for (ByteBuffer buffer : Arrays.asList(ByteBuffer.allocateDirect(150 * K), ByteBuffer.allocate(150 * K))) {
            in.position(500 * K);
            while (in.read(buffer) > 0) {
                // until the end of the data
            }
            assertFalse(buffer.hasRemaining());
            assertEquals(data.length, in.position());
            ((Buffer) buffer).flip();
            byte[] got = new byte[150 * K];
            buffer.get(got);
            assertArrayEquals(slice(data, 500 * K, 150 * K), got);
        }
        assertEquals(-1, in.read(ByteBuffer.allocate(1)));
        assertThrows(NonWritableChannelException.class, () -> in.write(ByteBuffer.allocate(1)));
        assertThrows(NonWritableChannelException.class, () -> in.truncate(0));
        in.close();
        assertFalse(in.isOpen());
        assertThrows(ClosedChannelException.class, () -> in.read(ByteBuffer.allocate(1)));
        assertThrows(ClosedChannelException.class, in::position);
    }

    @Test
    void readsFromAnySeekableChannelAlsoFromAnotherZstdStream() throws IOException {
        byte[] data = json(300 * K);
        byte[] outer = compress(compress(data, 100 * K, 3), 5 * K, 3);
        try (ZstdSeekableInputStream in = new ZstdSeekableInputStream(open(outer))) {
            assertArrayEquals(slice(data, 250 * K, 100), readAt(in, 250 * K, 100));
        }
    }

    // ---------------------------------------------------------------- reading

    @Test
    void readTakesOnlyTheFrameItNeeds() throws IOException {
        byte[] data = json(900 * K);
        byte[] file = compress(data, FRAME_SIZE, 1);
        List<Frame> frames = parse(file);
        MemorySource source = new MemorySource(file);
        try (ZstdSeekableInputStream in = new ZstdSeekableInputStream(source)) {
            source.bytesRead = 0;
            assertArrayEquals(slice(data, 600 * K, 100), readAt(in, 600 * K, 100));
            assertTrue(source.bytesRead <= frames.get(2).compressed.length, "read " + source.bytesRead);
            // In the middle of the file, near the end and at the start of a frame.
            for (int position : new int[] {590 * K, 300 * K}) {
                source.bytesRead = 0;
                assertArrayEquals(slice(data, position, 100), readAt(in, position, 100));
                assertTrue(source.bytesRead <= frames.get(1).compressed.length, "read " + source.bytesRead + " at " + position);
            }
            assertEquals(1, in.getFrameAt(600 * K - 1));
            assertEquals(2, in.getFrameAt(600 * K));
        }
        assertFalse(source.isOpen());
    }

    @Test
    void worksWithASourceThatGivesFewBytesAtATime() throws IOException {
        byte[] data = json(650 * K);
        MemorySource source = new MemorySource(compress(data, FRAME_SIZE, 3));
        source.maxRead = 7;
        try (ZstdSeekableInputStream in = new ZstdSeekableInputStream(source)) {
            assertArrayEquals(data, readAll(in));
        }
    }

    @Test
    void positionSkipAndAvailableFollowTheReads() throws IOException {
        byte[] data = json(400 * K);
        try (ZstdSeekableInputStream in = open(compress(data, FRAME_SIZE, 3))) {
            assertEquals('[', in.read());
            assertEquals(1, in.position());
            assertTrue(in.available() > 0);
            assertEquals(310 * K, in.skip(310 * K));
            assertEquals(310 * K + 1, in.position());
            assertEquals(data[310 * K + 1], in.read());
            assertEquals(90 * K - 2, in.skip(Long.MAX_VALUE));
            assertEquals(-1, in.read());
            in.seek(data.length);
            assertEquals(-1, in.read(new byte[10]));
            assertThrows(IllegalArgumentException.class, () -> in.seek(-1));
            in.seek(data.length + 1000);
            assertEquals(data.length + 1000, in.position());
            assertEquals(0, in.available());
            assertEquals(0, in.skip(5));
            assertEquals(-1, in.read());
            in.seek(0);
            assertEquals('[', in.read());
        }
    }

    @Test
    void failingSourceGivesItsOwnExceptionAndTheStreamGoesOn() throws IOException {
        byte[] data = json(900 * K);
        MemorySource source = new MemorySource(compress(data, FRAME_SIZE, 3));
        try (ZstdSeekableInputStream in = new ZstdSeekableInputStream(source)) {
            readAt(in, 0, 10);
            source.failure = new IOException("network down");
            assertSame(source.failure, assertThrows(IOException.class, () -> readAt(in, 700 * K, 10)));
            source.failure = null;
            assertArrayEquals(slice(data, 700 * K, 10), readAt(in, 700 * K, 10));
        }
    }

    @Test
    void fileWithoutDataHasAnEmptySeekTable() throws IOException {
        byte[] file = compress(new byte[0], 0, 3);
        assertEquals(17, file.length);
        assertTrue(parse(file).isEmpty());
        try (ZstdSeekableInputStream in = open(file)) {
            assertEquals(0, in.size());
            assertEquals(0, in.getFrameCount());
            assertEquals(-1, in.read());
        }
    }

    @Test
    void checksumsRevealChangedData() throws IOException {
        // Random data is stored as it is, so that zstd itself cannot notice a changed byte.
        byte[] data = new byte[100 * K];
        new Random(3).nextBytes(data);
        byte[] file = compress(data, 40 * K, 3, 1000, 0, true);
        assertTrue(parse(file).stream().allMatch(frame -> frame.checksum != null));
        try (ZstdSeekableInputStream in = open(file)) {
            assertArrayEquals(data, readAll(in));
        }
        file[1000]++;
        try (ZstdSeekableInputStream in = open(file)) {
            assertThrows(ZstdIOException.class, () -> readAll(in));
        }
    }

    /**
     * Scenario: a file with skippable frames, and frames that have no data, in all places and many in a row.
     * Expected: they change nothing in what is read, from the start and after a seek.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void framesWithoutDataAreLegal(boolean checksum) throws IOException {
        byte[] data = json(3000);
        List<Frame> withData = parse(compress(data, 1000, 3, 1000, 0, checksum));
        ByteArrayOutputStream unknownSize = new ByteArrayOutputStream();
        new ZstdOutputStream(unknownSize, 1).setChecksum(true).close();
        List<Frame> empty = new ArrayList<>();
        for (byte[] frame : Arrays.asList(skippableFrame(0), skippableFrame(200 * K), Zstd.compress(new byte[0]),
                unknownSize.toByteArray(), new byte[0])) {
            empty.add(new Frame(frame, 0, checksum ? 0 : null));
        }
        List<Frame> frames = new ArrayList<>(empty);
        for (Frame frame : withData) {
            frames.add(frame);
            for (int i = 0; i < 100; i++) {
                frames.addAll(empty);
            }
        }
        try (ZstdSeekableInputStream in = open(SeekableFiles.file(frames, checksum))) {
            assertEquals(3 + 5 * 301, in.getFrameCount());
            assertArrayEquals(data, readAll(in));
            assertEquals(-1, in.read());
            assertArrayEquals(slice(data, 2000, 1000), readAt(in, 2000, 1000));
            assertArrayEquals(slice(data, 0, 1500), readAt(in, 0, 1500));
        }
        try (ZstdSeekableInputStream in = open(SeekableFiles.file(empty, checksum))) {
            assertEquals(0, in.size());
            assertEquals(-1, in.read());
        }
    }

    /** Scenario: a skippable frame in the middle, which can have up to 4 GiB of anything. Expected: its content is not read. */
    @Test
    void theContentOfASkippableFrameIsNotRead() throws IOException {
        byte[] data = json(2000);
        List<Frame> frames = parse(compress(data, 1000, 3));
        frames.add(1, new Frame(skippableFrame(500 * K), 0, null));
        MemorySource source = new MemorySource(SeekableFiles.file(frames, false));
        try (ZstdSeekableInputStream in = new ZstdSeekableInputStream(source)) {
            assertArrayEquals(data, readAll(in));
        }
        assertTrue(source.bytesRead < 5000, "read " + source.bytesRead);
    }

    private static byte[] skippableFrame(int size) {
        return ByteBuffer.allocate(8 + size).order(ByteOrder.LITTLE_ENDIAN).putInt(0x184D2A50).putInt(size).array();
    }

    // ---------------------------------------------------------------- crashes

    @Test
    void fileWithoutSeekTableIsRefused() throws IOException {
        byte[] file = compress(json(400 * K), FRAME_SIZE, 3);
        for (int size : new int[] {0, 5, 100, file.length - 1}) {
            ZstdIOException e = assertThrows(ZstdIOException.class, () -> open(Arrays.copyOf(file, size)));
            assertEquals(Zstd.errPrefixUnknown(), e.getErrorCode());
            assertTrue(e.getMessage().contains("seek table"));
        }
    }

    /** Scenario: cut a file written with flushes, as a crash does. Expected: repair recovers all up to the last flush. */
    @Test
    void repairRecoversEverythingUpToTheLastFlush() throws IOException {
        byte[] data = json(700 * K);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        List<int[]> flushed = new ArrayList<>(); // file size, data size
        flushed.add(new int[] {0, 0});
        ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes, 3, FRAME_SIZE);
        for (int from = 0; from < data.length; from += 20 * K) {
            out.write(data, from, 20 * K);
            out.flush();
            flushed.add(new int[] {bytes.size(), from + 20 * K});
        }
        byte[] crashed = bytes.toByteArray();
        out.close();
        List<Frame> original = parse(bytes.toByteArray());

        List<Integer> cuts = new ArrayList<>(Arrays.asList(crashed.length, 0, 3));
        Random random = new Random(4);
        for (int i = 0; i < 40; i++) {
            cuts.add(random.nextInt(crashed.length));
        }
        for (int cut : cuts) {
            Repaired repaired = repair(Arrays.copyOf(crashed, cut), true);
            int atLeast = 0;
            for (int[] flush : flushed) {
                if (flush[0] <= cut) {
                    atLeast = flush[1];
                }
            }
            assertTrue(repaired.size >= atLeast && repaired.size <= atLeast + 20 * K, "cut at " + cut + ": " + repaired.size);
            List<Frame> frames = parse(repaired.file);
            assertEquals(repaired.size, frames.stream().mapToLong(frame -> frame.dataSize).sum());
            // Complete frames are copied, not compressed again.
            for (int i = 0; i < frames.size() - 1; i++) {
                assertArrayEquals(original.get(i).compressed, frames.get(i).compressed);
            }
            try (ZstdSeekableInputStream in = open(repaired.file)) {
                assertArrayEquals(Arrays.copyOf(data, (int) repaired.size), readAll(in));
            }
        }
    }

    @Test
    void repairRecoversWhatIsBeforeACorruptedBlock() throws IOException {
        byte[] data = json(200 * K);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes);
        out.write(data, 0, 60 * K);
        out.flush();
        int good = bytes.size();
        out.write(data, 60 * K, 140 * K);
        out.close();
        byte[] file = bytes.toByteArray();
        file[good] = 7; // a block of the reserved type, which is always an error
        Repaired repaired = repair(file, false);
        assertEquals(60 * K, repaired.size);
        try (ZstdSeekableInputStream in = open(repaired.file)) {
            assertArrayEquals(Arrays.copyOf(data, 60 * K), readAll(in));
        }
    }

    @Test
    void repairLeavesACompleteFileAndRefusesWhatIsNotZstd() throws IOException {
        byte[] file = compress(json(650 * K), FRAME_SIZE, 3);
        Repaired repaired = repair(file, false);
        assertEquals(650 * K, repaired.size);
        assertArrayEquals(file, repaired.file);
        ZstdIOException e = assertThrows(ZstdIOException.class, () -> repair("this is not zstd data".getBytes(UTF_8), false));
        assertEquals(Zstd.errPrefixUnknown(), e.getErrorCode());
        assertTrue(e.getMessage().startsWith("Nothing to recover: "));
    }

    @Test
    void repairWorksFromFileToFile(@TempDir Path dir) throws IOException {
        byte[] data = json(500 * K);
        byte[] file = compress(data, FRAME_SIZE, 3);
        Path damaged = dir.resolve("damaged.zst");
        Path fixed = dir.resolve("fixed.zst");
        Files.write(damaged, Arrays.copyOf(file, file.length - 10));
        try (FileChannel from = FileChannel.open(damaged);
             ZstdSeekableOutputStream to = new ZstdSeekableOutputStream(openForWrite(fixed))) {
            assertEquals(data.length, ZstdSeekableOutputStream.repair(from, to));
        }
        try (ZstdSeekableInputStream in = new ZstdSeekableInputStream(FileChannel.open(fixed))) {
            assertArrayEquals(data, readAll(in));
        }
    }

    /** Scenario: repair into a stream that has data, in a frame that is still open, then write more. Expected: all of it, in order. */
    @Test
    void repairAppendsToTheDataOfTheDestination() throws IOException {
        byte[] data = json(700 * K);
        byte[] file = compress(slice(data, 1000, 650 * K), FRAME_SIZE, 3);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZstdSeekableOutputStream to = new ZstdSeekableOutputStream(bytes, 3, 0, 0, true, false)) {
            to.write(data, 0, 1000);
            // Cut in the last frame, so that both ways are used: copied, and compressed again.
            MemorySource cut = new MemorySource(Arrays.copyOf(file, file.length - 100));
            long recovered = ZstdSeekableOutputStream.repair(cut, to);
            assertTrue(recovered >= 600 * K, "recovered " + recovered);
            assertEquals(1000 + recovered, to.position());
            to.write(data, (int) to.position(), 2000);
            assertEquals(3000 + recovered, to.position());
        }
        try (ZstdSeekableInputStream in = open(bytes.toByteArray())) {
            assertEquals(1000, in.getFrameSize(0));
            assertArrayEquals(Arrays.copyOf(data, (int) in.size()), readAll(in));
        }
    }

    @Test
    void failedWriteStopsTheStreamAndLeavesTheOutputAsACrashDoes() throws IOException {
        byte[] data = json(650 * K);
        FailingOutput bytes = new FailingOutput();
        ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes, 3, FRAME_SIZE);
        out.write(data, 0, 400 * K);
        out.flush();
        bytes.full = true;
        assertEquals("disk full", assertThrows(IOException.class, () -> out.write(data, 400 * K, 250 * K)).getMessage());
        bytes.full = false;
        assertThrows(IOException.class, () -> out.write(1));
        assertThrows(IOException.class, out::flush);
        out.close();
        assertTrue(bytes.closed);
        assertArrayEquals(Arrays.copyOf(data, 400 * K), decompressAll(bytes.written.toByteArray(), true));
    }

    @Test
    void closedStreamsRefuseToWorkAndCloseAgainQuietly() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes);
        out.close();
        int size = bytes.size();
        out.close();
        assertEquals(size, bytes.size());
        assertThrows(IOException.class, () -> out.write(1));
        ZstdSeekableInputStream in = open(bytes.toByteArray());
        in.close();
        in.close();
        assertThrows(IOException.class, in::read);
        assertThrows(IOException.class, () -> in.getFrameSize(0));
    }
}
