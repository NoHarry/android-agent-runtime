package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.runtime.log.records.RecordCodecs
import cc.noharry.agent.runtime.log.records.ThreadCreatedRecord
import cc.noharry.agent.runtime.log.records.ThreadOptionsJson
import cc.noharry.agent.runtime.log.records.ThreadOrigin
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecretValuesRefreshTest {
    @Test
    fun fourHungSourcesDoNotPreventRedactingARotatedCredential() = assertRotationWithHungSources(removeHung = false)

    @Test
    fun fourRemovedHungSourcesDoNotPreventRedactingARotatedCredential() = assertRotationWithHungSources(removeHung = true)

    private fun assertRotationWithHungSources(removeHung: Boolean) {
        val clock = AtomicLong(0)
        val hungStarted = CountDownLatch(4)
        val releaseHung = CountDownLatch(1)
        ThreadLogs(root = null, clock = clock::get).use { logs ->
            val hung = List(4) { index ->
                logs.secrets.register {
                    if (clock.get() != 0L) {
                        hungStarted.countDown()
                        releaseHung.await()
                    }
                    listOf("hung-credential-$index")
                }
            }
            try {
                clock.set(1_000)
                logs.secrets.current()
                assertTrue(hungStarted.await(5, TimeUnit.SECONDS))
                if (removeHung) hung.forEach(AutoCloseable::close)
                val credential = AtomicReference("healthy-initial-credential")
                logs.secrets.register { listOf(credential.get()) }.use {
                    val rotated = "healthy-rotated-credential"
                    credential.set(rotated)
                    clock.addAndGet(1_000)
                    val expected = if (removeHung) setOf(rotated) else (0..3).map { "hung-credential-$it" }.toSet() + rotated
                    awaitRefresh(logs.secrets, expected)
                    val log = logs.create("rotation", RecordCodecs.encode(ThreadCreatedRecord(
                        "rotation", clock.get(), ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK),
                    )))
                    val record = log.append(RecordType.FACT, obj("ns" to "fixture", "kind" to "probe", "body" to obj("v" to rotated)))
                    val stored = log.records(record.seq, record.seq).use { it.next()!!.data.toString() }
                    assertFalse("stored fact contains the rotated credential", rotated in stored)
                    assertTrue("stored fact contains a redaction", "[redacted]" in stored)
                }
            } finally {
                releaseHung.countDown()
                hung.forEach(AutoCloseable::close)
            }
        }
    }

    @Test
    fun healthySourcesRefreshOnceWhileAnotherHangsAndAnotherThrows() {
        val clock = AtomicLong(0)
        val secrets = SecretValues(clock::get, refresher = null)
        val hungStarted = CountDownLatch(1)
        val releaseHung = CountDownLatch(1)
        val healthyStarted = CountDownLatch(8)
        val repeatedRead = CountDownLatch(1)
        val releaseHealthy = CountDownLatch(1)
        val healthyCalls = AtomicInteger()
        secrets.register {
            if (clock.get() != 0L) {
                hungStarted.countDown()
                releaseHung.await()
            }
            listOf("retained-hung-credential")
        }
        secrets.register {
            check(clock.get() == 0L)
            listOf("retained-throwing-credential")
        }
        val initial = (1..8).map { "initial-credential-$it" }.toSet()
        val rotated = (1..8).map { "rotated-credential-$it" }.toSet()
        for (index in 1..8) {
            secrets.register {
                if (clock.get() == 0L) listOf("initial-credential-$index") else {
                    if (healthyCalls.incrementAndGet() > 8) repeatedRead.countDown()
                    healthyStarted.countDown()
                    releaseHealthy.await()
                    listOf("rotated-credential-$index")
                }
            }
        }

        try {
            clock.set(1_000)
            assertTrue(secrets.current().map { it.value }.containsAll(initial))
            assertTrue(hungStarted.await(5, TimeUnit.SECONDS))
            assertTrue(healthyStarted.await(5, TimeUnit.SECONDS))
            clock.addAndGet(1_000)
            secrets.current()
            assertFalse("a source refreshed while its previous read was in flight", repeatedRead.await(500, TimeUnit.MILLISECONDS))
            releaseHealthy.countDown()
            val expected = rotated + setOf("retained-hung-credential", "retained-throwing-credential")
            assertEquals(expected, awaitRefresh(secrets, expected))
        } finally {
            releaseHealthy.countDown()
            releaseHung.countDown()
            secrets.close()
        }
    }

    private fun awaitRefresh(secrets: SecretValues, expected: Set<String>): Set<String> {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var values = secrets.current().map { it.value }.toSet()
        while (values != expected && System.nanoTime() < deadline) {
            Thread.sleep(5)
            values = secrets.current().map { it.value }.toSet()
        }
        return values
    }
}
