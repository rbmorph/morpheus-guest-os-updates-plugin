package com.guestosupdates.engine

import groovy.util.logging.Slf4j

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps the result of a slow Morpheus lookup and serves it to every caller.
 *
 * - Younger than freshMs: returned as is.
 * - Older, but younger than maxStaleMs: returned as is while one background thread reloads it, so a
 *   page never waits for the reload.
 * - Missing or older than maxStaleMs: loaded while the caller waits (only one caller loads; the
 *   others wait for that result).
 *
 * Listing servers through the plugin API builds a full object per server and took about 5 seconds for
 * 40 servers on Morpheus 9.1, so the dashboard, the tabs and the scheduler share one copy instead of
 * each listing them again.
 */
@Slf4j
class RefreshingCache<T> {

	private static class Entry {
		volatile Object value
		volatile long loadedAt
		final AtomicBoolean refreshing = new AtomicBoolean(false)
		final Object lock = new Object()
	}

	final String name
	final long freshMs
	final long maxStaleMs
	private final Map<String, Entry> entries = new ConcurrentHashMap<>()
	private volatile boolean closed = false

	RefreshingCache(String name, long freshMs, long maxStaleMs) {
		this.name = name
		this.freshMs = freshMs
		this.maxStaleMs = maxStaleMs
	}

	T get(String key, Closure<T> loader) {
		Entry e = entries.computeIfAbsent(key) { new Entry() }
		long age = System.currentTimeMillis() - e.loadedAt
		if(e.loadedAt > 0 && age < freshMs) {
			return (T)e.value
		}
		if(e.loadedAt > 0 && age < maxStaleMs) {
			refreshInBackground(key, e, loader)
			return (T)e.value
		}
		synchronized(e.lock) {
			if(e.loadedAt > 0 && System.currentTimeMillis() - e.loadedAt < maxStaleMs) {
				return (T)e.value // another caller loaded it while we waited
			}
			load(e, loader)
			return (T)e.value
		}
	}

	/** The cached value if there is one (fresh or stale), without loading. */
	T peek(String key) {
		Entry e = entries[key]
		(e != null && e.loadedAt > 0 && System.currentTimeMillis() - e.loadedAt < maxStaleMs) ? (T)e.value : null
	}

	void invalidate() {
		entries.values().each { it.loadedAt = 0L }
	}

	/** Marks every entry stale: the next request still gets the current copy and triggers a background reload. */
	void expire() {
		long stale = System.currentTimeMillis() - freshMs
		entries.values().each { Entry e -> if(e.loadedAt > stale) { e.loadedAt = stale } }
	}

	void close() {
		closed = true
		entries.clear()
	}

	private void load(Entry e, Closure<T> loader) {
		long started = System.currentTimeMillis()
		e.value = loader.call()
		e.loadedAt = System.currentTimeMillis()
		long took = e.loadedAt - started
		if(took > 3000L) {
			log.info("Guest OS Updates: loading ${name} took ${took} ms")
		}
	}

	private void refreshInBackground(String key, Entry e, Closure<T> loader) {
		if(closed || !e.refreshing.compareAndSet(false, true)) {
			return
		}
		Thread t = new Thread({
			try {
				synchronized(e.lock) {
					if(!closed && System.currentTimeMillis() - e.loadedAt >= freshMs) {
						load(e, loader)
					}
				}
			} catch(Throwable ex) {
				log.warn("Guest OS Updates: background refresh of ${name} failed: ${ex.message}")
			} finally {
				e.refreshing.set(false)
			}
		} as Runnable, "gou-cache-${name}-${key}")
		t.daemon = true
		t.start()
	}
}
