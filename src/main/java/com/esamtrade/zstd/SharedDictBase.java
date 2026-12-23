package com.esamtrade.zstd;

abstract class SharedDictBase extends AutoCloseBase {

    @Override
    protected void finalize() {
        close();
    }
}
