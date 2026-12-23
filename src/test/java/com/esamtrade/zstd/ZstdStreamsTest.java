package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.util.Arrays;

import static com.esamtrade.zstd.SeekableFiles.join;
import static com.esamtrade.zstd.SeekableFiles.json;
import static com.esamtrade.zstd.SeekableFiles.random;
import static com.esamtrade.zstd.SeekableFiles.readAll;
import static com.esamtrade.zstd.ZstdRegressionTest.bytes;
import static com.esamtrade.zstd.ZstdRegressionTest.bufferStream;
import static com.esamtrade.zstd.ZstdRegressionTest.direct;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The streams: every setting, the state in which it is allowed, and streams that end or are closed at an odd moment. */
class ZstdStreamsTest {

    private static final byte[] DATA = json(3000);
    private static final byte[] DICT = json(2000);
    private static final int ROOM = 5000;

    // ---------------------------------------------------------------- output stream

    private interface Setter {
        void set(ZstdOutputStream stream, int value) throws IOException;
    }

    /** Scenario: each setting with a good value, with a bad one, inside a frame, and after close. */
    @Test
    void settingsOfTheOutputStream() throws IOException {
        try (ZstdDictCompress dict = new ZstdDictCompress(DICT, 3)) {
            Setter[] setters = {ZstdOutputStream::setWorkers, ZstdOutputStream::setOverlapLog, ZstdOutputStream::setJobSize,
                ZstdOutputStream::setTargetLength, ZstdOutputStream::setLevel, (s, value) -> s.setChecksum(value > 0),
                (s, value) -> s.setDict(DICT), (s, value) -> s.setDict(dict), ZstdOutputStream::setLong,
                ZstdOutputStream::setMinMatch, ZstdOutputStream::setSearchLog, ZstdOutputStream::setChainLog,
                ZstdOutputStream::setHashLog, ZstdOutputStream::setWindowLog, ZstdOutputStream::setStrategy};
            int[] good = {0, 5, 1 << 20, 100, 5, 1, 0, 0, 0, 5, 4, 15, 15, 20, 3};
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            ZstdOutputStream out = new ZstdOutputStream(bytes);
            for (int i = 0; i < setters.length; i++) {
                Setter setter = setters[i];
                setter.set(out, good[i]);
                if (i > 8) { // zstd accepts or limits the others itself
                    assertThrows(ZstdIOException.class, () -> setter.set(out, 1000), "setter " + i);
                }
            }
            out.setCloseFrameOnFlush(false);
            out.write(DATA);
            for (Setter setter : setters) {
                assertThrows(IllegalStateException.class, () -> setter.set(out, 1));
            }
            assertThrows(IllegalStateException.class, () -> out.setCloseFrameOnFlush(true));
            out.close();
            for (Setter setter : setters) {
                assertThrows(IOException.class, () -> setter.set(out, 1));
            }
            assertThrows(IOException.class, () -> out.write(1));
            assertThrows(IOException.class, out::flush);
            try (ZstdDictDecompress ddict = new ZstdDictDecompress(DICT)) {
                assertArrayEquals(DATA, Zstd.decompress(bytes.toByteArray(), ddict, ROOM));
            }
        }
    }

