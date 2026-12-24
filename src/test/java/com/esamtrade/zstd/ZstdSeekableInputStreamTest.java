package com.esamtrade.zstd;

import com.esamtrade.zstd.SeekableFiles.Frame;
import com.esamtrade.zstd.SeekableFiles.MemorySource;
import com.esamtrade.zstd.SeekableFiles.Repaired;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import static com.esamtrade.zstd.CodecFixtures.NOISE;
import static com.esamtrade.zstd.CodecFixtures.source;
import static com.esamtrade.zstd.SeekableFiles.BLOCK_SIZE;
import static com.esamtrade.zstd.SeekableFiles.FRAME_SIZE;
import static com.esamtrade.zstd.SeekableFiles.K;
import static com.esamtrade.zstd.SeekableFiles.compress;
import static com.esamtrade.zstd.SeekableFiles.join;
import static com.esamtrade.zstd.SeekableFiles.json;
import static com.esamtrade.zstd.SeekableFiles.open;
import static com.esamtrade.zstd.SeekableFiles.parse;
import static com.esamtrade.zstd.SeekableFiles.random;
import static com.esamtrade.zstd.SeekableFiles.readAll;
import static com.esamtrade.zstd.SeekableFiles.readAt;
import static com.esamtrade.zstd.SeekableFiles.repair;
import static com.esamtrade.zstd.SeekableFiles.slice;
import static com.esamtrade.zstd.SeekableFiles.withDataSize;
import static com.esamtrade.zstd.SeekableFiles.withoutFrameChecksums;
import static com.esamtrade.zstd.SeekableFiles.unchecked;
import static com.esamtrade.zstd.SettingsFixtures.readStream;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Reading the seekable format: good and damaged files, failing sources and wrong use. */
class ZstdSeekableInputStreamTest {

    @Test
    void readsFromAnySeekableChannelAlsoFromAnotherZstdStream() throws IOException {
        byte[] data = json(300 * K);
        byte[] outer = compress(compress(data, 100 * K, 3), 5 * K, 3);
        try (ZstdSeekableInputStream in = new ZstdSeekableInputStream(open(outer))) {
            assertArrayEquals(slice(data, 250 * K, 100), readAt(in, 250 * K, 100));
        }
    }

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
        new ZstdOutputStream(unknownSize, 1).close();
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

    @Test
    void fileWithoutSeekTableIsRefused() throws IOException {
        byte[] file = compress(json(400 * K), FRAME_SIZE, 3);
        for (int size : new int[] {0, 5, 100, file.length - 1}) {
            ZstdIOException e = assertThrows(ZstdIOException.class, () -> open(Arrays.copyOf(file, size)));
            assertEquals(Zstd.errPrefixUnknown(), e.getErrorCode());
            assertTrue(e.getMessage().contains("seek table"));
        }
    }

    static Stream<Arguments> olderSeekableFiles() throws IOException {
        byte[] both = SeekableFiles.compress(NOISE, 600, 3, 1000, 0, true);
        byte[] onlyInTheTable = SeekableFiles.withoutFrameChecksums(both);
        return Stream.of(
            Arguments.of(Named.of("no checksum", SeekableFiles.file(SeekableFiles.parse(onlyInTheTable), false))),
            Arguments.of(Named.of("only in the table", onlyInTheTable)),
            Arguments.of(Named.of("only in the frames", SeekableFiles.file(SeekableFiles.parse(both), false))));
    }

    @ParameterizedTest
    @MethodSource("olderSeekableFiles")
    void seekableFilesWithFewerChecksumsStayReadable(byte[] file) throws IOException {
        byte[] result = readStream(SeekableFiles.open(file));

        assertArrayEquals(NOISE, result);
    }

