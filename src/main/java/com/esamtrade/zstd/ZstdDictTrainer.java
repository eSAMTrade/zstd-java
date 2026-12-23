package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

public class ZstdDictTrainer {
    private final int allocatedSize;
    private final ByteBuffer trainingSamples;
    private final List<Integer> sampleSizes;
    private final int dictSize;
    private long filledSize;
    private int level;

    public ZstdDictTrainer(int sampleSize, int dictSize) {
        this(sampleSize, dictSize, Zstd.defaultCompressionLevel());
    }
    
    public ZstdDictTrainer(int sampleSize, int dictSize, int level) {
        trainingSamples = ByteBuffer.allocateDirect(sampleSize);
        sampleSizes =  new ArrayList<Integer>();
        this.allocatedSize = sampleSize;
        this.dictSize = dictSize;
        this.level = level;
    }

    public synchronized boolean addSample(byte @NotNull [] sample) {
        if (sample.length > allocatedSize - filledSize) {
            return false;
        }
        trainingSamples.put(sample);
        sampleSizes.add(sample.length);
        filledSize += sample.length;
        return true;
    }

    public @NotNull ByteBuffer trainSamplesDirect() throws ZstdException {
        return trainSamplesDirect(false);
    }

    public synchronized @NotNull ByteBuffer trainSamplesDirect(boolean legacy) throws ZstdException {
        ByteBuffer dictBuffer = ByteBuffer.allocateDirect(dictSize);
        long l = Zstd.trainFromBufferDirect(trainingSamples, copyToIntArray(sampleSizes), dictBuffer, legacy, level);
        ZstdException.check(l);
        if (l == 0) { // the legacy trainer does not call it an error
            throw new ZstdException(Zstd.errDictionaryCreationFailed(), "Not enough samples for a dictionary");
        }
        dictBuffer.limit((int) l);
        return dictBuffer;
    }

    public byte @NotNull [] trainSamples() throws ZstdException {
        return trainSamples(false);
    }

    public byte @NotNull [] trainSamples(boolean legacy) throws ZstdException {
        ByteBuffer byteBuffer = trainSamplesDirect(legacy);
        byte[] bytes = new byte[byteBuffer.remaining()];
        byteBuffer.get(bytes);
        return bytes;
    }

    private int @NotNull [] copyToIntArray(@NotNull List<Integer> list) {
        int[] ints = new int[list.size()];
        int idx = 0;
        for (Integer i: list) {
            ints[idx] = i;
            idx++;
        }
        return ints;
    }
}
