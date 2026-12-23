package com.esamtrade.zstd;

abstract class SharedDictBase extends AutoCloseBase {

    @Override
    protected void finalize() {
        // Whatever uses it can be finalized after it, and a finalizer runs only once.
        closeWhenUnused();
    }
}
