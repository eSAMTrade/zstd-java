package com.esamtrade.zstd;

/**
 * What {@link ZstdSeekableOutputStream#repair} does with a damaged frame: one that was finished, but has a wrong checksum or cannot be decompressed to its end.
 * <p>
 * The mode makes no difference for a frame in which the source ends, as after a crash. Only the last one can be cut like that. What decompresses of it is written, unless
 * {@link #STOP_AT_DAMAGED} stopped before it, but nothing verifies it.
 */
public enum ZstdRepairMode {
    /**
     * Writes nothing of a damaged frame, and goes on with the next one. The data of the damaged frames is lost, and what was before and after them becomes adjacent. Use it when
     * every record is useful without its neighbours.
     */
    SKIP_DAMAGED,
    /**
     * Writes only what is before the first damaged frame. Everything after it is lost, good frames too. Use it when a record is useful only together with all those before it, as
     * in a list of changes.
     */
    STOP_AT_DAMAGED,
    /**
     * Writes also what decompresses of a damaged frame, although it can be wrong: all of it if only the checksum is wrong, otherwise what comes before the error. Then it goes on
     * with the next frame. Use it when wrong data is better than none.
     * <p>
     * The repaired file gets new checksums, which are valid also for the wrong data. {@link ZstdRepairResult#getDamagedRanges} is the only trace of where that is.
     */
    KEEP_DAMAGED
}
