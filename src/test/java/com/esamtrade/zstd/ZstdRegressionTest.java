package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static com.esamtrade.zstd.SeekableFiles.json;
import static com.esamtrade.zstd.SeekableFiles.join;
import static com.esamtrade.zstd.SeekableFiles.random;
import static com.esamtrade.zstd.SeekableFiles.readAll;
import static com.esamtrade.zstd.SeekableFiles.slice;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** One test for each bug that was found, in the code this library started from or in later changes, and for what the fixes must not break. */
class ZstdRegressionTest {

    private static final byte[] DATA = json(1000);
    /** Unlike other bytes it has an id, which the frames made with it have too. */
    private static final byte[] FULL_DICT = trainedDictionary();

    // ---------------------------------------------------------------- buffers

    /** It was written to anyway; a read-only mapping of a file crashed the JVM. */
    @Test
    void aReadOnlyDirectDestinationIsRefused() throws IOException {
        ByteBuffer memory = ByteBuffer.allocateDirect(5000);
        ByteBuffer readOnly = memory.asReadOnlyBuffer();
        ByteBuffer data = direct(DATA);
        ByteBuffer compressed = direct(Zstd.compress(DATA));
        assertThrows(IllegalArgumentException.class, () -> Zstd.compress(readOnly, data));
        assertThrows(IllegalArgumentException.class, () -> Zstd.decompress(readOnly, compressed));
        assertThrows(IllegalArgumentException.class, () -> Zstd.decompress(readOnly, Zstd.compress(DATA)));
        try (ZstdCompressCtx ctx = new ZstdCompressCtx(); ZstdDecompressCtx dctx = new ZstdDecompressCtx()) {
            assertThrows(IllegalArgumentException.class, () -> ctx.compressDirectByteBufferStream(readOnly, data, EndDirective.END));
            assertThrows(IllegalArgumentException.class, () -> dctx.decompressDirectByteBufferStream(readOnly, compressed));
        }
        assertThrows(IllegalArgumentException.class, () -> new ZstdDirectBufferCompressingStreamNoFinalizer(readOnly, 3));
        assertThrows(IllegalArgumentException.class, () -> Zstd.trainFromBufferDirect(memory, new int[20], readOnly, false));
        try (ZstdDirectBufferCompressingStream out = new ZstdDirectBufferCompressingStream(ByteBuffer.allocateDirect(1), 3) {
            @Override
            protected ByteBuffer flushBuffer(ByteBuffer toFlush) {
                return readOnly;
            }
        }) {
            out.compress(data);
            assertThrows(IllegalArgumentException.class, out::flush);
            assertThrows(IllegalArgumentException.class, out::close);
        }
        assertEquals(ByteBuffer.allocateDirect(5000), memory);
    }

    /** The limit stayed at the size asked for, so zeros followed the data. */
    @Test
    void aDecompressedBufferEndsWhereTheDataEnds() {
        ByteBuffer result = Zstd.decompress(direct(Zstd.compress(DATA)), 5000);
        assertArrayEquals(DATA, bytes(result));
    }

