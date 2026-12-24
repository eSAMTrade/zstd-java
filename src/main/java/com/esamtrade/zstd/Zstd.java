package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Compresses and decompresses whole data in one call, and tells the limits and the errors of zstd. For many calls a {@link ZstdCompressCtx} and a {@link ZstdDecompressCtx} cost
 * less, and take all the settings.
 * <p>
 * Unless their documentation says otherwise:
 * <ul>
 * <li>The buffers must be direct. The methods that take an offset and a size ignore the position of a buffer and do not change it. The others use what remains in the buffers, and
 *     move their positions past what was read and written.</li>
 * <li>A method that compresses adds a checksum to the frame. {@link #compressBound} tells the size that the destination needs for data that does not compress.</li>
 * <li>The result is the size of what was written, and an error is a {@link ZstdException}.</li>
 * </ul>
 */
public class Zstd {
    private static final @NotNull String MAX_DECOMPRESS_SIZE_PROPERTY = "ZstdMaxDecompressSize";
    private static final long DEFAULT_MAX_DECOMPRESS_SIZE = 512L * 1024L * 1024L;
    /** The trainers of zstd need more samples than this. */
    private static final int TOO_FEW_SAMPLES = 10;

    /**
     * Max memory size automatically allocated on decompression when no explicit content size is supplied.
     *
     * It can be controlled by the ZstdMaxDecompressSize property and defaults to 512MiB
     */
    public static final long MAX_DECOMPRESS_SIZE;

    static {
        long configuredMax;
        try {
            String property = System.getProperty(MAX_DECOMPRESS_SIZE_PROPERTY);
            configuredMax = property == null ? DEFAULT_MAX_DECOMPRESS_SIZE : Long.parseLong(property);
        } catch (NumberFormatException e) {
            configuredMax = DEFAULT_MAX_DECOMPRESS_SIZE;
        }
        MAX_DECOMPRESS_SIZE = Math.min(configuredMax, Integer.MAX_VALUE); // of a byte array
    }

    /**
     * Note: This enum controls features which are conditionally beneficial. Zstd typically will make a final decision on whether to enable the feature ({@link #AUTO}), but setting
     * the switch to {@link #ENABLE} or {@link #DISABLE} allows for force enabling/disabling the feature.
     */
    public enum ParamSwitch {
        /**
         * Let the library automatically determine whether the feature shall be enabled
         */
        AUTO(0),
        /**
         * Force-enable the feature
         */
        ENABLE(1),
        /**
         * Do not use the feature
         */
        DISABLE(2);

        private final int value;

        ParamSwitch(int value) {
            this.value = value;
        }

        public int getValue() {
            return value;
        }
    }

    private static @NotNull ZstdCompressOptions createOptions(int level, boolean checksum) {
        return ZstdCompressOptions.builder().level(level).checksum(checksum).build();
    }

    private static @NotNull ZstdCompressOptions createOptions(byte @NotNull [] dict, int level) {
        return ZstdCompressOptions.builder().dict(dict).level(level).build();
    }

    private static @NotNull ZstdCompressOptions createOptions(@NotNull ZstdDictCompress dict) {
        return ZstdCompressOptions.builder().dict(dict).build();
    }

    private static @NotNull ZstdDecompressOptions createOptions(byte @NotNull [] dict) {
        return ZstdDecompressOptions.builder().dict(dict).build();
    }

    private static @NotNull ZstdDecompressOptions createOptions(@NotNull ZstdDictDecompress dict) {
        return ZstdDecompressOptions.builder().dicts(dict).build();
    }

    private static int compress(byte @NotNull [] dst, int dstOffset, int dstSize, byte @NotNull [] src, int srcOffset, int srcSize, @NotNull ZstdCompressOptions options) {
        try (ZstdCompressCtx ctx = new ZstdCompressCtx(options)) {
            return ctx.compressByteArray(dst, dstOffset, dstSize, src, srcOffset, srcSize);
        }
    }

    private static int compress(@NotNull ByteBuffer dst, int dstOffset, int dstSize, @NotNull ByteBuffer src, int srcOffset, int srcSize, @NotNull ZstdCompressOptions options) {
        try (ZstdCompressCtx ctx = new ZstdCompressCtx(options)) {
            return ctx.compressDirectByteBuffer(dst, dstOffset, dstSize, src, srcOffset, srcSize);
        }
    }

    private static byte @NotNull [] compress(byte @NotNull [] src, @NotNull ZstdCompressOptions options) {
        try (ZstdCompressCtx ctx = new ZstdCompressCtx(options)) {
            return ctx.compress(src);
        }
    }

    private static int compress(@NotNull ByteBuffer dst, @NotNull ByteBuffer src, @NotNull ZstdCompressOptions options) {
        try (ZstdCompressCtx ctx = new ZstdCompressCtx(options)) {
            return ctx.compress(dst, src);
        }
    }

    private static @NotNull ByteBuffer compress(@NotNull ByteBuffer src, @NotNull ZstdCompressOptions options) {
        try (ZstdCompressCtx ctx = new ZstdCompressCtx(options)) {
            return ctx.compress(src);
        }
    }

    private static int decompress(byte @NotNull [] dst, int dstOffset, int dstSize, byte @NotNull [] src, int srcOffset, int srcSize, @NotNull ZstdDecompressOptions options) {
        try (ZstdDecompressCtx ctx = new ZstdDecompressCtx(options)) {
            return ctx.decompressByteArray(dst, dstOffset, dstSize, src, srcOffset, srcSize);
        }
    }

    private static int decompress(@NotNull ByteBuffer dst, int dstOffset, int dstSize, @NotNull ByteBuffer src, int srcOffset, int srcSize,
                                  @NotNull ZstdDecompressOptions options) {
        try (ZstdDecompressCtx ctx = new ZstdDecompressCtx(options)) {
            return ctx.decompressDirectByteBuffer(dst, dstOffset, dstSize, src, srcOffset, srcSize);
        }
    }

    private static byte @NotNull [] decompress(byte @NotNull [] src, int originalSize, @NotNull ZstdDecompressOptions options) {
        try (ZstdDecompressCtx ctx = new ZstdDecompressCtx(options)) {
            return ctx.decompress(src, originalSize);
        }
    }

    private static int decompress(@NotNull ByteBuffer dst, @NotNull ByteBuffer src, @NotNull ZstdDecompressOptions options) {
        try (ZstdDecompressCtx ctx = new ZstdDecompressCtx(options)) {
            return ctx.decompress(dst, src);
        }
    }

    private static @NotNull ByteBuffer decompress(@NotNull ByteBuffer src, int originalSize, @NotNull ZstdDecompressOptions options) {
        try (ZstdDecompressCtx ctx = new ZstdDecompressCtx(options)) {
            return ctx.decompress(src, originalSize);
        }
    }

    public static long compress(byte @NotNull [] dst, byte @NotNull [] src, int level, boolean checksumFlag) {
        ZstdCompressOptions options = createOptions(level, checksumFlag);
        return compress(dst, 0, dst.length, src, 0, src.length, options);
    }

    public static long compress(byte @NotNull [] dst, byte @NotNull [] src, int level) {
        return compress(dst, src, level, true);
    }

    public static long compress(byte @NotNull [] dst, byte @NotNull [] src, byte @NotNull [] dict, int level) {
        ZstdCompressOptions options = createOptions(dict, level);
        return compress(dst, 0, dst.length, src, 0, src.length, options);
    }

    public static long compress(byte @NotNull [] dst, byte @NotNull [] src, @NotNull ZstdDictCompress dict) {
        ZstdCompressOptions options = createOptions(dict);
        return compress(dst, 0, dst.length, src, 0, src.length, options);
    }

    public static byte @NotNull [] compress(byte @NotNull [] src) {
        ZstdCompressOptions options = ZstdCompressOptions.getDefaults();
        return compress(src, options);
    }

    public static byte @NotNull [] compress(byte @NotNull [] src, int level) {
        ZstdCompressOptions options = createOptions(level, true);
        return compress(src, options);
    }

    public static byte @NotNull [] compress(byte @NotNull [] src, @NotNull ZstdDictCompress dict) {
        ZstdCompressOptions options = createOptions(dict);
        return compress(src, options);
    }

    public static byte @NotNull [] compressUsingDict(byte @NotNull [] src, byte @NotNull [] dict, int level) {
        ZstdCompressOptions options = createOptions(dict, level);
        return compress(src, options);
    }

    public static long compressByteArray(byte @NotNull [] dst, int dstOffset, int dstSize, byte @NotNull [] src, int srcOffset, int srcSize, int level, boolean checksumFlag) {
        ZstdCompressOptions options = createOptions(level, checksumFlag);
        return compress(dst, dstOffset, dstSize, src, srcOffset, srcSize, options);
    }

    public static long compressByteArray(byte @NotNull [] dst, int dstOffset, int dstSize, byte @NotNull [] src, int srcOffset, int srcSize, int level) {
        return compressByteArray(dst, dstOffset, dstSize, src, srcOffset, srcSize, level, true);
    }

    /** Compresses into all that follows {@code dstOffset}. */
    public static long compressUsingDict(byte @NotNull [] dst, int dstOffset, byte @NotNull [] src, int srcOffset, int length, byte @NotNull [] dict, int level) {
        ZstdCompressOptions options = createOptions(dict, level);
        return compress(dst, dstOffset, dst.length - dstOffset, src, srcOffset, length, options);
    }

    /** Compresses all that follows {@code srcOffset} into all that follows {@code dstOffset}. */
    public static long compressUsingDict(byte @NotNull [] dst, int dstOffset, byte @NotNull [] src, int srcOffset, byte @NotNull [] dict, int level) {
        return compressUsingDict(dst, dstOffset, src, srcOffset, src.length - srcOffset, dict, level);
    }

    /**
     * @deprecated Use compress(dst, src, dict, level) instead
     */
    @Deprecated
    public static long compressUsingDict(byte @NotNull [] dst, byte @NotNull [] src, byte @NotNull [] dict, int level) {
        return compress(dst, src, dict, level);
    }

    /** Compresses into all that follows {@code dstOffset}. */
    public static long compressFastDict(byte @NotNull [] dst, int dstOffset, byte @NotNull [] src, int srcOffset, int length, @NotNull ZstdDictCompress dict) {
        ZstdCompressOptions options = createOptions(dict);
        return compress(dst, dstOffset, dst.length - dstOffset, src, srcOffset, length, options);
    }

    /** Compresses all that follows {@code srcOffset} into all that follows {@code dstOffset}. */
    public static long compressFastDict(byte @NotNull [] dst, int dstOffset, byte @NotNull [] src, int srcOffset, @NotNull ZstdDictCompress dict) {
        return compressFastDict(dst, dstOffset, src, srcOffset, src.length - srcOffset, dict);
    }

    public static int compress(@NotNull ByteBuffer dstBuf, @NotNull ByteBuffer srcBuf) {
        ZstdCompressOptions options = ZstdCompressOptions.getDefaults();
        return compress(dstBuf, srcBuf, options);
    }

    public static int compress(@NotNull ByteBuffer dstBuf, @NotNull ByteBuffer srcBuf, int level, boolean checksumFlag) {
        ZstdCompressOptions options = createOptions(level, checksumFlag);
        return compress(dstBuf, srcBuf, options);
    }

    public static int compress(@NotNull ByteBuffer dstBuf, @NotNull ByteBuffer srcBuf, int level) {
        return compress(dstBuf, srcBuf, level, true);
    }

    public static int compress(@NotNull ByteBuffer dstBuff, @NotNull ByteBuffer srcBuff, byte @NotNull [] dict, int level) {
        ZstdCompressOptions options = createOptions(dict, level);
        return compress(dstBuff, srcBuff, options);
    }

    public static int compress(@NotNull ByteBuffer dstBuff, @NotNull ByteBuffer srcBuff, @NotNull ZstdDictCompress dict) {
        ZstdCompressOptions options = createOptions(dict);
        return compress(dstBuff, srcBuff, options);
    }

    /** @return a new direct buffer, ready to be read */
    public static @NotNull ByteBuffer compress(@NotNull ByteBuffer srcBuf, int level) {
        ZstdCompressOptions options = createOptions(level, true);
        return compress(srcBuf, options);
    }

    /** @return a new direct buffer, ready to be read */
    public static @NotNull ByteBuffer compress(@NotNull ByteBuffer srcBuff, byte @NotNull [] dict, int level) {
        ZstdCompressOptions options = createOptions(dict, level);
        return compress(srcBuff, options);
    }

    /** @return a new direct buffer, ready to be read */
    public static @NotNull ByteBuffer compress(@NotNull ByteBuffer srcBuff, @NotNull ZstdDictCompress dict) {
        ZstdCompressOptions options = createOptions(dict);
        return compress(srcBuff, options);
    }

    public static long compressDirectByteBuffer(@NotNull ByteBuffer dst, int dstOffset, int dstSize, @NotNull ByteBuffer src, int srcOffset, int srcSize, int level,
                                                boolean checksumFlag) {
        ZstdCompressOptions options = createOptions(level, checksumFlag);
        return compress(dst, dstOffset, dstSize, src, srcOffset, srcSize, options);
    }

    public static long compressDirectByteBuffer(@NotNull ByteBuffer dst, int dstOffset, int dstSize, @NotNull ByteBuffer src, int srcOffset, int srcSize, int level) {
        return compressDirectByteBuffer(dst, dstOffset, dstSize, src, srcOffset, srcSize, level, true);
    }

    public static long compressDirectByteBufferUsingDict(@NotNull ByteBuffer dst, int dstOffset, int dstSize, @NotNull ByteBuffer src, int srcOffset, int srcSize,
                                                         byte @NotNull [] dict, int level) {
        ZstdCompressOptions options = createOptions(dict, level);
        return compress(dst, dstOffset, dstSize, src, srcOffset, srcSize, options);
    }

    public static long compressDirectByteBufferFastDict(@NotNull ByteBuffer dst, int dstOffset, int dstSize, @NotNull ByteBuffer src, int srcOffset, int srcSize,
                                                        @NotNull ZstdDictCompress dict) {
        ZstdCompressOptions options = createOptions(dict);
        return compress(dst, dstOffset, dstSize, src, srcOffset, srcSize, options);
    }

    /**
     * Compresses between two addresses, which it does not check.
     *
     * @return the size of the frame, or an error for which {@link #isError} is true
     */
    public static long compressUnsafe(long dst, long dstSize, long src, long srcSize, int level, boolean checksumFlag) {
        return ZstdNative.compressUnsafe(dst, dstSize, src, srcSize, level, checksumFlag);
    }

    /** Compresses as {@link #compressUnsafe(long, long, long, long, int, boolean)} does, with a checksum. */
    public static long compressUnsafe(long dst, long dstSize, long src, long srcSize, int level) {
        return compressUnsafe(dst, dstSize, src, srcSize, level, true);
    }

    public static long decompress(byte @NotNull [] dst, byte @NotNull [] src) {
        ZstdDecompressOptions options = ZstdDecompressOptions.getDefaults();
        return decompress(dst, 0, dst.length, src, 0, src.length, options);
    }

    public static long decompress(byte @NotNull [] dst, byte @NotNull [] src, byte @NotNull [] dict) {
        ZstdDecompressOptions options = createOptions(dict);
        return decompress(dst, 0, dst.length, src, 0, src.length, options);
    }

    /** Only {@code srcBuf} is a direct buffer. */
    public static int decompress(byte @NotNull [] dst, @NotNull ByteBuffer srcBuf) {
        try (ZstdDecompressCtx ctx = new ZstdDecompressCtx()) {
            return ctx.decompress(dst, srcBuf);
        }
    }

    /** @param originalSize the most bytes that the data can have. If it has fewer, the result is copied to a smaller array. */
    public static byte @NotNull [] decompress(byte @NotNull [] src, int originalSize) {
        ZstdDecompressOptions options = ZstdDecompressOptions.getDefaults();
        return decompress(src, originalSize, options);
    }

    /** @param originalSize the most bytes that the data can have. If it has fewer, the result is copied to a smaller array. */
    public static byte @NotNull [] decompress(byte @NotNull [] src, @NotNull ZstdDictDecompress dict, int originalSize) {
        ZstdDecompressOptions options = createOptions(dict);
        return decompress(src, originalSize, options);
    }

    /** @param originalSize the most bytes that the data can have. If it has fewer, the result is copied to a smaller array. */
    public static byte @NotNull [] decompress(byte @NotNull [] src, byte @NotNull [] dict, int originalSize) {
        ZstdDecompressOptions options = createOptions(dict);
        return decompress(src, originalSize, options);
    }

    /**
     * Decompresses all the frames in {@code src}. Every frame must have the size of its data in its header, as those of the other methods of this class have, but those of streams
     * do not.
     *
     * @throws ZstdException if the data is not valid, or has more bytes than {@link #MAX_DECOMPRESS_SIZE}
     */
    public static byte @NotNull [] decompress(byte @NotNull [] src) {
        List<Frame> frames = findFrames(src);
        int size = frames.stream().mapToInt(frame -> frame.contentSize).sum();
        byte[] dst = new byte[size];
        int srcPosition = 0;
        int dstPosition = 0;
        try (ZstdDecompressCtx ctx = new ZstdDecompressCtx()) {
            for (Frame frame : frames) {
                ctx.decompressByteArray(dst, dstPosition, frame.contentSize, src, srcPosition, frame.compressedSize);
                srcPosition += frame.compressedSize;
                dstPosition += frame.contentSize;
            }
        }
        return dst;
    }

    private static @NotNull List<Frame> findFrames(byte @NotNull [] src) {
        List<Frame> frames = new ArrayList<>();
        long contentSize = 0;
        int position = 0;
        while (position < src.length) {
            Frame frame = findFrame(src, position);
            frames.add(frame);
            position += frame.compressedSize;
            contentSize += frame.contentSize;
            requireAllowedSize(contentSize);
        }
        return frames;
    }

    private static @NotNull Frame findFrame(byte @NotNull [] src, int position) {
        int compressedSize = (int) findFrameCompressedSize(src, position);
        long contentSize = getFrameContentSize(src, position, compressedSize);
        if (contentSize < 0) {
            throw new ZstdException(ZstdConstants.ERROR_GENERIC, "Content size is unknown");
        }
        requireAllowedSize(contentSize);
        return new Frame(compressedSize, (int) contentSize);
    }

    private static void requireAllowedSize(long contentSize) {
        if (contentSize > MAX_DECOMPRESS_SIZE) {
            throw new ZstdException(ZstdConstants.ERROR_GENERIC, "Content size " + contentSize + " is too large: the limit is " + MAX_DECOMPRESS_SIZE);
        }
    }

    private static final class Frame {
        final int compressedSize;
        final int contentSize;

        Frame(int compressedSize, int contentSize) {
            this.compressedSize = compressedSize;
            this.contentSize = contentSize;
        }
    }

    /** @param originalSize the most bytes that the data can have. If it has fewer, the result is copied to a smaller array. */
    public static byte @NotNull [] decompressFrame(byte @NotNull [] src, int srcOffset, int srcSize, int originalSize) {
        try (ZstdDecompressCtx ctx = new ZstdDecompressCtx()) {
            return ctx.decompress(src, srcOffset, srcSize, originalSize);
        }
    }

    /**
     * Decompresses only the frame that starts at {@code srcOffset}. It must have the size of its data in its header.
     *
     * @throws ZstdException if the data is not valid, or has more bytes than {@link #MAX_DECOMPRESS_SIZE}
     */
    public static byte @NotNull [] decompressFrame(byte @NotNull [] src, int srcOffset) {
        Frame frame = findFrame(src, srcOffset);
        return decompressFrame(src, srcOffset, frame.compressedSize, frame.contentSize);
    }

    /**
     * Decompresses only the first frame. It must have the size of its data in its header.
     *
     * @throws ZstdException if the data is not valid, or has more bytes than {@link #MAX_DECOMPRESS_SIZE}
     */
    public static byte @NotNull [] decompressFrame(byte @NotNull [] src) {
        return decompressFrame(src, 0);
    }

    public static long decompressByteArray(byte @NotNull [] dst, int dstOffset, int dstSize, byte @NotNull [] src, int srcOffset, int srcSize) {
        ZstdDecompressOptions options = ZstdDecompressOptions.getDefaults();
        return decompress(dst, dstOffset, dstSize, src, srcOffset, srcSize, options);
    }

    /** Decompresses into all that follows {@code dstOffset}. */
    public static long decompressUsingDict(byte @NotNull [] dst, int dstOffset, byte @NotNull [] src, int srcOffset, int length, byte @NotNull [] dict) {
        ZstdDecompressOptions options = createOptions(dict);
        return decompress(dst, dstOffset, dst.length - dstOffset, src, srcOffset, length, options);
    }

    /**
     * @deprecated Use decompress(dst, src, dict) instead
     */
    @Deprecated
    public static long decompressUsingDict(byte @NotNull [] dst, byte @NotNull [] src, byte @NotNull [] dict) {
        return decompress(dst, src, dict);
    }

    /** Decompresses into all that follows {@code dstOffset}. */
    public static long decompressFastDict(byte @NotNull [] dst, int dstOffset, byte @NotNull [] src, int srcOffset, int length, @NotNull ZstdDictDecompress dict) {
        ZstdDecompressOptions options = createOptions(dict);
        return decompress(dst, dstOffset, dst.length - dstOffset, src, srcOffset, length, options);
    }

    public static int decompress(@NotNull ByteBuffer dstBuf, @NotNull ByteBuffer srcBuf) {
        ZstdDecompressOptions options = ZstdDecompressOptions.getDefaults();
        return decompress(dstBuf, srcBuf, options);
    }

    /** Only {@code dstBuf} is a direct buffer. */
    public static int decompress(@NotNull ByteBuffer dstBuf, byte @NotNull [] src) {
        try (ZstdDecompressCtx ctx = new ZstdDecompressCtx()) {
            return ctx.decompress(dstBuf, src);
        }
    }

    public static int decompress(@NotNull ByteBuffer dstBuff, @NotNull ByteBuffer srcBuff, byte @NotNull [] dict) {
        ZstdDecompressOptions options = createOptions(dict);
        return decompress(dstBuff, srcBuff, options);
    }

    public static int decompress(@NotNull ByteBuffer dstBuff, @NotNull ByteBuffer srcBuff, @NotNull ZstdDictDecompress dict) {
        ZstdDecompressOptions options = createOptions(dict);
        return decompress(dstBuff, srcBuff, options);
    }

    /**
     * @param originalSize the most bytes that the data can have
     * @return a new direct buffer, ready to be read
     */
    public static @NotNull ByteBuffer decompress(@NotNull ByteBuffer srcBuf, int originalSize) {
        ZstdDecompressOptions options = ZstdDecompressOptions.getDefaults();
        return decompress(srcBuf, originalSize, options);
    }

    /**
     * @param originalSize the most bytes that the data can have
     * @return a new direct buffer, ready to be read
     */
    public static @NotNull ByteBuffer decompress(@NotNull ByteBuffer srcBuff, byte @NotNull [] dict, int originalSize) {
        ZstdDecompressOptions options = createOptions(dict);
        return decompress(srcBuff, originalSize, options);
    }

    /**
     * @param originalSize the most bytes that the data can have
     * @return a new direct buffer, ready to be read
     */
    public static @NotNull ByteBuffer decompress(@NotNull ByteBuffer srcBuff, @NotNull ZstdDictDecompress dict, int originalSize) {
        ZstdDecompressOptions options = createOptions(dict);
        return decompress(srcBuff, originalSize, options);
    }

    public static long decompressDirectByteBuffer(@NotNull ByteBuffer dst, int dstOffset, int dstSize, @NotNull ByteBuffer src, int srcOffset, int srcSize) {
        ZstdDecompressOptions options = ZstdDecompressOptions.getDefaults();
        return decompress(dst, dstOffset, dstSize, src, srcOffset, srcSize, options);
    }

    public static long decompressDirectByteBufferUsingDict(@NotNull ByteBuffer dst, int dstOffset, int dstSize, @NotNull ByteBuffer src, int srcOffset, int srcSize,
                                                           byte @NotNull [] dict) {
        ZstdDecompressOptions options = createOptions(dict);
        return decompress(dst, dstOffset, dstSize, src, srcOffset, srcSize, options);
    }

    public static long decompressDirectByteBufferFastDict(@NotNull ByteBuffer dst, int dstOffset, int dstSize, @NotNull ByteBuffer src, int srcOffset, int srcSize,
                                                          @NotNull ZstdDictDecompress dict) {
        ZstdDecompressOptions options = createOptions(dict);
        return decompress(dst, dstOffset, dstSize, src, srcOffset, srcSize, options);
    }

    /**
     * Decompresses between two addresses, which it does not check.
     *
     * @return the size of the data, or an error for which {@link #isError} is true
     */
    public static long decompressUnsafe(long dst, long dstSize, long src, long srcSize) {
        return ZstdNative.decompressUnsafe(dst, dstSize, src, srcSize);
    }

    /** Requires that there is a byte at the position, and as many as the size from there on. */
    private static void requireData(byte @NotNull [] src, int position, int size) {
        if (position < 0 || position >= src.length) {
            throw new ArrayIndexOutOfBoundsException(position);
        }
        if (size < 0 || size > src.length - position) {
            throw new ArrayIndexOutOfBoundsException(position + size);
        }
    }

    private static boolean hasRange(@Nullable ByteBuffer src, int position, int size) {
        return src != null && src.isDirect() && position >= 0 && size >= 0 && position <= src.capacity() - size;
    }

    /** The size of the frame that starts at {@code srcPosition}, with its header and its checksum. */
    public static long findFrameCompressedSize(byte @NotNull [] src, int srcPosition, int srcSize) {
        requireData(src, srcPosition, srcSize);
        long result = ZstdNative.findFrameCompressedSize(src, srcPosition, srcSize);
        return ZstdException.check(result);
    }

    /** The size of the frame that starts at {@code srcPosition}, with its header and its checksum. */
    public static long findFrameCompressedSize(byte @NotNull [] src, int srcPosition) {
        return findFrameCompressedSize(src, srcPosition, src.length - srcPosition);
    }

    /** The size of the first frame, with its header and its checksum. */
    public static long findFrameCompressedSize(byte @NotNull [] src) {
        return findFrameCompressedSize(src, 0);
    }

    /**
     * The size of the frame at the position of the buffer, with its header and its checksum. Does not move the position.
     *
     * @return the size, or an error for which {@link #isError} is true
     */
    public static long findFrameCompressedSize(@NotNull ByteBuffer srcBuf) {
        Checks.requireDirect(srcBuf, "srcBuf");
        int position = srcBuf.position();
        int size = srcBuf.remaining();
        return findDirectByteBufferFrameCompressedSize(srcBuf, position, size);
    }

    /**
     * The size of the frame that starts at {@code srcPosition}, with its header and its checksum.
     *
     * @return the size, or an error for which {@link #isError} is true
     */
    public static long findDirectByteBufferFrameCompressedSize(@NotNull ByteBuffer src, int srcPosition, int srcSize) {
        return hasRange(src, srcPosition, srcSize) ? ZstdNative.findFrameCompressedSizeDirect(src, srcPosition, srcSize) : -ZstdConstants.ERROR_GENERIC;
    }

    /**
     * The size of the data of a frame, from its header.
     *
     * @param magicless whether the frame is one without the 4 bytes that identify it
     * @return -1 if the header does not have it, -2 if it is not a valid header
     */
    public static long getFrameContentSize(byte @NotNull [] src, int srcPosition, int srcSize, boolean magicless) {
        requireData(src, srcPosition, srcSize);
        return ZstdNative.getFrameContentSize(src, srcPosition, srcSize, magicless);
    }

    /**
     * The size of the data of a frame, from its header.
     *
     * @return -1 if the header does not have it, -2 if it is not a valid header
     */
    public static long getFrameContentSize(byte @NotNull [] src, int srcPosition, int srcSize) {
        return getFrameContentSize(src, srcPosition, srcSize, false);
    }

    /**
     * The size of the data of a frame, from its header.
     *
     * @return -1 if the header does not have it, -2 if it is not a valid header
     */
    public static long getFrameContentSize(byte @NotNull [] src, int srcPosition) {
        return getFrameContentSize(src, srcPosition, src.length - srcPosition);
    }

    /**
     * The size of the data of a frame, from its header.
     *
     * @return -1 if the header does not have it, -2 if it is not a valid header
     */
    public static long getFrameContentSize(byte @NotNull [] src) {
        return getFrameContentSize(src, 0);
    }

    /**
     * The size of the data of a frame, from its header. Does not move the position of the buffer.
     *
     * @return -1 if the header does not have it, -2 if it is not a valid header
     */
    public static long getFrameContentSize(@NotNull ByteBuffer srcBuf) {
        Checks.requireDirect(srcBuf, "srcBuf");
        int position = srcBuf.position();
        int size = srcBuf.remaining();
        return getDirectByteBufferFrameContentSize(srcBuf, position, size);
    }

    /**
     * The size of the data of a frame, from its header.
     *
     * @param magicless whether the frame is one without the 4 bytes that identify it
     * @return -1 if the header does not have it or the range is not one of a direct buffer, -2 if it is not a valid header
     */
    public static long getDirectByteBufferFrameContentSize(@NotNull ByteBuffer src, int srcPosition, int srcSize, boolean magicless) {
        return hasRange(src, srcPosition, srcSize) ? ZstdNative.getFrameContentSizeDirect(src, srcPosition, srcSize, magicless) : -ZstdConstants.ERROR_GENERIC;
    }

    /**
     * The size of the data of a frame, from its header.
     *
     * @return -1 if the header does not have it or the range is not one of a direct buffer, -2 if it is not a valid header
     */
    public static long getDirectByteBufferFrameContentSize(@NotNull ByteBuffer src, int srcPosition, int srcSize) {
        return getDirectByteBufferFrameContentSize(src, srcPosition, srcSize, false);
    }

    /**
     * The size of the data of a frame, from its header, or 0 if it is not known.
     *
     * @deprecated Use `getFrameContentSize` to also return error codes from zstd
     */
    @Deprecated
    public static long decompressedSize(byte @NotNull [] src, int srcPosition, int srcSize, boolean magicless) {
        long size = getFrameContentSize(src, srcPosition, srcSize, magicless);
        return Math.max(0, size);
    }

    /**
     * The size of the data of a frame, from its header, or 0 if it is not known.
     *
     * @deprecated Use `getFrameContentSize` to also return error codes from zstd
     */
    @Deprecated
    public static long decompressedSize(byte @NotNull [] src, int srcPosition, int srcSize) {
        return decompressedSize(src, srcPosition, srcSize, false);
    }

    /**
     * The size of the data of a frame, from its header, or 0 if it is not known.
     *
     * @deprecated Use `getFrameContentSize` to also return error codes from zstd
     */
    @Deprecated
    public static long decompressedSize(byte @NotNull [] src, int srcPosition) {
        return decompressedSize(src, srcPosition, src.length - srcPosition);
    }

    /**
     * The size of the data of a frame, from its header, or 0 if it is not known.
     *
     * @deprecated Use `getFrameContentSize` to also return error codes from zstd
     */
    @Deprecated
    public static long decompressedSize(byte @NotNull [] src) {
        return decompressedSize(src, 0);
    }

    /**
     * The size of the data of a frame, from its header, or 0 if it is not known.
     *
     * @deprecated Use `getFrameContentSize` to also return error codes from zstd
     */
    @Deprecated
    public static long decompressedSize(@NotNull ByteBuffer srcBuf) {
        Checks.requireDirect(srcBuf, "srcBuf");
        int position = srcBuf.position();
        int size = srcBuf.remaining();
        return decompressedDirectByteBufferSize(srcBuf, position, size);
    }

    /**
     * The size of the data of a frame, from its header.
     *
     * @return 0 if it is not known, -1 if the range is not one of a direct buffer
     * @deprecated Use `getDirectByteBufferFrameContentSize` to also return error codes from zstd
     */
    @Deprecated
    public static long decompressedDirectByteBufferSize(@NotNull ByteBuffer src, int srcPosition, int srcSize, boolean magicless) {
        if (!hasRange(src, srcPosition, srcSize)) {
            return -ZstdConstants.ERROR_GENERIC;
        }
        long size = ZstdNative.getFrameContentSizeDirect(src, srcPosition, srcSize, magicless);
        return Math.max(0, size);
    }

    /**
     * The size of the data of a frame, from its header.
     *
     * @return 0 if it is not known, -1 if the range is not one of a direct buffer
     * @deprecated Use `getDirectByteBufferFrameContentSize` to also return error codes from zstd
     */
    @Deprecated
    public static long decompressedDirectByteBufferSize(@NotNull ByteBuffer src, int srcPosition, int srcSize) {
        return decompressedDirectByteBufferSize(src, srcPosition, srcSize, false);
    }

    /** The largest size that a frame can have for as many bytes of data. */
    public static long compressBound(long srcSize) {
        return ZstdNative.compressBound(srcSize);
    }

    /** Whether what a function of zstd returned is an error. */
    public static boolean isError(long code) {
        return ZstdNative.isError(code);
    }

    public static @NotNull String getErrorName(long code) {
        return ZstdNative.getErrorName(code);
    }

    /** @return one of the values of the err*() methods, if zstd considers the error stable */
    public static long getErrorCode(long code) {
        return ZstdNative.getErrorCode(code);
    }

    public static long errNoError() {
        return ZstdConstants.ERROR_NO_ERROR;
    }

    public static long errGeneric() {
        return ZstdConstants.ERROR_GENERIC;
    }

    public static long errPrefixUnknown() {
        return ZstdConstants.ERROR_PREFIX_UNKNOWN;
    }

    public static long errVersionUnsupported() {
        return ZstdConstants.ERROR_VERSION_UNSUPPORTED;
    }

    public static long errFrameParameterUnsupported() {
        return ZstdConstants.ERROR_FRAME_PARAMETER_UNSUPPORTED;
    }

    public static long errFrameParameterWindowTooLarge() {
        return ZstdConstants.ERROR_FRAME_PARAMETER_WINDOW_TOO_LARGE;
    }

    public static long errCorruptionDetected() {
        return ZstdConstants.ERROR_CORRUPTION_DETECTED;
    }

    public static long errChecksumWrong() {
        return ZstdConstants.ERROR_CHECKSUM_WRONG;
    }

    public static long errDictionaryCorrupted() {
        return ZstdConstants.ERROR_DICTIONARY_CORRUPTED;
    }

    public static long errDictionaryWrong() {
        return ZstdConstants.ERROR_DICTIONARY_WRONG;
    }

    public static long errDictionaryCreationFailed() {
        return ZstdConstants.ERROR_DICTIONARY_CREATION_FAILED;
    }

    public static long errParameterUnsupported() {
        return ZstdConstants.ERROR_PARAMETER_UNSUPPORTED;
    }

    public static long errParameterOutOfBound() {
        return ZstdConstants.ERROR_PARAMETER_OUT_OF_BOUND;
    }

    public static long errTableLogTooLarge() {
        return ZstdConstants.ERROR_TABLE_LOG_TOO_LARGE;
    }

    public static long errMaxSymbolValueTooLarge() {
        return ZstdConstants.ERROR_MAX_SYMBOL_VALUE_TOO_LARGE;
    }

    public static long errMaxSymbolValueTooSmall() {
        return ZstdConstants.ERROR_MAX_SYMBOL_VALUE_TOO_SMALL;
    }

    public static long errStageWrong() {
        return ZstdConstants.ERROR_STAGE_WRONG;
    }

    public static long errInitMissing() {
        return ZstdConstants.ERROR_INIT_MISSING;
    }

    public static long errMemoryAllocation() {
        return ZstdConstants.ERROR_MEMORY_ALLOCATION;
    }

    public static long errWorkSpaceTooSmall() {
        return ZstdConstants.ERROR_WORK_SPACE_TOO_SMALL;
    }

    public static long errDstSizeTooSmall() {
        return ZstdConstants.ERROR_DST_SIZE_TOO_SMALL;
    }

    public static long errSrcSizeWrong() {
        return ZstdConstants.ERROR_SRC_SIZE_WRONG;
    }

    public static long errDstBufferNull() {
        return ZstdConstants.ERROR_DST_BUFFER_NULL;
    }

    public static int magicNumber() {
        return ZstdConstants.MAGICNUMBER;
    }

    public static int windowLogMin() {
        return ZstdConstants.WINDOWLOG_MIN;
    }

    public static int windowLogMax() {
        return ZstdConstants.WINDOWLOG_MAX;
    }

    public static int chainLogMin() {
        return ZstdConstants.CHAINLOG_MIN;
    }

    public static int chainLogMax() {
        return ZstdConstants.CHAINLOG_MAX;
    }

    public static int hashLogMin() {
        return ZstdConstants.HASHLOG_MIN;
    }

    public static int hashLogMax() {
        return ZstdConstants.HASHLOG_MAX;
    }

    public static int searchLogMin() {
        return ZstdConstants.SEARCHLOG_MIN;
    }

    public static int searchLogMax() {
        return ZstdConstants.SEARCHLOG_MAX;
    }

    public static int searchLengthMin() {
        return ZstdConstants.MINMATCH_MIN;
    }

    public static int searchLengthMax() {
        return ZstdConstants.MINMATCH_MAX;
    }

    public static int blockSizeMax() {
        return ZstdConstants.BLOCKSIZE_MAX;
    }

    public static int defaultCompressionLevel() {
        return ZstdConstants.CLEVEL_DEFAULT;
    }

    public static int minCompressionLevel() {
        return ZstdConstants.MIN_CLEVEL;
    }

    public static int maxCompressionLevel() {
        return ZstdConstants.MAX_CLEVEL;
    }

    private static void requireEnoughSamples(int @NotNull [] sampleSizes, boolean legacy) {
        if (sampleSizes.length <= TOO_FEW_SAMPLES) {
            throw new ZstdException(ZstdConstants.ERROR_GENERIC, "nb of samples too low");
        }
        // FASTCOVER trains on the first ~75% of samples (d defaults to 8); if those sum to fewer than 8 bytes, nbDmers underflows in the vendored fastcover.c (meta/zstd#4499).
        int usedForTraining = (int) (sampleSizes.length * 0.75);
        if (!legacy && Arrays.stream(sampleSizes, 0, usedForTraining).asLongStream().sum() < 8) {
            throw new ZstdException(ZstdConstants.ERROR_GENERIC, "training samples too small");
        }
    }

    /**
     * Makes a dictionary from samples of the data that will be compressed with it.
     *
     * @param legacy whether to use the older trainer of zstd
     * @param compressionLevel the level for which the dictionary is made; 0 is the default one
     * @return the size of the dictionary, or an error for which {@link #isError} is true
     */
    public static long trainFromBuffer(byte @NotNull [][] samples, byte @NotNull [] dictBuffer, boolean legacy, int compressionLevel) {
        Objects.requireNonNull(samples, "samples");
        Objects.requireNonNull(dictBuffer, "dictBuffer");
        int[] sampleSizes = Arrays.stream(samples).mapToInt(sample -> Objects.requireNonNull(sample, "sample").length).toArray();
        requireEnoughSamples(sampleSizes, legacy);
        return JniArrays.trainFromBuffer(samples, dictBuffer, legacy, compressionLevel);
    }

    /**
     * Makes a dictionary from samples of the data that will be compressed with it.
     *
     * @param legacy whether to use the older trainer of zstd
     * @return the size of the dictionary, or an error for which {@link #isError} is true
     */
    public static long trainFromBuffer(byte @NotNull [][] samples, byte @NotNull [] dictBuffer, boolean legacy) {
        return trainFromBuffer(samples, dictBuffer, legacy, 0);
    }

    /**
     * Makes a dictionary from samples of the data that will be compressed with it.
     *
     * @return the size of the dictionary, or an error for which {@link #isError} is true
     */
    public static long trainFromBuffer(byte @NotNull [][] samples, byte @NotNull [] dictBuffer) {
        return trainFromBuffer(samples, dictBuffer, false);
    }

    /**
     * Makes a dictionary from samples of the data that will be compressed with it.
     *
     * @param samples the samples, one after the other from the start of the buffer
     * @param dictBuffer gets the dictionary at its start
     * @param legacy whether to use the older trainer of zstd
     * @param compressionLevel the level for which the dictionary is made; 0 is the default one
     * @return the size of the dictionary, or an error for which {@link #isError} is true
     */
    public static long trainFromBufferDirect(@NotNull ByteBuffer samples, int @NotNull [] sampleSizes, @NotNull ByteBuffer dictBuffer, boolean legacy, int compressionLevel) {
        Objects.requireNonNull(samples, "samples");
        Objects.requireNonNull(sampleSizes, "sampleSizes");
        Objects.requireNonNull(dictBuffer, "dictBuffer");
        Checks.requireWritable(dictBuffer, "dictBuffer");
        int[] sizes = sampleSizes.clone(); // so that they stay as they are checked
        requireEnoughSamples(sizes, legacy);
        boolean hasNegative = Arrays.stream(sizes).anyMatch(size -> size < 0);
        long total = Arrays.stream(sizes).asLongStream().sum();
        if (!samples.isDirect() || !dictBuffer.isDirect() || hasNegative || total > samples.capacity()) {
            return -ZstdConstants.ERROR_MEMORY_ALLOCATION;
        }
        return ZstdNative.trainFromBufferDirect(samples, sizes, dictBuffer, legacy, compressionLevel);
    }

    /**
     * Makes a dictionary from samples of the data that will be compressed with it.
     *
     * @param samples the samples, one after the other from the start of the buffer
     * @param dictBuffer gets the dictionary at its start
     * @param legacy whether to use the older trainer of zstd
     * @return the size of the dictionary, or an error for which {@link #isError} is true
     */
    public static long trainFromBufferDirect(@NotNull ByteBuffer samples, int @NotNull [] sampleSizes, @NotNull ByteBuffer dictBuffer, boolean legacy) {
        return trainFromBufferDirect(samples, sampleSizes, dictBuffer, legacy, 0);
    }

    /**
     * Makes a dictionary from samples of the data that will be compressed with it.
     *
     * @param samples the samples, one after the other from the start of the buffer
     * @param dictBuffer gets the dictionary at its start
     * @return the size of the dictionary, or an error for which {@link #isError} is true
     */
    public static long trainFromBufferDirect(@NotNull ByteBuffer samples, int @NotNull [] sampleSizes, @NotNull ByteBuffer dictBuffer) {
        return trainFromBufferDirect(samples, sampleSizes, dictBuffer, false);
    }

    /**
     * The ID of the dictionary with which a frame was compressed.
     *
     * @return 0 if there is none, or if this is not a frame, or null
     */
    public static long getDictIdFromFrame(byte @Nullable [] src) {
        return src == null ? 0 : ZstdNative.getDictIdFromFrame(src, src.length);
    }

    /**
     * The ID of the dictionary with which the frame at the start of the buffer, whatever its position is, was compressed.
     *
     * @return 0 if there is none, or if this is not a frame
     */
    public static long getDictIdFromFrameBuffer(@NotNull ByteBuffer src) {
        Checks.requireDirect(src, "src");
        int size = src.capacity();
        return ZstdNative.getDictIdFromFrameDirect(src, size);
    }

    /**
     * The ID of a dictionary.
     *
     * @return 0 if this is not a dictionary of zstd, which raw content is not, or null
     */
    public static long getDictIdFromDict(byte @Nullable [] dict) {
        return dict == null ? 0 : ZstdNative.getDictIdFromDict(dict, 0, dict.length);
    }

    /**
     * The ID of the dictionary that remains in the buffer. Does not move its position.
     *
     * @return 0 if this is not a dictionary of zstd: raw content has no ID
     */
    public static long getDictIdFromDictDirect(@NotNull ByteBuffer dict) {
        Checks.requireDirect(dict, "dict");
        int position = dict.position();
        int size = dict.remaining();
        return ZstdNative.getDictIdFromDictDirect(dict, position, size);
    }
}
