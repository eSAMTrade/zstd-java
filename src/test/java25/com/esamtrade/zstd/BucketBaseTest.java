package com.esamtrade.zstd;

import com.esamtrade.bucketbase.AbstractAppendOnlySynchronizedBucket;
import com.esamtrade.bucketbase.FSBucket;
import com.esamtrade.bucketbase.IBucket;
import com.esamtrade.bucketbase.MemoryBucket;
import com.esamtrade.bucketbase.ObjectWriter;
import com.esamtrade.bucketbase.PurePosixPath;
import com.esamtrade.bucketbase.PurePosixPrefix;
import com.esamtrade.bucketbase.SeekableInputStream;
import com.esamtrade.bucketbase.ShallowListing;
import com.esamtrade.zstd.SeekableFiles.MemorySource;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

import static com.esamtrade.zstd.SeekableFiles.FRAME_SIZE;
import static com.esamtrade.zstd.SeekableFiles.K;
import static com.esamtrade.zstd.SeekableFiles.json;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every function of a BucketBase {@link IBucket} that reads or writes objects, with zstd data: once in the seekable
 * format and once as plain zstd. In a source set of its own, because BucketBase needs Java 25.
 * The S3 buckets are not here: they need a server.
 */
class BucketBaseTest {

    private static final byte[] DATA = json(3 * FRAME_SIZE + 12_345);
    private static final PurePosixPath NAME = PurePosixPath.from("logs/2026/trades.jsonl.zst");
    private static final PurePosixPath COPY = PurePosixPath.from("copies/trades.jsonl.zst");

    @TempDir
    Path tempDir;

    // ---------------------------------------------------------------- what the tests run with

    enum Storage { MEMORY, FILES, APPEND_ONLY }

    enum Format {
        SEEKABLE {
            @Override
            OutputStream compressTo(OutputStream out) throws IOException {
                return new ZstdSeekableOutputStream(out, 3, FRAME_SIZE);
            }

            @Override
            InputStream decompress(SeekableInputStream object) throws IOException {
                return new ZstdSeekableInputStream(object);
            }

            @Override
            InputStream decompress(byte[] object) throws IOException {
                return new ZstdSeekableInputStream(new MemorySource(object));
            }
        },
        PLAIN {
            @Override
            OutputStream compressTo(OutputStream out) throws IOException {
                return new ZstdOutputStream(out, 3);
            }

            @Override
            InputStream decompress(SeekableInputStream object) throws IOException {
                return new ZstdInputStream(object);
            }

            @Override
            InputStream decompress(byte[] object) throws IOException {
                return new ZstdInputStream(new ByteArrayInputStream(object));
            }
        };

        abstract OutputStream compressTo(OutputStream out) throws IOException;

        abstract InputStream decompress(SeekableInputStream object) throws IOException;

        abstract InputStream decompress(byte[] object) throws IOException;

