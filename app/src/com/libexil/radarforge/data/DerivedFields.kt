package com.libexil.radarforge.data

import android.os.Handler
import android.os.Looper
import com.libexil.radarforge.RfLog
import com.libexil.radarforge.core.Field
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class DerivedFields(@Volatile var onReady: () -> Unit) {
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "rf-derive").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 } }
    private val main = Handler(Looper.getMainLooper())
    private val gen = AtomicInteger()
    private var bytes = 0L
    /** Memory the cache may use. */
    var maxBytes = 96L shl 20

    private val cache = object : LinkedHashMap<String, Field>(64, 0.75f, true) {}
    private val pending = HashMap<String, Int>()      // key -> job token; main thread only
    private val failed = HashSet<String>()            // main thread only
    private val made = HashMap<String, Int>()         // main thread only
    private var token = 0

    private fun size(f: Field) = (f.codes8?.size?.toLong() ?: (f.codes16!!.size * 2L)) + f.nRays * 12L

    private fun cached(key: String): Field? = synchronized(cache) { cache[key] }

    private fun store(key: String, f: Field) = synchronized(cache) {
        cache.put(key, f)?.let { bytes -= size(it) }
        bytes += size(f)
        val it = cache.entries.iterator()
        while (bytes > maxBytes && cache.size > 1 && it.hasNext()) {
            val e = it.next()
            if (e.key == key) continue
            bytes -= size(e.value)
            it.remove()
        }
    }

    fun peek(key: String): Field? = cached(key)

    fun get(key: String, force: Boolean = false, job: () -> Field?): Field? {
        cached(key)?.let { return it }
        if (key in pending || key in failed) return null
        if (!force && (made[key] ?: 0) >= 2) return null
        if (made.size > 2000) made.clear()
        val t = ++token
        pending[key] = t
        val g = gen.get()
        try {
            exec.execute {
                val f = if (g != gen.get()) null else try { cached(key) ?: job() } catch (t2: Throwable) {
                    RfLog.w("derived field failed: $t2")
                    null
                }
                if (f != null) store(key, f)
                main.post {
                    if (pending[key] == t) pending.remove(key)
                    if (f != null) { made[key] = (made[key] ?: 0) + 1; onReady() }
                    else if (g == gen.get()) failed.add(key)
                }
            }
        } catch (e: Exception) {
            pending.remove(key)          // shutting down
        }
        return null
    }

    fun now(key: String, job: () -> Field?): Field? {
        cached(key)?.let { return it }
        val f = job() ?: return null
        store(key, f)
        return f
    }

    fun roomFor(n: Long): Boolean = synchronized(cache) { bytes + n <= maxBytes }

    /** True while work is queued or running. */
    val busy: Boolean get() = pending.isNotEmpty()

    fun cancelQueued() {
        gen.incrementAndGet()
        pending.clear()
        failed.clear()
        made.clear()
    }

    fun clear() {
        cancelQueued()
        synchronized(cache) { cache.clear(); bytes = 0 }
    }

    fun shutdown() {
        cancelQueued()
        exec.shutdownNow()
    }
}
