package com.esamtrade.zstd;

import com.esamtrade.zstd.SeekableFiles.FailingOutput;
import com.esamtrade.zstd.SeekableFiles.Frame;
import com.esamtrade.zstd.SeekableFiles.MemorySource;
import com.esamtrade.zstd.SeekableFiles.Opener;
import com.esamtrade.zstd.SeekableFiles.Repaired;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.SyncFailedException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.Channels;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.NonReadableChannelException;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static com.esamtrade.zstd.CodecFixtures.NOISE;
import static com.esamtrade.zstd.CodecFixtures.bytes;
import static com.esamtrade.zstd.CodecFixtures.direct;
import static com.esamtrade.zstd.CodecFixtures.source;
import static com.esamtrade.zstd.CodecFixtures.target;
import static com.esamtrade.zstd.SeekableFiles.BLOCK_SIZE;
import static com.esamtrade.zstd.SeekableFiles.FRAME_SIZE;
import static com.esamtrade.zstd.SeekableFiles.K;
import static com.esamtrade.zstd.SeekableFiles.blockStarts;
import static com.esamtrade.zstd.SeekableFiles.compress;
import static com.esamtrade.zstd.SeekableFiles.concat;
import static com.esamtrade.zstd.SeekableFiles.dataSizes;
import static com.esamtrade.zstd.SeekableFiles.decompressAll;
import static com.esamtrade.zstd.SeekableFiles.join;
import static com.esamtrade.zstd.SeekableFiles.json;
import static com.esamtrade.zstd.SeekableFiles.open;
import static com.esamtrade.zstd.SeekableFiles.openForWrite;
import static com.esamtrade.zstd.SeekableFiles.parse;
import static com.esamtrade.zstd.SeekableFiles.random;
import static com.esamtrade.zstd.SeekableFiles.readAll;
import static com.esamtrade.zstd.SeekableFiles.readAt;
import static com.esamtrade.zstd.SeekableFiles.repair;
import static com.esamtrade.zstd.SeekableFiles.slice;
import static com.esamtrade.zstd.SeekableFiles.unchecked;
import static com.esamtrade.zstd.SeekableFiles.write;
import static com.esamtrade.zstd.SettingsFixtures.Writer;
import static com.esamtrade.zstd.SettingsFixtures.readStream;
import static com.esamtrade.zstd.SettingsFixtures.reader;
import static com.esamtrade.zstd.SettingsFixtures.writer;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Black box tests of writing the seekable format, and of repair: what comes out is checked as bytes, with a reader of the format of the tests. */
class ZstdSeekableOutputStreamTest {

    private static final int DEFAULT_FRAME_SIZE = 16 * 1024 * K;

