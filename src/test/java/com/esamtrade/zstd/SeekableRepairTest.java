package com.esamtrade.zstd;

import com.esamtrade.zstd.SeekableFiles.MemorySource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static com.esamtrade.zstd.SeekableFiles.compress;
import static com.esamtrade.zstd.SeekableFiles.decompressAll;
import static com.esamtrade.zstd.SeekableFiles.join;
import static com.esamtrade.zstd.SeekableFiles.json;
import static com.esamtrade.zstd.SeekableFiles.parse;
import static com.esamtrade.zstd.SeekableFiles.random;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What is found in sources whose damage or whose end is not of the usual kind. */
class SeekableRepairTest {

    private static final class Repaired {
        final byte[] data;
        final ZstdRepairResult result;

        Repaired(byte[] source, ZstdRepairMode mode) throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes)) {
                result = ZstdSeekableOutputStream.repair(new MemorySource(source), out, mode);
            }
            data = decompressAll(bytes.toByteArray(), false);
            assertRangesAreInside(source.length);
        }

        /** In their order, and without overlaps. */
        private void assertRangesAreInside(int sourceSize) {
            long end = 0;
            for (ZstdRepairResult.DamagedRange range : result.getDamagedRanges()) {
                assertTrue(range.getSourcePosition() >= end && range.getSourceSize() > 0);
                end = range.getSourcePosition() + range.getSourceSize();
            }
            assertTrue(end <= sourceSize);
        }

        Repaired(byte[] source) throws IOException {
            this(source, ZstdRepairMode.SKIP_DAMAGED);
        }

        long[] getRange(int index) {
            ZstdRepairResult.DamagedRange range = result.getDamagedRanges().get(index);
            return new long[] {range.getSourcePosition(), range.getSourceSize(), range.getDataPosition(), range.getDataSize()};
        }
    }

    private static byte[] seekable(byte[] data, int frameSize) throws IOException {
        return compress(data, frameSize, 3, 1000, 0, true);
    }

    /** Frames of the given size, without the seek table. */
    private static byte[] frames(byte[] data, int frameSize) throws IOException {
        byte[] file = seekable(data, frameSize);
        return Arrays.copyOf(file, start(file, (data.length + frameSize - 1) / frameSize));
    }

    private static int start(byte[] file, int frame) {
        return parse(file).subList(0, frame).stream().mapToInt(before -> before.compressed.length).sum();
    }

    private static byte[] without(byte[] data, int from, int to) {
        return join(Arrays.copyOf(data, from), Arrays.copyOfRange(data, to, data.length));
    }

    @Test
    void aSourceOfZerosHasNothingToRecover() {
        ZstdIOException e = assertThrows(ZstdIOException.class, () -> new Repaired(new byte[10_000]));

        assertEquals(Zstd.errPrefixUnknown(), e.getErrorCode());
    }

    @Test
    void zerosAfterTheLastFrameAreNotDamage() throws IOException {
        byte[] data = json(3000);

        Repaired repaired = new Repaired(join(frames(data, 1000), new byte[10_000]));

        assertArrayEquals(data, repaired.data);
        assertTrue(repaired.result.getDamagedRanges().isEmpty());
        assertFalse(repaired.result.isLastFrameCut());
    }

    /** After a power loss the file has its size, but zeros where the data did not get to the disk, here from inside a compressed block on. */
    @Test
    void aFrameThatGoesOnWithZerosIsCut() throws IOException {
        byte[] data = json(300 * 1024);
        byte[] file = frames(data, data.length);
        Arrays.fill(file, file.length - 5000, file.length, (byte) 0);

        Repaired repaired = new Repaired(file);

        assertTrue(repaired.data.length >= 128 * 1024);
        assertArrayEquals(Arrays.copyOf(data, repaired.data.length), repaired.data);
        assertEquals(0, repaired.result.getVerifiedSize());
        assertTrue(repaired.result.getDamagedRanges().isEmpty());
        assertTrue(repaired.result.isLastFrameCut());
    }

    @Test
    void aDamagedFrameBeforeZerosIsDamaged() throws IOException {
        byte[] data = json(300 * 1024);
        byte[] file = frames(data, data.length);
        Arrays.fill(file, 6, 9, (byte) 0xFF);
        Arrays.fill(file, file.length - 5000, file.length, (byte) 0);

        Repaired repaired = new Repaired(file);

        assertEquals(0, repaired.data.length);
        assertArrayEquals(new long[] {0, file.length, 0, 0}, repaired.getRange(0));
        assertFalse(repaired.result.isLastFrameCut());
    }

    private static byte[] streamFile(byte[] data) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZstdOutputStream out = new ZstdOutputStream(bytes)) {
            out.write(data);
        }
        return bytes.toByteArray();
    }

    /** A file as a crash leaves it after a flush: one frame, that is not finished. */
    private static byte[] flushed(byte[] data) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(bytes)) {
            out.write(data);
            out.flush();
            return bytes.toByteArray();
        }
    }

    private static void assertCut(byte[] data, byte[] source, ZstdRepairMode mode) throws IOException {
        Repaired repaired = new Repaired(source, mode);

        assertArrayEquals(data, repaired.data);
        assertEquals(0, repaired.result.getVerifiedSize());
        assertTrue(repaired.result.getDamagedRanges().isEmpty());
        assertTrue(repaired.result.isLastFrameCut());
    }

    /** Scenario: nothing is damaged, but the data goes on to the end of the source with a whole seekable file, up to its seek table. Expected: all the data that was flushed. */
    @ParameterizedTest
    @EnumSource
    void aSeekableFileInTheDataOfACutFrameIsData(ZstdRepairMode mode) throws IOException {
        byte[] data = join(random(100, 1), seekable(random(5000, 2), 1000));

        assertCut(data, flushed(data), mode);
        assertCut(data, join(flushed(data), new byte[1000]), mode);
    }

    /** The same with files of a stream, in many sizes, as these are only sometimes like the frames of the source. */
    @ParameterizedTest
    @EnumSource
    void aStreamFileInTheDataOfACutFrameIsData(ZstdRepairMode mode) throws IOException {
        for (int seed = 0; seed < 200; seed++) {
            byte[] data = join(random(1 + 37 * seed, seed), streamFile(random(60_000 + seed, seed + 1)));

            assertCut(data, flushed(data), mode);
        }
    }

    /**
     * Scenario: a frame ends right after the block header of a file in the data, so the cut one after it starts with the block and the checksum of that file. The block header can
     * be in more than one frame.
     * Expected: that the checksum is right for what is before it does not show the end of a frame of the source.
     */
    @ParameterizedTest
    @EnumSource
    void theChecksumOfAFileThatStartsInAFrameBeforeIsData(ZstdRepairMode mode) throws IOException {
        byte[] hexDigits = String.format("%0256x", new BigInteger(1, random(128, 3))).getBytes(StandardCharsets.US_ASCII);
        for (byte[] content : new byte[][] {random(1000, 2), hexDigits, {}}) {
            int headersSize = content.length == 0 ? 6 + 3 : 7 + 3;
            byte[] nested = join(Zstd.compress(content), Zstd.compress(random(300, 5)));
            byte[] data = join(random(500, 1), nested);
            byte[] cut = flushed(Arrays.copyOfRange(data, 500 + headersSize, data.length));
            for (int frameSize : new int[] {500 + headersSize, 250, 2, 1}) {
                byte[] before = frames(Arrays.copyOf(data, 500 + headersSize), frameSize);

                Repaired repaired = new Repaired(join(before, cut), mode);

                assertArrayEquals(data, repaired.data);
                assertTrue(repaired.result.getDamagedRanges().isEmpty());
            }
        }
    }

    /** Scenario: as before, but the header of the first block is damaged. Expected: the seek table in the data is not that of the source. */
    @ParameterizedTest
    @EnumSource(names = {"SKIP_DAMAGED", "KEEP_DAMAGED"})
    void theFramesOfATableThatDoesNotAddUpAreNotTaken(ZstdRepairMode mode) throws IOException {
        byte[] source = flushed(join(random(100, 1), seekable(random(5000, 2), 1000)));
        Arrays.fill(source, 6, 9, (byte) 0xFF);

        Repaired repaired = new Repaired(source, mode);

        assertEquals(0, repaired.data.length);
        assertArrayEquals(new long[] {0, source.length, 0, 0}, repaired.getRange(0));
    }

    /** Scenario: overlapping frames, where from each one the headers lead through all of the source. Expected: what is read does not grow faster than the source. */
    @ParameterizedTest
    @ValueSource(ints = {100_000, 400_000})
    void whatTheSearchReadsHasALimit(int size) throws IOException {
        byte[] source = join(Zstd.compress(new byte[] {1}), new byte[size]);
        byte[] frame = {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0, 0x58, 6 << 3, 0, 0}; // the only block reaches the header of the block in the next frame
        int good = source.length - size;
        for (int i = good; i < source.length; i++) {
            source[i] = frame[(i - good) % frame.length];
        }
        source[good + 6] = 6; // a block that is none
        MemorySource channel = new MemorySource(source);

        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(new ByteArrayOutputStream())) {
            ZstdRepairResult result = ZstdSeekableOutputStream.repair(channel, out);

            assertEquals(1, result.getRecoveredSize());
            assertEquals(1, result.getDamagedRanges().size());
            assertEquals(size, result.getDamagedRanges().get(0).getSourceSize());
        }
        assertTrue(channel.bytesRead < 8_000_000 + 512L * source.length, "read " + channel.bytesRead);
    }

    /** Scenario: a cut frame without an error, with a possible start of a frame every six bytes, far from its header. Expected: all the data, and not much work. */
    @Test
    void theSearchInACutFrameHasALimitToo() throws IOException {
        int blockSize = 128 * 1024;
        byte[] data = random(24 * blockSize, 1);
        byte[] frameStart = {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 4, 0x58};
        for (int i = 20 * blockSize; i < data.length; i++) {
            data[i] = frameStart[i % frameStart.length];
        }
        byte[] blockHeader = {0, 0, 16}; // the data as it is, and not the last block
        ByteArrayOutputStream source = new ByteArrayOutputStream();
        source.write(frameStart);
        for (int i = 0; i < data.length; i += blockSize) {
            source.write(blockHeader);
            source.write(data, i, blockSize);
        }
        MemorySource channel = new MemorySource(source.toByteArray());

        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(new ByteArrayOutputStream())) {
            ZstdRepairResult result = ZstdSeekableOutputStream.repair(channel, out);

            assertEquals(data.length, result.getRecoveredSize());
            assertTrue(result.isLastFrameCut());
        }
        assertTrue(channel.bytesRead < 8_000_000 + 512L * source.size(), "read " + channel.bytesRead);
    }

    @Test
    void whatFollowsTheLastFrameAndIsNoneIsDamaged() throws IOException {
        byte[] data = json(3000);
        byte[] frames = frames(data, 1000);

        Repaired repaired = new Repaired(join(frames, new byte[] {9, 9, 9, 9, 9, 9, 0, 0, 0}));

        assertArrayEquals(data, repaired.data);
        assertArrayEquals(new long[] {frames.length, 9, 3000, 0}, repaired.getRange(0));
    }

    /** Scenario: the size of the block of the damaged frame leads into the next frames, and the ends of frames without a checksum cannot be verified. */
    @Test
    void theFramesAfterADamagedHeaderAreFoundAlsoWithoutChecksums() throws IOException {
        byte[] data = random(6 * 100_000, 1);
        byte[] file = compress(data, 100_000, 3, 1000, 0, false);
        int end = start(file, 1);
        Arrays.fill(file, 6, 9, (byte) 0xFF);

        Repaired repaired = new Repaired(Arrays.copyOf(file, file.length - 60));

        assertEquals(end, repaired.getRange(0)[1]);
        assertArrayEquals(without(data, 0, 100_000), repaired.data);
    }

    /** Scenario: every size of block, wrong headers of several frames, large frames. Expected: only what is damaged is lost. */
    @Test
    void everyGoodFrameIsRecoveredFromAFileOfLargeFrames() throws IOException {
        byte[] data = join(random(500_000, 1), json(1_500_000));
        byte[] file = seekable(data, 400_000);
        int second = start(file, 1);
        int third = start(file, 2);
        byte[] damaged = file.clone();
        Arrays.fill(damaged, second + 6, second + 9, (byte) 0xFF);

        Repaired repaired = new Repaired(Arrays.copyOf(damaged, start(file, 5)));

        assertArrayEquals(without(data, 400_000, 800_000), repaired.data);
        assertArrayEquals(new long[] {second, third - second, 400_000, 0}, repaired.getRange(0));
    }

    /**
     * Scenario: the data of a frame ends with frames, the last of them cut in its only block, which has the size that makes it end with the frame around it.
     * Expected: the frame after that is the next one, whether the source has its table, many more frames, or few and is cut.
     */
    @ParameterizedTest
    @CsvSource({"true, table", "true, many", "true, cut", "false, table", "false, many", "false, cut"})
    void aFrameInTheDataThatSeemsToEndWithItsFrameIsNotTheNext(boolean sameWriter, String end) throws IOException {
        byte[] whole = sameWriter ? frames(random(300, 2), 300) : Zstd.compress(random(300, 2));
        int headerSize = whole.length - 300 - 4 - 3;
        int checksumOfOuter = 4;
        byte[] cut = join(Arrays.copyOf(whole, headerSize + 3), random(20, 6));
        int size = 20 + checksumOfOuter - 4; // its checksum is that of the outer frame
        cut[headerSize] = (byte) (1 | size << 3);
        cut[headerSize + 1] = (byte) (size >> 5);
        cut[headerSize + 2] = 0;
        byte[] first = join(random(1500, 4), join(whole, cut));
        byte[] data = join(first, random(end.equals("many") ? 200_000 : 4 * first.length - 100, 5));
        byte[] file = compress(data, first.length, 3, 1000, 1024, true);
        int second = start(file, 1);
        file[8] = (byte) 0xFF; // of the header of the first outer block
        file[20] ^= 1;

        Repaired repaired = new Repaired(end.equals("table") ? file : Arrays.copyOf(file, end.equals("cut") ? file.length - 100 : file.length - 1));

        assertEquals(second, repaired.getRange(0)[1]);
        assertArrayEquals(Arrays.copyOfRange(data, first.length, first.length + 1000), Arrays.copyOf(repaired.data, 1000));
    }

    @Test
    void theLastDamagedFrameEndsWhereTheTableStarts() throws IOException {
        byte[] data = random(3000, 8);
        byte[] file = seekable(data, 1000);
        int last = start(file, 2);
        Arrays.fill(file, last + 6, last + 9, (byte) 0xFF);

        Repaired repaired = new Repaired(file);

        assertArrayEquals(Arrays.copyOf(data, 2000), repaired.data);
        assertArrayEquals(new long[] {last, 1013, 2000, 0}, repaired.getRange(0));
    }

    /** Scenario: one wrong bit in the seek table. Expected: all the data, and at most one range, that ends with the source. */
    @ParameterizedTest
    @ValueSource(ints = {1, 5, 300})
    void damageInTheTableIsOneRangeAtTheEnd(int frames) throws IOException {
        byte[] data = random(frames, 1);
        byte[] file = seekable(data, 1);
        for (int bit = 8 * start(file, frames); bit < 8 * file.length; bit++) {
            byte[] damaged = file.clone();
            damaged[bit / 8] ^= (byte) (1 << bit % 8);

            Repaired repaired = new Repaired(damaged);

            assertArrayEquals(data, repaired.data);
            assertFalse(repaired.result.isLastFrameCut());
            List<ZstdRepairResult.DamagedRange> ranges = repaired.result.getDamagedRanges();
            assertTrue(ranges.size() <= 1, "bit " + bit);
            for (ZstdRepairResult.DamagedRange range : ranges) {
                assertEquals(damaged.length, range.getSourcePosition() + range.getSourceSize(), "bit " + bit);
            }
        }
    }

    /** Scenario: each entry of the seek table names a frame that is damaged, but whose blocks go on through all the frames after it. Expected: none is read past its entry. */
    @ParameterizedTest
    @ValueSource(ints = {0, 1000})
    void aFrameIsNotReadPastItsEntryInTheTable(int zeros) throws IOException {
        int count = 20_000;
        byte[] frame = {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0, 0x58, 6 << 3, 0, 0}; // the only block reaches the header of the block in the next frame
        int start = count * frame.length;
        ByteBuffer source = ByteBuffer.allocate(start + 8 + 8 * count + 9 + zeros).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < count - 1; i++) {
            source.put(frame);
        }
        source.put(new byte[] {0, 0, 0, 0, 0, 0, 7, 0, 0}); // the last block is none
        source.putInt(SeekTable.MAGIC).putInt(8 * count + 9);
        for (int i = 0; i < count; i++) {
            source.putInt(frame.length).putInt(5);
        }
        source.putInt(count).put((byte) 0).putInt(0x8F92EAB1);
        MemorySource channel = new MemorySource(source.array());

        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(new ByteArrayOutputStream())) {
            ZstdRepairResult result = ZstdSeekableOutputStream.repair(channel, out);

            assertEquals(count, result.getDamagedRanges().size());
        }
        assertTrue(channel.bytesRead < 10L * source.capacity(), "read " + channel.bytesRead);
    }

    /** Scenario: the damaged header leads to a frame in the data. Expected: the end of the frame is still found. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aHeaderThatLeadsIntoTheDataIsNotTrusted(boolean hasTable) throws IOException {
        byte[] data = join(join(random(400, 4), Zstd.compress(random(200, 5))), random(3000, 6));
        byte[] file = seekable(data, 1000);
        int end = start(file, 1);
        int size = 400 - 4;
        file[6] = (byte) (1 | size << 3);
        file[7] = (byte) (size >> 5);

        Repaired repaired = new Repaired(hasTable ? file : Arrays.copyOf(file, start(file, 4)));

        assertArrayEquals(new long[] {0, end, 0, 0}, repaired.getRange(0));
        assertArrayEquals(Arrays.copyOfRange(data, 1000, data.length), repaired.data);
    }

    /**
     * Scenario: the first frame is good, the header of the second is lost, and there is no seek table. Expected: the header of the first shows that the third is of the same kind.
     */
    @Test
    void aFrameIsKnownByTheHeaderOfTheOneBeforeTheDamage() throws IOException {
        byte[] data = random(3000, 7);
        byte[] file = seekable(data, 1000);
        int[] starts = {start(file, 1), start(file, 2)};
        Arrays.fill(file, starts[0], starts[0] + 6, (byte) 0xFF);

        Repaired repaired = new Repaired(Arrays.copyOf(file, starts[1] + 1013));

        assertArrayEquals(new long[] {starts[0], starts[1] - starts[0], 1000, 0}, repaired.getRange(0));
        assertArrayEquals(without(data, 1000, 2000), repaired.data);
    }

    /** What is not a frame is not cut by the zeros after it. */
    @Test
    void whatIsNoFrameBeforeZerosIsDamaged() throws IOException {
        byte[] data = json(1000);
        byte[] frame = frames(data, 1000);

        Repaired repaired = new Repaired(join(frame, join(new byte[] {9}, new byte[100])));

        assertArrayEquals(data, repaired.data);
        assertArrayEquals(new long[] {frame.length, 101, 1000, 0}, repaired.getRange(0));
        assertFalse(repaired.result.isLastFrameCut());
    }

    /** Scenario: so many frames in the data of a large damaged frame that to verify each as its end would take too long. */
    @Test
    void theSearchHasALimit() throws IOException {
        ByteArrayOutputStream nested = new ByteArrayOutputStream();
        for (int i = 0; i < 100; i++) {
            nested.write(random(3, i));
            nested.write(Zstd.compress(random(300, i)));
        }
        byte[] file = frames(join(random(100_000, 9), nested.toByteArray()), 1 << 20);
        file[6] ^= 1;
        file[50] ^= 1;

        Repaired repaired = new Repaired(Arrays.copyOf(file, file.length - 200));

        assertEquals(1, repaired.result.getDamagedRanges().size());
    }

    /** Scenario: as before, but good frames follow. Expected: that no more ends are verified does not end the search for these. */
    @Test
    void theNextFrameIsFoundAfterTheLimitOfWhatIsVerified() throws IOException {
        ByteArrayOutputStream nested = new ByteArrayOutputStream();
        for (int i = 0; i < 400; i++) {
            nested.write(random(3, i));
            nested.write(Zstd.compress(random(300, i)));
        }
        byte[] data = join(nested.toByteArray(), random(500_000, 9));
        int frameSize = 200_000;
        byte[] file = seekable(data, frameSize);
        int[] starts = {start(file, 1), start(file, 3)};
        Arrays.fill(file, 6, 9, (byte) 0xFF);

        Repaired repaired = new Repaired(Arrays.copyOf(file, starts[1]));

        assertArrayEquals(new long[] {0, starts[0], 0, 0}, repaired.getRange(0));
        assertArrayEquals(Arrays.copyOfRange(data, frameSize, 3 * frameSize), repaired.data);
    }

    /** Scenario: the header of the only block of a frame is lost, for data that compresses and data that does not. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theEndOfAFrameIsVerifiedByItsChecksum(boolean compresses) throws IOException {
        byte[] data = compresses ? json(4000) : random(4000, 3);
        byte[] file = seekable(data, 1000);
        int[] starts = {start(file, 1), start(file, 2), start(file, 3), start(file, 4)};
        Arrays.fill(file, starts[0] + 6, starts[0] + 9, (byte) 0xFF);
        Arrays.fill(file, starts[2] + 6, starts[2] + 9, (byte) 0xFF);

        Repaired repaired = new Repaired(Arrays.copyOf(file, starts[3]));

        assertArrayEquals(new long[] {starts[0], starts[1] - starts[0], 1000, 0}, repaired.getRange(0));
        assertArrayEquals(new long[] {starts[2], starts[3] - starts[2], 2000, 0}, repaired.getRange(1));
        assertArrayEquals(Arrays.copyOfRange(data, 0, 1000), Arrays.copyOf(repaired.data, 1000));
        assertArrayEquals(Arrays.copyOfRange(data, 2000, 3000), Arrays.copyOfRange(repaired.data, 1000, 2000));
    }

    /** Scenario: a frame of another program before many of this one, so that their headers are not alike. Expected: the checksum shows where the damaged frame ends. */
    @Test
    void theEndOfAFrameIsVerifiedBeforeManyFramesOfAnotherKind() throws IOException {
        byte[] data = random(300_000, 4);
        byte[] first = Zstd.compress(random(1000, 3));
        byte[] source = join(first, frames(data, 1000));
        Arrays.fill(source, 7, 10, (byte) 0xFF);

        Repaired repaired = new Repaired(source);

        assertArrayEquals(new long[] {0, first.length, 0, 0}, repaired.getRange(0));
        assertArrayEquals(data, repaired.data);
    }

    /**
     * Scenario: many frames of 128 bytes without a table, where two in a hundred have a wrong bit in the size of their block. Every second of these sizes leads to the start of
     * a later frame, the others into the data. Expected: only these frames are lost.
     */
    @Test
    void wrongSizesOfBlocksLoseNoGoodFrames() throws IOException {
        int frames = 5000;
        int dataSize = 128 - 13;
        byte[] data = random(dataSize * frames, 1);
        byte[] file = seekable(data, dataSize);
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        for (int i = 0; i < frames; i++) {
            if (i % 50 == 10 && i < frames - 50) {
                file[128 * i + 7] ^= (byte) (i / 50 % 2 == 0 ? 1 : 4 << i / 100 % 6);
            } else {
                expected.write(data, dataSize * i, dataSize);
            }
        }

        Repaired repaired = new Repaired(Arrays.copyOf(file, 128 * frames));

        assertArrayEquals(expected.toByteArray(), repaired.data);
        assertEquals(frames / 50 - 1, repaired.result.getDamagedRanges().size());
    }

    /** Scenario: no table, a frame with wrong data, and a few frames before and after it one with a wrong block header. Expected: the good frames between them are not lost. */
    @Test
    void goodHeadersBetweenTwoDamagedOnesAreFollowed() throws IOException {
        byte[] data = random(200_000, 1);
        byte[] file = seekable(data, 1000);
        int[] starts = {start(file, 1), start(file, 5), start(file, 10), start(file, 200)};
        Arrays.fill(file, starts[0] + 6, starts[0] + 9, (byte) 0xFF);
        file[starts[1] + 500] ^= 1;
        Arrays.fill(file, starts[2] + 6, starts[2] + 9, (byte) 0xFF);

        Repaired repaired = new Repaired(Arrays.copyOf(file, starts[3]));

        assertEquals(3, repaired.result.getDamagedRanges().size());
        byte[] withoutLast = without(data, 10_000, 11_000);
        byte[] withoutLastTwo = without(withoutLast, 5000, 6000);
        assertArrayEquals(without(withoutLastTwo, 1000, 2000), repaired.data);
    }

    /** Scenario: many tiny frames without a table, where one of ten has a wrong bit in its header, but not the last ones. Expected: the limit of the search is enough. */
    @Test
    void theLimitOfTheSearchIsEnoughForManyDamagedTinyFrames() throws IOException {
        int frames = 20_000;
        int damagedFrames = frames - 2000;
        byte[] data = random(100 * frames, 1);
        byte[] file = seekable(data, 100);
        int frameSize = start(file, 1);
        Random random = new Random(3);
        for (int i = 0; i < damagedFrames; i++) {
            if (random.nextInt(10) == 0) {
                file[i * frameSize + random.nextInt(6)] ^= (byte) (1 << random.nextInt(8));
            }
        }

        Repaired repaired = new Repaired(Arrays.copyOf(file, frames * frameSize));

        int size = repaired.data.length;
        assertTrue(size > 75 * frames, "recovered " + size);
        assertArrayEquals(Arrays.copyOfRange(data, 100 * damagedFrames, data.length), Arrays.copyOfRange(repaired.data, size - 100 * 2000, size));
    }

    /** Scenario: frames in the data right after a damaged header, and farther from it than the size of a block. */
    @Test
    void framesThatCannotFollowTheDamagedBlockAreNotTried() throws IOException {
        byte[] nested = Zstd.compress(random(200, 5));
        byte[] data = join(join(nested, random(200_000, 4)), join(nested, random(100_000, 6)));
        byte[] file = seekable(join(data, data), data.length);
        int end = start(file, 1);
        Arrays.fill(file, 6, 9, (byte) 0xFF);

        Repaired repaired = new Repaired(file);

        assertArrayEquals(new long[] {0, end, 0, 0}, repaired.getRange(0));
        assertArrayEquals(data, repaired.data);
    }

    /** Scenario: the wrong size of a block goes on after the end of the source, so that there is no error. Expected: the checksum shows the right size. */
    @Test
    void aDamagedSizeThatLeadsOutOfTheSourceIsNotACut() throws IOException {
        byte[] data = random(110_000, 3);
        byte[] file = seekable(data, 100_000);
        int[] starts = {start(file, 1), start(file, 2)};
        file[6] = (byte) (1 | 130_000 << 3);
        file[7] = (byte) (130_000 >> 5);
        file[8] = (byte) (130_000 >> 13);

        Repaired repaired = new Repaired(Arrays.copyOf(file, starts[1]));

        assertArrayEquals(new long[] {0, starts[0], 0, 0}, repaired.getRange(0));
        assertArrayEquals(Arrays.copyOfRange(data, 100_000, 110_000), repaired.data);
        assertFalse(repaired.result.isLastFrameCut());
    }

    /** Scenario: the block header and the data of a frame are damaged, and so is the data of the next one. Expected: two damaged ranges. */
    @Test
    void theNextFrameCanBeDamagedToo() throws IOException {
        byte[] data = random(200_000, 3);
        byte[] file = seekable(data, 1000);
        int[] starts = {start(file, 1), start(file, 2), start(file, 3)};
        Arrays.fill(file, starts[0] + 6, starts[0] + 20, (byte) 0xFF);
        file[starts[1] + 20] ^= 1;

        Repaired repaired = new Repaired(Arrays.copyOf(file, starts[2] + 197 * (starts[2] - starts[1])));

        assertArrayEquals(new long[] {starts[0], starts[1] - starts[0], 1000, 0}, repaired.getRange(0));
        assertArrayEquals(new long[] {starts[1], starts[2] - starts[1], 1000, 0}, repaired.getRange(1));
        assertArrayEquals(without(data, 1000, 3000), repaired.data);
    }

    /** Scenario: many frames in the data of a cut frame, all of the kind that the file has. Expected: none is taken for one of the file. */
    @Test
    void theSearchDoesNotTakeTheDataOfACutFrame() throws IOException {
        ByteArrayOutputStream nested = new ByteArrayOutputStream();
        for (int i = 0; i < 400; i++) {
            nested.write(frames(random(300, i), 300));
        }
        byte[] data = join(random(200, 9), nested.toByteArray());
        byte[] file = frames(data, 1 << 20);
        file[6] ^= 6;

        Repaired repaired = new Repaired(Arrays.copyOf(file, file.length - 200));

        List<ZstdRepairResult.DamagedRange> ranges = repaired.result.getDamagedRanges();
        assertEquals(1, ranges.size());
        assertEquals(file.length - 200, ranges.get(0).getSourceSize());
        assertEquals(0, repaired.data.length);
    }
}
