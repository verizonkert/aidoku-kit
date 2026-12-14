package com.aidokukit.runtime

/**
 * Low-level JNI wrapper around the WebAssembly Micro Runtime (`libaidoku-wamr-jni.so`).
 */
object WamrEngine {
    init {
        System.loadLibrary("aidoku-wamr-jni")
    }

    @Volatile
    private var initialized = false

    fun ensureInitialized() {
        if (!initialized) {
            synchronized(this) {
                if (!initialized) {
                    check(nativeInit()) { "Failed to initialize WAMR native runtime" }
                    initialized = true
                }
            }
        }
    }

    external fun nativeInit(): Boolean
    external fun nativeDestroy()
    external fun nativeLoadModule(wasmBytes: ByteArray, hostBridge: Any): Long
    external fun nativeUnloadModule(handle: Long)
    external fun nativeHasFunction(handle: Long, funcName: String): Boolean
    external fun nativeCallI32(handle: Long, funcName: String, args: IntArray): Int
    external fun nativeCallVoid(handle: Long, funcName: String, args: IntArray)
    external fun nativeReadMemory(handle: Long, guestPtr: Int, len: Int): ByteArray?
    external fun nativeWriteMemory(handle: Long, guestPtr: Int, data: ByteArray): Boolean
}
