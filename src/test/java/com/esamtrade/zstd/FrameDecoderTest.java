package com.esamtrade.zstd;

import com.esamtrade.zstd.SeekableFiles.MemorySource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.Arrays;

import static com.esamtrade.zstd.SeekableFiles.json;
import static com.esamtrade.zstd.SeekableFiles.random;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FrameDecoderTest {

    private final ZstdDecompressCtx ctx = new ZstdDecompressCtx();

    @AfterEach
    void closeContext() {
        ctx.close();
    }

    private static byte[] frame(byte[] data, boolean checksum) {
        ZstdCompressOptions options = ZstdCompressOptions.builder().checksum(checksum).build();
        try (ZstdCompressCtx compressor = new ZstdCompressCtx(options)) {
            return compressor.compress(data);
        }
    }

    private FrameDecoder startAtFirst(byte [] source) throws IOException {
        FrameDecoder decoder = new FrameDecoder(new MemorySource(source), ctx);
        decoder.start(0, Long.MAX_VALUE);
        return decoder;
    }

    @Test
    void aWholeFrameIsDecodedUpToItsEnd() throws IOException {
        byte[] data = json(300 * 1024);
        byte[] compressed = frame(data, true);

        FrameDecoder decoder = startAtFirst(SeekableFiles.join(compressed, compressed));

        assertTrue(decoder.decodeToEnd());
        assertEquals(compressed.length, decoder.getCompressedSize());
        assertEquals(data.length, decoder.getDataSize());
        assertTrue(decoder.hasChecksum());
        assertNull(decoder.getError());
    }

    @Test
    void aFrameWithoutAChecksumIsKnownAsSuch() throws IOException {
        FrameDecoder decoder = startAtFirst(frame(json(1000), false));

        assertTrue(decoder.decodeToEnd());
        assertFalse(decoder.hasChecksum());
    }

    @Test
    void aCutFrameEndsWithoutAnError() throws IOException {
        byte[] compressed = frame(random(1000, 1), true);

        FrameDecoder decoder = startAtFirst(Arrays.copyOf(compressed, compressed.length - 1));

        assertFalse(decoder.decodeToEnd());
        assertFalse(decoder.isComplete());
        assertNull(decoder.getError());
    }

    @Test
    void aWrongChecksumIsAStateAndNotAnException() throws IOException {
        byte[] compressed = frame(json(1000), true);
        compressed[compressed.length - 1] ^= 1;

        FrameDecoder decoder = startAtFirst(compressed);

        assertFalse(decoder.decodeToEnd());
        assertNotNull(decoder.getError());
        assertEquals(Zstd.errChecksumWrong(), decoder.getError().getErrorCode());
    }

    @Test
    void startingAgainForgetsAnError() throws IOException {
        byte[] compressed = frame(json(1000), true);
        byte[] damaged = compressed.clone();
        damaged[damaged.length - 1] ^= 1;
        FrameDecoder decoder = startAtFirst(SeekableFiles.join(damaged, compressed));
        decoder.decodeToEnd();

        decoder.start(damaged.length, Long.MAX_VALUE);

        assertTrue(decoder.decodeToEnd());
        assertNull(decoder.getError());
        assertEquals(1000, decoder.getDataSize());
    }

    /** Scenario: the header of the only block of a frame is lost, and replaced by the right one. Expected: also if a read ends inside that header. */
    @ParameterizedTest
    @ValueSource(ints = {5, 10, 100_000})
    void aBlockHeaderCanBeReplaced(int maxRead) throws IOException {
        byte[] data = random(1000, 2);
        byte[] compressed = frame(data, true);
        int header = compressed.length - data.length - FrameScanner.CHECKSUM_SIZE - FrameScanner.BLOCK_HEADER_SIZE;
        Arrays.fill(compressed, header, header + FrameScanner.BLOCK_HEADER_SIZE, (byte) 0xFF);
        MemorySource source = new MemorySource(SeekableFiles.join(compressed, compressed));
        source.maxRead = maxRead;
        FrameDecoder decoder = new FrameDecoder(source, ctx);

        decoder.startWithBlockHeader(0, compressed.length, header, FrameScanner.createLastBlockHeader(data.length, false));

        assertTrue(decoder.decodeToEnd());
        assertEquals(data.length, decoder.getDataSize());
        assertEquals(compressed.length, source.bytesRead, "nothing after the frame is read");
    }
}