    @Test
    void nullDictionariesAreRefused() throws IOException {
        try (ZstdOutputStream out = new ZstdOutputStream(new ByteArrayOutputStream());
             ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(DATA));
             ZstdBufferDecompressingStream buffer = new ZstdBufferDecompressingStream(ByteBuffer.wrap(DATA))) {
            assertEquals(Zstd.errDictionaryWrong(), assertThrows(ZstdIOException.class, () -> out.setDict((ZstdDictCompress) null)).getErrorCode());
            assertEquals(Zstd.errDictionaryWrong(), assertThrows(ZstdIOException.class, () -> in.setDict((ZstdDictDecompress) null)).getErrorCode());
            assertThrows(NullPointerException.class, () -> buffer.setDict((ZstdDictDecompress) null));
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    void constructorsOfTheOutputStream() throws Throwable {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        OutputStream[] streams = {
            new ZstdOutputStream(bytes, 3), new ZstdOutputStream(bytes, 3, true), new ZstdOutputStream(bytes, 3, true, true),
            new ZstdOutputStream(bytes, NoPool.INSTANCE), new ZstdOutputStream(bytes, RecyclingBufferPool.INSTANCE, 3),
            new ZstdOutputStreamNoFinalizer(bytes, 3), new ZstdOutputStreamNoFinalizer(bytes, RecyclingBufferPool.INSTANCE, 3)};
        for (OutputStream out : streams) {
            out.write(DATA, 0, 1000);
            out.flush();
            out.write(DATA, 1000, 2000);
            if (out instanceof ZstdOutputStream) {
                ((ZstdOutputStream) out).setFinalize(true);
                ((ZstdOutputStream) out).finalize();
            }
            out.close();
        }
        byte[] all = readAll(new ZstdInputStream(new ByteArrayInputStream(bytes.toByteArray())));
        assertEquals(streams.length * DATA.length, all.length);
        assertArrayEquals(DATA, Arrays.copyOfRange(all, all.length - DATA.length, all.length));
        assertTrue(ZstdOutputStream.recommendedCOutSize() > 0);
    }

    @Test
    void theParentCanStayOpen() throws IOException {
        boolean[] closed = new boolean[1];
        ByteArrayOutputStream bytes = new ByteArrayOutputStream() {
            @Override
            public void close() {
                closed[0] = true;
            }
        };
        ZstdOutputStreamNoFinalizer out = new ZstdOutputStreamNoFinalizer(bytes);
        out.closeWithoutClosingParentStream();
        out.close();
        assertFalse(closed[0]);
        assertEquals(0, readAll(new ZstdInputStream(new ByteArrayInputStream(bytes.toByteArray()))).length);
    }

    @Test
    void writesOutsideOfTheArrayAreRefused() throws IOException {
        try (ZstdOutputStream out = new ZstdOutputStream(new ByteArrayOutputStream());
             ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(DATA))) {
            for (int[] range : new int[][] {{-1, 1}, {0, -1}, {1, 10}}) {
                assertThrows(IndexOutOfBoundsException.class, () -> out.write(new byte[10], range[0], range[1]));
                assertThrows(IndexOutOfBoundsException.class, () -> in.read(new byte[10], range[0], range[1]));
            }
            assertEquals(0, in.read(new byte[0]));
        }
    }

    /** Scenario: a flush ends the frame, then close() with nothing more to write. Expected: no empty frame is added. */
    @Test
    void aFrameThatAFlushEnded() throws IOException {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        ZstdOutputStream out = new ZstdOutputStream(compressed).setCloseFrameOnFlush(true);
        out.write(DATA);
        out.flush();
        int size = compressed.size();
        assertEquals(size, Zstd.findFrameCompressedSize(compressed.toByteArray()));
        out.close();
        assertEquals(size, compressed.size());
    }

    /** Scenario: each dictionary replaces the one before. Expected: only the last is in use, and it is the one that counts. */
    @Test
    void theOutputStreamUsesTheLastDictionary() throws IOException {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        ZstdDictCompress first = new ZstdDictCompress(random(1000, 1), 3);
        ZstdDictCompress second = new ZstdDictCompress(DATA, 3);
        try (ZstdOutputStream out = new ZstdOutputStream(compressed).setDict(first).setDict(second)) {
            first.close();
            assertThrows(IllegalStateException.class, second::close);
            out.write(DATA);
        }
        second.close();
        assertArrayEquals(DATA, Zstd.decompress(compressed.toByteArray(), DATA, DATA.length));
        assertThrows(ZstdException.class, () -> Zstd.decompress(compressed.toByteArray(), random(1000, 1), DATA.length));
    }

