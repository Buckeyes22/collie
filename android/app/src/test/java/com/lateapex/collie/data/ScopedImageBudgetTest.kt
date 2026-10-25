package com.lateapex.collie.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ScopedImageBudgetTest {
    @Test fun reservationsConvertAtomicallyAndEveryTokenReleasesOnlyOnce() {
        val budget = ScopedImageBudget(maxResidentBytes = 1_000, maxCacheBytes = 400)
        val first = budget.reserve(800)!!
        assertNull("reserved bytes count against the aggregate cap", budget.reserve(201))
        assertEquals(800, budget.residentAndReservedBytesForTest())

        val charge = first.commit(500)!!
        first.close()
        first.close()
        assertEquals("conversion replaces the reservation with actual allocation", 500, budget.residentAndReservedBytesForTest())
        assertEquals(500, budget.residentBytesForTest())

        charge.close()
        charge.close()
        assertEquals(0, budget.residentAndReservedBytesForTest())

        val failed = budget.reserve(100)!!
        assertNull("an allocation larger than its reservation is rejected", failed.commit(101))
        failed.close()
        assertEquals("failed conversion refunds its exact reservation", 0, budget.residentAndReservedBytesForTest())
        val afterFailure = budget.reserve(1)
        assertNotNull("failed conversion does not poison later admission", afterFailure)
        afterFailure!!.close()
    }

    @Test fun aggregateCacheAdmissionHasExactIdempotentRelease() {
        val budget = ScopedImageBudget(maxResidentBytes = 1_000, maxCacheBytes = 400)
        val first = budget.tryAdmitCache(300)!!
        assertNull(budget.tryAdmitCache(101))
        first.close()
        first.close()
        assertEquals(0, budget.cachedBytesForTest())
        val full = budget.tryAdmitCache(400)
        assertNotNull(full)
        full!!.close()
    }
}
