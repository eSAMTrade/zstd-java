package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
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
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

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

    private static final int K = 1024;
    private static final int BLOCK_SIZE = 128 * K;
    private static final int FRAME_SIZE = 300 * K; // two blocks and a partial one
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
        assertThrows(ZstdIOException.class, () -> repair("this is not zstd data".getBytes(UTF_8), false));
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

    // ---------------------------------------------------------------- data

    /** A JSON array of exactly the given size: order book updates, then padding inside the last string. */
    private static byte[] json(int size) {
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

    // ---------------------------------------------------------------- an independent reader of the format

    private static final class Frame {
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
            ByteBuffer b = ByteBuffer.wrap(compressed).order(ByteOrder.LITTLE_ENDIAN);
            assertEquals(0xFD2FB528, b.getInt());
            int descriptor = b.get() & 0xFF;
            int singleSegment = (descriptor >> 5) & 1;
            int contentSize = descriptor >> 6 == 0 ? singleSegment : 1 << (descriptor >> 6);
            skip(b, 1 - singleSegment + new int[] {0, 1, 2, 4}[descriptor & 3] + contentSize);
            int count = 0;
            boolean last = false;
            while (!last) {
                int header = (b.get() & 0xFF) | (b.get() & 0xFF) << 8 | (b.get() & 0xFF) << 16;
                last = (header & 1) == 1;
                boolean isRle = ((header >> 1) & 3) == 1;
                skip(b, isRle ? 1 : header >> 3);
                count++;
            }
            if ((descriptor & 4) != 0) {
                skip(b, 4);
            }
            assertFalse(b.hasRemaining(), "the frame ends where the seek table says");
            return count;
        }
    }

    /** Through Buffer: ByteBuffer has its own position(int) only since Java 9. */
    private static void skip(Buffer b, int count) {
        b.position(b.position() + count);
    }

    /** Splits a file into its frames, by the seek table at its end. */
    private static List<Frame> parse(byte[] file) {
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

    private static int[] dataSizes(List<Frame> frames) {
        return frames.stream().mapToInt(frame -> frame.dataSize).toArray();
    }

    /** The data of the frames, each decompressed alone. */
    private static byte[] concat(List<Frame> frames) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Frame frame : frames) {
            out.write(frame.data());
        }
        return out.toByteArray();
    }

    /** With the plain zstd stream, which knows nothing about seek tables. */
    private static byte[] decompressAll(byte[] file, boolean continuous) throws IOException {
        try (InputStream in = new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(file)).setContinuous(continuous)) {
            return readAll(in);
        }
    }

    // ---------------------------------------------------------------- helpers

    private interface Opener {
        ZstdSeekableOutputStream open(OutputStream out) throws IOException;
    }

    private static byte[] write(byte[] data, Opener opener) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZstdSeekableOutputStream out = opener.open(bytes)) {
            out.write(data);
        }
        return bytes.toByteArray();
    }

    private static byte[] compress(byte[] data, int frameSize, int level) throws IOException {
        return compress(data, frameSize, level, 1000, 0, false);
    }

    private static byte[] compress(byte[] data, int frameSize, int level, int writeSize, int blockSize, boolean checksum)
            throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes, level, frameSize, blockSize, checksum, false)) {
            for (int from = 0; from < data.length; from += writeSize) {
                out.write(data, from, Math.min(writeSize, data.length - from));
            }
        }
        return bytes.toByteArray();
    }

    private static final class Repaired {
        final long size;
        final byte[] file;

        Repaired(long size, byte[] file) {
            this.size = size;
            this.file = file;
        }
    }

    private static Repaired repair(byte[] damaged, boolean checksum) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        long size;
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes, 3, 0, 0, checksum, false)) {
            size = ZstdSeekableOutputStream.repair(new MemorySource(damaged), out);
        }
        return new Repaired(size, bytes.toByteArray());
    }

    private static ZstdSeekableInputStream open(byte[] file) throws IOException {
        return new ZstdSeekableInputStream(new MemorySource(file));
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[10000];
        for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static byte[] readAt(ZstdSeekableInputStream in, long position, int size) throws IOException {
        in.seek(position);
        byte[] result = new byte[size];
        new DataInputStream(in).readFully(result);
        return result;
    }

    private static byte[] slice(byte[] data, int from, int count) {
        return Arrays.copyOfRange(data, from, from + count);
    }

    private static FileChannel openForWrite(Path file) throws IOException {
        return FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    }

    /** Any storage can be a source; this one also counts what is read from it, may give little at a time, or fail. */
    private static final class MemorySource implements SeekableByteChannel {
        private final byte[] bytes;
        private long at;
        private boolean closed;
        int maxRead = Integer.MAX_VALUE;
        long bytesRead;
        IOException failure;

        MemorySource(byte[] bytes) {
            this.bytes = bytes;
        }

        @Override
        public int read(ByteBuffer dst) throws IOException {
            if (failure != null) {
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

    private static final class FailingOutput extends OutputStream {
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
}
