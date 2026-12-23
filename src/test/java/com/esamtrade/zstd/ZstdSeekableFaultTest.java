package com.esamtrade.zstd;

import com.esamtrade.zstd.SeekableFiles.FailingOutput;
import com.esamtrade.zstd.SeekableFiles.Frame;
import com.esamtrade.zstd.SeekableFiles.MemorySource;
import com.esamtrade.zstd.SeekableFiles.Repaired;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.SyncFailedException;
import java.io.UncheckedIOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.Channels;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.esamtrade.zstd.SeekableFiles.BLOCK_SIZE;
import static com.esamtrade.zstd.SeekableFiles.FRAME_SIZE;
import static com.esamtrade.zstd.SeekableFiles.K;
import static com.esamtrade.zstd.SeekableFiles.compress;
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
import static com.esamtrade.zstd.SeekableFiles.withDataSize;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The seekable streams with damaged files, failing sources and outputs, wrong use and sizes at the limits. */
class ZstdSeekableFaultTest {

    private static final boolean IS_LINUX = "Linux".equals(System.getProperty("os.name"));

    // ---------------------------------------------------------------- outputs that are not empty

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
        assertEquals(0, new ProcessBuilder("mkfifo", pipe.toString()).start().waitFor());
        Process reader = new ProcessBuilder("cat", pipe.toString()).redirectOutput(copy.toFile()).start();
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(new FileOutputStream(pipe.toFile()))) {
            out.write(data);
        }
        assertEquals(0, reader.waitFor());
        assertArrayEquals(compress(data, 0, 3), Files.readAllBytes(copy));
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
            assertArrayEquals(compress(data, 0, 3), Files.readAllBytes(file));
        }
    }

    // ---------------------------------------------------------------- damaged files

    /**
     * Scenario: change one byte of data that zstd stores as it is, in frames that are a multiple of a block and in others.
     * Expected: the checksum reveals it, whether the file is read from the start or only the damaged frame's end is.
     */
    @ParameterizedTest
    @ValueSource(ints = {BLOCK_SIZE, 2 * BLOCK_SIZE, 1024 * K, 100_000})
    void checksumsAreVerifiedAtTheEndOfEveryFrame(int frameSize) throws IOException {
        byte[] data = random(1024 * K, 3);
        byte[] file = compress(data, frameSize, 1, 10_000, 0, true);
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
        try (ZstdOutputStream out = new ZstdOutputStream(plain, 1).setChecksum(true)) {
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
        byte[] file = compress(data, frameSize, 3, 1000, 0, true);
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

    // ---------------------------------------------------------------- failing sources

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

    // ---------------------------------------------------------------- failing outputs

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
            ((ZstdCompressCtx) field("ctx").get(out)).setWorkers(1).setJobSize(1024 * K);
            out.write(data, 0, 1000);
            out.write(data, 1000, data.length - 1000);
        }
        try (ZstdSeekableInputStream in = open(bytes.toByteArray())) {
            assertEquals(2, in.getFrameCount());
            assertArrayEquals(data, readAll(in));
        }
    }

    private static Field field(String name) throws NoSuchFieldException {
        Field field = ZstdSeekableOutputStream.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    // ---------------------------------------------------------------- repair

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

    // ---------------------------------------------------------------- the disk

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

    // ---------------------------------------------------------------- sizes at the limits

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

    /** Scenario: flush just below and exactly at the frame size. Expected: only the second one ends the frame. */
    @Test
    void endFramesOnFlushEndsAFrameThatHasExactlyTheFrameSize() throws IOException {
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

    // ---------------------------------------------------------------- helpers

    private interface Action {
        Object run() throws IOException;
    }

    private interface VoidAction {
        void run() throws IOException;
    }

    private static ZstdIOException assertCorrupted(Action action) {
        ZstdIOException e = assertThrows(ZstdIOException.class, action::run);
        assertEquals(Zstd.errCorruptionDetected(), e.getErrorCode());
        return e;
    }

    private static void unchecked(VoidAction action) {
        try {
            action.run();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
