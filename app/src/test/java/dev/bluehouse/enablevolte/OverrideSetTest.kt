package dev.bluehouse.enablevolte

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverrideSetTest {
    private val sample: Map<String, Any> =
        linkedMapOf(
            "carrier_volte_available_bool" to true,
            "wfc_spn_format_idx_int" to 3,
            "some_long" to 1234567890123L,
            "some_double" to 1.5,
            "ims.ims_user_agent_string" to "Pixel\tIMS, 1.0\n%20=x",
            "carrier_nr_availabilities_int_array" to intArrayOf(1, 2),
            "some_long_array" to longArrayOf(-1L, 5L),
            "some_bool_array" to booleanArrayOf(true, false),
            "some_double_array" to doubleArrayOf(0.25),
            "some_string_array" to arrayOf("a,b", "", "c\td"),
            "empty_int_array" to IntArray(0),
        )

    @Test
    fun encodeDecodeRoundTrip() {
        val decoded = OverrideSet.decode(OverrideSet.encode(sample))
        assertEquals(sample.keys.toList(), decoded.keys.toList())
        for ((key, value) in sample) {
            assertTrue("value of $key", OverrideSet.valuesEqual(value, decoded[key]))
        }
    }

    @Test
    fun decodeSkipsMalformedLines() {
        val text = "b\tok\ttrue\ni\tbad\tnot-a-number\nzz\tunknown\t1\nb\tbad-bool\tyes\ns\tbad%escape\t%zz\ngarbage\n\n"
        val decoded = OverrideSet.decode(text)
        assertEquals(mapOf("ok" to true), decoded)
    }

    @Test
    fun mergeOverwritesAndKeepsOtherKeys() {
        val merged =
            OverrideSet.merge(
                mapOf("a" to true, "b" to 1),
                mapOf("b" to 2, "c" to "x", "ignored_null" to null, "ignored_type" to Any()),
            )
        assertEquals(mapOf("a" to true, "b" to 2, "c" to "x"), merged)
    }

    @Test
    fun revertRestoresPreviousValuesAndDropsNewKeys() {
        val previous = mapOf("a" to true, "keep" to 1)
        val changes = mapOf<String, Any?>("a" to false, "new" to intArrayOf(1, 2))
        val current = OverrideSet.merge(previous, changes)
        assertEquals(previous, OverrideSet.revert(current, previous, changes))
    }

    @Test
    fun revertKeepsKeysWrittenAgainByALaterChange() {
        val previous = mapOf<String, Any>("a" to true)
        val changes = mapOf<String, Any?>("a" to false)
        // A later change set "a" to "later" before the failure was reported.
        val current = mapOf<String, Any>("a" to "later")
        assertEquals(current, OverrideSet.revert(current, previous, changes))
    }

    @Test
    fun revertWithoutPreviousStoreRemovesTheChange() {
        val changes = mapOf<String, Any?>("a" to true)
        assertEquals(emptyMap<String, Any>(), OverrideSet.revert(mapOf("a" to true), null, changes))
    }

    @Test
    fun mismatchedKeysComparesArraysByContent() {
        val stored = mapOf("arr" to intArrayOf(1, 2), "flag" to true, "name" to "x", "missing" to 1)
        val live = mapOf<String, Any>("arr" to intArrayOf(1, 2), "flag" to false, "name" to "x")
        assertEquals(listOf("flag", "missing"), OverrideSet.mismatchedKeys(stored) { live[it] })
    }

    @Test
    fun valuesEqualTreatsDifferentTypesAsDifferent() {
        assertFalse(OverrideSet.valuesEqual(1, 1L))
        assertFalse(OverrideSet.valuesEqual(intArrayOf(1), longArrayOf(1)))
        assertTrue(OverrideSet.valuesEqual(arrayOf("a"), arrayOf("a")))
    }

    @Test
    fun stringArrayWithOneEmptyItemIsNotTheEmptyArray() {
        val decoded = OverrideSet.decode(OverrideSet.encode(mapOf("one" to arrayOf(""), "none" to emptyArray<String>())))
        @Suppress("UNCHECKED_CAST")
        assertArrayEquals(arrayOf(""), decoded["one"] as Array<String>)
        @Suppress("UNCHECKED_CAST")
        assertArrayEquals(emptyArray<String>(), decoded["none"] as Array<String>)
    }

    @Test
    fun malformedStringArraysAreSkipped() {
        val text = "sa\tno_count\ta,b\nsa\twrong_count\t3:a,b\nsa\tempty_with_body\t0:a\nsa\tok\t2:a,b\n"
        assertEquals(listOf("ok"), OverrideSet.decode(text).keys.toList())
    }

    @Test
    fun stringArrayRoundTripKeepsItems() {
        val decoded = OverrideSet.decode(OverrideSet.encode(mapOf("s" to arrayOf("x y", "z"))))
        @Suppress("UNCHECKED_CAST")
        assertArrayEquals(arrayOf("x y", "z"), decoded["s"] as Array<String>)
    }
}

class ReapplyGuardTest {
    @Test
    fun firstAttemptAndNewBootAreAllowed() {
        assertTrue(ReapplyGuard.mayReapply(null, bootCount = 5, now = 0))
        val exhausted = ReapplyGuard.State(bootCount = 4, attempts = ReapplyGuard.MAX_ATTEMPTS_PER_BOOT, lastAttemptAt = 0)
        assertTrue(ReapplyGuard.mayReapply(exhausted, bootCount = 5, now = 1))
    }

    @Test
    fun attemptsAreSpacedAndCappedWithinABoot() {
        var state: ReapplyGuard.State? = null
        var now = 1_000_000L
        repeat(ReapplyGuard.MAX_ATTEMPTS_PER_BOOT) {
            assertTrue(ReapplyGuard.mayReapply(state, 7, now))
            state = ReapplyGuard.next(state, 7, now)
            assertFalse(ReapplyGuard.mayReapply(state, 7, now + ReapplyGuard.MIN_INTERVAL_MS - 1))
            now += ReapplyGuard.MIN_INTERVAL_MS
        }
        assertFalse(ReapplyGuard.mayReapply(state, 7, now + 10 * ReapplyGuard.MIN_INTERVAL_MS))
        assertEquals(ReapplyGuard.MAX_ATTEMPTS_PER_BOOT, state!!.attempts)
    }

    @Test
    fun nextResetsCountOnNewBoot() {
        val previous = ReapplyGuard.State(bootCount = 1, attempts = 3, lastAttemptAt = 10)
        assertEquals(ReapplyGuard.State(2, 1, 20), ReapplyGuard.next(previous, 2, 20))
    }

    @Test
    fun clockMovingBackwardsDoesNotBlock() {
        val previous = ReapplyGuard.State(bootCount = 1, attempts = 1, lastAttemptAt = 100_000)
        assertTrue(ReapplyGuard.mayReapply(previous, 1, 50_000))
    }
}
