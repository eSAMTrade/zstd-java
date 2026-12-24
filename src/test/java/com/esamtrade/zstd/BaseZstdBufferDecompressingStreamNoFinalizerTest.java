package com.esamtrade.zstd;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;

import static com.esamtrade.zstd.CodecFixtures.ROOM;
import static com.esamtrade.zstd.CodecFixtures.SHORT_JSON;
import static com.esamtrade.zstd.CodecFixtures.SMALL_JSON;
import static com.esamtrade.zstd.CodecFixtures.brokenFrame;
import static com.esamtrade.zstd.CodecFixtures.bufferStream;
import static com.esamtrade.zstd.CodecFixtures.bytes;
import static com.esamtrade.zstd.CodecFixtures.direct;
import static com.esamtrade.zstd.CodecFixtures.part;
import static com.esamtrade.zstd.CodecFixtures.readBuffers;
import static com.esamtrade.zstd.CodecFixtures.source;
import static com.esamtrade.zstd.CodecFixtures.target;
import static com.esamtrade.zstd.SeekableFiles.json;
import static com.esamtrade.zstd.SeekableFiles.random;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the streams over heap and over direct buffers share. */
class BaseZstdBufferDecompressingStreamNoFinalizerTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSourceOfTheOtherKindIsRefused(boolean direct) {
        ByteBuffer wrong = direct ? ByteBuffer.allocate(1) : ByteBuffer.allocateDirect(1);

        assertThrows(IllegalArgumentException.class, () -> {
            if (direct) {
                new ZstdDirectBufferDecompressingStreamNoFinalizer(wrong);
            } else {
                new ZstdBufferDecompressingStreamNoFinalizer(wrong);
            }
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aTargetOfTheOtherKindIsRefused(boolean direct) throws IOException {
        ByteBuffer wrong = direct ? ByteBuffer.allocate(1) : ByteBuffer.allocateDirect(1);
        try (BaseZstdBufferDecompressingStreamNoFinalizer in = bufferStream(Zstd.compress(SMALL_JSON), direct)) {
            assertThrows(IllegalArgumentException.class, () -> in.read(wrong));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aReadOnlyTargetIsRefusedAndTheStreamGoesOn(boolean direct) throws IOException {
        ByteBuffer right = direct ? ByteBuffer.allocateDirect(1) : ByteBuffer.allocate(1);
        try (BaseZstdBufferDecompressingStreamNoFinalizer in = bufferStream(Zstd.compress(SMALL_JSON), direct)) {
            assertThrows(IllegalArgumentException.class, () -> in.read(right.asReadOnlyBuffer()));

            assertEquals(1, in.read(right));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void whatIsNotAFrameIsAnError(boolean direct) throws IOException {
        ByteBuffer target = direct ? ByteBuffer.allocateDirect(1) : ByteBuffer.allocate(1);
        try (BaseZstdBufferDecompressingStreamNoFinalizer in = bufferStream(random(100, 1), direct)) {
            assertThrows(ZstdIOException.class, () -> in.read(target));
        }
    }

    /** Scenario: refill gives the rest of the data. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void refillGivesTheRestOfTheData(boolean direct) throws IOException {
        byte[] compressed = Zstd.compress(SMALL_JSON);
        ByteBuffer[] next = new ByteBuffer[1];
        try (BaseZstdBufferDecompressingStreamNoFinalizer in = refilling(part(compressed, 0, 20, direct), next)) {
            ByteBuffer target = direct ? ByteBuffer.allocateDirect(ROOM) : ByteBuffer.allocate(ROOM);
            next[0] = part(compressed, 20, compressed.length - 20, direct);

            in.read(target); // the first piece, after which refill is asked for the next
            in.read(target);

            assertEquals(SMALL_JSON.length, target.position());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRefillOfTheOtherKindIsRefused(boolean direct) throws IOException {
        byte[] compressed = Zstd.compress(SMALL_JSON);
        ByteBuffer[] next = new ByteBuffer[1];
        try (BaseZstdBufferDecompressingStreamNoFinalizer in = refilling(part(compressed, 0, 20, direct), next)) {
            ByteBuffer target = direct ? ByteBuffer.allocateDirect(ROOM) : ByteBuffer.allocate(ROOM);
            next[0] = part(compressed, 20, compressed.length - 20, direct);
            in.read(target);
            next[0] = part(new byte[0], 0, 0, !direct);

            assertThrows(IllegalArgumentException.class, () -> in.read(target));
        }
    }

    /** The documented loop, while (hasRemaining()) read(), never ended. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aBufferStreamWithoutAWholeHeaderEnds(boolean direct) {
        byte[] compressed = Zstd.compress(SHORT_JSON);
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            assertEquals(0, readBuffers(bufferStream(new byte[0], direct), direct).length);
            for (int size : new int[] {1, 3, 5, compressed.length - 1}) {
                ZstdIOException e = assertThrows(ZstdIOException.class,
                    () -> readBuffers(bufferStream(Arrays.copyOf(compressed, size), direct), direct), "size " + size);
                if (size < 6) {
                    assertEquals(Zstd.errCorruptionDetected(), e.getErrorCode());
                }
            }
            assertArrayEquals(SHORT_JSON, readBuffers(bufferStream(compressed, direct), direct));
        });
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
        byte[] compressed = Zstd.compress(SHORT_JSON);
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
            assertArrayEquals(SHORT_JSON, bytes(target));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aWholeFrameNeedsNoWindow(boolean direct) throws IOException {
        byte[] data = json(2 << 20);
        byte[] compressed = Zstd.compress(data);
        ZstdDecompressOptions options = ZstdDecompressOptions.builder().windowLogMax(20).build();
        ByteBuffer dst = target(data.length, direct ? 1 : 0);

        try (BaseZstdBufferDecompressingStreamNoFinalizer in = direct
                ? new ZstdDirectBufferDecompressingStreamNoFinalizer(direct(compressed), options)
                : new ZstdBufferDecompressingStreamNoFinalizer(ByteBuffer.wrap(compressed), options)) {
            assertEquals(data.length, in.read(dst));
        }

        ((Buffer) dst).flip();
        assertArrayEquals(data, bytes(dst));
    }

    private static BaseZstdBufferDecompressingStreamNoFinalizer refilling(ByteBuffer first, ByteBuffer[] next) {
        return first.isDirect() ? new ZstdDirectBufferDecompressingStreamNoFinalizer(first) {
            @Override
            protected ByteBuffer refill(ByteBuffer toRefill) {
                return next[0];
            }
        } : new ZstdBufferDecompressingStreamNoFinalizer(first) {
            @Override
            protected ByteBuffer refill(ByteBuffer toRefill) {
                return next[0];
            }
        };
    }
}
