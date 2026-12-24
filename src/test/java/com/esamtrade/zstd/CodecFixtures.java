package com.esamtrade.zstd;

import org.junit.jupiter.api.Named;
import org.junit.jupiter.params.provider.Arguments;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.stream.Stream;

import static com.esamtrade.zstd.SeekableFiles.join;
import static com.esamtrade.zstd.SeekableFiles.json;
import static com.esamtrade.zstd.SeekableFiles.random;
import static com.esamtrade.zstd.SettingsFixtures.BIG_ROOM;

/** Data and helpers shared by the tests of the compressors and decompressors. */
final class CodecFixtures {

    static final byte[] SMALL_JSON = json(3000);
    static final byte[] SMALL_DICT = json(2000);
    static final byte[] SHORT_JSON = json(1000);
    static final int ROOM = 5000;
    /** Not compressible: zstd stores it as it is, so only a checksum can notice a changed byte. */
    static final byte[] NOISE = random(1000, 7);
    /** Unlike other bytes it has an id, which the frames made with it have too. */
    static final byte[] FULL_DICT = trainedDictionary();

    /** The header of a frame made by hand, with a window of 1 KiB, and a block of a type that does not exist. */
    static final byte[] FRAME_START = {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0, 0};

    static final byte[] BAD_BLOCK = {6, 0, 0};

    private CodecFixtures() {
    }

    /** A block that is not compressed. */
    static byte[] block(String data, boolean last) {
        return join(new byte[] {(byte) (data.length() << 3 | (last ? 1 : 0)), 0, 0}, data.getBytes(StandardCharsets.US_ASCII));
    }

    /** A read of 3 bytes ends inside its first block, one of 100 with an error. */
    static byte[] brokenFrame() {
        return join(join(FRAME_START, block("some ", false)), join(block("data", false), BAD_BLOCK));
    }

    /** With bit 0 of kinds the target is direct, with bit 1 the source. */
    static ByteBuffer target(int size, int kinds) {
        return (kinds & 1) == 0 ? ByteBuffer.allocate(size) : ByteBuffer.allocateDirect(size);
    }

    static ByteBuffer source(byte[] data, int kinds) {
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

    static byte[] trainedDictionary() {
        ZstdDictTrainer trainer = new ZstdDictTrainer(100_000, 1000);
        for (int size = 300; size < 400; size++) {
            trainer.addSample(json(size));
        }
        return trainer.trainSamples();
    }

    static long checked(long result) {
        if (Zstd.isError(result)) {
            throw new ZstdException(result);
        }
        return result;
    }

    static ByteBuffer part(byte[] data, int from, int size, boolean direct) {
        byte[] part = Arrays.copyOfRange(data, from, from + size);
        return direct ? direct(part) : ByteBuffer.wrap(part);
    }

    static final class CountingPool implements BufferPool {
        int taken;
        int returned;

        @Override
        public ByteBuffer get(int capacity) {
            taken++;
            return ByteBuffer.allocate(capacity);
        }

        @Override
        public void release(ByteBuffer buffer) {
            returned++;
        }
    }

    interface CompressorMaker {
        Closeable make(ZstdCompressOptions options, BufferPool pool) throws IOException;
    }

    static Stream<Arguments> compressingStreams() {
        return Stream.of(
            compressor("ZstdOutputStream", (o, p) -> new ZstdOutputStream(new ByteArrayOutputStream(), o, false, p)),
            compressor("ZstdOutputStreamNoFinalizer", (o, p) -> new ZstdOutputStreamNoFinalizer(new ByteArrayOutputStream(), o, false, p)),
            compressor("ZstdDirectBufferCompressingStream", (o, p) -> new ZstdDirectBufferCompressingStream(ByteBuffer.allocateDirect(BIG_ROOM), o)),
            compressor("ZstdDirectBufferCompressingStreamNoFinalizer",
                (o, p) -> new ZstdDirectBufferCompressingStreamNoFinalizer(ByteBuffer.allocateDirect(BIG_ROOM), o)));
    }

    static Stream<Arguments> compressors() {
        return Stream.concat(Stream.of(compressor("ZstdCompressCtx", (o, p) -> new ZstdCompressCtx(o))), compressingStreams());
    }

    interface DecompressorMaker {
        Closeable make(ZstdDecompressOptions options, BufferPool pool) throws IOException;
    }

    static Stream<Arguments> decompressingStreams() {
        return Stream.of(
            decompressor("ZstdInputStream", (o, p) -> new ZstdInputStream(new ByteArrayInputStream(SMALL_JSON), o, false, p)),
            decompressor("ZstdInputStreamNoFinalizer", (o, p) -> new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(SMALL_JSON), o, false, p)),
            decompressor("ZstdBufferDecompressingStream", (o, p) -> new ZstdBufferDecompressingStream(ByteBuffer.wrap(SMALL_JSON), o)),
            decompressor("ZstdBufferDecompressingStreamNoFinalizer",
                (o, p) -> new ZstdBufferDecompressingStreamNoFinalizer(ByteBuffer.wrap(SMALL_JSON), o)),
            decompressor("ZstdDirectBufferDecompressingStream", (o, p) -> new ZstdDirectBufferDecompressingStream(direct(SMALL_JSON), o)),
            decompressor("ZstdDirectBufferDecompressingStreamNoFinalizer",
                (o, p) -> new ZstdDirectBufferDecompressingStreamNoFinalizer(direct(SMALL_JSON), o)));
    }

    static Stream<Arguments> decompressors() {
        return Stream.concat(Stream.of(decompressor("ZstdDecompressCtx", (o, p) -> new ZstdDecompressCtx(o))), decompressingStreams());
    }

    static Arguments compressor(String name, CompressorMaker maker) {
        return Arguments.of(Named.of(name, maker));
    }

    static Arguments decompressor(String name, DecompressorMaker maker) {
        return Arguments.of(Named.of(name, maker));
    }
}
