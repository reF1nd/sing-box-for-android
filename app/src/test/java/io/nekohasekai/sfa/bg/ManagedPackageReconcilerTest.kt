package io.nekohasekai.sfa.bg

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ManagedPackageReconcilerTest {
    @Test
    fun reconcilesOnceOnColdStartThenUsesSinglePackageUpdates() = runBlocking {
        val reconciler = ManagedPackageReconciler()
        var fullScans = 0
        var singleScans = 0
        var savedList = setOf("existing.app")

        assertTrue(
            reconciler.reconcileIfNeeded(
                isEnabled = { true },
                scanAll = {
                    fullScans++
                    setOf("existing.app", "offline.installed.app")
                },
                saveList = { savedList = it },
            ),
        )
        assertEquals(1, fullScans)
        assertEquals(setOf("existing.app", "offline.installed.app"), savedList)

        assertFalse(
            reconciler.reconcileIfNeeded(
                isEnabled = { true },
                scanAll = {
                    fullScans++
                    emptySet()
                },
                saveList = { savedList = it },
            ),
        )
        assertEquals(1, fullScans)

        reconciler.updatePackage(
            isEnabled = { true },
            scanAll = {
                fullScans++
                emptySet()
            },
            saveList = { savedList = it },
            updateSingle = {
                singleScans++
                savedList = savedList + "broadcast.app"
            },
        )
        assertEquals(1, fullScans)
        assertEquals(1, singleScans)
        assertEquals(setOf("existing.app", "offline.installed.app", "broadcast.app"), savedList)
    }

    @Test
    fun broadcastBeforeColdStartReconciliationRunsFullScanFirst() = runBlocking {
        val reconciler = ManagedPackageReconciler()
        var fullScans = 0
        var singleScans = 0
        var savedList = emptySet<String>()

        reconciler.updatePackage(
            isEnabled = { true },
            scanAll = {
                fullScans++
                setOf("offline.installed.app", "broadcast.app")
            },
            saveList = { savedList = it },
            updateSingle = { singleScans++ },
        )
        assertEquals(1, fullScans)
        assertEquals(0, singleScans)
        assertEquals(setOf("offline.installed.app", "broadcast.app"), savedList)

        reconciler.updatePackage(
            isEnabled = { true },
            scanAll = {
                fullScans++
                emptySet()
            },
            saveList = { savedList = it },
            updateSingle = { singleScans++ },
        )
        assertEquals(1, fullScans)
        assertEquals(1, singleScans)
    }

    @Test
    fun retriesReconciliationAfterFailureOrWhenEnabledLater() = runBlocking {
        val reconciler = ManagedPackageReconciler()
        var fullScans = 0
        var enabled = false

        assertFalse(
            reconciler.reconcileIfNeeded(
                isEnabled = { enabled },
                scanAll = {
                    fullScans++
                    emptySet()
                },
                saveList = {},
            ),
        )
        assertEquals(0, fullScans)

        enabled = true
        var failed = false
        try {
            reconciler.reconcileIfNeeded(
                isEnabled = { enabled },
                scanAll = {
                    fullScans++
                    error("transient pm failure")
                },
                saveList = {},
            )
        } catch (_: IllegalStateException) {
            failed = true
        }
        assertTrue(failed)
        assertEquals(1, fullScans)

        assertTrue(
            reconciler.reconcileIfNeeded(
                isEnabled = { enabled },
                scanAll = {
                    fullScans++
                    setOf("recovered.app")
                },
                saveList = {},
            ),
        )
        assertEquals(2, fullScans)
    }

    @Test
    fun preservesExistingListAndRetriesWhenFullScanUnavailable() = runBlocking {
        val reconciler = ManagedPackageReconciler()
        var fullScans = 0
        var singleScans = 0
        var savedList = setOf("existing.china.app")

        // Empty raw package enumeration returns null: do not wipe savedList or mark reconciled.
        assertFalse(
            reconciler.reconcileIfNeeded(
                isEnabled = { true },
                scanAll = {
                    fullScans++
                    null
                },
                saveList = { savedList = it },
            ),
        )
        assertEquals(1, fullScans)
        assertEquals(setOf("existing.china.app"), savedList)

        // Broadcast while full scan is still unavailable falls back to single-package update.
        reconciler.updatePackage(
            isEnabled = { true },
            scanAll = {
                fullScans++
                null
            },
            saveList = { savedList = it },
            updateSingle = {
                singleScans++
                savedList = savedList + "new.china.app"
            },
        )
        assertEquals(2, fullScans)
        assertEquals(1, singleScans)
        assertEquals(setOf("existing.china.app", "new.china.app"), savedList)

        // Legitimate empty result (non-null emptySet) saves empty list and marks reconciled.
        assertTrue(
            reconciler.reconcileIfNeeded(
                isEnabled = { true },
                scanAll = {
                    fullScans++
                    emptySet()
                },
                saveList = { savedList = it },
            ),
        )
        assertEquals(3, fullScans)
        assertEquals(emptySet<String>(), savedList)
    }

    @Test
    fun fallsBackToSinglePackageUpdateWhenFullScanThrowsAndRetriesLater() = runBlocking {
        val reconciler = ManagedPackageReconciler()
        var fullScans = 0
        var singleScans = 0
        var scanErrors = 0
        var savedList = setOf("existing.china.app", "removed.china.app")

        // Full scan failure (e.g. revoked root permission) falls back to single-package update.
        reconciler.updatePackage(
            isEnabled = { true },
            scanAll = {
                fullScans++
                throw IOException("permission denied")
            },
            saveList = { savedList = it },
            updateSingle = {
                singleScans++
                savedList = savedList - "removed.china.app"
            },
            onScanError = { scanErrors++ },
        )
        assertEquals(1, fullScans)
        assertEquals(1, singleScans)
        assertEquals(1, scanErrors)
        assertEquals(setOf("existing.china.app"), savedList)

        // CancellationException still propagates without invoking single-package fallback.
        var cancelled = false
        try {
            reconciler.updatePackage(
                isEnabled = { true },
                scanAll = {
                    fullScans++
                    throw CancellationException("cancelled")
                },
                saveList = { savedList = it },
                updateSingle = { singleScans++ },
                onScanError = { scanErrors++ },
            )
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(2, fullScans)
        assertEquals(1, singleScans)
        assertEquals(1, scanErrors)

        // Subsequent cold-start reconciliation still runs because earlier full scan failed.
        assertTrue(
            reconciler.reconcileIfNeeded(
                isEnabled = { true },
                scanAll = {
                    fullScans++
                    setOf("existing.china.app", "offline.china.app")
                },
                saveList = { savedList = it },
            ),
        )
        assertEquals(3, fullScans)
        assertEquals(setOf("existing.china.app", "offline.china.app"), savedList)
    }
}