    /** Scenario: the parent closes the stream when it gets data, at a write, a flush, or the end of a frame. Expected: it stops there. */
    @ParameterizedTest
    @ValueSource(strings = {"write", "flush", "flush with frames", "close"})
    void aParentCanCloseTheStream(String when) throws IOException {
        ZstdOutputStreamNoFinalizer[] zstd = new ZstdOutputStreamNoFinalizer[1];
        int[] writes = new int[1];
        BufferPool small = new BufferPool() { // so that there is always more to write
            @Override
            public ByteBuffer get(int capacity) {
                return ByteBuffer.allocate(1000);
            }

            @Override
            public void release(ByteBuffer buffer) {
            }
        };
        zstd[0] = new ZstdOutputStreamNoFinalizer(new OutputStream() {
            @Override
            public void write(int b) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void write(byte[] b, int offset, int length) throws IOException {
                if (writes[0]++ == 0) {
                    zstd[0].closeWithoutClosingParentStream();
                }
            }
        }, small);
        zstd[0].setCloseFrameOnFlush(when.endsWith("frames"));
        if (when.equals("write")) {
            zstd[0].write(random(1_000_000, 1));
        } else {
            zstd[0].write(random(100_000, 1));
            if (when.equals("close")) {
                zstd[0].close();
            } else {
                zstd[0].flush();
            }
        }
        assertThrows(IOException.class, () -> zstd[0].write(1));
        zstd[0].close();
    }

