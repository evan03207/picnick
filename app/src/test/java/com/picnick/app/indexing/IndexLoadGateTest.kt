package com.picnick.app.indexing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IndexLoadGateTest {

    private val inUse = IndexDeviceConditions(inUse = true, powered = false, powerSaving = false)
    private val locked = IndexDeviceConditions(inUse = false, powered = false, powerSaving = false)
    private val away = inUse.copy(appVisible = false)
    private val portion = IndexLoadGate.PORTION_PHOTO_BUDGET
    private var now = inUse

    private fun gate(budget: Int, userRequested: Boolean = false) =
        IndexLoadGate(userRequested, budget) { now }

    private fun IndexLoadGate.countAllowed(attempts: Int = 100) = (1..attempts).count { tryNext() }

    @Test
    fun unlockedOrPoweredIndexingIsNotLimited() {
        for (conditions in listOf(
            inUse,
            inUse.copy(powerSaving = true),
            locked.copy(powered = true),
            locked.copy(powered = true, powerSaving = true)
        )) {
            now = conditions
            val gate = gate(budget = 0)
            assertFalse("$conditions", gate.isBlocked())
            assertEquals("$conditions", 100, gate.countAllowed())
            assertFalse("$conditions", gate.hasYielded)
        }
    }

    @Test
    fun lockingStopsAtTheNextPhoto_andUnlockingDoesNotReviveTheSameRun() {
        val gate = gate(budget = 0)
        assertEquals(3, gate.countAllowed(attempts = 3))
        now = locked
        assertFalse(gate.tryNext())
        assertTrue(gate.hasYielded)
        now = inUse
        assertFalse(gate.tryNext())
    }

    @Test
    fun lockedRunHandlesAtMostItsBudgetInTotal() {
        now = locked
        val gate = gate(budget = 5)
        assertFalse(gate.isBlocked())
        assertEquals(3, gate.countAllowed(attempts = 3))
        now = inUse
        assertEquals(10, gate.countAllowed(attempts = 10))
        now = locked
        assertEquals(2, gate.countAllowed())
        assertTrue(gate.hasYielded)
    }

    @Test
    fun powerSavingAllowsNothingWhileLocked() {
        now = locked.copy(powerSaving = true)
        assertTrue(gate(budget = 5).isBlocked())
        assertEquals(0, gate(budget = 5).countAllowed())
    }

    @Test
    fun userRequestIsNeverLimited() {
        now = locked.copy(powerSaving = true)
        val gate = gate(budget = 0, userRequested = true)
        assertFalse(gate.isBlocked())
        assertEquals(100, gate.countAllowed())
    }

    @Test
    fun afterLeavingTheApp_onlyOnePortionIsHandled() {
        val gate = gate(budget = 0)
        assertEquals(30, gate.countAllowed(attempts = 30))
        now = away
        assertFalse(gate.isBlocked())
        assertEquals(portion, gate.countAllowed())
        assertTrue(gate.hasYielded)
        assertFalse("Unlocking alone must not start another portion", gate.stoppedByLock)
        now = inUse
        assertFalse(gate.tryNext())
    }

    @Test
    fun returningBeforeThePortionIsUsed_continuesTheSameRun() {
        now = away
        val gate = gate(budget = 0)
        assertEquals(portion - 1, gate.countAllowed(attempts = portion - 1))
        now = inUse
        assertEquals(100, gate.countAllowed())
        assertFalse(gate.hasYielded)
    }

    @Test
    fun lockingAfterLeaving_stillStopsAtOnce_andSharesOneBudget() {
        now = away
        val quick = gate(budget = 0)
        assertEquals(3, quick.countAllowed(attempts = 3))
        now = locked
        assertFalse(quick.tryNext())
        assertTrue(quick.stoppedByLock)

        now = away
        val background = gate(budget = portion)
        assertEquals(portion - 5, background.countAllowed(attempts = portion - 5))
        now = locked
        assertEquals(5, background.countAllowed())
    }

    @Test
    fun powerSavingOrHeatAllowsNothingAfterLeavingOrLocking() {
        for (conditions in listOf(
            away.copy(powerSaving = true),
            away.copy(overheated = true),
            locked.copy(overheated = true)
        )) {
            now = conditions
            assertTrue("$conditions", gate(budget = 5).isBlocked())
            assertEquals("$conditions", 0, gate(budget = 5).countAllowed())
        }
    }

    @Test
    fun heatWhileTheAppIsOpen_limitsTheRunToOnePortion() {
        now = inUse.copy(overheated = true)
        val gate = gate(budget = 0)
        assertFalse(gate.isBlocked())
        assertEquals(portion, gate.countAllowed())
    }

    @Test
    fun leavingOrHeatDoesNotLimitPoweredOrUserRequestedIndexing() {
        now = away.copy(powered = true, overheated = true)
        assertEquals(100, gate(budget = 0).countAllowed())
        now = away.copy(powerSaving = true, overheated = true)
        val requested = gate(budget = 0, userRequested = true)
        assertFalse(requested.isBlocked())
        assertEquals(100, requested.countAllowed())
    }
}
