package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.io.Closeable;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;

abstract class AutoCloseBase implements Closeable {

    @NotNull
    private static final AtomicIntegerFieldUpdater<AutoCloseBase> SHARED_LOCK_UPDATER =
            AtomicIntegerFieldUpdater.newUpdater(AutoCloseBase.class, "sharedLock");
    private static final int SHARED_LOCK_CLOSED = -1;

    private volatile int sharedLock;
    private volatile boolean closeWhenUnused;

    void storeFence() {
        // volatile field write has a storeFence effect. Note: when updated to Java 9+, this method could be replaced
        // with VarHandle.storeStoreFence().
        sharedLock = 0;
    }

    /**
     * For private library usage only. This call must be paired with a try block with {@link #releaseSharedLock()} in
     * the finally block.
     */
    void acquireSharedLock() {
        SHARED_LOCK_UPDATER.updateAndGet(this, lock -> {
            checkNotClosed(lock);
            if (lock == Integer.MAX_VALUE) {
                throw new IllegalStateException("Shared lock overflow");
            }
            return lock + 1;
        });
    }

    void releaseSharedLock() {
        SHARED_LOCK_UPDATER.updateAndGet(this, lock -> {
            checkNotClosed(lock);
            if (lock == 0) {
                throw new IllegalStateException("Shared lock underflow");
            }
            return lock - 1;
        });
        if (closeWhenUnused) {
            closeWhenUnused();
        }
    }

    private static void checkNotClosed(int lock) {
        if (lock == SHARED_LOCK_CLOSED) {
            throw new IllegalStateException("Closed");
        }
    }

    /** Closes this now or, if it is in use, when its last user releases it. */
    void closeWhenUnused() {
        synchronized (this) {
            closeWhenUnused = true;
            if (SHARED_LOCK_UPDATER.compareAndSet(this, 0, SHARED_LOCK_CLOSED)) {
                doClose();
            }
        }
    }

    abstract void doClose();

    @Override
    public void close() {
        // Note: still should use synchronized in addition to sharedLock, because this class must support racy close(),
        // the second could happen through finalization or cleaning (when Cleaner is used). When updated to Java 9+,
        // synchronization block could be replaced with try { ... } finally { Reference.reachabilityFence(this); }
        synchronized (this) {
            if (sharedLock == SHARED_LOCK_CLOSED) {
                return;
            }
            if (!SHARED_LOCK_UPDATER.compareAndSet(this, 0, SHARED_LOCK_CLOSED)) {
                throw new IllegalStateException("Attempt to close while in use");
            }
            doClose();
        }
    }

}