    /** An empty mapping has the address 0, which was taken for an error. */
    @Test
    void anEmptyMappedFileCanBeCompressed(@TempDir Path dir) throws IOException {
        Path file = Files.createFile(dir.resolve("empty"));
        try (FileChannel channel = FileChannel.open(file)) {
            ByteBuffer empty = channel.map(FileChannel.MapMode.READ_ONLY, 0, 0);
            ByteBuffer compressed = Zstd.compress(empty, 3);
            assertEquals(0, Zstd.decompress(compressed, 0).remaining());
            try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
                ByteBuffer out = ByteBuffer.allocateDirect(100);
                assertTrue(ctx.compressDirectByteBufferStream(out, empty, EndDirective.END));
                assertTrue(out.position() > 0);
            }
        }
    }

    @Test
    void theDictIdOfAFrameNeedsADirectBuffer() {
        assertThrows(NullPointerException.class, () -> Zstd.getDictIdFromFrameBuffer(null)); // crashed the JVM
        assertThrows(IllegalArgumentException.class, () -> Zstd.getDictIdFromFrameBuffer(ByteBuffer.wrap(DATA)));
        assertEquals(0, Zstd.getDictIdFromFrameBuffer(direct(Zstd.compress(DATA))));
    }

    /** The deprecated methods promise 0 for an unknown size, but gave -1 or -2; without magic an error was "unknown". */
    @Test
    @SuppressWarnings("deprecation")
    void sizesThatAreNotKnown() throws IOException {
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        try (ZstdOutputStream out = new ZstdOutputStream(stream)) {
            out.write(DATA);
        }
        byte[] unknown = stream.toByteArray();
        byte[] garbage = random(100, 1);
        assertEquals(0, Zstd.decompressedSize(unknown));
        assertEquals(0, Zstd.decompressedSize(garbage));
        assertEquals(0, Zstd.decompressedSize(direct(unknown)));
        assertEquals(0, Zstd.decompressedSize(direct(garbage)));
        assertEquals(-1, Zstd.getFrameContentSize(unknown));
        assertEquals(-2, Zstd.getFrameContentSize(garbage));
        assertEquals(-1, Zstd.getFrameContentSize(direct(unknown)));
        assertEquals(-2, Zstd.getFrameContentSize(direct(garbage)));
        assertEquals(-2, Zstd.getFrameContentSize(new byte[] {(byte) 0xFF}, 0, 1, true));
        assertEquals(-2, Zstd.getDirectByteBufferFrameContentSize(direct(new byte[] {(byte) 0xFF}), 0, 1, true));
        assertEquals(DATA.length, Zstd.decompressedSize(Zstd.compress(DATA)));
    }

    /** They gave -1, which says that the size is not known, or the error code of a wrong argument. */
    @Test
    @SuppressWarnings("deprecation")
    void theSizesOfAFrameNeedADirectBuffer() {
        ByteBuffer heap = ByteBuffer.wrap(Zstd.compress(DATA));
        assertThrows(IllegalArgumentException.class, () -> Zstd.getFrameContentSize(heap));
        assertThrows(IllegalArgumentException.class, () -> Zstd.decompressedSize(heap));
        assertThrows(IllegalArgumentException.class, () -> Zstd.findFrameCompressedSize(heap));
        ByteBuffer direct = direct(bytes(heap));
        assertEquals(DATA.length, Zstd.getFrameContentSize(direct));
        assertEquals(DATA.length, Zstd.decompressedSize(direct));
        assertEquals(heap.remaining(), Zstd.findFrameCompressedSize(direct));
    }

    // ---------------------------------------------------------------- streams over buffers

    /** The documented loop, while (hasRemaining()) read(), never ended. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aBufferStreamWithoutAWholeHeaderEnds(boolean direct) {
        byte[] compressed = Zstd.compress(DATA);
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            assertEquals(0, readBuffers(bufferStream(new byte[0], direct), direct).length);
            for (int size : new int[] {1, 3, 5, compressed.length - 1}) {
                ZstdIOException e = assertThrows(ZstdIOException.class,
                    () -> readBuffers(bufferStream(Arrays.copyOf(compressed, size), direct), direct), "size " + size);
                if (size < 6) {
                    assertEquals(Zstd.errCorruptionDetected(), e.getErrorCode());
                }
            }
            assertArrayEquals(DATA, readBuffers(bufferStream(compressed, direct), direct));
        });
    }

    /** With no room in the target nothing can be read, which is not the end of the source. */
    @Test
    void readingIntoAFullBufferIsNotTheEnd() throws IOException {
        byte[] large = random(300_000, 5); // some blocks, so that the source has more as well
        try (ZstdBufferDecompressingStream in = new ZstdBufferDecompressingStream(ByteBuffer.wrap(Zstd.compress(large)))) {
            ByteBuffer target = ByteBuffer.allocate(large.length);
            ((Buffer) target).limit(10);
            for (int i = 0; i < 10; i++) { // zstd gives an error after 16
                in.read(target);
            }
            assertEquals(10, target.position());
            ((Buffer) target).limit(large.length);
            while (in.hasRemaining()) {
                in.read(target);
            }
            assertArrayEquals(large, target.array());
        }
        // Also when all the source was read, but not all that was in it.
        int firstBlock = 128 << 10;
        ByteBuffer source = ByteBuffer.wrap(Zstd.compress(large), 0, firstBlock + 12);
        try (ZstdBufferDecompressingStream in = new ZstdBufferDecompressingStream(source)) {
            ByteBuffer target = ByteBuffer.allocate(large.length);
            ((Buffer) target).limit(10);
            for (int i = 0; i < 10; i++) {
                in.read(target);
            }
            assertEquals(0, source.remaining());
            assertTrue(in.hasRemaining());
            ((Buffer) target).limit(large.length);
            assertThrows(ZstdIOException.class, () -> {
                while (in.hasRemaining()) {
                    in.read(target);
                }
            });
            assertEquals(firstBlock, target.position());
        }
        try (ZstdBufferDecompressingStream in = new ZstdBufferDecompressingStream(ByteBuffer.wrap(Zstd.compress(DATA)))) {
            ByteBuffer target = ByteBuffer.allocate(5000);
            ((Buffer) target).limit(10);
            in.read(target);
            for (int i = 0; i < 5; i++) {
                assertEquals(0, in.read(target));
            }
            ((Buffer) target).limit(5000);
            in.read(target);
            assertEquals(DATA.length, target.position());
        }
    }

    /** The source was stored again after a refill that closed the stream, so the documented loop went on, into an exception. */
    @ParameterizedTest
    @ValueSource(ints = {0, 10})
    void nothingRemainsInAStreamThatRefillClosed(int missing) throws IOException {
        byte[] compressed = Zstd.compress(DATA);
        ZstdBufferDecompressingStreamNoFinalizer in =
            new ZstdBufferDecompressingStreamNoFinalizer(ByteBuffer.wrap(compressed, 0, compressed.length - missing)) {
                @Override
                protected ByteBuffer refill(ByteBuffer toRefill) {
                    close();
                    return toRefill;
                }
            };
        assertTrue(in.hasRemaining());
        assertEquals(missing == 0 ? DATA.length : 0, in.read(ByteBuffer.allocate(5000)));
        assertFalse(in.hasRemaining());
        assertThrows(IOException.class, () -> in.read(ByteBuffer.allocate(5000)));
    }

    /** An error left zstd in the middle of its work, and the next read gave data again, of which some was missing. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aBufferStreamFailsAgainAfterAnError(boolean direct) throws IOException {
        try (BaseZstdBufferDecompressingStreamNoFinalizer in = bufferStream(brokenFrame(), direct)) {
            assertEquals(3, in.read(target(3, direct ? 1 : 0)));
            for (int size : new int[] {100, 3, 100}) {
                ByteBuffer target = target(size, direct ? 1 : 0);
                ZstdIOException e = assertThrows(ZstdIOException.class, () -> in.read(target), size + " bytes");
                assertEquals(Zstd.errCorruptionDetected(), e.getErrorCode());
                assertTrue(in.hasRemaining());
            }
        }
    }

    /** The error about reads that had nothing to do must not end the stream, as the ones above do. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aBufferStreamGoesOnAfterReadsInVain(boolean direct) throws IOException {
        byte[] compressed = Zstd.compress(DATA);
        for (boolean noRoom : new boolean[] {false, true}) {
            ByteBuffer source = direct ? direct(compressed) : ByteBuffer.wrap(compressed);
            ByteBuffer target = target(5000, direct ? 1 : 0);
            ((Buffer) (noRoom ? target : source)).limit(10);
            try (BaseZstdBufferDecompressingStreamNoFinalizer in = direct
                    ? new ZstdDirectBufferDecompressingStreamNoFinalizer(source) : new ZstdBufferDecompressingStreamNoFinalizer(source)) {
                assertThrows(ZstdIOException.class, () -> {
                    for (int i = 0; i < 20; i++) {
                        in.read(target);
                    }
                });
                ((Buffer) target).limit(5000);
                ((Buffer) source).limit(compressed.length);
                while (in.hasRemaining()) {
                    in.read(target);
                }
            }
            ((Buffer) target).flip();
            assertArrayEquals(DATA, bytes(target));
        }
    }

    /**
     * The native code looked for its fields in the class of the object, so a subclass with a field of the same name got
     * the numbers instead, and from then on every other stream too.
     */
    @Test
    void subclassesCanHaveFieldsWithTheNamesOfOurs() throws IOException {
        byte[] compressed = Zstd.compress(DATA);
        assertArrayEquals(DATA, readBuffers(new ZstdBufferDecompressingStreamNoFinalizer(ByteBuffer.wrap(compressed)) {
            int consumed;
            int produced;
        }, false));
        assertArrayEquals(DATA, readBuffers(new ZstdDirectBufferDecompressingStreamNoFinalizer(direct(compressed)) {
            int consumed;
            int produced;
        }, true));
        try (InputStream in = new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(compressed)) {
            long srcPos;
            long dstPos;
        }) {
            assertArrayEquals(DATA, readAll(in));
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (OutputStream out = new ZstdOutputStreamNoFinalizer(bytes) {
            long srcPos;
            long dstPos;
        }) {
            out.write(DATA);
        }
        assertArrayEquals(DATA, Zstd.decompress(bytes.toByteArray(), 5000));
        ByteBuffer target = ByteBuffer.allocateDirect(5000);
        try (ZstdDirectBufferCompressingStreamNoFinalizer out = new ZstdDirectBufferCompressingStreamNoFinalizer(target, 3) {
            int consumed;
            int produced;
        }) {
            out.compress(direct(DATA));
        }
        ((Buffer) target).flip();
        assertArrayEquals(DATA, Zstd.decompress(bytes(target), 5000));
        try (ZstdDictCompress dict = new ZstdDictCompress(DATA, 3) {
            long nativePtr = 1;
        }; ZstdDictDecompress ddict = new ZstdDictDecompress(DATA) {
            long nativePtr = 1;
        }) {
            assertArrayEquals(DATA, Zstd.decompress(Zstd.compress(DATA, dict), ddict, DATA.length));
        }
        // And the plain ones still work.
        try (InputStream in = new ZstdInputStream(new ByteArrayInputStream(compressed))) {
            assertArrayEquals(DATA, readAll(in));
        }
        assertArrayEquals(DATA, readBuffers(bufferStream(compressed, false), false));
        assertArrayEquals(DATA, readBuffers(bufferStream(compressed, true), true));
    }

    // ---------------------------------------------------------------- input and output streams

    /** The wrapped stream stayed open for good, as a second close did nothing. */
    @Test
    void theWrappedStreamIsClosedAlsoWhenTheLastWriteFails() throws IOException {
        int[] closed = new int[1];
        OutputStream full = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("disk full");
            }

            @Override
            public void close() throws IOException {
                closed[0]++;
                throw new IOException("close fails too");
            }
        };
        ZstdOutputStream out = new ZstdOutputStream(full);
        out.write(DATA);
        IOException e = assertThrows(IOException.class, out::close);
        assertEquals("disk full", e.getMessage());
        assertEquals("close fails too", e.getSuppressed()[0].getMessage());
        assertEquals(1, closed[0]);
        out.close();
        assertEquals(1, closed[0]);
    }

    @Test
    void flushReachesTheWrappedStreamAlsoBetweenFrames() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        BufferedOutputStream buffered = new BufferedOutputStream(bytes);
        try (ZstdOutputStream out = new ZstdOutputStream(buffered)) {
            buffered.write(7);
            out.flush();
            assertEquals(1, bytes.size());
        }
    }

    /** reset() went to the wrapped stream, which then gave compressed data again. */
    @Test
    void markAndResetAreRefused() throws IOException {
        ByteArrayInputStream source = new ByteArrayInputStream(Zstd.compress(DATA));
        for (InputStream in : new InputStream[] {new ZstdInputStream(source), new ZstdInputStreamNoFinalizer(source)}) {
            assertFalse(in.markSupported());
            in.mark(1000);
            assertThrows(IOException.class, in::reset);
        }
        try (InputStream in = new ZstdInputStream(new ByteArrayInputStream(Zstd.compress(DATA)))) {
            byte[] start = new byte[100];
            assertEquals(100, in.read(start));
            assertThrows(IOException.class, in::reset);
            assertArrayEquals(DATA, join(start, readAll(in)));
        }
    }

    /** available() was 1 after every read that filled its array, so a BufferedInputStream went on to wait for more. */
    @Test
    void availableDoesNotPromiseDataThatIsNotThere() {
        byte[] data = json(8192);
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            PipedOutputStream pipe = new PipedOutputStream();
            PipedInputStream source = new PipedInputStream(pipe, 100_000);
            ZstdOutputStream out = new ZstdOutputStream(pipe);
            out.write(data);
            out.flush();
            InputStream in = new BufferedInputStream(new ZstdInputStream(source));
            byte[] got = new byte[5000];
            assertEquals(5000, in.read(got));
            assertArrayEquals(Arrays.copyOf(data, 5000), got);
            assertEquals(3192, in.read(got));
            assertArrayEquals(slice(data, 5000, 3192), Arrays.copyOf(got, 3192));
            out.close();
            assertEquals(-1, in.read(got));
        });
    }

    /** Scenario: ask for the available data before every read, of all sizes. Expected: the same data, in the same order. */
    @Test
    void availableLosesNothing() throws IOException {
        byte[] data = json(300_000);
        byte[] compressed = join(Zstd.compress(slice(data, 0, 200_000)), Zstd.compress(slice(data, 200_000, 100_000)));
        ZstdInputStreamNoFinalizer in = new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(compressed) {
            @Override
            public synchronized int read(byte[] b, int offset, int length) {
                return super.read(b, offset, Math.min(length, 777));
            }
        });
        ByteArrayOutputStream got = new ByteArrayOutputStream();
        int size = 1;
        for (int read = 0; read >= 0; size = size * 3 % 10_007) {
            byte[] buffer = new byte[size];
            in.available();
            in.available();
            read = in.read(buffer);
            got.write(buffer, 0, Math.max(read, 0));
        }
        assertArrayEquals(data, got.toByteArray());
        in.resetSession(new ByteArrayInputStream(Zstd.compress(new byte[] {1, 2, 3})));
        assertEquals(1, in.read());
        assertEquals(1, in.available());
        assertEquals(2, in.read());
        assertEquals(1, in.available());
        assertEquals(1, in.read(new byte[10]), "the last byte, and no wait for more");
        assertEquals(-1, in.read());
        // It also must not survive a reset.
        in.resetSession(new ByteArrayInputStream(Zstd.compress(data)));
        assertEquals(10, in.read(new byte[10]));
        assertEquals(1, in.available());
        in.resetSession(new ByteArrayInputStream(Zstd.compress(DATA)));
        assertArrayEquals(DATA, readAll(in));
        in.close();
    }

    @Test
    void anErrorThatAvailableFindsIsForTheNextRead() throws IOException {
        byte[] compressed = join(Zstd.compress(DATA), "this is not zstd".getBytes("UTF-8"));
        try (ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(compressed))) {
            byte[] got = new byte[DATA.length];
            assertEquals(DATA.length, in.read(got));
            assertArrayEquals(DATA, got);
            assertEquals(1, in.available());
            for (int i = 0; i < 2; i++) {
                assertEquals(Zstd.errPrefixUnknown(), assertThrows(ZstdIOException.class, in::read).getErrorCode());
            }
        }
    }

    /** The look-ahead of available() started the next frame, and inside a frame no setting can change. */
    @Test
    void settingsCanChangeBetweenFramesAlsoAfterAvailable() throws IOException {
        byte[] second = json(3000);
        byte[] third = random(500, 9);
        byte[] frames = join(join(Zstd.compress(DATA), Zstd.compress(new byte[0])),
            join(Zstd.compressUsingDict(second, DATA, 3), Zstd.compress(third)));
        try (ZstdDictDecompress dict = new ZstdDictDecompress(DATA); ZstdDictDecompress other = new ZstdDictDecompress(random(100, 1));
             ZstdInputStreamNoFinalizer in = new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(frames))) {
            byte[] got = new byte[5000];
            assertEquals(DATA.length, in.read(got));
            assertEquals(1, in.available());
            in.setLongMax(20);
            assertEquals(1, in.available());
            in.setRefMultipleDDicts(false);
            assertEquals(1, in.available());
            in.setDict(random(100, 1));
            assertEquals(1, in.available());
            in.setDict(other);
            assertEquals(1, in.available());
            in.setDict(dict);
            assertEquals(1, in.available());
            assertEquals(second[0], in.read());
            assertEquals(1, in.available());
            ZstdIOException e = assertThrows(ZstdIOException.class, () -> in.setDict(other));
            assertEquals(Zstd.errStageWrong(), e.getErrorCode(), "now this frame has started");
            assertEquals(second.length - 1, in.read(got));
            assertArrayEquals(slice(second, 1, second.length - 1), Arrays.copyOf(got, second.length - 1));
            assertEquals(1, in.available());
            assertEquals(third.length, in.setDict(new byte[0]).read(got));
            assertArrayEquals(third, Arrays.copyOf(got, third.length));
            in.setDict(dict);
            assertEquals(-1, in.read());
        }
    }

    /** Scenario: the stream has got only the start of the next frame, or all of it, but it needs another dictionary. */
    @ParameterizedTest
    @ValueSource(ints = {3, 9, 1000})
    void aDictionaryCanChangeAfterAvailableFoundNoData(int part) throws IOException {
        byte[] first = Zstd.compress(DATA);
        byte[] frames = join(first, Zstd.compressUsingDict(DATA, FULL_DICT, 3));
        ByteArrayInputStream source = new ByteArrayInputStream(frames) {
            @Override
            public synchronized int read(byte[] b, int offset, int length) {
                return super.read(b, offset, pos == 0 ? first.length + part : length);
            }

            @Override
            public synchronized int available() {
                return 0;
            }
        };
        try (ZstdInputStreamNoFinalizer in = new ZstdInputStreamNoFinalizer(source)) {
            byte[] got = new byte[DATA.length];
            assertEquals(DATA.length, in.read(got));
            assertArrayEquals(DATA, got);
            assertEquals(part < 1000 ? 0 : 1, in.available()); // 1 for the error, as the next read does not have to wait
            in.setDict(FULL_DICT);
            assertArrayEquals(DATA, readAll(in));
        }
    }

    /** When available() had found the last byte of a frame, the read of it went on into the next one, and lost it if that is damaged. */
    @Test
    void aReadOfTheLastByteOfAFrameEndsThere() throws IOException {
        byte[] frames = join(Zstd.compress(DATA), "this is not zstd".getBytes(StandardCharsets.US_ASCII));
        try (ZstdInputStreamNoFinalizer in = new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(frames))) {
            assertEquals(DATA.length - 1, in.read(new byte[DATA.length - 1]));
            assertEquals(1, in.available());
            byte[] got = new byte[100];
            assertEquals(1, in.read(got));
            assertEquals(DATA[DATA.length - 1], got[0]);
            assertEquals(Zstd.errPrefixUnknown(), assertThrows(ZstdIOException.class, () -> in.read(got)).getErrorCode());
        }
    }

    /** The same read decoded the next frame before the caller could set the dictionary of that. */
    @Test
    void aDictionaryCanChangeAfterTheLastByteOfAFrame() throws IOException {
        byte[] frames = join(Zstd.compress(DATA), Zstd.compressUsingDict(DATA, FULL_DICT, 3));
        try (ZstdInputStreamNoFinalizer in = new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(frames))) {
            assertEquals(DATA.length - 1, in.skip(DATA.length - 1));
            assertEquals(1, in.available());
            assertEquals(1, in.read(new byte[100]));
            assertArrayEquals(DATA, readAll(in.setDict(FULL_DICT)));
        }
    }

    /** An error left zstd in the middle of its work, and the next read gave data again, of which some was missing. */
    @Test
    void anInputStreamFailsAgainAfterAnError() throws IOException {
        try (ZstdInputStreamNoFinalizer in = new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(brokenFrame()))) {
            assertEquals(3, in.read(new byte[3]));
            for (int size : new int[] {100, 3, 100}) {
                ZstdIOException e = assertThrows(ZstdIOException.class, () -> in.read(new byte[size]), size + " bytes");
                assertEquals(Zstd.errCorruptionDetected(), e.getErrorCode());
            }
            in.resetSession(new ByteArrayInputStream(Zstd.compress(DATA)));
            assertArrayEquals(DATA, readAll(in));
        }
    }

    /** The context leaked when the pool failed, and nothing was released when the pool failed to take its buffer back. */
    @Test
    void aFailingPool() throws IOException {
        BufferPool failing = new BufferPool() {
            @Override
            public ByteBuffer get(int capacity) {
                return ByteBuffer.allocate(capacity);
            }

            @Override
            public void release(ByteBuffer buffer) {
                throw new IllegalStateException("not mine");
            }
        };
        boolean[] closed = new boolean[1];
        InputStream source = new FilterInputStream(new ByteArrayInputStream(Zstd.compress(DATA))) {
            @Override
            public void close() {
                closed[0] = true;
            }
        };
        ZstdInputStream in = new ZstdInputStream(source, failing);
        assertThrows(IllegalStateException.class, in::close);
        assertTrue(closed[0]);
        BufferPool empty = new BufferPool() {
            @Override
            public ByteBuffer get(int capacity) {
                return null;
            }

            @Override
            public void release(ByteBuffer buffer) {
            }
        };
        assertThrows(ZstdIOException.class, () -> new ZstdOutputStream(new ByteArrayOutputStream(), empty));
    }

    // ---------------------------------------------------------------- dictionaries

    /** Finalizers run in any order, and once: a dictionary finalized first, while in use, was never freed. */
    @Test
    void aDictionaryFinalizedBeforeItsStreamIsFreedWithTheStream() throws IOException {
        ZstdDictCompress dict = new ZstdDictCompress(DATA, 3);
        ZstdOutputStream first = new ZstdOutputStream(new ByteArrayOutputStream()).setDict(dict);
        ZstdOutputStream second = new ZstdOutputStream(new ByteArrayOutputStream()).setDict(dict);
        dict.finalize();
        first.close();
        assertNotEquals(0, dict.nativePtr());
        second.close();
        assertEquals(0, dict.nativePtr());
        dict.close();

        ZstdDictDecompress unused = new ZstdDictDecompress(DATA);
        unused.finalize();
        assertEquals(0, unused.nativePtr());
        unused.finalize();
    }

    /** It was freed as soon as the stream released it, while the threads that compress with it still ran: the JVM crashed. */
    @Test
    void aDictionaryIsFreedAfterTheThreadsThatUseItEnd() throws IOException {
        OutputStream full = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("disk full");
            }
        };
        byte[] data = random(4 << 20, 1); // does not compress, so that zstd searches the dictionary all the time
        ZstdDictCompress dict = new ZstdDictCompress(random(1 << 20, 2), 19);
        ZstdOutputStreamNoFinalizer out = new ZstdOutputStreamNoFinalizer(full, 19);
        out.setWorkers(2).setJobSize(data.length).setDict(dict);
        dict.closeWhenUnused(); // as its finalizer does
        assertThrows(IOException.class, () -> {
            out.write(data);
            out.write(data, 0, 1000); // more than one job, so that the first one starts
            out.flush();
        });
        assertNotEquals(0, dict.nativePtr());
        assertThrows(IOException.class, out::close);
        assertEquals(0, dict.nativePtr());
    }

    /** They stayed locked until the stream was closed, though zstd forgets all of them in both cases. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theDictionariesOfASetAreReleasedWithTheSet(boolean bySingleMode) throws IOException {
        byte[] compressed = Zstd.compressUsingDict(DATA, FULL_DICT, 3);
        try (ZstdInputStreamNoFinalizer in = new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(compressed))) {
            ZstdDictDecompress first = new ZstdDictDecompress(FULL_DICT);
            ZstdDictDecompress second = new ZstdDictDecompress(DATA);
            in.setRefMultipleDDicts(true).setDict(first).setDict(second);
            in.setRefMultipleDDicts(true);
            assertThrows(IllegalStateException.class, first::close);
            assertThrows(IllegalStateException.class, second::close);
            if (bySingleMode) {
                in.setRefMultipleDDicts(false);
            } else {
                in.setDict(new byte[0]);
            }
            first.close();
            second.close();
            assertEquals(Zstd.errDictionaryWrong(), assertThrows(ZstdIOException.class, in::read).getErrorCode());
        }
    }

    /** Scenario: a single dictionary, then the other mode and back without one more. Expected: zstd still has it, so it is in use. */
    @Test
    void aSingleDictionaryStaysWhenTheModeChanges() throws IOException {
        byte[] compressed = Zstd.compressUsingDict(DATA, FULL_DICT, 3);
        ZstdDictDecompress dict = new ZstdDictDecompress(FULL_DICT);
        try (ZstdInputStreamNoFinalizer in = new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(compressed))) {
            in.setDict(dict).setRefMultipleDDicts(true).setRefMultipleDDicts(false);
            assertThrows(IllegalStateException.class, dict::close);
            assertArrayEquals(DATA, readAll(in));
        }
        dict.close();
    }

    /** Setting a dictionary as bytes left the one before it locked until the stream was closed, or for good. */
    @Test
    void aReplacedDictionaryCanBeClosed() throws IOException {
        List<ZstdDictCompress> dicts = new ArrayList<>();
        List<ZstdDictDecompress> ddicts = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            dicts.add(new ZstdDictCompress(DATA, 3));
            ddicts.add(new ZstdDictDecompress(DATA));
        }
        ZstdOutputStream out = new ZstdOutputStream(new ByteArrayOutputStream()).setDict(dicts.get(0)).setDict(DATA).setDict(DATA);
        dicts.get(0).close();
        ZstdDirectBufferCompressingStream direct = new ZstdDirectBufferCompressingStream(ByteBuffer.allocateDirect(1000), 3)
            .setDict(dicts.get(1)).setDict(DATA);
        dicts.get(1).close();
        ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(DATA)).setDict(ddicts.get(0)).setDict(DATA).setDict(DATA);
        ddicts.get(0).close();
        ZstdBufferDecompressingStream buffer = new ZstdBufferDecompressingStream(ByteBuffer.wrap(DATA)).setDict(ddicts.get(1)).setDict(DATA).setDict(DATA);
        ddicts.get(1).close();
        out.close();
        direct.close();
        in.close();
        buffer.close();
    }

    @Test
    void aClosedStreamTakesNoDictionary() throws IOException {
        ZstdDirectBufferCompressingStreamNoFinalizer out = new ZstdDirectBufferCompressingStreamNoFinalizer(ByteBuffer.allocateDirect(1000), 3);
        out.close();
        try (ZstdDictCompress dict = new ZstdDictCompress(DATA, 3)) {
            assertThrows(IllegalStateException.class, () -> out.setDict(dict));
        } // which failed as "in use"
        assertThrows(IllegalStateException.class, () -> out.setDict(DATA));
    }

    /** The legacy trainer gives 0, not an error, and that became an empty dictionary. */
    @Test
    void trainingWithoutEnoughSamplesIsAnError() {
        ZstdDictTrainer trainer = new ZstdDictTrainer(1000, 500);
        for (int i = 0; i < 20; i++) {
            trainer.addSample(new byte[] {(byte) i, 2, 3});
        }
        ZstdException e = assertThrows(ZstdException.class, () -> trainer.trainSamples(true));
        assertEquals(Zstd.errDictionaryCreationFailed(), e.getErrorCode());
    }

    // ---------------------------------------------------------------- the direct compressing stream

    /** Its finalizer was off, unlike what the documentation says, so an abandoned stream leaked. */
    @Test
    void theDirectCompressingStreamIsClosedByItsFinalizer() throws Throwable {
        ByteBuffer target = ByteBuffer.allocateDirect(5000);
        ZstdDirectBufferCompressingStream out = new ZstdDirectBufferCompressingStream(target, 3);
        out.compress(direct(DATA));
        out.finalize();
        assertThrows(IOException.class, () -> out.compress(direct(DATA)));
        ((Buffer) target).flip();
        assertArrayEquals(DATA, Zstd.decompress(bytes(target), 5000));

        ZstdDirectBufferCompressingStream notFinalized = new ZstdDirectBufferCompressingStream(ByteBuffer.allocateDirect(5000), 3);
        notFinalized.setFinalize(false);
        notFinalized.finalize();
        notFinalized.compress(direct(DATA));
        notFinalized.close();
    }

    // ---------------------------------------------------------------- the compression context

    /** Above 27 it silently turned long distance matching off instead. */
    @Test
    void longDistanceMatchingWorksWithAnyWindow() {
        byte[] repeated = random(5 << 20, 11);
        byte[] data = join(join(repeated, random(4 << 20, 12)), repeated);
        try (ZstdCompressCtx ctx = new ZstdCompressCtx(); ZstdDecompressCtx dctx = new ZstdDecompressCtx()) {
            ctx.setLevel(1);
            int without = ctx.compress(data).length;
            for (int windowLog : new int[] {27, 28, Zstd.windowLogMax()}) {
                byte[] compressed = ctx.setLong(windowLog).compress(data);
                assertTrue(compressed.length < without - (4 << 20), windowLog + ": " + compressed.length + " and " + without);
                assertArrayEquals(data, dctx.setLongMax(windowLog).decompress(compressed, data.length));
            }
            assertThrows(ZstdException.class, () -> ctx.setLong(Zstd.windowLogMax() + 1));
            assertEquals(without, ctx.setLong(0).compress(data).length);
        }
    }

    /** They did nothing, without an error, also for the frames after the current one. */
    @Test
    void settingsThatCannotChangeInsideAFrameSaySo() {
        try (ZstdCompressCtx ctx = new ZstdCompressCtx(); ZstdDecompressCtx dctx = new ZstdDecompressCtx()) {
            ByteBuffer out = ByteBuffer.allocateDirect(5000);
            ctx.compressDirectByteBufferStream(out, direct(DATA), EndDirective.FLUSH);
            assertStageWrong(() -> ctx.setChecksum(true));
            assertStageWrong(() -> ctx.setMagicless(true));
            assertStageWrong(() -> ctx.setContentSize(false));
            assertStageWrong(() -> ctx.setDictID(false));
            assertStageWrong(() -> ctx.setLong(20));
            assertStageWrong(() -> ctx.setLong(28));
            assertStageWrong(() -> ctx.registerSequenceProducer(null));
            ctx.compressDirectByteBufferStream(out, direct(new byte[0]), EndDirective.END);
            ctx.setChecksum(true).setContentSize(false).setDictID(false).setMagicless(false).registerSequenceProducer(null);

            ((Buffer) out).flip();
            dctx.decompressDirectByteBufferStream(ByteBuffer.allocateDirect(1), out);
            assertStageWrong(() -> dctx.setMagicless(true));
            dctx.reset();
            dctx.setMagicless(true);
        }
    }

    /** A failed compression left the context inside a frame, so all the settings above were refused after it. */
    @Test
    void theContextCanBeUsedAfterAFailedCompression() {
        try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
            byte[] small = new byte[20];
            assertThrows(ZstdException.class, () -> ctx.compress(small, DATA));
            byte[] compressed = ctx.setChecksum(true).setWorkers(1).registerSequenceProducer(null).compress(DATA);
            assertArrayEquals(DATA, Zstd.decompress(compressed));
            assertThrows(ZstdException.class, () -> ctx.compress(ByteBuffer.allocateDirect(20), direct(DATA)));
            assertEquals(compressed.length - 4, ctx.setChecksum(false).setWorkers(0).registerSequenceProducer(null).compress(DATA).length);
        }
    }

    /** The context took it for the start of a frame, and refused to change the producer. */
    @Test
    void aCallWithWrongBuffersStartsNoFrame() {
        ByteBuffer heap = ByteBuffer.allocate(100);
        ByteBuffer direct = ByteBuffer.allocateDirect(100);
        try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
            ZstdException e = assertThrows(ZstdException.class, () -> ctx.compressDirectByteBufferStream(heap, direct, EndDirective.END));
            assertEquals(-Zstd.errDstSizeTooSmall(), e.getErrorCode());
            ctx.registerSequenceProducer(null);
            e = assertThrows(ZstdException.class, () -> ctx.compressDirectByteBufferStream(direct, heap, EndDirective.END));
            assertEquals(-Zstd.errSrcSizeWrong(), e.getErrorCode());
            ctx.registerSequenceProducer(null);
        }
    }

    /** The context stayed in the broken frame and took what came next for the rest of it: wrong data, or an exception that says "no error". */
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void aContextStartsANewFrameAfterAnErrorInAStream(int kinds) {
        try (ZstdDecompressCtx ctx = new ZstdDecompressCtx().loadDict(FULL_DICT)) {
            ByteBuffer dst = target(5000, kinds);
            for (int i = 0; i < 2; i++) {
                ((Buffer) dst).clear();
                assertFalse(ctx.decompressByteBufferStream(dst, source(FRAME_START, kinds)));
                ZstdException e = assertThrows(ZstdException.class, () -> ctx.decompressByteBufferStream(dst, source(BAD_BLOCK, kinds)));
                assertEquals(-Zstd.errCorruptionDetected(), e.getErrorCode());
                e = assertThrows(ZstdException.class, () -> ctx.decompressByteBufferStream(dst, source(block("the rest", true), kinds)));
                assertEquals(-Zstd.errPrefixUnknown(), e.getErrorCode());
                // The dictionary is still there.
                assertTrue(ctx.decompressByteBufferStream(dst, source(Zstd.compressUsingDict(DATA, FULL_DICT, 3), kinds)));
                ((Buffer) dst).flip();
                assertArrayEquals(DATA, bytes(dst));
            }
        }
    }

    /** The error about calls that had nothing to do must not end the frame, as the ones above do. */
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void aContextGoesOnAfterCallsInVain(int kinds) {
        byte[] compressed = Zstd.compress(DATA);
        for (boolean noRoom : new boolean[] {false, true}) {
            ByteBuffer dst = target(5000, kinds);
            ByteBuffer src = source(compressed, kinds);
            ((Buffer) (noRoom ? dst : src)).limit(10);
            try (ZstdDecompressCtx ctx = new ZstdDecompressCtx()) {
                assertThrows(ZstdException.class, () -> {
                    for (int i = 0; i < 20; i++) {
                        ctx.decompressByteBufferStream(dst, src);
                    }
                });
                ((Buffer) dst).limit(5000);
                ((Buffer) src).limit(compressed.length);
                assertTrue(ctx.decompressByteBufferStream(dst, src));
                ((Buffer) dst).flip();
                assertArrayEquals(DATA, bytes(dst));
            }
        }
    }

    /**
     * zstd decodes a frame without a window of its own, and so without the check of the window's size, when one call has
     * all of the frame and room for its data. On JDK 22+ such a call was cut into parts of 1 MiB, and then valid frames were refused.
     */
    @Test
    void aWholeFrameNeedsNoWindow() throws IOException {
        byte[] data = json(2 << 20);
        byte[] compressed = Zstd.compress(data);
        for (int kinds = 0; kinds < 4; kinds++) {
            ByteBuffer dst = target(data.length, kinds);
            try (ZstdDecompressCtx ctx = new ZstdDecompressCtx().setLongMax(20)) {
                assertTrue(ctx.decompressByteBufferStream(dst, source(compressed, kinds)), "kinds " + kinds);
            }
            ((Buffer) dst).flip();
            assertArrayEquals(data, bytes(dst));
        }
        for (boolean direct : new boolean[] {false, true}) {
            ByteBuffer dst = target(data.length, direct ? 1 : 0);
            try (BaseZstdBufferDecompressingStreamNoFinalizer in = bufferStream(compressed, direct).setLongMax(20)) {
                assertEquals(data.length, in.read(dst));
            }
            ((Buffer) dst).flip();
            assertArrayEquals(data, bytes(dst));
        }
        byte[] same = new byte[2 << 20];
        Arrays.fill(same, (byte) 7); // so that all of the frame is in the buffer of the stream
        try (ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(Zstd.compress(same))).setLongMax(20)) {
            byte[] got = new byte[same.length + 5];
            assertEquals(same.length, in.read(got, 3, same.length));
            assertArrayEquals(same, slice(got, 3, same.length));
            assertEquals(0, got[2] + got[same.length + 3]);
        }
    }

    /** The size was not compared with the array, so zstd read the memory after it. */
    @Test
    void theSizeOfADictionaryIsChecked() {
        try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
            for (int size : new int[] {-1, DATA.length + 1, Integer.MAX_VALUE}) {
                assertEquals(-Zstd.errDictionaryWrong(), Zstd.loadDictCompress(ctx.getNativePtr(), DATA, size));
                assertEquals(-Zstd.errDictionaryWrong(), Zstd.loadDictDecompress(ctx.getNativePtr(), DATA, size)); // not used
            }
            assertEquals(0, Zstd.loadDictCompress(ctx.getNativePtr(), DATA, DATA.length));
        }
    }

    /**
     * On JDK 22+ the JVM could not stop the thread that compresses, so every GC, for example, made all the threads
     * wait until it was done: 13 seconds for 24 MiB.
     */
    @Test
    void otherThreadsRunDuringALongCompression() throws Exception {
        byte[] data = json(300_000);
        Zstd.compress(DATA); // loads the classes, so that native code is all that takes long
        assertOthersRun(() -> Zstd.compress(data, 19));
        assertOthersRun(() -> new ZstdDictCompress(data, 19).close());
        assertOthersRun(() -> {
            try (ZstdOutputStream out = new ZstdOutputStream(new ByteArrayOutputStream(), 19)) {
                out.write(data);
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        });
        assertOthersRun(() -> {
            try (ZstdCompressCtx ctx = new ZstdCompressCtx().setLevel(19)) {
                ctx.compressByteBufferStream(ByteBuffer.allocate(data.length), ByteBuffer.wrap(data), EndDirective.END);
            }
        });
    }

    /** The same for calls that only read an array, but a large one. */
    @Test
    void otherThreadsRunDuringLongReadsOfAnArray() throws Exception {
        byte[] blocks = Arrays.copyOf(FRAME_START, 150_000_000); // empty ones, of 3 bytes, and none is the last
        Zstd.compress(DATA);
        assertOthersRun(() -> assertThrows(ZstdException.class, () -> Zstd.findFrameCompressedSize(blocks)));
        try (ZstdCompressCtx ctx = new ZstdCompressCtx(); ZstdDecompressCtx dctx = new ZstdDecompressCtx()) {
            assertOthersRun(() -> ctx.loadDict(blocks, ZstdDictContentType.RAW_CONTENT));
            assertOthersRun(() -> dctx.loadDict(blocks, ZstdDictContentType.RAW_CONTENT));
            ctx.reset();
            assertOthersRun(() -> assertEquals(0, Zstd.loadDictCompress(ctx.getNativePtr(), blocks, blocks.length)));
        }
        try (ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(DATA))) {
            assertOthersRun(() -> {
                try {
                    in.setDict(blocks);
                } catch (IOException e) {
                    throw new AssertionError(e);
                }
            });
        }
    }

    /**
     * Another thread can stop the one that makes the call, as a GC has to, in the middle of the call: after its first quarter
     * and before its last one. If the JVM cannot stop it, that waits for the end of the call, however long the call takes.
     */
    private static void assertOthersRun(Runnable work) throws Exception {
        StringBuilder results = new StringBuilder();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        int stopped = 0;
        for (int calls = 1; calls <= 3 || System.nanoTime() < deadline; calls++) {
            long[] times = new long[2];
            CountDownLatch started = new CountDownLatch(1);
            FutureTask<Void> call = new FutureTask<>(() -> {
                times[0] = System.nanoTime();
                started.countDown();
                work.run();
                times[1] = System.nanoTime();
            }, null);
            Thread thread = new Thread(call);
            thread.start();
            started.await();
            List<long[]> stops = new ArrayList<>();
            while (!call.isDone()) {
                long before = System.nanoTime();
                thread.getStackTrace();
                stops.add(new long[] {before, System.nanoTime()});
                LockSupport.parkNanos(100_000);
            }
            call.get();
            long quarter = (times[1] - times[0]) / 4;
            int inTheMiddle = 0;
            long longest = 0;
            for (long[] stop : stops) {
                inTheMiddle += stop[0] - times[0] > quarter && times[1] - stop[1] > quarter ? 1 : 0;
                longest = Math.max(longest, stop[1] - stop[0]);
            }
            stopped += inTheMiddle > 0 ? 1 : 0;
            // On a busy machine the threads also wait for each other, so it does not have to be every call.
            if (stopped >= 3 && stopped * 3 >= calls) {
                return;
            }
            if (calls <= 10) {
                results.append(String.format("%n  call of %d us: %d stops, %d in the middle, the longest %d us",
                    4 * quarter / 1000, stops.size(), inTheMiddle, longest / 1000));
            }
        }
        // Gradle shows neither the message of a failed test nor what it prints, but it does show what the process itself writes.
        String message = "The others could stop only " + stopped + " calls:" + results;
        new PrintStream(new FileOutputStream(FileDescriptor.out), true).println(message);
        fail(message);
    }

    private static void assertStageWrong(Runnable action) {
        assertEquals(Zstd.errStageWrong(), assertThrows(ZstdException.class, action::run).getErrorCode());
    }

    /** The state of the previous producer was freed while zstd could still use it, or never. */
    @Test
    void theStatesOfSequenceProducersAreFreedOnceNothingUsesThem() {
        FakeProducer first = new FakeProducer();
        FakeProducer second = new FakeProducer();
        try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
            ctx.registerSequenceProducer(first);
            second.createError = new UnsatisfiedLinkError("no library");
            assertSame(second.createError, assertThrows(Error.class, () -> ctx.registerSequenceProducer(second)));
            assertEquals(0, first.freed);
            second.createError = null;
            second.functionError = new IllegalStateException("no function");
            assertSame(second.functionError, assertThrows(RuntimeException.class, () -> ctx.registerSequenceProducer(second)));
            assertEquals(0, first.freed);
            assertEquals(second.created, second.freed);
            second.functionError = null;
            ctx.registerSequenceProducer(second);
            assertEquals(1, first.freed);
            assertEquals(1, second.created - second.freed);
        }
        assertEquals(second.created, second.freed);
    }

    private static final class FakeProducer implements SequenceProducer {
        Error createError;
        RuntimeException functionError;
        int created;
        int freed;

        @Override
        public long getFunctionPointer() {
            if (functionError != null) {
                throw functionError;
            }
            return 0x1000; // never called here
        }

        @Override
        public long createState() {
            if (createError != null) {
                throw createError;
            }
            return ++created;
        }

        @Override
        public void freeState(long state) {
            assertEquals(created, state);
            freed++;
        }
    }

    // ---------------------------------------------------------------- helpers

    private static byte[] trainedDictionary() {
        ZstdDictTrainer trainer = new ZstdDictTrainer(100_000, 1000);
        for (int size = 300; size < 400; size++) {
            trainer.addSample(json(size));
        }
        return trainer.trainSamples();
    }

    /** The header of a frame made by hand, with a window of 1 KiB, and a block of a type that does not exist. */
    private static final byte[] FRAME_START = {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0, 0};
    private static final byte[] BAD_BLOCK = {6, 0, 0};

    /** A block that is not compressed. */
    private static byte[] block(String data, boolean last) {
        return join(new byte[] {(byte) (data.length() << 3 | (last ? 1 : 0)), 0, 0}, data.getBytes(StandardCharsets.US_ASCII));
    }

    /** A read of 3 bytes ends inside its first block, one of 100 with an error. */
    private static byte[] brokenFrame() {
        return join(join(FRAME_START, block("some ", false)), join(block("data", false), BAD_BLOCK));
    }

    /** With bit 0 of kinds the target is direct, with bit 1 the source. */
    private static ByteBuffer target(int size, int kinds) {
        return (kinds & 1) == 0 ? ByteBuffer.allocate(size) : ByteBuffer.allocateDirect(size);
    }

    private static ByteBuffer source(byte[] data, int kinds) {
        return (kinds & 2) == 0 ? ByteBuffer.wrap(data) : direct(data);
    }

    static ByteBuffer direct(byte[] data) {
        ByteBuffer buffer = ByteBuffer.allocateDirect(data.length);
        buffer.put(data);
        ((Buffer) buffer).flip();
        return buffer;
    }

    static byte[] bytes(ByteBuffer buffer) {
        byte[] result = new byte[buffer.remaining()];
        buffer.duplicate().get(result);
        return result;
    }

    static BaseZstdBufferDecompressingStreamNoFinalizer bufferStream(byte[] compressed, boolean direct) {
        return direct ? new ZstdDirectBufferDecompressingStreamNoFinalizer(direct(compressed))
            : new ZstdBufferDecompressingStreamNoFinalizer(ByteBuffer.wrap(compressed));
    }

    static byte[] readBuffers(BaseZstdBufferDecompressingStreamNoFinalizer stream, boolean direct) throws IOException {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        try (BaseZstdBufferDecompressingStreamNoFinalizer in = stream) {
            while (in.hasRemaining()) {
                ByteBuffer target = direct ? ByteBuffer.allocateDirect(300) : ByteBuffer.allocate(300);
                in.read(target);
                ((Buffer) target).flip();
                result.write(bytes(target));
            }
        }
        return result.toByteArray();
    }
}
