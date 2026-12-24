package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static com.esamtrade.zstd.CodecFixtures.SMALL_DICT;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The lock that a user of a dictionary holds. */
class SharedDictBaseTest {

    @Test
    void releasingALockThatIsNotHeldIsAnError() {
        try (ZstdDictDecompress dict = new ZstdDictDecompress(SMALL_DICT)) {
            assertThrows(IllegalStateException.class, dict::releaseSharedLock);
        }
    }

    @Test
    void aClosedObjectHasNoLockToRelease() {
        ZstdDictDecompress dict = new ZstdDictDecompress(SMALL_DICT);

        dict.close();

        assertThrows(IllegalStateException.class, dict::releaseSharedLock);
    }

    /** By reflection: to get there through the methods takes 2^31 calls. */
    @Test
    void theLockCountCannotOverflow() throws ReflectiveOperationException {
        try (ZstdDictDecompress dict = new ZstdDictDecompress(SMALL_DICT)) {
            Field lock = SharedDictBase.class.getDeclaredField("sharedLock");
            lock.setAccessible(true);
            lock.setInt(dict, Integer.MAX_VALUE);

            assertThrows(IllegalStateException.class, dict::acquireSharedLock);

            lock.setInt(dict, 0);
        }
    }
}
