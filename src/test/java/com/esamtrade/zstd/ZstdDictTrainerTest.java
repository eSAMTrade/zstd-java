package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static com.esamtrade.zstd.CodecFixtures.direct;
import static com.esamtrade.zstd.SeekableFiles.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ZstdDictTrainerTest {

    @Test
    void theTrainerTakesSamplesWhileTheyFit() {
        ZstdDictTrainer trainer = new ZstdDictTrainer(100_000, 1000, 5);
        int count = 0;
        while (trainer.addSample(java.util.Arrays.copyOf(json(300 + count), 200))) {
            count++;
        }
        assertEquals(500, count);
        byte[] dict = trainer.trainSamples();
        assertTrue(dict.length > 100);
        assertNotEquals(0, Zstd.getDictIdFromDict(dict));
        assertEquals(Zstd.getDictIdFromDict(dict), Zstd.getDictIdFromDictDirect(direct(dict)));
        assertThrows(IllegalArgumentException.class, () -> Zstd.getDictIdFromDictDirect(ByteBuffer.wrap(dict)));
        assertTrue(trainer.trainSamplesDirect().remaining() > 100);
        // A dictionary smaller than the least that zstd makes.
        assertThrows(ZstdException.class, () -> smallTrainer().trainSamples());
    }

    /**
     * The legacy trainer gives 0, not an error, and that became an empty dictionary.
     */
    @Test
    void trainingWithoutEnoughSamplesIsAnError() {
        ZstdDictTrainer trainer = new ZstdDictTrainer(1000, 500);
        for (int i = 0; i < 20; i++) {
            trainer.addSample(new byte[]{(byte) i, 2, 3});
        }
        ZstdException e = assertThrows(ZstdException.class, () -> trainer.trainSamples(true));
        assertEquals(Zstd.errDictionaryCreationFailed(), e.getErrorCode());
    }

    private static ZstdDictTrainer smallTrainer() {
        ZstdDictTrainer trainer = new ZstdDictTrainer(100_000, 10);
        for (int i = 0; i < 100; i++) {
            trainer.addSample(json(300 + i));
        }
        return trainer;
    }
}
