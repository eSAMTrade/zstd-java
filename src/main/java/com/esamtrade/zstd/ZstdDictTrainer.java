package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

public class ZstdDictTrainer {
    private final @NotNull ByteBuffer trainingSamples;
    private final @NotNull List<Integer> sampleSizes = new ArrayList<>();
    private final int dictSize;
    private final int level;

    public ZstdDictTrainer(int samplesCapacity, int dictSize) {
        this(samplesCapacity, dictSize, Zstd.defaultCompressionLevel());
    }

    /**
     * @param samplesCapacity the room for all the samples together
     * @param dictSize the most bytes that the dictionary can have
     */
    public ZstdDictTrainer(int samplesCapacity, int dictSize, int level) {
        this.trainingSamples = ByteBuffer.allocateDirect(samplesCapacity);
        this.dictSize = dictSize;
        this.level = level;
    }

    /** @return false if there is no more room for this sample, which is then not used */
    public synchronized boolean addSample(byte @NotNull [] sample) {
        if (sample.length > trainingSamples.remaining()) {
            return false;
        }
        trainingSamples.put(sample);
        sampleSizes.add(sample.length);
        return true;
    }

    public @NotNull ByteBuffer trainSamplesDirect() throws ZstdException {
        return trainSamplesDirect(false);
    }

    public synchronized @NotNull ByteBuffer trainSamplesDirect(boolean legacy) throws ZstdException {
        ByteBuffer dict = ByteBuffer.allocateDirect(dictSize);
        int[] sizes = sampleSizes.stream().mapToInt(Integer::intValue).toArray();
        long size = Zstd.trainFromBufferDirect(trainingSamples, sizes, dict, legacy, level);
        ZstdException.check(size);
        if (size == 0) { // the legacy trainer does not call it an error
            throw new ZstdException(ZstdConstants.ERROR_DICTIONARY_CREATION_FAILED, "Not enough samples for a dictionary");
        }
        dict.limit((int) size);
        return dict;
    }

    public byte @NotNull [] trainSamples() throws ZstdException {
        return trainSamples(false);
    }

    public byte @NotNull [] trainSamples(boolean legacy) throws ZstdException {
        ByteBuffer dict = trainSamplesDirect(legacy);
        byte[] bytes = new byte[dict.remaining()];
        dict.get(bytes);
        return bytes;
    }
}
