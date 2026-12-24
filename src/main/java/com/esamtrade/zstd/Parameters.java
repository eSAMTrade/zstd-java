package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.util.Arrays;

/** The parameters of zstd that options set, by the IDs in {@link ZstdConstants}. Immutable: a builder and what it has built can share one. */
final class Parameters {

    static final @NotNull Parameters NONE = new Parameters();

    /** An ID, its value, the next ID, and so on. */
    private final int @NotNull [] idsAndValues;

    private Parameters(int @NotNull ... idsAndValues) {
        this.idsAndValues = idsAndValues;
    }

    /** The same parameters, but with this value for that one. */
    @NotNull Parameters copyWith(int id, int value) {
        int index = 0;
        while (index < idsAndValues.length && idsAndValues[index] != id) {
            index += 2;
        }
        int length = Math.max(idsAndValues.length, index + 2);
        int[] changed = Arrays.copyOf(idsAndValues, length);
        changed[index] = id;
        changed[index + 1] = value;
        return new Parameters(changed);
    }

    /** @throws ZstdException if zstd does not accept one of the values */
    void applyTo(long context, @NotNull Setter setter) {
        for (int i = 0; i < idsAndValues.length; i += 2) {
            ZstdException.check(setter.setParameter(context, idsAndValues[i], idsAndValues[i + 1]));
        }
    }

    /** The native function for a kind of context. */
    interface Setter {
        long setParameter(long context, int id, int value);
    }
}
