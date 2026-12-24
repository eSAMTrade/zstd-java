package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.Closeable;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;

/** A dictionary prepared in native memory. What uses it holds its shared lock, so that it cannot be closed until then. */
abstract class SharedDictBase implements Closeable {

    private static final @NotNull AtomicIntegerFieldUpdater<SharedDictBase> SHARED_LOCK_UPDATER = AtomicIntegerFieldUpdater.newUpdater(SharedDictBase.class, "sharedLock");
    private static final int SHARED_LOCK_CLOSED = -1;

    private long nativePtr;
    /** Keeps the memory that the native dictionary refers to from being garbage collected. */
    private @Nullable ByteBuffer byReferenceBuffer;
    private volatile int sharedLock;
    private volatile boolean closeWhenUnused;

    /** @param byReferenceBuffer what the native dictionary refers to, or null if it has a copy */
    SharedDictBase(long nativePtr, @Nullable ByteBuffer byReferenceBuffer) {
        this.nativePtr = nativePtr;
        this.byReferenceBuffer = byReferenceBuffer;
        // Even if this is published through a race, no thread can see a pointer that is 0: a write to a volatile field is a fence for those before it.
        this.sharedLock = 0;
    }

    static void checkPart(byte @NotNull [] dict, int offset, int length) {
        if (offset < 0 || length < 0 || length > dict.length - offset) {
            throw new IllegalArgumentException("Invalid offset/length for dictionary buffer");
        }
    }

    static void checkBuffer(@NotNull ByteBuffer dict) {
        Checks.requireDirect(dict, "dict");
        if (!dict.hasRemaining()) {
            throw new IllegalArgumentException("dict cannot be empty.");
        }
    }

    /** The buffer that this dictionary refers to, or null if it has a copy or is closed. */
    public @Nullable ByteBuffer getByReferenceBuffer() {
        return byReferenceBuffer;
    }

    /** 0 after this is closed. */
    long getNativePtr() {
        return nativePtr;
    }

    abstract void free(long nativePtr);

    /** Every call must be paired with one of {@link #releaseSharedLock()}. */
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
    synchronized void closeWhenUnused() {
        closeWhenUnused = true;
        if (SHARED_LOCK_UPDATER.compareAndSet(this, 0, SHARED_LOCK_CLOSED)) {
            freeMemory();
        }
    }

    /**
     * Synchronized in addition to the shared lock, because a finalizer can close this at the same time.
     *
     * @throws IllegalStateException if a context or a stream uses it
     */
    @Override
    public synchronized void close() {
        if (sharedLock == SHARED_LOCK_CLOSED) {
            return;
        }
        if (!SHARED_LOCK_UPDATER.compareAndSet(this, 0, SHARED_LOCK_CLOSED)) {
            throw new IllegalStateException("Attempt to close while in use");
        }
        freeMemory();
    }

    private void freeMemory() {
        free(nativePtr);
        nativePtr = 0;
        byReferenceBuffer = null;
    }

    @Override
    protected void finalize() {
        // Whatever uses it can be finalized after it, and a finalizer runs only once.
        closeWhenUnused();
    }
}