    @Test
    void theSeekableReaderReportsAChangedByteByTheFrameChecksumAlone() throws IOException {
        byte[] file = SeekableFiles.file(SeekableFiles.parse(SeekableFiles.write(NOISE, ZstdSeekableOutputStream::new)), false);
        file[file.length / 3] ^= 1;

        assertThrows(IOException.class, () -> readStream(SeekableFiles.open(file)));
    }

    /**
     * Scenario: change one byte of data that zstd stores as it is, in frames that are a multiple of a block and in others.
     * Expected: the checksum reveals it, whether the file is read from the start or only the damaged frame's end is.
     */
    @ParameterizedTest
    @ValueSource(ints = {BLOCK_SIZE, 2 * BLOCK_SIZE, 1024 * K, 100_000})
    void checksumsAreVerifiedAtTheEndOfEveryFrame(int frameSize) throws IOException {
        byte[] data = random(1024 * K, 3);
        byte[] file = withoutFrameChecksums(compress(data, frameSize, 1, 10_000, 0, true)); // so that the table has to notice
        try (ZstdSeekableInputStream in = open(file)) {
            assertArrayEquals(data, readAll(in));
        }
        int start = 0;
        int end = 0;
        for (Frame frame : parse(file)) {
            end += frame.dataSize;
            byte[] damaged = file.clone();
            damaged[start + frame.compressed.length / 2]++;
            start += frame.compressed.length;
            try (ZstdSeekableInputStream in = open(damaged)) {
                assertCorrupted(() -> readAll(in));
            }
            try (ZstdSeekableInputStream in = open(damaged)) {
                int last = end - 10;
                assertCorrupted(() -> readAt(in, last, 10));
                // Again, not taken from what the failed read left behind.
                assertCorrupted(() -> readAt(in, last, 10));
            }
        }
    }

    /** Scenario: a frame with zstd's own checksum, which only repair can bring in. Expected: it is verified too. */
    @Test
    void theChecksumOfZstdIsVerifiedToo() throws IOException {
        byte[] data = random(2 * BLOCK_SIZE, 5);
        ByteArrayOutputStream plain = new ByteArrayOutputStream();
        try (ZstdOutputStream out = new ZstdOutputStream(plain, 1)) {
            out.write(data);
        }
        byte[] file = repair(plain.toByteArray(), false).file;
        try (ZstdSeekableInputStream in = open(file)) {
            assertArrayEquals(data, readAll(in));
        }
        file[plain.size() - 1]++;
        try (ZstdSeekableInputStream in = open(file)) {
            assertThrows(ZstdIOException.class, () -> readAll(in));
        }
    }