        byte[] compress(byte[] data) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (OutputStream zstd = compressTo(out)) {
                zstd.write(data);
            }
            return out.toByteArray();
        }
    }

    static Stream<Arguments> everything() {
        return Arrays.stream(Storage.values())
            .flatMap(storage -> Arrays.stream(Format.values()).map(format -> Arguments.of(storage, format)));
    }

    /** Without the append-only bucket, which refuses to remove objects. */
    static Stream<Arguments> removable() {
        return everything().filter(arguments -> arguments.get()[0] != Storage.APPEND_ONLY);
    }

    private IBucket open(Storage storage, String directory) throws IOException {
        return switch (storage) {
            case MEMORY -> new MemoryBucket();
            case FILES -> new FSBucket(tempDir.resolve(directory));
            case APPEND_ONLY -> new AppendOnlyBucket(new FSBucket(tempDir.resolve(directory)));
        };
    }

    private IBucket open(Storage storage) throws IOException {
        return open(storage, "bucket");
    }

    private static final class AppendOnlyBucket extends AbstractAppendOnlySynchronizedBucket {
        private final ReentrantLock lock = new ReentrantLock();

        AppendOnlyBucket(IBucket bucket) {
            super(bucket);
        }

        @Override
        protected void lockObject(PurePosixPath name) {
            lock.lock();
        }

        @Override
        protected void unlockObject(PurePosixPath name) {
            lock.unlock();
        }
    }

    /** Reads an object back through getObjectStream. */
    private static void assertObject(byte[] data, IBucket bucket, PurePosixPath name, Format format) throws IOException {
        try (InputStream in = format.decompress(bucket.getObjectStream(name))) {
            assertArrayEquals(data, in.readAllBytes());
        }
    }

    // ---------------------------------------------------------------- whole objects

    @ParameterizedTest
    @MethodSource("everything")
    void putObjectAndGetObject(Storage storage, Format format) throws IOException {
        byte[] compressed = format.compress(DATA);
        try (IBucket bucket = open(storage)) {
            assertFalse(bucket.exists(NAME));
            bucket.putObject(NAME, compressed);

            assertTrue(bucket.exists(NAME));
            assertEquals(compressed.length, bucket.getSize(NAME));
            byte[] object = bucket.getObject(NAME);
            assertArrayEquals(compressed, object);
            try (InputStream in = format.decompress(object)) {
                assertArrayEquals(DATA, in.readAllBytes());
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Storage.class)
    void compressAndDecompressArrays(Storage storage) throws IOException {
        try (IBucket bucket = open(storage)) {
            bucket.putObject(NAME, Zstd.compress(DATA, 3));
            byte[] object = bucket.getObject(NAME);
            assertEquals(DATA.length, Zstd.getFrameContentSize(object));
            assertArrayEquals(DATA, Zstd.decompress(object, DATA.length));
            assertObject(DATA, bucket, NAME, Format.PLAIN);
        }
    }

    @ParameterizedTest
    @MethodSource("everything")
    void fputObjectAndFgetObject(Storage storage, Format format) throws IOException {
        Path source = tempDir.resolve("source.zst");
        Path target = tempDir.resolve("target.zst");
        try (OutputStream zstd = format.compressTo(Files.newOutputStream(source))) {
            zstd.write(DATA);
        }
        try (IBucket bucket = open(storage)) {
            bucket.fputObject(NAME, source);
            bucket.fgetObject(NAME, target);
            assertObject(DATA, bucket, NAME, format);
        }
        try (InputStream in = format.decompress(Files.readAllBytes(target))) {
            assertArrayEquals(DATA, in.readAllBytes());
        }
    }

    @ParameterizedTest
    @MethodSource("everything")
    void objectWithoutData(Storage storage, Format format) throws IOException {
        try (IBucket bucket = open(storage)) {
            bucket.putObject(NAME, format.compress(new byte[0]));
            try (InputStream in = format.decompress(bucket.getObjectStream(NAME))) {
                assertEquals(-1, in.read());
            }
        }
    }

    // ---------------------------------------------------------------- putObjectStream

    @ParameterizedTest
    @MethodSource("everything")
    void putObjectStreamOfCompressedData(Storage storage, Format format) throws IOException {
        try (IBucket bucket = open(storage)) {
            bucket.putObjectStream(NAME, new ByteArrayInputStream(format.compress(DATA)));
            assertObject(DATA, bucket, NAME, format);
        }
    }

    /** The bucket reads from the zstd stream itself, and stores the decompressed data. */
    @ParameterizedTest
    @MethodSource("everything")
    void putObjectStreamFromZstdStream(Storage storage, Format format) throws IOException {
        PurePosixPath decompressed = PurePosixPath.from("logs/2026/trades.jsonl");
        try (IBucket bucket = open(storage)) {
            bucket.putObject(NAME, format.compress(DATA));
            try (InputStream in = format.decompress(bucket.getObjectStream(NAME))) {
                bucket.putObjectStream(decompressed, in);
            }
            assertArrayEquals(DATA, bucket.getObject(decompressed));
        }
    }

    @ParameterizedTest
    @MethodSource("everything")
    void damagedObjectIsNotStoredDecompressed(Storage storage, Format format) throws IOException {
        PurePosixPath decompressed = PurePosixPath.from("logs/2026/trades.jsonl");
        byte[] damaged = format.compress(DATA);
        Arrays.fill(damaged, 2_000, 2_100, (byte) 0xFF);
        try (IBucket bucket = open(storage)) {
            bucket.putObject(NAME, damaged);
            try (InputStream in = format.decompress(bucket.getObjectStream(NAME))) {
                assertThrows(ZstdIOException.class, () -> bucket.putObjectStream(decompressed, in));
            }
            assertFalse(bucket.exists(decompressed));
        }
    }

    // ---------------------------------------------------------------- getObjectStream

    @ParameterizedTest
    @MethodSource("everything")
    void getObjectStreamReadInParts(Storage storage, Format format) throws IOException {
        try (IBucket bucket = open(storage)) {
            bucket.putObject(NAME, format.compress(DATA));
            SeekableInputStream object = bucket.getObjectStream(NAME);
            try (InputStream in = format.decompress(object)) {
                assertEquals(DATA[0] & 0xFF, in.read());
                assertArrayEquals(Arrays.copyOfRange(DATA, 1, 1_001), in.readNBytes(1_000));
                in.skipNBytes(FRAME_SIZE);
                ByteArrayOutputStream rest = new ByteArrayOutputStream();
                in.transferTo(rest);
                assertArrayEquals(Arrays.copyOfRange(DATA, 1_001 + FRAME_SIZE, DATA.length), rest.toByteArray());
                assertEquals(-1, in.read());
            }
            assertFalse(object.isOpen(), "closing the zstd stream closes the stream of the bucket");
        }
    }

    @ParameterizedTest
    @EnumSource(Storage.class)
    void getObjectStreamWithSeek(Storage storage) throws IOException {
        try (IBucket bucket = open(storage)) {
            bucket.putObject(NAME, Format.SEEKABLE.compress(DATA));
            try (ZstdSeekableInputStream in = new ZstdSeekableInputStream(bucket.getObjectStream(NAME))) {
                assertEquals(DATA.length, in.size());
                assertEquals(4, in.getFrameCount());
                Random random = new Random(7);
                for (int i = 0; i < 100; i++) {
                    int start = random.nextInt(DATA.length);
                    byte[] expected = Arrays.copyOfRange(DATA, start, Math.min(DATA.length, start + 5_000));
                    if (i % 2 == 0) {
                        in.seek(start);
                        assertArrayEquals(expected, in.readNBytes(5_000));
                    } else {
                        ByteBuffer part = i % 4 == 1 ? ByteBuffer.allocateDirect(expected.length)
                            : ByteBuffer.allocate(expected.length);
                        in.position(start);
                        while (part.hasRemaining()) {
                            assertTrue(in.read(part) > 0);
                        }
                        assertEquals(ByteBuffer.wrap(expected), part.flip());
                    }
                    assertEquals(start + expected.length, in.position());
                }
            }
        }
    }

    /** The plain reader skips the seek table; the seekable one needs it. */
    @ParameterizedTest
    @EnumSource(Storage.class)
    void readersWithTheOtherFormat(Storage storage) throws IOException {
        try (IBucket bucket = open(storage)) {
            bucket.putObject(NAME, Format.SEEKABLE.compress(DATA));
            assertObject(DATA, bucket, NAME, Format.PLAIN);

            bucket.putObject(COPY, Format.PLAIN.compress(DATA));
            try (SeekableInputStream object = bucket.getObjectStream(COPY)) {
                assertThrows(ZstdIOException.class, () -> new ZstdSeekableInputStream(object));
                // Refused, but still open: the plain reader can take over from the start.
                object.seek(0);
                try (InputStream in = Format.PLAIN.decompress(object)) {
                    assertArrayEquals(DATA, in.readAllBytes());
                }
            }
        }
    }

    /** Both formats, with the stream of the bucket used as a channel that fills direct buffers. */
    @ParameterizedTest
    @MethodSource("everything")
    void getObjectStreamToDirectBuffers(Storage storage, Format format) throws IOException {
        try (IBucket bucket = open(storage)) {
            bucket.putObject(NAME, format.compress(DATA));
            ByteBuffer target = ByteBuffer.allocateDirect(DATA.length);
            try (SeekableInputStream object = bucket.getObjectStream(NAME);
                 ZstdDirectBufferDecompressingStream in = new ZstdDirectBufferDecompressingStream(
                     ByteBuffer.allocateDirect(10 * K).limit(0)) {
                     @Override
                     protected ByteBuffer refill(ByteBuffer source) {
                         try {
                             source.clear();
                             object.read(source);
                             return source.flip();
                         } catch (IOException e) {
                             throw new UncheckedIOException(e);
                         }
                     }
                 }) {
                while (target.hasRemaining() && in.hasRemaining()) {
                    in.read(target);
                }
            }
            assertEquals(ByteBuffer.wrap(DATA), target.flip());
        }
    }

    // ---------------------------------------------------------------- openWrite

    @ParameterizedTest
    @MethodSource("everything")
    void openWriteAndCommit(Storage storage, Format format) throws IOException {
        try (IBucket bucket = open(storage)) {
            try (ObjectWriter writer = bucket.openWrite(NAME)) {
                try (OutputStream zstd = format.compressTo(writer.stream())) {
                    zstd.write(DATA[0]);
                    zstd.flush();
                    for (int start = 1; start < DATA.length; start += 10_000) {
                        zstd.write(DATA, start, Math.min(10_000, DATA.length - start));
                    }
                }
                assertFalse(bucket.exists(NAME), "closing the zstd stream does not store the object");
                writer.commit();
            }
            assertObject(DATA, bucket, NAME, format);
        }
    }

    @ParameterizedTest
    @MethodSource("everything")
    void openWriteWithTimeoutAndNoCommit(Storage storage, Format format) throws IOException {
        try (IBucket bucket = open(storage)) {
            try (ObjectWriter writer = bucket.openWrite(NAME, 30_000);
                 OutputStream zstd = format.compressTo(writer.stream())) {
                zstd.write(DATA);
            }
            assertFalse(bucket.exists(NAME));

            try (ObjectWriter writer = bucket.openWrite(NAME, 30_000)) {
                try (OutputStream zstd = format.compressTo(writer.stream())) {
                    zstd.write(DATA);
                }
                writer.commit();
            }
            assertObject(DATA, bucket, NAME, format);
        }
    }

    /** From an object cut by a crash to a complete one, with nothing but streams of the buckets. */
    @ParameterizedTest
    @MethodSource("everything")
    void repairFromBucketToBucket(Storage storage, Format format) throws IOException {
        byte[] compressed = format.compress(DATA);
        try (IBucket bucket = open(storage)) {
            bucket.putObject(NAME, Arrays.copyOf(compressed, compressed.length * 2 / 3));
            long recovered;
            try (SeekableInputStream cut = bucket.getObjectStream(NAME); ObjectWriter writer = bucket.openWrite(COPY)) {
                try (ZstdSeekableOutputStream repaired = new ZstdSeekableOutputStream(writer.stream(), 3, FRAME_SIZE)) {
                    recovered = ZstdSeekableOutputStream.repair(cut, repaired).getRecoveredSize();
                }
                writer.commit();
            }
            assertTrue(recovered > 0 && recovered < DATA.length, "recovered " + recovered);
            assertObject(Arrays.copyOf(DATA, (int) recovered), bucket, COPY, Format.SEEKABLE);
        }
    }

    // ---------------------------------------------------------------- copies, lists and removal

    @ParameterizedTest
    @MethodSource("everything")
    void copyObjectFrom(Storage storage, Format format) throws IOException {
        try (IBucket source = open(storage, "source"); IBucket target = open(storage, "target")) {
            source.putObject(NAME, format.compress(DATA));
            target.copyObjectFrom(source, NAME, COPY);
            assertObject(DATA, target, COPY, format);
        }
    }

    @ParameterizedTest
    @MethodSource("everything")
    void copyPrefix(Storage storage, Format format) throws IOException {
        try (IBucket source = open(storage, "source"); IBucket target = open(storage, "target")) {
            putParts(source, format);
            source.copyPrefix(target, PurePosixPrefix.from("logs/"), PurePosixPrefix.from("backup/"), 4);
            assertParts(target, "backup/", format);
            assertParts(source, "logs/", format);
        }
    }

    @ParameterizedTest
    @MethodSource("removable")
    void movePrefix(Storage storage, Format format) throws IOException {
        try (IBucket source = open(storage, "source"); IBucket target = open(storage, "target")) {
            putParts(source, format);
            source.movePrefix(target, PurePosixPrefix.from("logs/"), PurePosixPrefix.from("backup/"), 4);
            assertParts(target, "backup/", format);
            assertEquals(List.of(), source.listObjects());
        }
    }

    @ParameterizedTest
    @MethodSource("everything")
    void listedObjectsAreReadable(Storage storage, Format format) throws IOException {
        try (IBucket bucket = open(storage)) {
            putParts(bucket, format);
            bucket.putObject(PurePosixPath.from("root.zst"), format.compress(DATA));

            assertEquals(7, bucket.listObjects().size());
            for (PurePosixPath name : bucket.listObjects()) {
                try (InputStream in = format.decompress(bucket.getObjectStream(name))) {
                    assertTrue(in.readAllBytes().length > 0);
                }
            }
            ShallowListing root = bucket.shallowListObjects();
            assertEquals(List.of(PurePosixPath.from("root.zst")), root.objects());
            assertEquals(List.of(PurePosixPrefix.from("logs/")), root.prefixes());
            ShallowListing logs = bucket.shallowListObjects(PurePosixPrefix.from("logs/"));
            assertEquals(3, logs.objects().size());
            assertEquals(List.of(PurePosixPrefix.from("logs/old/")), logs.prefixes());
        }
    }

    @ParameterizedTest
    @MethodSource("removable")
    void removeObjectsAfterReading(Storage storage, Format format) throws IOException {
        PurePosixPath part = PurePosixPath.from("logs/part-0.zst");
        try (IBucket bucket = open(storage)) {
            putParts(bucket, format);
            assertObject(part(0), bucket, part, format);
            // Windows refuses to delete a file that is still open: the zstd stream has to have closed it.
            assertEquals(List.of(), bucket.removeObjects(List.of(part)));
            assertFalse(bucket.exists(part));
            bucket.removePrefix(PurePosixPrefix.from("logs/"));
            assertEquals(List.of(), bucket.listObjects());
        }
    }

    private static byte[] part(int index) {
        return Arrays.copyOf(DATA, 100_000 * (index + 1));
    }

    private static String partName(int index) {
        return (index < 3 ? "" : "old/") + "part-" + index + ".zst";
    }

    /** Three objects in logs/, and three in logs/old/. */
    private static void putParts(IBucket bucket, Format format) throws IOException {
        for (int i = 0; i < 6; i++) {
            bucket.putObject(PurePosixPath.from("logs/" + partName(i)), format.compress(part(i)));
        }
    }

    private static void assertParts(IBucket bucket, String prefix, Format format) throws IOException {
        assertEquals(6, Set.copyOf(bucket.listObjects(PurePosixPrefix.from(prefix))).size());
        for (int i = 0; i < 6; i++) {
            assertObject(part(i), bucket, PurePosixPath.from(prefix + partName(i)), format);
        }
    }
}
