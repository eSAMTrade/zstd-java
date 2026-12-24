package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** What {@link ZstdSeekableOutputStream#repair} wrote, and what was damaged. All sizes and positions are in bytes. */
public final class ZstdRepairResult {

    private final long recoveredSize;
    private final long verifiedSize;
    private final @NotNull List<DamagedRange> damagedRanges;
    private final boolean lastFrameCut;

    ZstdRepairResult(long recoveredSize, long verifiedSize, @NotNull List<DamagedRange> damagedRanges, boolean lastFrameCut) {
        this.recoveredSize = recoveredSize;
        this.verifiedSize = verifiedSize;
        List<DamagedRange> copy = new ArrayList<>(damagedRanges);
        this.damagedRanges = Collections.unmodifiableList(copy);
        this.lastFrameCut = lastFrameCut;
    }

    /** The data that this repair wrote, before compression. */
    public long getRecoveredSize() {
        return recoveredSize;
    }

    /**
     * The part of {@link #getRecoveredSize} that a checksum confirmed, the one at the end of its own frame. The rest is from a cut frame, from damaged frames that were kept, or
     * from frames without a checksum. The checksums in the seek table of the source are not used.
     */
    public long getVerifiedSize() {
        return verifiedSize;
    }

    /** The damaged frames, in the order of the source. {@link ZstdRepairMode#STOP_AT_DAMAGED} gives only the first one, as it does not look at what follows. */
    public @NotNull List<DamagedRange> getDamagedRanges() {
        return damagedRanges;
    }

    /** Whether the source ends inside a frame. False if {@link ZstdRepairMode#STOP_AT_DAMAGED} stopped before the end. */
    public boolean isLastFrameCut() {
        return lastFrameCut;
    }

    /** One damaged frame. If the damage hides where the next one starts, this can also have more frames, or all the rest of the source. */
    public static final class DamagedRange {

        private final long sourcePosition;
        private final long sourceSize;
        private final long dataPosition;
        private final long dataSize;

        DamagedRange(long sourcePosition, long sourceSize, long dataPosition, long dataSize) {
            this.sourcePosition = sourcePosition;
            this.sourceSize = sourceSize;
            this.dataPosition = dataPosition;
            this.dataSize = dataSize;
        }

        /** Where the range starts in the source, which is compressed. */
        public long getSourcePosition() {
            return sourcePosition;
        }

        /** The size of the range in the source. */
        public long getSourceSize() {
            return sourceSize;
        }

        /** Where the data of the range starts in the decompressed data of the destination, or would start if none was kept. */
        public long getDataPosition() {
            return dataPosition;
        }

        /** How much data of the range was kept, any of which can be wrong. It is 0 unless the mode is {@link ZstdRepairMode#KEEP_DAMAGED}. */
        public long getDataSize() {
            return dataSize;
        }
    }
}