    /** Scenario: a seek table that has less or more data for a frame than it has. Expected: an error, also when tried again. */
    @ParameterizedTest
    @ValueSource(ints = {-40, 40})
    void aFrameWithAnotherSizeThanInTheSeekTableIsAnError(int difference) throws IOException {
        byte[] file = compress(random(300, 1), 100, 3);
        ByteBuffer table = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN);
        table.putInt(file.length - 9 - 3 * 8 + 4, 100 + difference);
        try (ZstdSeekableInputStream in = open(file)) {
            assertEquals(300 + difference, in.size());
            for (int i = 0; i < 3; i++) {
                assertCorrupted(() -> readAt(in, 100 + difference - 5, 5));
            }
        }
    }

    /**
     * Scenario: the seek table has a smaller, a larger or no size for one of the frames; read all of the file.
     * Expected: an error, never other data, with checksums and without, also when tried again.
     */
    @ParameterizedTest
    @CsvSource({"3000, 1000, false", "3000, 1000, true", "700, 1000, false", // one frame
        "921600, 307200, false", "921600, 307200, true", "524288, 131072, false"}) // of 300 KiB and 128 KiB
    void aWrongSizeInTheSeekTableIsAnErrorWhenAllIsRead(int size, int frameSize, boolean checksum) throws IOException {
        byte[] data = random(size, 4);
        byte[] file = compress(data, frameSize, 1, 100_000, 0, checksum);
        int frames = parse(file).size();
        for (int frame = 0; frame < frames; frame++) {
            int right = parse(file).get(frame).dataSize;
            for (int wrong : new int[] {0, 1, right / 3, right / 2, right - 1, right + 1, right * 2}) {
                String what = "frame " + frame + " with " + wrong + " instead of " + right;
                try (ZstdSeekableInputStream in = open(withDataSize(file, frame, wrong))) {
                    ByteArrayOutputStream read = new ByteArrayOutputStream();
                    for (int i = 0; i < 2; i++) {
                        ZstdIOException e = assertThrows(ZstdIOException.class, () -> {
                            byte[] buffer = new byte[10_000];
                            for (int count = in.read(buffer); count >= 0; count = in.read(buffer)) {
                                read.write(buffer, 0, count);
                            }
                        }, what);
                        assertEquals(Zstd.errCorruptionDetected(), e.getErrorCode(), what);
                    }
                    assertArrayEquals(Arrays.copyOf(data, read.size()), read.toByteArray(), what);
                }
            }
        }
    }

    /** Scenario: the size of a frame is changed to 0, and a frame that really is empty follows it. Expected: an error, not a gap. */
    @Test
    void aFrameHiddenBeforeAnEmptyOneIsAnErrorWhenAllIsRead() throws IOException {
        List<Frame> frames = parse(compress(random(3000, 4), 1000, 3));
        frames.add(2, new Frame(Zstd.compress(new byte[0]), 0, null));
        byte[] file = SeekableFiles.file(frames, false);
        try (ZstdSeekableInputStream in = open(file)) {
            assertEquals(3000, readAll(in).length);
        }
        try (ZstdSeekableInputStream in = open(withDataSize(file, 1, 0))) {
            assertCorrupted(() -> readAll(in));
        }
    }

    /** Scenario: damage one of many small frames. Expected: every other one can be read, and all data before it in sequence. */
    @Test
    void aDamagedSmallFrameLeavesTheOnesBeforeItReadable() throws IOException {
        int frameSize = 10 * K;
        byte[] data = random(20 * frameSize, 1);
        byte[] file = withoutFrameChecksums(compress(data, frameSize, 3, 1000, 0, true));
        file[12 * parse(file).get(0).compressed.length + 500]++;
        try (ZstdSeekableInputStream in = open(file)) {
            for (int frame = 0; frame < 20; frame++) {
                int start = frame * frameSize;
                if (frame == 12) {
                    assertCorrupted(() -> readAt(in, start, 100));
                } else {
                    assertArrayEquals(slice(data, start, 100), readAt(in, start, 100), "frame " + frame);
                }
            }
            assertArrayEquals(Arrays.copyOf(data, 12 * frameSize), readAt(in, 0, 12 * frameSize));
            assertCorrupted(in::read);
        }
    }

    /** Scenario: two seekable files, one after the other. Expected: refused, not the data of the wrong one; repair gets all of it. */
    @Test
    void filesPutTogetherAreRefusedAndRepairJoinsThem() throws IOException {
        byte[] first = random(1000, 1);
        byte[] second = random(1000, 2);
        byte[] both = join(compress(first, 500, 3), compress(second, 500, 3));
        assertCorrupted(() -> open(both));
        Repaired repaired = repair(both, false);
        assertEquals(2000, repaired.size);
        try (ZstdSeekableInputStream in = open(repaired.file)) {
            assertEquals(4, in.getFrameCount());
            assertArrayEquals(join(first, second), readAll(in));
        }
    }

    @Test
    void anInvalidSeekTableIsRefused() throws IOException {
        byte[] file = compress(json(2000), 1000, 3);
        byte[] tooManyFrames = file.clone();
        tooManyFrames[file.length - 8] = 1; // 256 more than there is room for
        assertThrows(ZstdIOException.class, () -> open(tooManyFrames));
        byte[] reservedBits = file.clone();
        reservedBits[file.length - 5] = 4;
        ZstdIOException e = assertCorrupted(() -> open(reservedBits));
        assertEquals("Invalid zstd seek table", e.getMessage());
    }

    @Test
    void whatIsNotDamagedCanStillBeRead() throws IOException {
        byte[] data = json(900 * K);
        byte[] file = compress(data, FRAME_SIZE, 3);
        Arrays.fill(file, 0, 20, (byte) 0);
        try (ZstdSeekableInputStream in = open(file)) {
            assertThrows(ZstdIOException.class, () -> readAt(in, 0, 10));
            assertArrayEquals(slice(data, 300 * K, 600 * K), readAt(in, 300 * K, 600 * K));
            assertThrows(ZstdIOException.class, () -> readAt(in, 0, 10));
        }
    }

    /** Scenario: a source that gives few bytes at a time fails at every possible read. Expected: reading again gives the right data. */
    @Test
    void readingAgainAfterAFailedReadGivesTheRightData() throws IOException {
        byte[] data = random(3 * BLOCK_SIZE, 6);
        byte[] file = compress(data, 3 * BLOCK_SIZE, 3, 10_000, 0, true);
        IOException failure = new IOException("network down");
        int failures = 0;
        for (int position : new int[] {200 * K, data.length - 100}) {
            boolean failed = true;
            for (int reads = 0; failed; reads++) {
                MemorySource source = new MemorySource(file);
                source.maxRead = 30_000;
                try (ZstdSeekableInputStream in = new ZstdSeekableInputStream(source)) {
                    source.failure = failure;
                    source.readsBeforeFailure = reads;
                    try {
                        readAt(in, position, 100);
                        failed = false;
                    } catch (IOException e) {
                        assertSame(failure, e);
                        failures++;
                    }
                    source.failure = null;
                    assertArrayEquals(slice(data, position, 100), readAt(in, position, 100));
                    assertArrayEquals(slice(data, position - 5000, 100), readAt(in, position - 5000, 100));
                }
            }
        }
        assertTrue(failures > 20, "failed reads: " + failures);
    }

    @Test
    void aSourceThatBecomesShorterIsAnError() throws IOException {
        byte[] data = json(FRAME_SIZE);
        byte[] file = compress(data, FRAME_SIZE, 3);
        MemorySource source = new MemorySource(file) {
            @Override
            public int read(ByteBuffer dst) throws IOException {
                return position() < 1000 || position() > file.length - 100 ? super.read(dst) : -1;
            }
        };
        source.maxRead = 1000;
        try (ZstdSeekableInputStream in = new ZstdSeekableInputStream(source)) {
            assertThrows(EOFException.class, () -> readAll(in));
        }
    }

    @Test
    void aSourceThatFailsWhileTheSeekTableIsReadStaysOpen() throws IOException {
        MemorySource source = new MemorySource(compress(json(2000), 1000, 3));
        source.failure = new IOException("network down");
        assertSame(source.failure, assertThrows(IOException.class, () -> new ZstdSeekableInputStream(source)));
        assertTrue(source.isOpen());
        source.failure = null;
        try (ZstdSeekableInputStream in = new ZstdSeekableInputStream(source)) {
            assertEquals(2000, readAll(in).length);
        }
    }

    /** Scenario: the source fails while a frame without data is checked. Expected: reading again goes on from there. */
    @Test
    void readingGoesOnAfterAFailureAtAFrameWithoutData() throws IOException {
        byte[] data = json(2000);
        List<Frame> frames = parse(compress(data, 1000, 3));
        Frame empty = new Frame(Zstd.compress(new byte[0]), 0, null);
        frames.add(1, empty);
        frames.add(empty);
        MemorySource source = new MemorySource(SeekableFiles.file(frames, false));
        try (ZstdSeekableInputStream in = new ZstdSeekableInputStream(source)) {
            for (int end : new int[] {1000, 2000}) {
                assertArrayEquals(slice(data, end - 1000, 1000), readAt(in, end - 1000, 1000));
                source.failure = new IOException("network down");
                for (int i = 0; i < 2; i++) {
                    assertSame(source.failure, assertThrows(IOException.class, in::read));
                }
                source.failure = null;
            }
            assertEquals(-1, in.read());
        }
    }

    /** Scenario: a source that uses the stream that reads it, which would free the memory zstd works with. Expected: an exception. */
    @Test
    void aSourceCannotCloseOrUseTheStreamThatReadsIt() throws IOException {
        byte[] data = json(FRAME_SIZE);
        MemorySource source = new MemorySource(compress(data, FRAME_SIZE, 3));
        try (ZstdSeekableInputStream in = new ZstdSeekableInputStream(source)) {
            source.onRead = () -> unchecked(in::close);
            assertThrows(IllegalStateException.class, in::read);
            source.onRead = () -> unchecked(in::read);
            assertThrows(IllegalStateException.class, in::read);
            source.onRead = () -> { };
            assertArrayEquals(data, readAll(in));
        }
        assertFalse(source.isOpen());
    }

    /** Scenario: more frames than the table reader takes at once, with and without checksums. Expected: every one is found. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFileCanHaveManyFrames(boolean checksum) throws IOException {
        byte[] data = json(40_000);
        byte[] file = compress(data, 2, -1, 1000, 0, checksum);
        try (ZstdSeekableInputStream in = open(file)) {
            assertEquals(20_000, in.getFrameCount());
            for (int frame : new int[] {0, 1, 10_922, 10_923, 16_383, 16_384, 19_999}) {
                assertEquals(2 * frame, in.getFrameStart(frame));
                assertEquals(2, in.getFrameSize(frame));
                assertEquals(frame, in.getFrameAt(2 * frame + 1));
                assertArrayEquals(slice(data, 2 * frame, 2), readAt(in, 2 * frame, 2));
            }
            in.seek(0);
            assertArrayEquals(data, readAll(in));
            assertThrows(IndexOutOfBoundsException.class, () -> in.getFrameSize(20_000));
            assertThrows(IndexOutOfBoundsException.class, () -> in.getFrameStart(-1));
            assertThrows(IllegalArgumentException.class, () -> in.getFrameAt(data.length));
            assertThrows(IllegalArgumentException.class, () -> in.getFrameAt(-1));
        }
    }

    @Test
    void anEmptyBufferAsksForNothing() throws IOException {
        try (ZstdSeekableInputStream in = open(compress(json(1000), 0, 3))) {
            assertEquals(0, in.read(new byte[0]));
            assertEquals(0, in.skip(-1));
            in.seek(1000);
            assertEquals(0, in.read(ByteBuffer.allocate(0)));
            in.seek(500);
            in.read();
            assertEquals(499, in.available());
            in.seek(100);
            assertEquals(0, in.available());
            assertTrue(in.isOpen());
        }
    }

    @Test
    void aClosedStreamRefusesToWorkAndClosesAgainQuietly() throws IOException {
        ZstdSeekableInputStream in = open(compress(json(1000), 0, 3));
        in.close();

        in.close();

        assertThrows(IOException.class, in::read);
        assertThrows(IOException.class, () -> in.getFrameSize(0));
    }

    private static byte[] skippableFrame(int size) {
        return ByteBuffer.allocate(8 + size).order(ByteOrder.LITTLE_ENDIAN).putInt(0x184D2A50).putInt(size).array();
    }

    private interface Action {
        Object run() throws IOException;
    }

    private static ZstdIOException assertCorrupted(Action action) {
        ZstdIOException e = assertThrows(ZstdIOException.class, action::run);
        assertEquals(Zstd.errCorruptionDetected(), e.getErrorCode());
        return e;
    }
}
