package com.anonimo00.hdfull

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HdfullLoginGateTest {
    @Test
    fun concurrentCallersShareOneLoginAttempt() = runBlocking {
        val gate = HdfullLoginGate(timeoutMs = 2_000)
        var ownerCalls = 0

        val results = (1..8).map {
            async {
                gate.run {
                    ownerCalls++
                    delay(50)
                    "PHPSESSID=shared"
                }
            }
        }.awaitAll()

        assertEquals(1, ownerCalls)
        assertEquals(1, results.count { it.owner })
        assertTrue(results.all { it.value == "PHPSESSID=shared" })
    }

    @Test
    fun ownerTimeoutCompletesWaitersWithNull() = runBlocking {
        val gate = HdfullLoginGate(timeoutMs = 100)

        val owner = async { gate.run { delay(500); "late" } }
        delay(20)
        val waiter = async { gate.run { error("waiter must not own the login") } }

        assertNull(owner.await().value)
        assertNull(waiter.await().value)
    }
}
