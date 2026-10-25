package com.lateapex.collie.multiserver

import com.lateapex.collie.data.CipherEnvelope
import com.lateapex.collie.data.SecretCipher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import java.io.IOException
import java.util.PriorityQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Latch barrier for MockWebServer dispatchers and worker-thread publication hooks. */
internal class DeterministicGate {
    private val enteredLatch = CountDownLatch(1)
    private val releaseLatch = CountDownLatch(1)
    private val opened = AtomicBoolean(false)

    fun enterAndWait(timeout: Long = 5, unit: TimeUnit = TimeUnit.SECONDS) {
        enteredLatch.countDown()
        check(releaseLatch.await(timeout, unit)) { "Deterministic gate was not released" }
    }

    fun awaitEntered(timeout: Long = 2, unit: TimeUnit = TimeUnit.SECONDS): Boolean =
        enteredLatch.await(timeout, unit)

    fun release() {
        if (opened.compareAndSet(false, true)) releaseLatch.countDown()
    }
}

/** Coroutine barrier with no polling or wall-clock delay. */
internal class CoroutineGate {
    private val enteredSignal = CompletableDeferred<Unit>()
    private val releaseSignal = CompletableDeferred<Unit>()

    suspend fun enterAndWait() {
        enteredSignal.complete(Unit)
        releaseSignal.await()
    }

    suspend fun awaitEntered() = enteredSignal.await()

    fun release() {
        releaseSignal.complete(Unit)
    }
}

/** A coroutine test scheduler exposed as a clock plus explicit run/advance operations. */
internal class FixtureCoroutineTime(val scheduler: TestCoroutineScheduler) {
    val nowMillis: Long get() = scheduler.currentTime

    fun advanceBy(millis: Long) {
        require(millis >= 0)
        scheduler.advanceTimeBy(millis)
        scheduler.runCurrent()
    }

    fun runCurrent() = scheduler.runCurrent()
}

/** A tiny deterministic scheduler for non-coroutine callback consumers. */
internal class FixtureClockScheduler(startMillis: Long = 1_000L) {
    private data class Task(val at: Long, val sequence: Long, val action: () -> Unit)
    private val tasks = PriorityQueue<Task>(compareBy<Task> { it.at }.thenBy { it.sequence })
    private var sequence = 0L
    var nowMillis: Long = startMillis
        private set

    fun schedule(delayMillis: Long, action: () -> Unit): AutoCloseable {
        require(delayMillis >= 0)
        val task = Task(Math.addExact(nowMillis, delayMillis), sequence++, action)
        tasks += task
        return AutoCloseable {
            tasks.remove(task)
        }
    }

    fun advanceBy(millis: Long) {
        require(millis >= 0)
        val target = Math.addExact(nowMillis, millis)
        while (tasks.peek()?.at?.let { it <= target } == true) {
            val task = tasks.remove()
            nowMillis = task.at
            task.action()
        }
        nowMillis = target
    }

    val pendingCount: Int get() = tasks.size
}

/** Reusable failure switches for storage tests; each configured failure is consumed once. */
internal class PersistenceFaults {
    enum class Point { BEFORE_ENCRYPT, BEFORE_COMMIT, AFTER_COMMIT, BEFORE_LEGACY_CLEANUP }

    private val armed = mutableSetOf<Point>()

    @Synchronized fun failOnceAt(point: Point) {
        armed += point
    }

    @Synchronized fun checkpoint(point: Point) {
        if (armed.remove(point)) throw IOException("fixture persistence fault at $point")
    }
}

/** A SecretCipher wrapper for encryption/decryption failures without real key material. */
internal class FaultInjectingSecretCipher(private val delegate: SecretCipher) : SecretCipher {
    @Volatile var failNextEncrypt: Boolean = false
    @Volatile var failNextDecrypt: Boolean = false

    override fun encrypt(plaintext: ByteArray): CipherEnvelope {
        if (consumeEncryptFailure()) throw IOException("fixture encryption failure")
        return delegate.encrypt(plaintext)
    }

    override fun decrypt(envelope: CipherEnvelope): ByteArray {
        if (consumeDecryptFailure()) throw IOException("fixture decryption failure")
        return delegate.decrypt(envelope)
    }

    private fun consumeEncryptFailure(): Boolean = synchronized(this) {
        val fail = failNextEncrypt
        failNextEncrypt = false
        fail
    }

    private fun consumeDecryptFailure(): Boolean = synchronized(this) {
        val fail = failNextDecrypt
        failNextDecrypt = false
        fail
    }
}

/** Named migration boundaries let tests stop at each durable handoff point. */
internal class MigrationCrashPoints {
    enum class Point { BEFORE_NEW_COMMIT, AFTER_NEW_COMMIT, BEFORE_LEGACY_CLEANUP }

    private val armed = mutableSetOf<Point>()

    @Synchronized fun crashOnceAt(point: Point) {
        armed += point
    }

    @Synchronized fun checkpoint(point: Point) {
        if (armed.remove(point)) throw SimulatedMigrationCrash(point)
    }
}

internal class SimulatedMigrationCrash(val point: MigrationCrashPoints.Point) : RuntimeException(
    "simulated migration crash at $point",
)
