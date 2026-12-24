package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;

import static com.esamtrade.zstd.SeekableFiles.MemorySource;
import static com.esamtrade.zstd.SeekableFiles.compress;
import static com.esamtrade.zstd.SeekableFiles.parse;
import static com.esamtrade.zstd.SeekableFiles.random;
import static com.esamtrade.zstd.SettingsFixtures.assertImmutableClass;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ZstdRepairResultTest {

    @Test
    void theResultIsAnImmutableValue() {
        assertImmutableClass(ZstdRepairResult.class);
    }

    @Test
    void aDamagedRangeIsAnImmutableValue() {
        assertImmutableClass(ZstdRepairResult.DamagedRange.class);
    }

    @Test
    void theDamagedRangesCannotBeChanged() throws IOException {
        byte[] file = compress(random(3000, 5), 1000, 3, 1000, 0, true);
        file[parse(file).get(0).compressed.length - 1] ^= 1;
        try (ZstdSeekableOutputStream out = new ZstdSeekableOutputStream(new ByteArrayOutputStream())) {
            List<ZstdRepairResult.DamagedRange> ranges = ZstdSeekableOutputStream.repair(new MemorySource(file), out).getDamagedRanges();

            assertThrows(UnsupportedOperationException.class, ranges::clear);
        }
    }
}