    /** With a pool that gives small buffers, or one that starts later in its array. */
    @Test
    void anyBufferOfAPoolIsGood() throws IOException {
        BufferPool pool = new BufferPool() {
            @Override
            public ByteBuffer get(int capacity) {
                ByteBuffer buffer = ByteBuffer.allocate(60);
                ((Buffer) buffer).position(10);
                return ((ByteBuffer) ((Buffer) buffer.slice()).position(3));
            }

            @Override
            public void release(ByteBuffer buffer) {
            }
        };
        byte[] data = random(300_000, 2);
        for (boolean closeFrames : new boolean[] {false, true}) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ZstdOutputStream out = new ZstdOutputStream(bytes, pool).setCloseFrameOnFlush(closeFrames)) {
                out.write(data, 0, 200_000);
                out.flush();
                out.write(data, 200_000, 100_000);
            }
            try (ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(bytes.toByteArray()), pool)) {
                assertEquals(1000, in.skip(1000));
                assertArrayEquals(Arrays.copyOfRange(data, 1000, data.length), readAll(in));
            }
        }
    }

    // ---------------------------------------------------------------- input stream

    @Test
    void settingsOfTheInputStream() throws Throwable {
        byte[] compressed = Zstd.compressUsingDict(DATA, DICT, 3);
        ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(join(compressed, compressed)), NoPool.INSTANCE);
        assertTrue(ZstdInputStream.recommendedDInSize() > 0);
        assertTrue(ZstdInputStream.recommendedDOutSize() > 0);
        assertFalse(in.getContinuous());
        assertTrue(in.setContinuous(true).getContinuous());
        in.setContinuous(false).setLongMax(27).setRefMultipleDDicts(false).setDict(DICT);
        in.setFinalize(true);
        assertThrows(ZstdIOException.class, () -> in.setLongMax(100));
        assertEquals(DATA[0], in.read());
        try (ZstdDictDecompress dict = new ZstdDictDecompress(DICT)) {
            assertThrows(ZstdIOException.class, () -> in.setDict(dict));
            assertThrows(ZstdIOException.class, () -> in.setDict(DICT));
            assertThrows(ZstdIOException.class, () -> in.setRefMultipleDDicts(true));
        } // it is not in use
        assertEquals(0, in.skip(0));
        assertEquals(0, in.skip(-5));
        assertEquals(2 * DATA.length - 1, in.skip(Long.MAX_VALUE));
        assertEquals(-1, in.read());
        in.finalize();
        assertThrows(IOException.class, in::read);
        assertThrows(IOException.class, in::available);
        assertThrows(IOException.class, () -> in.skip(1));
        assertThrows(IOException.class, () -> in.setLongMax(27));
        assertThrows(IOException.class, () -> in.setRefMultipleDDicts(true));
        assertThrows(IOException.class, () -> in.setDict(DICT));
        try (ZstdDictDecompress dict = new ZstdDictDecompress(DICT)) {
            assertThrows(IOException.class, () -> in.setDict(dict));
        }
    }

    /** Scenario: single dictionaries, then many at once, then a single one. Expected: those in the set are in use until that mode ends. */
    @Test
    void manyDictionariesAtOnce() throws IOException {
        byte[] compressed = Zstd.compressUsingDict(DATA, DICT, 3);
        ZstdDictDecompress single = new ZstdDictDecompress(DICT);
        ZstdDictDecompress inSet = new ZstdDictDecompress(DICT);
        ZstdDictDecompress last = new ZstdDictDecompress(DICT);
        ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(compressed));
        in.setDict(single).setRefMultipleDDicts(true).setDict(inSet);
        single.close();
        assertThrows(IllegalStateException.class, inSet::close);
        in.setRefMultipleDDicts(false).setDict(last);
        inSet.close();
        assertArrayEquals(DATA, readAll(in));
        assertThrows(IllegalStateException.class, last::close);
        in.close();
        last.close();
    }

    @Test
    void aSourceThatBreaksItsContract() throws IOException {
        try (ZstdInputStream in = new ZstdInputStream(new InputStream() {
            @Override
            public int read() {
                return -1;
            }

            @Override
            public int read(byte[] b, int offset, int length) {
                return length + 1;
            }
        })) {
            assertThrows(IOException.class, in::read);
        }
        ZstdInputStreamNoFinalizer[] closing = new ZstdInputStreamNoFinalizer[1];
        closing[0] = new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(Zstd.compress(DATA)) {
            @Override
            public synchronized int read(byte[] b, int offset, int length) {
                try {
                    closing[0].close();
                } catch (IOException e) {
                    throw new AssertionError(e);
                }
                return super.read(b, offset, length);
            }
        });
        assertThrows(IOException.class, () -> closing[0].read());
    }

    /** Scenario: a source cut inside a frame that says it has more. Expected: an error, or in continuous mode what there is, then the end. */
    @Test
    void aSourceThatEndsWhileItSaysItHasMore() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ZstdOutputStream out = new ZstdOutputStream(bytes);
        out.write(DATA);
        out.flush();
        for (boolean continuous : new boolean[] {false, true}) {
            try (ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(bytes.toByteArray()) {
                @Override
                public synchronized int available() {
                    return 1;
                }
            }).setContinuous(continuous)) {
                byte[] got = new byte[ROOM];
                if (continuous) {
                    assertEquals(DATA.length, in.read(got));
                    assertEquals(-1, in.read(got));
                } else {
                    assertEquals(Zstd.errCorruptionDetected(), assertThrows(ZstdIOException.class, () -> in.read(got)).getErrorCode());
                }
            }
        }
        out.close();
    }

    // ---------------------------------------------------------------- streams over buffers

    @Test
    void theStreamsOverBuffers() throws Throwable {
        byte[] compressed = Zstd.compressUsingDict(DATA, DICT, 3);
        assertTrue(ZstdBufferDecompressingStream.recommendedTargetBufferSize() > 0);
        assertTrue(ZstdDirectBufferDecompressingStream.recommendedTargetBufferSize() > 0);
        assertTrue(ZstdDirectBufferCompressingStream.recommendedOutputBufferSize() > 0);
        for (boolean finalize : new boolean[] {false, true}) {
            ZstdDictDecompress dict = new ZstdDictDecompress(DICT);
            ByteBuffer target = ByteBuffer.allocate(ROOM);
            ZstdBufferDecompressingStream heap = new ZstdBufferDecompressingStream(ByteBuffer.wrap(compressed));
            heap.setLongMax(27).setDict(dict).setDict(dict).setFinalize(finalize);
            assertTrue(heap.hasRemaining());
            assertEquals(DATA.length, heap.read(target));
            assertFalse(heap.hasRemaining());
            assertEquals(0, heap.read(target));
            ByteBuffer directTarget = ByteBuffer.allocateDirect(ROOM);
            ZstdDirectBufferDecompressingStream direct = new ZstdDirectBufferDecompressingStream(direct(compressed));
            direct.setLongMax(27).setDict(dict).setDict(DICT).setFinalize(finalize);
            assertTrue(direct.hasRemaining());
            assertEquals(DATA.length, direct.read(directTarget));
            heap.finalize();
            direct.finalize();
            if (finalize) {
                assertThrows(IOException.class, () -> heap.read(target));
                assertThrows(IOException.class, () -> direct.read(directTarget));
            } else {
                heap.close();
                direct.close();
            }
            heap.close();
            direct.close();
            assertFalse(heap.hasRemaining());
            assertThrows(IOException.class, () -> heap.setLongMax(27));
            assertThrows(IOException.class, () -> heap.setDict(DICT));
            assertThrows(IOException.class, () -> heap.setDict(dict));
            dict.close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void errorsOfTheStreamsOverBuffers(boolean direct) throws IOException {
        ByteBuffer right = direct ? ByteBuffer.allocateDirect(1) : ByteBuffer.allocate(1);
        ByteBuffer wrong = direct ? ByteBuffer.allocate(1) : ByteBuffer.allocateDirect(1);
        if (direct) {
            assertThrows(IllegalArgumentException.class, () -> new ZstdDirectBufferDecompressingStreamNoFinalizer(wrong));
        } else {
            assertThrows(IllegalArgumentException.class, () -> new ZstdBufferDecompressingStreamNoFinalizer(wrong));
            try (ZstdBufferDecompressingStream in = new ZstdBufferDecompressingStream(ByteBuffer.wrap(DATA).asReadOnlyBuffer())) {
                assertThrows(IllegalArgumentException.class, () -> in.read(right));
            }
        }
        try (BaseZstdBufferDecompressingStreamNoFinalizer in = bufferStream(Zstd.compress(DATA), direct);
             ZstdDictDecompress dict = new ZstdDictDecompress(DICT)) {
            assertThrows(IllegalArgumentException.class, () -> in.read(wrong));
            assertThrows(IllegalArgumentException.class, () -> in.read(right.asReadOnlyBuffer()));
            assertThrows(ZstdIOException.class, () -> in.setLongMax(100));
            assertEquals(1, in.read(right));
            assertThrows(ZstdIOException.class, () -> in.setDict(dict));
            assertThrows(ZstdIOException.class, () -> in.setDict(DICT));
        } // which is not in use
        try (BaseZstdBufferDecompressingStreamNoFinalizer in = bufferStream(random(100, 1), direct)) {
            assertThrows(ZstdIOException.class, () -> in.read(right));
        }
    }

    /** Scenario: refill gives the rest of the data in pieces, or a buffer of the wrong kind, or none. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void refill(boolean direct) throws IOException {
        byte[] compressed = Zstd.compress(DATA);
        ByteBuffer[] next = new ByteBuffer[1];
        ByteBuffer first = part(compressed, 0, 20, direct);
        try (BaseZstdBufferDecompressingStreamNoFinalizer in = direct
                ? new ZstdDirectBufferDecompressingStreamNoFinalizer(first) {
                    @Override
                    protected ByteBuffer refill(ByteBuffer toRefill) {
                        return next[0];
                    }
                } : new ZstdBufferDecompressingStreamNoFinalizer(first) {
                    @Override
                    protected ByteBuffer refill(ByteBuffer toRefill) {
                        return next[0];
                    }
                }) {
            ByteBuffer target = direct ? ByteBuffer.allocateDirect(ROOM) : ByteBuffer.allocate(ROOM);
            next[0] = part(compressed, 20, compressed.length - 20, direct);
            in.read(target);
            next[0] = part(new byte[0], 0, 0, !direct);
            assertThrows(IllegalArgumentException.class, () -> in.read(target));
            assertEquals(DATA.length, target.position());
        }
        ZstdBufferDecompressingStream wrapper = new ZstdBufferDecompressingStream(part(compressed, 0, 20, false)) {
            @Override
            protected ByteBuffer refill(ByteBuffer toRefill) {
                return null;
            }
        };
        assertThrows(NullPointerException.class, () -> wrapper.read(ByteBuffer.allocate(ROOM)));
        assertFalse(wrapper.hasRemaining());
        assertThrows(IOException.class, () -> wrapper.read(ByteBuffer.allocate(ROOM)));
        wrapper.close();
    }

    /** Scenario: a source that is empty at first, and one that the caller moves to its end. */
    @Test
    void theSourceCanChangeBetweenReads() throws IOException {
        byte[] compressed = Zstd.compress(DATA);
        int[] refills = new int[1];
        try (ZstdBufferDecompressingStream in = new ZstdBufferDecompressingStream(ByteBuffer.allocate(0)) {
            @Override
            protected ByteBuffer refill(ByteBuffer toRefill) {
                return ++refills[0] == 5 ? ByteBuffer.wrap(compressed) : toRefill;
            }
        }) {
            ByteBuffer target = ByteBuffer.allocate(ROOM);
            while (in.hasRemaining()) {
                in.read(target);
            }
            assertEquals(DATA.length, target.position());
        }
        ByteBuffer twoFrames = ByteBuffer.wrap(join(compressed, compressed));
        try (ZstdBufferDecompressingStream in = new ZstdBufferDecompressingStream(twoFrames)) {
            assertEquals(DATA.length, in.read(ByteBuffer.allocate(ROOM)));
            assertTrue(in.hasRemaining());
            ((Buffer) twoFrames).position(twoFrames.limit());
            assertFalse(in.hasRemaining());
        }
    }

    private static ByteBuffer part(byte[] data, int from, int size, boolean direct) {
        byte[] part = Arrays.copyOfRange(data, from, from + size);
        return direct ? direct(part) : ByteBuffer.wrap(part);
    }

    // ---------------------------------------------------------------- the direct compressing stream

    @Test
    void theDirectCompressingStream() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ByteBuffer target = ByteBuffer.allocateDirect(100);
        byte[] data = random(300_000, 3);
        try (ZstdDictCompress dict = new ZstdDictCompress(DICT, 3)) {
            ZstdDirectBufferCompressingStream out = new ZstdDirectBufferCompressingStream(target, 3) {
                @Override
                protected ByteBuffer flushBuffer(ByteBuffer toFlush) throws IOException {
                    ((Buffer) toFlush).flip();
                    bytes.write(bytes(toFlush));
                    ((Buffer) toFlush).clear();
                    return toFlush;
                }
            };
            out.flush(); // nothing yet
            out.setDict(DICT).setDict(dict).setDict(dict);
            assertThrows(IllegalArgumentException.class, () -> out.compress(ByteBuffer.wrap(data)));
            out.compress(direct(Arrays.copyOf(data, 100)));
            out.compress(direct(Arrays.copyOfRange(data, 100, data.length)));
            assertThrows(IllegalStateException.class, () -> out.setDict(DICT));
            assertThrows(IllegalStateException.class, () -> out.setDict(dict));
            out.flush();
            out.close();
            out.close();
            assertThrows(IOException.class, () -> out.compress(direct(data)));
            assertThrows(IOException.class, out::flush);
        }
        assertArrayEquals(data, Zstd.decompress(bytes.toByteArray(), DICT, data.length));
        assertThrows(IllegalArgumentException.class, () -> new ZstdDirectBufferCompressingStream(ByteBuffer.allocate(10), 3));
        // A dictionary as bytes.
        ByteBuffer whole = ByteBuffer.allocateDirect(ROOM);
        try (ZstdDirectBufferCompressingStream out = new ZstdDirectBufferCompressingStream(whole, 3).setDict(DICT)) {
            out.compress(direct(DATA));
        }
        ((Buffer) whole).flip();
        assertArrayEquals(DATA, Zstd.decompress(bytes(whole), DICT, ROOM));
    }

    /** Scenario: flushBuffer leaves the target full, or closes the stream. Expected: an error, unless everything was written. */
    @Test
    void aTargetThatIsNotEmptied() throws IOException {
        ZstdDirectBufferCompressingStreamNoFinalizer full = new ZstdDirectBufferCompressingStreamNoFinalizer(ByteBuffer.allocateDirect(10), 3);
        assertThrows(IOException.class, () -> full.compress(direct(random(1_000_000, 4))));
        assertThrows(IOException.class, full::flush);
        assertThrows(IOException.class, full::close);
        full.close();

        for (int size : new int[] {10, ROOM}) { // more to write, or not
            boolean[] closed = new boolean[1];
            ByteBuffer target = ByteBuffer.allocateDirect(size);
            ZstdDirectBufferCompressingStreamNoFinalizer out = new ZstdDirectBufferCompressingStreamNoFinalizer(target, 3) {
                @Override
                protected ByteBuffer flushBuffer(ByteBuffer toFlush) throws IOException {
                    ((Buffer) toFlush).clear();
                    if (!closed[0]) {
                        closed[0] = true;
                        close();
                    }
                    return toFlush;
                }
            };
            out.compress(direct(DATA));
            if (size == ROOM) {
                out.flush();
            } else {
                assertThrows(IOException.class, out::flush);
            }
            assertThrows(IOException.class, out::flush);

            closed[0] = false;
            ByteBuffer last = ByteBuffer.allocateDirect(ROOM);
            ZstdDirectBufferCompressingStreamNoFinalizer closing = new ZstdDirectBufferCompressingStreamNoFinalizer(last, 3) {
                @Override
                protected ByteBuffer flushBuffer(ByteBuffer toFlush) throws IOException {
                    if (!closed[0]) {
                        closed[0] = true;
                        close();
                    }
                    return toFlush;
                }
            };
            closing.compress(direct(DATA));
            closing.close();
            ((Buffer) last).flip();
            assertArrayEquals(DATA, Arrays.copyOf(readAll(new ZstdInputStream(new ByteArrayInputStream(bytes(last)))), DATA.length));
        }
    }

    @Test
    void errorsOfTheDirectCompressingStream() throws IOException {
        // A frame cannot be larger than what was promised, which only the context can do.
        ZstdDictCompress dict = new ZstdDictCompress(DICT, 3);
        ZstdDirectBufferCompressingStreamNoFinalizer out = new ZstdDirectBufferCompressingStreamNoFinalizer(ByteBuffer.allocateDirect(ROOM), 3);
        out.setDict(dict);
        out.compress(direct(DATA));
        assertThrows(IllegalStateException.class, dict::close);
        out.close();
        dict.close();
        assertThrows(IllegalStateException.class, () -> out.setDict(dict));
        ZstdDirectBufferCompressingStreamNoFinalizer unused = new ZstdDirectBufferCompressingStreamNoFinalizer(ByteBuffer.allocateDirect(ROOM), 3);
        assertThrows(IllegalStateException.class, () -> unused.setDict(dict));
        unused.close();
        assertSame(null, dict.getByReferenceBuffer());
    }
}
