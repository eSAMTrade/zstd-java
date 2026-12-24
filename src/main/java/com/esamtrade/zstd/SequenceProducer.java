package com.esamtrade.zstd;

/**
 * Finds matches in place of zstd. It is given to a compressor by {@link ZstdCompressOptions.Builder#sequenceProducer}, and one producer can serve many contexts and streams, each
 * with a state of its own.
 */
public interface SequenceProducer {

    /**
     * Called once for each context or stream, after {@link #createState}. The function can call Java code, as an upcall stub on JDK 22+ does. That code must not use the context or
     * the stream that it serves: every method of them that needs zstd throws an {@link IllegalStateException}, since zstd is still working.
     *
     * @return a pointer of type {@code ZSTD_sequenceProducer_F *}
     */
    long getFunctionPointer();

    /**
     * Called once for each context or stream, when it is created.
     *
     * @return a {@code void *} pointer, which zstd passes to the function
     */
    long createState();

    /**
     * Called once for each state, when its context or stream is closed or could not be created. Nothing uses the state any more.
     *
     * @param statePointer what {@link #createState} returned
     */
    void freeState(long statePointer);
}