    private static final boolean IS_LINUX = "Linux".equals(System.getProperty("os.name"));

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
        assertThrows(IllegalArgumentException.class, () -> new ZstdSeekableOutputStream(bytes, 3, -1));
        assertThrows(IllegalArgumentException.class, () -> new ZstdSeekableOutputStream(bytes, 3, (1 << 30) + 1));
        assertThrows(IllegalArgumentException.class, () -> new ZstdSeekableOutputStream(bytes, 3, 0, 1023, false, false));
        assertThrows(IllegalArgumentException.class, () -> new ZstdSeekableOutputStream(bytes, 3, 0, BLOCK_SIZE + 1, false, false));
    }

    @Test
    void aLevelOutsideTheRangeOfZstdIsRefused() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int max = Zstd.maxCompressionLevel();
        int min = Zstd.minCompressionLevel();

        assertThrows(IllegalArgumentException.class, () -> new ZstdSeekableOutputStream(bytes, max + 1));
        assertThrows(IllegalArgumentException.class, () -> new ZstdSeekableOutputStream(bytes, min - 1));
        assertThrows(IllegalArgumentException.class, () -> new ZstdSeekableOutputStream(Channels.newChannel(bytes), max + 1));
        new ZstdSeekableOutputStream(bytes, max).close();
        new ZstdSeekableOutputStream(bytes, min).close();
    }

    /** Scenario: the constructors with fewer settings. Expected: level 3, frames of 16 MiB, checksums; 0 as in C. */
    @Test
    void defaults() throws IOException {
        byte[] data = json(17 * 1024 * K);
        byte[] file = write(data, ZstdSeekableOutputStream::new);
        List<Frame> frames = parse(file);
        assertArrayEquals(new int[] {DEFAULT_FRAME_SIZE, 1024 * K}, dataSizes(frames));
        assertTrue(frames.stream().allMatch(frame -> frame.checksum != null));

        assertArrayEquals(file, write(data, out -> new ZstdSeekableOutputStream(out, 3)));
        assertArrayEquals(file, write(data, out -> new ZstdSeekableOutputStream(out, 0, DEFAULT_FRAME_SIZE)));
        assertArrayEquals(file, write(data, out -> new ZstdSeekableOutputStream(Channels.newChannel(out))));
        assertArrayEquals(file, write(data, out -> new ZstdSeekableOutputStream(Channels.newChannel(out), 3)));
        assertArrayEquals(file, write(data, out -> new ZstdSeekableOutputStream(out, 3, DEFAULT_FRAME_SIZE, 0, true, false)));
        assertArrayEquals(file, write(data,
            out -> new ZstdSeekableOutputStream(Channels.newChannel(out), 3, DEFAULT_FRAME_SIZE, BLOCK_SIZE, true, false)));
        assertArrayEquals(file, write(data, out -> new ZstdSeekableOutputStream(out, 3, DEFAULT_FRAME_SIZE, false)));
        assertArrayEquals(file, write(data, out -> new ZstdSeekableOutputStream(Channels.newChannel(out), 3, DEFAULT_FRAME_SIZE, false)));
        // Frame size 0 is the largest frame, so everything is in one.
        assertArrayEquals(new int[] {data.length}, dataSizes(parse(write(data, out -> new ZstdSeekableOutputStream(out, 3, 0)))));
    }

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

    static Stream<Arguments> waitingForAFlush() {
        return Stream.of(
            opener("all arguments", out -> new ZstdSeekableOutputStream(out, 3, FRAME_SIZE, 0, false, true)),
            opener("(out, level, frameSize, true)", out -> new ZstdSeekableOutputStream(out, 3, FRAME_SIZE, true)),
            opener("(channel, level, frameSize, true)", out -> new ZstdSeekableOutputStream(Channels.newChannel(out), 3, FRAME_SIZE, true)));
    }

    @ParameterizedTest
    @MethodSource("waitingForAFlush")
    void waitingForAFlushNeverCutsARecord(Opener opener) throws IOException {
        StringBuilder written = new StringBuilder();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZstdSeekableOutputStream out = opener.open(bytes)) {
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

    static Stream<Arguments> frameEnds() {
        return Stream.of(false, true).flatMap(wait -> {
            int[] frameSizes = wait ? new int[] {FRAME_SIZE + 1000} : new int[] {FRAME_SIZE, 1000};
            Opener toStream = out -> new ZstdSeekableOutputStream(out, 3, FRAME_SIZE, wait);
            Opener toChannel = out -> new ZstdSeekableOutputStream(Channels.newChannel(out), 3, FRAME_SIZE, wait);
            return Stream.of(
                Arguments.of(Named.of("stream, wait " + wait, toStream), frameSizes),
                Arguments.of(Named.of("channel, wait " + wait, toChannel), frameSizes));
        });
    }

    /** Scenario: more than a frame size of data in one write, then close. Expected: cut only if it does not wait for a flush. */
    @ParameterizedTest
    @MethodSource("frameEnds")
    void aFrameEndsAtTheFrameSizeUnlessItWaitsForAFlush(Opener opener, int[] frameSizes) throws IOException {
        byte[] data = json(FRAME_SIZE + 1000);

        byte[] file = write(data, opener);

        assertArrayEquals(frameSizes, dataSizes(parse(file)));
        assertArrayEquals(data, decompressAll(file, false));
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

    @Test
    void syncIsRefusedWhenTheOutputIsNotAFile() throws IOException {
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(new ByteArrayOutputStream())) {
            assertThrows(UnsupportedOperationException.class, out::sync);
        }
    }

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

    @ParameterizedTest
    @ValueSource(ints = {1000, FRAME_SIZE})
    void everyFinishedFrameOfACrashedFileHasAChecksum(int frameSize) throws IOException {
        Crashed crashed = new Crashed(frameSize);

        int start = 0;
        for (Frame frame : crashed.finished) {
            byte[] inTheFile = slice(crashed.file, start, frame.compressed.length);
            assertTrue(SettingsFixtures.FrameHeader.parse(inTheFile).checksum);
            start += inTheFile.length;
        }
        assertArrayEquals(crashed.data, decompressAll(crashed.file, true));
    }

    @ParameterizedTest
    @ValueSource(ints = {1000, FRAME_SIZE})
    void aPlainReaderRefusesAFlippedBitInACrashedFile(int frameSize) throws IOException {
        byte[] damaged = new Crashed(frameSize).damaged(1);

        ZstdIOException e = assertThrows(ZstdIOException.class, () -> decompressAll(damaged, true));

        assertEquals(Zstd.errChecksumWrong(), e.getErrorCode());
    }

    @Test
    void aFrameWithACorruptedBlockIsSkippedWhole() throws IOException {
        Repaired repaired = repair(withACorruptedSecondBlock(json(200 * K), 60 * K), false);

        assertEquals(0, repaired.size);
        assertEquals(1, repaired.result.getDamagedRanges().size());
    }

    @Test
    void whatIsBeforeACorruptedBlockCanBeKept() throws IOException {
        byte[] data = json(200 * K);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes)) {
            MemorySource source = new MemorySource(withACorruptedSecondBlock(data, 60 * K));
            ZstdSeekableOutputStream.repair(source, out, ZstdRepairMode.KEEP_DAMAGED);
        }

        assertArrayEquals(Arrays.copyOf(data, 60 * K), decompressAll(bytes.toByteArray(), false));
    }

    static Stream<Arguments> damage() {
        return Stream.of(ZstdRepairMode.values()).flatMap(mode -> Stream.of(Damage.values())
            // What is kept before the error of a wrong block size is not specified.
            .filter(damage -> mode != ZstdRepairMode.KEEP_DAMAGED || damage != Damage.BLOCK_SIZE)
            .flatMap(damage -> Stream.of(1000, FRAME_SIZE).flatMap(frameSize -> Stream.of(false, true)
                .map(complete -> Arguments.of(mode, damage, frameSize, complete)))));
    }

    /** Scenario: one damaged frame, each of them in turn, in a file with a seek table or left without one by a crash. */
    @ParameterizedTest(name = "{0}, {1}, frames of {2}, complete {3}")
    @MethodSource("damage")
    void repairReportsOneDamagedFrameAsItsModeSays(ZstdRepairMode mode, Damage damage, int frameSize, boolean complete) throws IOException {
        Damageable file = new Damageable(frameSize, complete);
        for (int frame = 0; frame < file.frames.size(); frame++) {
            assertRepair(file, mode, damage, frame);
        }
    }

    static Stream<Arguments> twoDamagedFrames() {
        return Stream.of(ZstdRepairMode.values()).flatMap(mode -> Stream.of(Damage.CHECKSUM, Damage.BLOCK_TYPE, Damage.MAGIC)
            .flatMap(damage -> Stream.of(new int[] {0, 1}, new int[] {0, 2}, new int[] {1, 2})
                .map(frames -> Arguments.of(mode, damage, frames[0], frames[1]))));
    }

    @ParameterizedTest(name = "{0}, {1}, frames {2} and {3}")
    @MethodSource("twoDamagedFrames")
    void repairReportsTwoDamagedFramesInFileOrder(ZstdRepairMode mode, Damage damage, int first, int second) throws IOException {
        assertRepair(new Damageable(1000, false), mode, damage, first, second);
    }

    @ParameterizedTest
    @EnumSource
    void aCutLastFrameKeepsWhatDecompresses(ZstdRepairMode mode) throws IOException {
        Damageable file = new Damageable(FRAME_SIZE, false);

        assertRepair(file, mode, Damage.CHECKSUM);
    }

    /** Scenario: a damaged frame, and a last frame that ends inside its first block. */
    @ParameterizedTest
    @EnumSource(names = {"SKIP_DAMAGED", "KEEP_DAMAGED"})
    void aCutInsideABlockIsReportedWithADamagedFrame(ZstdRepairMode mode) throws IOException {
        Damageable file = new Damageable(FRAME_SIZE, false);
        byte[] damaged = Arrays.copyOf(file.damage(Damage.CHECKSUM, 1), file.getStart(3) + 200);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        ZstdRepairResult result = repairInto(bytes, damaged, mode);

        byte[] recovered = decompressAll(bytes.toByteArray(), false);
        ByteArrayOutputStream finished = new ByteArrayOutputStream();
        finished.write(file.getData(0));
        if (mode == ZstdRepairMode.KEEP_DAMAGED) {
            finished.write(file.getData(1));
        }
        finished.write(file.getData(2));
        assertArrayEquals(finished.toByteArray(), Arrays.copyOf(recovered, finished.size()));
        assertTrue(recovered.length - finished.size() < 200, "no more than the source has: " + recovered.length);
        assertArrayEquals(slice(file.data, 3 * FRAME_SIZE, recovered.length - finished.size()),
            slice(recovered, finished.size(), recovered.length - finished.size()));
        assertEquals(recovered.length, result.getRecoveredSize());
        assertEquals(2 * FRAME_SIZE, result.getVerifiedSize());
        assertEquals(1, result.getDamagedRanges().size());
        assertTrue(result.isLastFrameCut());
    }

    @ParameterizedTest
    @EnumSource(names = {"SKIP_DAMAGED", "KEEP_DAMAGED"})
    void aFileWithOnlyDamagedFramesIsAResultNotAnError(ZstdRepairMode mode) throws IOException {
        Damageable file = new Damageable(1000, true);

        assertRepair(file, mode, Damage.CHECKSUM, 0, 1, 2, 3);
    }

    @Test
    void stoppingAtTheFirstFrameOfAFileWithOnlyDamagedFramesRecoversNothing() throws IOException {
        Damageable file = new Damageable(1000, true);

        assertRepair(file, ZstdRepairMode.STOP_AT_DAMAGED, Damage.CHECKSUM, 0, 1, 2, 3);
    }

    @ParameterizedTest
    @EnumSource
    void framesWithoutAChecksumAreRecoveredButNotVerified(ZstdRepairMode mode) throws IOException {
        byte[] data = random(3500, 31);
        byte[] file = compress(data, 1000, 3, 1000, 0, false);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        ZstdRepairResult result = repairInto(bytes, file, mode);

        assertArrayEquals(data, decompressAll(bytes.toByteArray(), false));
        assertEquals(data.length, result.getRecoveredSize());
        assertEquals(0, result.getVerifiedSize());
        assertTrue(result.getDamagedRanges().isEmpty());
        assertFalse(result.isLastFrameCut());
    }

    @ParameterizedTest
    @EnumSource
    void aFrameWithoutAChecksumThatCannotBeDecompressedIsDamaged(ZstdRepairMode mode) throws IOException {
        byte[] file = compress(random(3500, 31), 1000, 3, 1000, 0, false);
        List<Frame> frames = parse(file);
        byte[] damaged = file.clone();
        Damage.BLOCK_TYPE.apply(damaged, frames.get(0).compressed.length, frames.get(1).compressed);

        ZstdRepairResult result = repairInto(new ByteArrayOutputStream(), damaged, mode);

        ZstdRepairResult.DamagedRange range = result.getDamagedRanges().get(0);
        assertEquals(frames.get(0).compressed.length, range.getSourcePosition());
        assertEquals(frames.get(1).compressed.length, range.getSourceSize());
        assertEquals(0, result.getVerifiedSize());
    }

    static Stream<Arguments> damageAroundNestedFrames() {
        return Stream.of(ZstdRepairMode.SKIP_DAMAGED, ZstdRepairMode.KEEP_DAMAGED)
            .flatMap(mode -> Stream.of(Damage.MAGIC, Damage.DESCRIPTOR, Damage.BLOCK_TYPE, Damage.BLOCK_SIZE)
                .filter(damage -> mode == ZstdRepairMode.SKIP_DAMAGED || damage != Damage.BLOCK_SIZE)
                .flatMap(damage -> Stream.of(false, true).map(complete -> Arguments.of(mode, damage, complete))));
    }

    /** The data holds whole zstd frames, stored as they are: after a damaged header they must not be taken for frames of the file. */
    @ParameterizedTest(name = "{0}, {1}, complete {2}")
    @MethodSource("damageAroundNestedFrames")
    void framesInTheDataAreNotTakenForFramesOfTheFile(ZstdRepairMode mode, Damage damage, boolean complete) throws IOException {
        Damageable file = new Damageable(framesInFrames(), 1000, complete);
        byte[] nested = Zstd.compress(random(300, 40));
        assertTrue(indexOf(file.frames.get(0).compressed, nested) > 0, "the nested frame is in the file as it is");

        for (int frame = 0; frame < 3; frame++) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();

            ZstdRepairResult result = repairInto(bytes, file.damage(damage, frame), mode);

            ZstdRepairResult.DamagedRange range = result.getDamagedRanges().get(0);
            assertEquals(1, result.getDamagedRanges().size());
            assertEquals(file.getStart(frame), range.getSourcePosition());
            assertEquals(file.frames.get(frame).compressed.length, range.getSourceSize());
            assertArrayEquals(file.getDataWithout(frame), decompressAll(bytes.toByteArray(), false));
        }
    }

    @ParameterizedTest
    @EnumSource
    void anEmptySourceHasNothingToReport(ZstdRepairMode mode) throws IOException {
        ZstdRepairResult result = repairInto(new ByteArrayOutputStream(), new byte[0], mode);

        assertEquals(0, result.getRecoveredSize());
        assertEquals(0, result.getVerifiedSize());
        assertTrue(result.getDamagedRanges().isEmpty());
        assertFalse(result.isLastFrameCut());
    }

    @ParameterizedTest
    @EnumSource
    void aSourceWithoutAnyFrameIsAnError(ZstdRepairMode mode) {
        byte[] garbage = "this is not zstd data".getBytes(UTF_8);

        assertThrows(ZstdIOException.class, () -> repairInto(new ByteArrayOutputStream(), garbage, mode));
    }

    @Test
    void repairNeedsItsMode() throws IOException {
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(new ByteArrayOutputStream())) {
            assertThrows(NullPointerException.class, () -> ZstdSeekableOutputStream.repair(new MemorySource(new byte[0]), out, null));
        }
    }

    @Test
    void repairWithoutAModeSkipsDamagedFrames() throws IOException {
        Damageable file = new Damageable(1000, false);

        Repaired repaired = repair(file.damage(Damage.CHECKSUM, 1), true);

        assertArrayEquals(file.getDataWithout(1), decompressAll(repaired.file, false));
        assertEquals(1, repaired.result.getDamagedRanges().size());
    }

    /** Scenario: the source fails at each of its reads in turn, also those that look for the next frame after a damaged header. */
    @ParameterizedTest
    @EnumSource
    void anErrorOfTheSourceIsThrownAndNotReportedAsDamage(ZstdRepairMode mode) throws IOException {
        byte[] damaged = new Damageable(1000, false).damage(Damage.MAGIC, 1);
        IOException failure = new IOException("network down");
        int reads = 0;
        for (boolean failed = true; failed; reads++) {
            MemorySource source = new MemorySource(damaged);
            source.maxRead = 200;
            source.failure = failure;
            source.readsBeforeFailure = reads;
            try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(new ByteArrayOutputStream())) {
                ZstdSeekableOutputStream.repair(source, out, mode);
                failed = false;
            } catch (IOException e) {
                assertSame(failure, e, "read " + reads);
            }
        }
        assertTrue(reads > 3, "reads " + reads);
    }

    @ParameterizedTest
    @EnumSource
    void anErrorOfTheDestinationIsThrown(ZstdRepairMode mode) throws IOException {
        byte[] file = new Damageable(FRAME_SIZE, false).damage(Damage.CHECKSUM, 1);
        FailingOutput full = new FailingOutput();
        full.full = true;
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(full)) {
            IOException e = assertThrows(IOException.class, () -> ZstdSeekableOutputStream.repair(new MemorySource(file), out, mode));

            assertEquals("disk full", e.getMessage());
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
            assertEquals(data.length, ZstdSeekableOutputStream.repair(from, to).getRecoveredSize());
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
            long recovered = ZstdSeekableOutputStream.repair(cut, to).getRecoveredSize();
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

    static Stream<Arguments> seekableWritersByDefault() {
        return Stream.of(
            writer("(out)", d -> SeekableFiles.write(d, ZstdSeekableOutputStream::new)),
            writer("(out, level)", d -> SeekableFiles.write(d, out -> new ZstdSeekableOutputStream(out, 3))),
            writer("(out, level, frameSize)", d -> SeekableFiles.write(d, out -> new ZstdSeekableOutputStream(out, 3, 600))),
            writer("(channel)", d -> writeToChannel(d, ZstdSeekableOutputStream::new)),
            writer("(channel, level)", d -> writeToChannel(d, out -> new ZstdSeekableOutputStream(out, 3))),
            writer("(channel, level, frameSize)", d -> writeToChannel(d, out -> new ZstdSeekableOutputStream(out, 3, 600))),
            writer("(out, level, frameSize, wait)", d -> SeekableFiles.write(d, out -> new ZstdSeekableOutputStream(out, 3, 600, true))),
            writer("(channel, level, frameSize, wait)", d -> writeToChannel(d, out -> new ZstdSeekableOutputStream(out, 3, 600, true))),
            writer("all arguments, checksum true", d -> SeekableFiles.compress(d, 600, 3, 1000, 0, true)));
    }

    @ParameterizedTest
    @MethodSource("seekableWritersByDefault")
    void aSeekableFileHasBothChecksums(Writer writer) throws Exception {
        byte[] file = writer.write(NOISE);

        for (SeekableFiles.Frame frame : SeekableFiles.parse(file)) {
            assertTrue(frame.checksum != null, "checksum in the seek table");
            assertTrue(SettingsFixtures.FrameHeader.parse(frame.compressed).checksum, "checksum of the frame");
        }
    }

    @Test
    void aSeekableFileWithoutChecksumHasNeither() throws IOException {
        byte[] file = SeekableFiles.compress(NOISE, 600, 3, 1000, 0, false);

        for (SeekableFiles.Frame frame : SeekableFiles.parse(file)) {
            assertTrue(frame.checksum == null, "no checksum in the seek table");
            assertFalse(SettingsFixtures.FrameHeader.parse(frame.compressed).checksum, "no checksum of the frame");
        }
    }

    /** The plain readers know nothing about the seek table: the checksum of the frame is what they have. */
    @Test
    void aPlainReaderReportsAChangedByteOfASeekableFile() throws IOException {
        byte[] file = SeekableFiles.write(NOISE, ZstdSeekableOutputStream::new);
        file[file.length / 2] ^= 1;

        assertThrows(ZstdIOException.class, () -> readStream(new ZstdInputStream(new ByteArrayInputStream(file))));
    }

    /** Scenario: open files that have data, in all the ways that keep it. Expected: refused, and the file stays as it was. */
    @Test
    void aFileWithDataIsNeitherWrittenOverNorAppendedTo(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("data.zst");
        byte[] old = compress(json(200 * K), FRAME_SIZE, 3);
        Files.write(file, old);
        try (FileChannel over = openForWrite(file);
             FileChannel append = FileChannel.open(file, StandardOpenOption.APPEND);
             FileOutputStream appendStream = new FileOutputStream(file.toFile(), true)) {
            assertThrows(IllegalArgumentException.class, () -> new ZstdSeekableOutputStream(over));
            assertThrows(IllegalArgumentException.class, () -> new ZstdSeekableOutputStream(append));
            assertThrows(IllegalArgumentException.class, () -> new ZstdSeekableOutputStream(appendStream));
        }
        assertArrayEquals(old, Files.readAllBytes(file));
        // An empty file, but the first byte would not be at its start.
        try (FileChannel moved = openForWrite(dir.resolve("empty.zst"))) {
            moved.position(10);
            assertThrows(IllegalArgumentException.class, () -> new ZstdSeekableOutputStream(moved));
        }
        try (FileOutputStream moved = new FileOutputStream(dir.resolve("empty.zst").toFile())) {
            moved.getChannel().position(10);
            assertThrows(IllegalArgumentException.class, () -> new ZstdSeekableOutputStream(moved));
        }
    }

    /** Scenario: a FileOutputStream that is not a file. Expected: a pipe works, although it has no position, and so does a device. */
    @Test
    void aFileOutputStreamCanBeAPipeOrADevice(@TempDir Path dir) throws Exception {
        assumeTrue(IS_LINUX);
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(new FileOutputStream("/dev/null"))) {
            out.write(1);
        }
        byte[] data = json(1000);
        Path pipe = dir.resolve("pipe");
        Path copy = dir.resolve("copy.zst");
        assertEquals(0, runToTheEnd(new ProcessBuilder("mkfifo", pipe.toString()).start()));
        Process reader = new ProcessBuilder("cat", pipe.toString()).redirectOutput(copy.toFile()).start();
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(new FileOutputStream(pipe.toFile()))) {
            out.write(data);
        }
        assertEquals(0, runToTheEnd(reader));
        assertArrayEquals(compress(data, 0, 3, 1000, 0, true), Files.readAllBytes(copy));
    }

    @Test
    void aFileIsReplacedWhenItIsOpenedToBeEmptied(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("data.zst");
        byte[] data = json(10 * K);
        for (int i = 0; i < 2; i++) {
            Files.write(file, compress(json(200 * K), FRAME_SIZE, 3));
            try (ZstdSeekableOutputStream out = i == 0 ? new ZstdSeekableOutputStream(new FileOutputStream(file.toFile()))
                    : new ZstdSeekableOutputStream(FileChannel.open(file, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING))) {
                out.write(data);
            }
            assertArrayEquals(compress(data, 0, 3, 1000, 0, true), Files.readAllBytes(file));
        }
    }

    /** Scenario: the output closes the stream that writes to it, at a write, a flush or its own close. Expected: no crash of the JVM. */
    @Test
    void anOutputCanCloseTheStreamThatWritesToIt() throws IOException {
        byte[] data = random(FRAME_SIZE, 7);
        ClosingOutput atWrite = new ClosingOutput();
        atWrite.closeAtWrite = true;
        assertThrows(AsynchronousCloseException.class, () -> atWrite.zstd.write(data));
        assertFalse(atWrite.zstd.isOpen());
        assertThrows(ClosedChannelException.class, () -> atWrite.zstd.write(data));
        atWrite.zstd.close();
        assertEquals(1, atWrite.closed);

        ClosingOutput atFlush = new ClosingOutput();
        atFlush.closeAtFlush = true;
        atFlush.zstd.write(data);
        atFlush.zstd.flush();
        assertFalse(atFlush.zstd.isOpen());
        assertArrayEquals(data, decompressAll(atFlush.written.toByteArray(), true));

        ClosingOutput atClose = new ClosingOutput();
        atClose.zstd.write(data);
        atClose.zstd.close();
        assertEquals(1, atClose.closed);
        try (ZstdSeekableInputStream in = open(atClose.written.toByteArray())) {
            assertArrayEquals(data, readAll(in));
        }

        ClosingOutput atEnd = new ClosingOutput();
        atEnd.zstd.write(data);
        atEnd.closeAtWrite = true;
        atEnd.zstd.close();
        assertEquals(1, atEnd.closed);
    }

    /** Scenario: the disk becomes full in the middle of a write. Expected: the error of the disk; repair recovers all that was flushed. */
    @Test
    void afterADiskIsFullRepairRecoversWhatWasFlushed() throws IOException {
        byte[] data = random(700 * K, 8);
        for (int room : new int[] {400 * K, 500 * K + 1, 650 * K}) {
            ByteArrayOutputStream disk = new ByteArrayOutputStream();
            WritableByteChannel channel = new WritableByteChannel() {
                private boolean open = true;

                @Override
                public int write(ByteBuffer src) throws IOException {
                    if (disk.size() == room) {
                        throw new IOException("No space left on device");
                    }
                    byte[] some = new byte[Math.min(Math.min(src.remaining(), 40_000), room - disk.size())];
                    src.get(some);
                    disk.write(some, 0, some.length);
                    return some.length;
                }

                @Override
                public boolean isOpen() {
                    return open;
                }

                @Override
                public void close() {
                    open = false;
                }
            };
            ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(channel, 3, FRAME_SIZE);
            int flushed = 0;
            IOException full = null;
            while (full == null) {
                try {
                    out.write(data, flushed, 20 * K);
                    out.flush();
                    flushed += 20 * K;
                } catch (IOException e) {
                    full = e;
                }
            }
            assertEquals("No space left on device", full.getMessage());
            assertEquals("An earlier write failed", assertThrows(IOException.class, out::flush).getMessage());
            out.close();
            assertFalse(channel.isOpen());
            assertEquals(room, disk.size(), "close wrote nothing");

            Repaired repaired = repair(disk.toByteArray(), true);
            assertTrue(repaired.size >= flushed && repaired.size < flushed + 20 * K, flushed + " flushed, " + repaired.size + " repaired");
            try (ZstdSeekableInputStream in = open(repaired.file)) {
                assertArrayEquals(Arrays.copyOf(data, (int) repaired.size), readAll(in));
            }
        }
    }

    @Test
    void aFailedFlushOrSyncOfTheOutputStopsTheStream(@TempDir Path dir) throws IOException {
        IOException failure = new IOException("disk removed");
        ZstdSeekableOutputStream flushed = new ZstdSeekableOutputStream(new ByteArrayOutputStream() {
            @Override
            public void flush() throws IOException {
                throw failure;
            }
        });
        flushed.write(1);
        assertSame(failure, assertThrows(IOException.class, flushed::flush));
        assertThrows(IOException.class, () -> flushed.write(1));
        flushed.close();

        Path file = dir.resolve("data.zst");
        ZstdSeekableOutputStream synced = new ZstdSeekableOutputStream(openForWrite(file));
        synced.write(json(1000));
        Thread.currentThread().interrupt(); // makes the JDK close the channel
        assertThrows(ClosedByInterruptException.class, synced::sync);
        assertTrue(Thread.interrupted());
        assertThrows(IOException.class, () -> synced.write(1));
        synced.close();
    }

    @Test
    void aFailureOfZstdItselfStopsTheStream() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes);
        // The only way to make it fail: promise it another size than the frame will have.
        ((ZstdCompressCtx) field("ctx").get(out)).setPledgedSrcSize(5);
        out.write(new byte[2]);
        ZstdIOException e = assertThrows(ZstdIOException.class, out::endFrame);
        assertEquals(Zstd.errSrcSizeWrong(), e.getErrorCode());
        assertThrows(IOException.class, () -> out.write(1));
        out.close();
    }

    @Test
    void aFrameEndsBeforeItsCompressedDataIsTooLargeForTheSeekTable() throws Exception {
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(new ByteArrayOutputStream())) {
            out.write(1);
            assertEquals(1, out.getFrameData());
            // Really getting there takes over a billion of flushes, one for each byte.
            field("frameCompressed").setLong(out, 0xFFFFFFFFL - 1000);
            out.write(1);
            assertEquals(0, out.getFrameData());
        }
        ZstdSeekableOutputStream over = new ZstdSeekableOutputStream(new ByteArrayOutputStream());
        over.write(1);
        field("frameCompressed").setLong(over, 0xFFFFFFFFL);
        assertThrows(IOException.class, over::endFrame);
        over.close();
    }

    /** Scenario: fill the seek table, without the writes, which would take minutes. Expected: an error for one more frame. */
    @Test
    void theSeekTableHasAMaximumOfFrames() throws Throwable {
        assumeFalse("32".equals(System.getProperty("sun.arch.data.model")), "the table takes 1.6 GB");
        ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(new ByteArrayOutputStream());
        long table = field("table").getLong(out);
        Method method = ZstdSeekableOutputStream.class.getDeclaredMethod("logFrame", long.class, int.class, int.class);
        method.setAccessible(true);
        MethodHandle logFrame = MethodHandles.lookup().unreflect(method);
        for (int i = 0; i < 0x8000000; i++) {
            long result = (long) logFrame.invokeExact(table, 1, 1);
        }
        out.write(1);
        ZstdIOException e = assertThrows(ZstdIOException.class, out::endFrame);
        assertEquals("Frame index is too large", e.getMessage());
        out.close();
    }

    /**
     * Scenario: threads inside zstd make it take less than a whole buffer at once, and give more than one at the end.
     * Expected: it is all written, in more steps.
     */
    @Test
    void writesInStepsWhatDoesNotFitTheOutputBuffer() throws Exception {
        byte[] data = random(5000 * K, 10);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes, 1, 4000 * K)) {
            // Not a setting of this stream. A job is 1 MiB, and 1000 bytes first make its end fall inside a buffer.
            Field pointer = ZstdCompressCtx.class.getDeclaredField("nativePtr");
            pointer.setAccessible(true);
            long ctx = pointer.getLong(field("ctx").get(out));
            CompressionNative.setParameter(ctx, ZstdConstants.C_NB_WORKERS, 1);
            CompressionNative.setParameter(ctx, ZstdConstants.C_JOB_SIZE, 1024 * K);
            out.write(data, 0, 1000);
            out.write(data, 1000, data.length - 1000);
        }
        try (ZstdSeekableInputStream in = open(bytes.toByteArray())) {
            assertEquals(2, in.getFrameCount());
            assertArrayEquals(data, readAll(in));
        }
    }

    /**
     * Scenario: repair a zstd file, of a plain zstd stream, with a frame larger than the seekable format allows and one more.
     * Expected: the large one is split, and all the data can be read, with checksums that match.
     */
    @Test
    void repairSplitsAFrameOver1GiB() throws IOException {
        long large = (1L << 30) + 1000;
        byte[] zeros = new byte[1024 * K];
        ByteArrayOutputStream plain = new ByteArrayOutputStream();
        try (ZstdOutputStream out = new ZstdOutputStream(plain, 1)) {
            for (long left = large; left > 0; left -= zeros.length) {
                out.write(zeros, 0, (int) Math.min(zeros.length, left));
            }
        }
        byte[] tail = random(1000, 9);
        plain.write(Zstd.compress(tail));

        Repaired repaired = repair(plain.toByteArray(), true);
        assertEquals(large + tail.length, repaired.size);
        assertArrayEquals(new int[] {1 << 30, 1000, tail.length}, dataSizes(parse(repaired.file)));
        try (ZstdSeekableInputStream in = open(repaired.file)) {
            assertEquals(large + tail.length, in.size());
            byte[] end = readAt(in, large - 1000, 2000);
            assertArrayEquals(new byte[1000], slice(end, 0, 1000));
            assertArrayEquals(tail, slice(end, 1000, 1000));
        }
    }

    /** Scenario: a crash right after a block that fills a buffer exactly. Expected: all of it is recovered. */
    @Test
    void repairRecoversAFileCutAfterAFullBlock() throws IOException {
        byte[] data = json(2 * BLOCK_SIZE);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes);
        out.write(data);
        out.flush();
        Repaired repaired = repair(bytes.toByteArray(), true);
        out.close();
        assertEquals(data.length, repaired.size);
        try (ZstdSeekableInputStream in = open(repaired.file)) {
            assertArrayEquals(data, readAll(in));
        }
    }

    @Test
    void repairStopsWhenTheSourceFailsShrinksOrClosesTheDestination() throws IOException {
        byte[] file = compress(json(650 * K), FRAME_SIZE, 3);
        MemorySource failing = new MemorySource(file);
        failing.maxRead = 1000;
        failing.failure = new IOException("network down");
        failing.readsBeforeFailure = 5;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZstdSeekableOutputStream to = new ZstdSeekableOutputStream(bytes, 3, 0, 0, true, false)) {
            assertSame(failing.failure, assertThrows(IOException.class, () -> ZstdSeekableOutputStream.repair(failing, to)));
            to.write(1); // the destination can go on
        }
        try (ZstdSeekableInputStream in = open(bytes.toByteArray())) {
            assertArrayEquals(new byte[] {1}, readAll(in));
        }

        // Shorter at the second pass over a frame, the one that copies it.
        MemorySource shrinking = new MemorySource(file) {
            private int passes;

            @Override
            public java.nio.channels.SeekableByteChannel position(long position) {
                passes++;
                return super.position(position);
            }

            @Override
            public int read(ByteBuffer dst) throws IOException {
                return passes > 1 ? -1 : super.read(dst);
            }
        };
        try (ZstdSeekableOutputStream to = new ZstdSeekableOutputStream(new ByteArrayOutputStream())) {
            assertThrows(IOException.class, () -> ZstdSeekableOutputStream.repair(shrinking, to));
        }

        MemorySource closing = new MemorySource(file);
        ZstdSeekableOutputStream to = new ZstdSeekableOutputStream(new ByteArrayOutputStream());
        closing.onRead = () -> unchecked(to::close);
        assertThrows(AsynchronousCloseException.class, () -> ZstdSeekableOutputStream.repair(closing, to));
        assertThrows(ClosedChannelException.class, () -> ZstdSeekableOutputStream.repair(closing, to));
    }

    /**
     * Scenario: the source fails while a frame is copied, after a part of it was written.
     * Expected: the destination takes nothing more, as after a failed write, because what follows could not be read.
     */
    @Test
    void repairThatFailsInsideAFrameStopsTheDestination() throws IOException {
        byte[] file = compress(random(900 * K, 1), FRAME_SIZE, 3);
        FailingAtPass source = new FailingAtPass(file, 4, 2); // the second frame
        FailingOutput bytes = new FailingOutput();
        ZstdSeekableOutputStream to = new ZstdSeekableOutputStream(bytes);
        assertSame(source.failure, assertThrows(IOException.class, () -> ZstdSeekableOutputStream.repair(source, to)));
        int size = bytes.written.size();
        assertEquals(parse(file).get(0).compressed.length + 200_000, size);
        assertEquals(FRAME_SIZE, to.position());
        assertThrows(IOException.class, () -> to.write(1));
        assertThrows(IOException.class, to::flush);
        assertThrows(IOException.class, to::endFrame);
        assertThrows(IOException.class, () -> ZstdSeekableOutputStream.repair(new MemorySource(file), to));
        to.close();
        assertTrue(bytes.closed);
        assertEquals(size, bytes.written.size(), "close wrote nothing");
    }

    /** Scenario: the source fails before any byte of a frame was written. Expected: the destination can go on. */
    @ParameterizedTest
    @ValueSource(ints = {3, 4}) // when the second frame is measured, and when it is copied
    void repairThatFailsBetweenFramesLeavesTheDestinationUsable(int pass) throws IOException {
        byte[] data = random(900 * K, 1);
        FailingAtPass source = new FailingAtPass(compress(data, FRAME_SIZE, 3), pass, 0);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZstdSeekableOutputStream to = new ZstdSeekableOutputStream(bytes, 3, 0, 0, true, false)) {
            assertSame(source.failure, assertThrows(IOException.class, () -> ZstdSeekableOutputStream.repair(source, to)));
            to.write(data, FRAME_SIZE, 1000);
        }
        try (ZstdSeekableInputStream in = open(bytes.toByteArray())) {
            assertArrayEquals(Arrays.copyOf(data, FRAME_SIZE + 1000), readAll(in));
        }
    }

    /** Scenario: the source closes the destination, at any call that repair makes. Expected: an exception, no crash of the JVM. */
    @Test
    void aSourceCanCloseTheDestinationOfARepair() throws IOException {
        byte[] file = compress(json(650 * K), FRAME_SIZE, 3);
        int calls = 0;
        for (boolean closed = true; closed; calls++) {
            ZstdSeekableOutputStream to = new ZstdSeekableOutputStream(new ByteArrayOutputStream(), 3, 0, 0, true, false);
            int last = calls;
            MemorySource closing = new MemorySource(Arrays.copyOf(file, file.length - 100)) {
                private int call;

                private void called() {
                    if (call++ == last) {
                        unchecked(to::close);
                    }
                }

                @Override
                public long size() {
                    called();
                    return super.size();
                }

                @Override
                public java.nio.channels.SeekableByteChannel position(long position) {
                    called();
                    return super.position(position);
                }

                @Override
                public int read(ByteBuffer dst) throws IOException {
                    called();
                    return super.read(dst);
                }
            };
            try {
                ZstdSeekableOutputStream.repair(closing, to);
                closed = false;
                to.close();
            } catch (AsynchronousCloseException e) {
                assertFalse(to.isOpen());
            }
        }
        assertTrue(calls > 10, "calls " + calls);
    }

    /** Scenario: sync and close, to a channel. Expected: both put the file on the disk, after they wrote all of it. */
    @Test
    void syncAndCloseForceAChannel(@TempDir Path dir) throws IOException {
        RecordingFile file = new RecordingFile(openForWrite(dir.resolve("data.zst")));
        ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(file);
        out.write(1);
        out.flush();
        assertEquals(Arrays.asList("write"), file.calls);
        out.write(1);
        out.sync();
        assertEquals(Arrays.asList("write", "write", "force true"), file.calls);
        file.calls.clear();
        out.write(1);
        out.close();
        assertEquals("write", file.calls.get(0));
        assertEquals(Arrays.asList("write", "force true", "close"), file.calls.subList(file.calls.size() - 3, file.calls.size()));
    }

    /** Scenario: sync to a device that the system cannot sync. Expected: its error, which shows that it was asked to. */
    @Test
    void syncForcesAFileOutputStream() throws IOException {
        assumeTrue(IS_LINUX);
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(new FileOutputStream("/dev/null"))) {
            out.write(1);
            assertThrows(SyncFailedException.class, out::sync);
        }
    }

    /** Scenario: flush just below and exactly at the frame size. Expected: only the second one ends the frame. */
    @Test
    void waitingForAFlushEndsAFrameThatHasExactlyTheFrameSize() throws IOException {
        byte[] data = json(FRAME_SIZE + 1000);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes, 3, FRAME_SIZE, 0, false, true)) {
            out.write(data, 0, FRAME_SIZE - 1);
            out.flush();
            assertEquals(FRAME_SIZE - 1, out.getFrameData());
            out.write(data, FRAME_SIZE - 1, 1);
            assertEquals(FRAME_SIZE, out.getFrameData());
            out.flush();
            assertEquals(0, out.getFrameData());
            int size = bytes.size();
            out.flush();
            assertEquals(size, bytes.size());
            out.write(data, FRAME_SIZE, 1000);
        }
        List<Frame> frames = parse(bytes.toByteArray());
        assertArrayEquals(new int[] {FRAME_SIZE, 1000}, dataSizes(frames));
        assertArrayEquals(data, SeekableFiles.concat(frames));
    }

    @Test
    void aHigherLevelCompressesBetter() throws IOException {
        byte[] data = json(900 * K);
        int fast = compress(data, FRAME_SIZE, 1).length;
        int best = compress(data, FRAME_SIZE, Zstd.maxCompressionLevel()).length;
        assertTrue(best < fast * 0.9, best + " and " + fast);
    }

    @Test
    void theOutputPositionCannotMoveAndTruncateOnlyKeepsAll() throws IOException {
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(Channels.newChannel(new ByteArrayOutputStream()))) {
            out.write(json(1000));
            assertSame(out, out.truncate(1000));
            assertSame(out, out.truncate(2000));
            assertThrows(IllegalArgumentException.class, () -> out.truncate(-1));
            assertEquals(1000, out.position());
        }
    }

    @Test
    void aClosedStreamRefusesToWorkAndClosesAgainQuietly() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes);
        out.close();
        int size = bytes.size();

        out.close();

        assertEquals(size, bytes.size());
        assertThrows(IOException.class, () -> out.write(1));
    }

    private static Arguments opener(String name, Opener opener) {
        return Arguments.of(Named.of(name, opener));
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

    /** A file as a crash leaves it, without its seek table, and the frames that it has finished. */
    private static final class Crashed {
        final byte[] data;
        final byte[] file;
        final List<Frame> finished;

        Crashed(int frameSize) throws IOException {
            data = random(3 * frameSize + frameSize / 2, 11); // stored as it is: only a checksum notices a changed byte
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes, 3, frameSize)) {
                out.write(data);
                out.flush();
                file = bytes.toByteArray();
            }
            finished = parse(bytes.toByteArray()).subList(0, 3);
        }

        /** A copy with one bit flipped in the middle of the first block of a finished frame. */
        byte[] damaged(int frame) {
            int start = 0;
            for (Frame before : finished.subList(0, frame)) {
                start += before.compressed.length;
            }
            byte[] copy = file.clone();
            copy[start + Math.min(finished.get(frame).compressed.length, BLOCK_SIZE) / 2] ^= 1;
            return copy;
        }
    }

    private enum Damage {
        CONTENT, CHECKSUM, BLOCK_TYPE, BLOCK_SIZE, MAGIC, DESCRIPTOR;

        /** Where in the data of the frame the flipped bit of CONTENT is. */
        private static final int CHANGED = 100;

        /** Damages the frame that starts at the given position of the file. */
        void apply(byte[] file, int start, byte[] frame) {
            List<Integer> blocks = blockStarts(frame);
            int block = start + blocks.get(getDamagedBlock(blocks));
            switch (this) {
                case CONTENT:
                    file[start + blocks.get(0) + 3 + CHANGED] ^= 1; // random data is stored as it is
                    break;
                case CHECKSUM:
                    file[start + frame.length - 1] ^= 1;
                    break;
                case BLOCK_TYPE:
                    file[block] |= 6; // the reserved type
                    break;
                case BLOCK_SIZE:
                    file[block + 1] ^= 0x20;
                    break;
                case MAGIC:
                    file[start] ^= 1;
                    break;
                default:
                    file[start + 4] |= 8; // a reserved bit
                    break;
            }
        }

        /** What KEEP_DAMAGED writes of a frame of random data, which is stored in raw blocks. */
        byte[] getKept(byte[] data, byte[] frame) {
            switch (this) {
                case CONTENT:
                    byte[] changed = data.clone();
                    changed[CHANGED] ^= 1;
                    return changed;
                case CHECKSUM:
                    return data;
                case BLOCK_TYPE:
                    List<Integer> blocks = blockStarts(frame);
                    int block = getDamagedBlock(blocks);
                    return Arrays.copyOf(data, blocks.get(block) - blocks.get(0) - 3 * block);
                default:
                    return new byte[0];
            }
        }

        /** The second block where there is one, so that something is before it. */
        private static int getDamagedBlock(List<Integer> blocks) {
            return Math.min(1, blocks.size() - 1);
        }
    }

    /**
     * A seekable file of three frames and a half: with its seek table, or as a crash leaves it, with the half frame not finished.
     * What it says about the frames comes from the complete file, not from repair.
     */
    private static final class Damageable {
        final byte[] data;
        final byte[] file;
        final boolean complete;
        /** The finished ones. */
        final List<Frame> frames;
        private final int frameSize;

        Damageable(int frameSize, boolean complete) throws IOException {
            this(random(3 * frameSize + frameSize / 2, 11), frameSize, complete);
        }

        Damageable(byte[] data, int frameSize, boolean complete) throws IOException {
            this.data = data;
            this.frameSize = frameSize;
            this.complete = complete;
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] crashed;
            try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes, 3, frameSize)) {
                out.write(data);
                out.flush();
                crashed = bytes.toByteArray();
            }
            file = complete ? bytes.toByteArray() : crashed;
            frames = parse(bytes.toByteArray()).subList(0, complete ? 4 : 3);
        }

        int getStart(int frame) {
            return frames.subList(0, frame).stream().mapToInt(before -> before.compressed.length).sum();
        }

        byte[] getData(int frame) {
            return slice(data, frame * frameSize, frames.get(frame).dataSize);
        }

        byte[] getDataWithout(int frame) {
            int from = frame * frameSize;
            return join(Arrays.copyOf(data, from), Arrays.copyOfRange(data, from + frames.get(frame).dataSize, data.length));
        }

        byte[] damage(Damage damage, int... damagedFrames) {
            byte[] copy = file.clone();
            for (int frame : damagedFrames) {
                damage.apply(copy, getStart(frame), frames.get(frame).compressed);
            }
            return copy;
        }
    }

    private static ZstdRepairResult repairInto(ByteArrayOutputStream bytes, byte[] source, ZstdRepairMode mode) throws IOException {
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes)) {
            return ZstdSeekableOutputStream.repair(new MemorySource(source), out, mode);
        }
    }

    /** Repairs a damaged copy, and compares all of the result with what the file and the mode say. */
    private static void assertRepair(Damageable file, ZstdRepairMode mode, Damage damage, int... damagedFrames) throws IOException {
        byte[] damaged = file.damage(damage, damagedFrames);
        byte[] asItWas = damaged.clone();
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        List<long[]> ranges = new ArrayList<>();
        long verified = 0;
        boolean stopped = false;
        for (int i = 0; i < file.frames.size() && !stopped; i++) {
            byte[] frame = file.frames.get(i).compressed;
            int index = i;
            if (IntStream.of(damagedFrames).noneMatch(number -> number == index)) {
                data.write(file.getData(i));
                verified += file.frames.get(i).dataSize;
                continue;
            }
            byte[] kept = mode == ZstdRepairMode.KEEP_DAMAGED ? damage.getKept(file.getData(i), frame) : new byte[0];
            ranges.add(new long[] {file.getStart(i), frame.length, data.size(), kept.length});
            data.write(kept);
            stopped = mode == ZstdRepairMode.STOP_AT_DAMAGED;
        }
        if (!stopped && !file.complete) {
            int finished = file.frames.stream().mapToInt(frame -> frame.dataSize).sum();
            data.write(slice(file.data, finished, file.data.length - finished));
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        String what = damage + " in frames " + Arrays.toString(damagedFrames);

        ZstdRepairResult result = repairInto(bytes, damaged, mode);

        assertArrayEquals(asItWas, damaged, "the source is only read");
        assertArrayEquals(data.toByteArray(), decompressAll(bytes.toByteArray(), false), what);
        assertEquals(data.size(), result.getRecoveredSize(), what);
        assertEquals(verified, result.getVerifiedSize(), what);
        List<ZstdRepairResult.DamagedRange> reported = result.getDamagedRanges();
        if (stopped) {
            // Whether what follows the first damaged frame is reported too is not specified.
            reported = reported.subList(0, 1);
        } else {
            assertEquals(!file.complete, result.isLastFrameCut(), what);
        }
        assertEquals(ranges.size(), reported.size(), what);
        for (int i = 0; i < ranges.size(); i++) {
            ZstdRepairResult.DamagedRange range = reported.get(i);
            long[] found = {range.getSourcePosition(), range.getSourceSize(), range.getDataPosition(), range.getDataSize()};
            assertArrayEquals(ranges.get(i), found, what + ", range " + i + ": source position and size, data position and size");
        }
    }

    /** Four frames of 1000 bytes, the last of 500, each with whole zstd frames inside. */
    private static byte[] framesInFrames() {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        for (int frame = 0; frame < 4; frame++) {
            byte[] nested = Zstd.compress(random(300, 40 + frame));
            byte[] content = join(random(50, 50 + frame), join(nested, Zstd.compress(random(300, 70 + frame))));
            content = frame < 3 ? join(content, random(1000 - content.length, 60 + frame)) : Arrays.copyOf(content, 500);
            data.write(content, 0, content.length);
        }
        return data.toByteArray();
    }

    private static int indexOf(byte[] bytes, byte[] part) {
        return IntStream.rangeClosed(0, bytes.length - part.length)
            .filter(at -> Arrays.equals(part, slice(bytes, at, part.length)))
            .findFirst()
            .orElse(-1);
    }

    /** A file with one frame of the data, flushed at the given size, and the block after that corrupted. */
    private static byte[] withACorruptedSecondBlock(byte[] data, int flushedAt) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int good;
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes)) {
            out.write(data, 0, flushedAt);
            out.flush();
            good = bytes.size();
            out.write(data, flushedAt, data.length - flushedAt);
        }
        byte[] file = bytes.toByteArray();
        file[good] = 7; // a block of the reserved type, which is always an error
        return file;
    }

    private interface ChannelOpener {
        ZstdSeekableOutputStream open(java.nio.channels.WritableByteChannel channel) throws IOException;
    }

    private static byte[] writeToChannel(byte[] data, ChannelOpener opener) throws IOException {
        ByteArrayOutputStream target = new ByteArrayOutputStream();
        try (ZstdSeekableOutputStream out = opener.open(Channels.newChannel(target))) {
            out.write(data);
        }
        return target.toByteArray();
    }

    private static int runToTheEnd(Process process) throws InterruptedException {
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        return process.exitValue();
    }

    private static final class ClosingOutput extends OutputStream {
        final ByteArrayOutputStream written = new ByteArrayOutputStream();
        final ZstdSeekableOutputStream zstd = new ZstdSeekableOutputStream(this, 1, 0, 0, true, false);
        boolean closeAtWrite;
        boolean closeAtFlush;
        int closed;

        ClosingOutput() throws IOException {
        }

        @Override
        public void write(int b) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void write(byte[] b, int offset, int length) throws IOException {
            written.write(b, offset, length);
            if (closeAtWrite) {
                zstd.close();
            }
        }

        @Override
        public void flush() throws IOException {
            if (closeAtFlush) {
                zstd.close();
            }
        }

        @Override
        public void close() throws IOException {
            closed++;
            zstd.close();
        }
    }

    private static Field field(String name) throws NoSuchFieldException {
        Field field = ZstdSeekableOutputStream.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    /** Fails after some reads of 100 kB in one of the passes over the frames: each is measured, then copied. */
    private static final class FailingAtPass extends MemorySource {
        private final int failingPass;
        private int pass;

        FailingAtPass(byte[] file, int failingPass, int reads) {
            super(file);
            this.failingPass = failingPass;
            maxRead = 100_000;
            failure = new IOException("network down");
            readsBeforeFailure = reads;
        }

        @Override
        public java.nio.channels.SeekableByteChannel position(long position) {
            pass++;
            return super.position(position);
        }

        @Override
        public int read(ByteBuffer dst) throws IOException {
            readsBeforeFailure += pass == failingPass ? 0 : 1; // not counted
            return super.read(dst);
        }
    }

    /** A file that remembers the calls which change it. */
    private static final class RecordingFile extends FileChannel {
        final List<String> calls = new ArrayList<>();
        private final FileChannel file;

        RecordingFile(FileChannel file) {
            this.file = file;
        }

        @Override
        public int write(ByteBuffer src) throws IOException {
            calls.add("write");
            return file.write(src);
        }

        @Override
        public void force(boolean metaData) throws IOException {
            calls.add("force " + metaData);
            file.force(metaData);
        }

        @Override
        protected void implCloseChannel() throws IOException {
            calls.add("close");
            file.close();
        }

        @Override
        public long position() throws IOException {
            return file.position();
        }

        @Override
        public long size() throws IOException {
            return file.size();
        }

        @Override
        public int read(ByteBuffer dst) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long read(ByteBuffer[] dsts, int offset, int length) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long write(ByteBuffer[] srcs, int offset, int length) {
            throw new UnsupportedOperationException();
        }

        @Override
        public FileChannel position(long newPosition) {
            throw new UnsupportedOperationException();
        }

        @Override
        public FileChannel truncate(long size) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long transferTo(long position, long count, WritableByteChannel target) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long transferFrom(ReadableByteChannel src, long position, long count) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int read(ByteBuffer dst, long position) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int write(ByteBuffer src, long position) {
            throw new UnsupportedOperationException();
        }

        @Override
        public MappedByteBuffer map(MapMode mode, long position, long size) {
            throw new UnsupportedOperationException();
        }

        @Override
        public FileLock lock(long position, long size, boolean shared) {
            throw new UnsupportedOperationException();
        }

        @Override
        public FileLock tryLock(long position, long size, boolean shared) {
            throw new UnsupportedOperationException();
        }
    }
}
