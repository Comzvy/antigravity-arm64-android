package com.agy.shell;

import android.content.Context;

/**
 * Rootless shell access through the bundled Shizuku `rish` bridge.
 * No Shizuku API library is linked; `rish` is executed as a child process.
 */
public final class ShizukuBridge {

    private final RishLocator locator;

    public ShizukuBridge(Context context) {
        this.locator = new RishLocator(context);
    }

    public boolean isAvailable() {
        java.io.File rish = locator.rishBinary();
        return rish.exists() && rish.canExecute();
    }
}
