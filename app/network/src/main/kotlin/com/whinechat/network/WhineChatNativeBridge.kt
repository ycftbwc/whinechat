package com.whinechat.network

/**
 * Loads the UniFFI-generated native Rust core library when packaged in CI builds,
 * exposing hardware-AES availability and version diagnostics without crashing
 * JVM unit tests or environments missing `.so` artifacts.
 */
object WhineChatNativeBridge {
    val isLoaded: Boolean by lazy {
        runCatching {
            System.loadLibrary("whinechat_ffi")
            true
        }.getOrDefault(false)
    }
}
