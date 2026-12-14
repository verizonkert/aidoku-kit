package com.aidokukit.runtime

import java.util.concurrent.atomic.AtomicInteger

/**
 * Maps opaque 32-bit integer handles (`rid`) passed across the WASM boundary
 * to JVM host objects (Jsoup nodes, JSON values, OkHttp requests, Aidoku models).
 */
class HandleStore {
    private val nextId = AtomicInteger(1)
    private val objects = HashMap<Int, Any>()

    fun put(value: Any?): Int {
        if (value == null) return -1
        val id = nextId.getAndIncrement()
        objects[id] = value
        return id
    }

    fun get(rid: Int): Any? = if (rid <= 0) null else objects[rid]

    inline fun <reified T> getTyped(rid: Int): T? = get(rid) as? T

    fun copy(rid: Int): Int {
        val existing = get(rid) ?: return -1
        return put(existing)
    }

    fun remove(rid: Int) {
        if (rid > 0) {
            objects.remove(rid)
        }
    }

    fun clear() {
        objects.clear()
    }
}
