package io.nekohasekai.sfa.vendor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PackageSnapshotCacheTest {
    @Test
    fun staleLoadDoesNotOverwriteConcurrentInvalidation() {
        val cache = PackageSnapshotCache<String>(reloadIntervalMs = 10_000L)
        var now = 1_000L
        var loads = 0

        val first = cache.query(
            reload = false,
            nowMs = { now },
            isReady = { true },
            load = {
                loads++
                // Simulate a broadcast arriving and invalidating the cache while load() is in flight.
                cache.invalidate()
                "stale-snapshot"
            },
        )
        assertNull(first)
        assertEquals(1, loads)

        // Subsequent query must not observe the stale snapshot and must not be throttled.
        now += 100L
        val second = cache.query(
            reload = false,
            nowMs = { now },
            isReady = { true },
            load = {
                loads++
                "fresh-snapshot"
            },
        )
        assertEquals("fresh-snapshot", second)
        assertEquals(2, loads)

        // Cached value is reused when reload is false.
        val cached = cache.query(
            reload = false,
            nowMs = { now },
            isReady = { true },
            load = {
                loads++
                "unexpected"
            },
        )
        assertEquals("fresh-snapshot", cached)
        assertEquals(2, loads)

        // Reload within the throttle interval returns the cached snapshot without reloading.
        now += 1_000L
        val throttled = cache.query(
            reload = true,
            nowMs = { now },
            isReady = { true },
            load = {
                loads++
                "unexpected"
            },
        )
        assertEquals("fresh-snapshot", throttled)
        assertEquals(2, loads)

        // Invalidating resets both snapshot and throttle interval immediately.
        cache.invalidate()
        val afterInvalidate = cache.query(
            reload = false,
            nowMs = { now },
            isReady = { true },
            load = {
                loads++
                "reloaded-snapshot"
            },
        )
        assertEquals("reloaded-snapshot", afterInvalidate)
        assertEquals(3, loads)
    }
}
