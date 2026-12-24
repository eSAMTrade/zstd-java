package com.esamtrade.zstd;

import org.junit.jupiter.api.Named;
import org.junit.jupiter.params.provider.Arguments;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static com.esamtrade.zstd.SeekableFiles.json;
import static com.esamtrade.zstd.SeekableFiles.readAll;
import static com.esamtrade.zstd.CodecFixtures.bytes;
import static com.esamtrade.zstd.CodecFixtures.direct;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Data, frame headers and ways to write and read frames, for the tests of the options. */
final class SettingsFixtures {

    static final int MAGIC = 0xFD2FB528;
    static final byte[] DATA = json(20_000);
    static final int BIG_ROOM = 1 << 20;
    static final byte[] TRAINED_DICT = trainDictionary(1, "order");
    static final byte[] OTHER_DICT = trainDictionary(2, "trade");
    static final byte[] SAMPLE = sample(new Random(3), "order");

    private SettingsFixtures() {
    }

    private static byte[] sample(Random random, String kind) {
        StringBuilder text = new StringBuilder();
        for (int line = 0; line < 8; line++) {
            text.append("{\"").append(kind).append("Id\":").append(random.nextInt(100_000))
                .append(",\"state\":\"ACTIVE\",\"deliveryArea\":\"10YRO-TEL------P\",\"price\":").append(random.nextInt(500)).append("}\n");
        }
        return text.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static byte[] trainDictionary(int seed, String kind) {
        Random random = new Random(seed);
        ZstdDictTrainer trainer = new ZstdDictTrainer(1 << 20, 2000);
        for (int i = 0; i < 500; i++) {
            trainer.addSample(sample(random, kind));
        }
        return trainer.trainSamples();
    }

    /** The header of a zstd frame, read as RFC 8878 says. */
    static final class FrameHeader {
        final boolean magic;
        final boolean checksum;
        final long dictId; // 0 when the header has none
        final long contentSize; // -1 when the header has none
        final long windowSize;

        private FrameHeader(boolean magic, boolean checksum, long dictId, long contentSize, long windowSize) {
            this.magic = magic;
            this.checksum = checksum;
            this.dictId = dictId;
            this.contentSize = contentSize;
            this.windowSize = windowSize;
        }

        /** A frame that does not start with the magic number is read as a magicless one. */
        static FrameHeader parse(byte[] frame) {
            ByteBuffer b = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
            boolean magic = b.getInt(0) == MAGIC;
            if (magic) {
                b.getInt();
            }
            int descriptor = b.get() & 0xFF;
            boolean singleSegment = (descriptor & 0x20) != 0;
            long window = 0;
            if (!singleSegment) {
                int windowDescriptor = b.get() & 0xFF;
                long base = 1L << (10 + (windowDescriptor >> 3));
                window = base + base / 8 * (windowDescriptor & 7);
            }
            long dictId = readUnsigned(b, new int[] {0, 1, 2, 4}[descriptor & 3]);
            int flag = descriptor >> 6;
            int sizeBytes = flag == 0 ? (singleSegment ? 1 : 0) : 1 << flag;
            long contentSize = sizeBytes == 0 ? -1 : readUnsigned(b, sizeBytes) + (sizeBytes == 2 ? 256 : 0);
            return new FrameHeader(magic, (descriptor & 4) != 0, dictId, contentSize, singleSegment ? contentSize : window);
        }

        private static long readUnsigned(ByteBuffer b, int count) {
            long value = 0;
            for (int i = 0; i < count; i++) {
                value |= (long) (b.get() & 0xFF) << (8 * i);
            }
            return value;
        }
    }

    /** A frame made by hand: a window of 2^windowLog, no content size, and one block that is not compressed. */
    static byte[] frameWithWindow(int windowLog) {
        return new byte[] {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0, (byte) ((windowLog - 10) << 3), 3 << 3 | 1, 0, 0, 'a', 'b', 'c'};
    }

    static byte[] compress(ZstdCompressOptions options, byte[] data) {
        try (ZstdCompressCtx ctx = new ZstdCompressCtx(options)) {
            return ctx.compress(data);
        }
    }

    static byte[] decompress(ZstdDecompressOptions options, byte[] frame) throws IOException {
        return readStream(new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(frame), options));
    }

    interface StreamOpener {
        OutputStream open(OutputStream target) throws IOException;
    }

    static byte[] write(byte[] data, StreamOpener opener) throws IOException {
        ByteArrayOutputStream target = new ByteArrayOutputStream();
        try (OutputStream out = opener.open(target)) {
            out.write(data);
        }
        return target.toByteArray();
    }

    static byte[] writeStream(ZstdCompressOptions options, byte[] data) throws IOException {
        return write(data, target -> new ZstdOutputStreamNoFinalizer(target, options));
    }

    static byte[] writeDirect(ZstdCompressOptions options, byte[] data) throws IOException {
        ByteBuffer target = ByteBuffer.allocateDirect((int) Zstd.compressBound(data.length) + 1024);
        try (ZstdDirectBufferCompressingStreamNoFinalizer out = new ZstdDirectBufferCompressingStreamNoFinalizer(target, options)) {
            out.compress(direct(data));
        }
        ((Buffer) target).flip();
        return bytes(target);
    }

    static byte[] readStream(InputStream in) throws IOException {
        try (InputStream stream = in) {
            return readAll(stream);
        }
    }

    /** The options classes are values: nothing of them can change, and nothing of them shows. */
    static void assertImmutableClass(Class<?> type) {
        assertTrue(Modifier.isFinal(type.getModifiers()), type + " is final");
        assertTrue(java.util.Arrays.stream(type.getDeclaredConstructors())
            .filter(constructor -> !constructor.isSynthetic())
            .allMatch(constructor -> !Modifier.isPublic(constructor.getModifiers())), "constructors of " + type + " are not public");
        List<String> wrong = new ArrayList<>();
        for (Field field : type.getDeclaredFields()) {
            int modifiers = field.getModifiers();
            if (!field.isSynthetic() && !(Modifier.isPrivate(modifiers) && Modifier.isFinal(modifiers))) {
                wrong.add(field.getName());
            }
        }
        assertTrue(wrong.isEmpty(), "not private and final: " + wrong);
    }

    interface Writer {
        byte[] write(byte[] data) throws Exception;
    }

    interface Reader {
        byte[] read(byte[] frame) throws Exception;
    }

    static Arguments writer(String name, Writer writer) {
        return Arguments.of(Named.of(name, writer));
    }

    static Arguments reader(String name, Reader reader) {
        return Arguments.of(Named.of(name, reader));
    }

    static byte[] flipped(ByteBuffer buffer) {
        ((Buffer) buffer).flip();
        return bytes(buffer);
    }

    /** Its function is null, which zstd takes for no producer: it is never called, only its states are made and freed. */
    static final class FakeProducer implements SequenceProducer {
        private final Set<Long> live = new HashSet<>();
        Error createError;
        RuntimeException functionError;
        int created;
        int freed;

        @Override
        public long getFunctionPointer() {
            if (functionError != null) {
                throw functionError;
            }
            return 0;
        }

        @Override
        public long createState() {
            if (createError != null) {
                throw createError;
            }
            live.add((long) ++created);
            return created;
        }

        @Override
        public void freeState(long state) {
            assertTrue(live.remove(state), "a state that is alive: " + state);
            freed++;
        }
    }
}
