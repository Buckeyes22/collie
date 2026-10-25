package com.lateapex.collie.data

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Phone-wide limits shared by every scoped image loader. */
class ScopedImageBudget(
    val maxResidentBytes: Long = DEFAULT_MAX_RESIDENT_BYTES,
    val maxCacheBytes: Long = DEFAULT_MAX_CACHE_BYTES,
    maxConcurrentDecodes: Int = DEFAULT_MAX_CONCURRENT_DECODES,
) {
    private val lock = Any()
    private val decodeSlots = Semaphore(maxConcurrentDecodes)
    private var residentBytes = 0L
    private var reservedBytes = 0L
    private var cachedBytes = 0L

    init {
        require(maxResidentBytes > 0)
        require(maxCacheBytes > 0 && maxCacheBytes <= maxResidentBytes)
        require(maxConcurrentDecodes > 0)
    }

    /** All loaders using this budget share the same decode concurrency ceiling. */
    suspend fun <T> withDecodePermit(block: suspend () -> T): T = decodeSlots.withPermit { block() }

    /** Reserve an upper bound before bitmap allocation. The reservation can be converted once. */
    fun reserve(bytes: Long): Reservation? = synchronized(lock) {
        if (bytes <= 0 || bytes > maxResidentBytes || bytes > maxResidentBytes - residentBytes - reservedBytes) {
            return@synchronized null
        }
        reservedBytes += bytes
        Reservation(this, bytes)
    }

    /** Admit a bitmap into any loader's local cache, subject to one aggregate cache ceiling. */
    fun tryAdmitCache(bytes: Long): CacheAdmission? = synchronized(lock) {
        if (bytes <= 0 || bytes > maxCacheBytes || bytes > maxCacheBytes - cachedBytes) return@synchronized null
        cachedBytes += bytes
        CacheAdmission(this, bytes)
    }

    internal fun residentAndReservedBytesForTest(): Long = synchronized(lock) { residentBytes + reservedBytes }
    internal fun residentBytesForTest(): Long = synchronized(lock) { residentBytes }
    internal fun cachedBytesForTest(): Long = synchronized(lock) { cachedBytes }

    private fun commit(reservation: Reservation, actualBytes: Long): ResidentCharge? = synchronized(lock) {
        if (reservation.state != Reservation.State.ACTIVE) return@synchronized null
        reservation.state = Reservation.State.RELEASED
        reservedBytes -= reservation.bytes
        if (actualBytes <= 0 || actualBytes > reservation.bytes) return@synchronized null
        residentBytes += actualBytes
        reservation.state = Reservation.State.COMMITTED
        ResidentCharge(this, actualBytes)
    }

    private fun release(reservation: Reservation) = synchronized(lock) {
        if (reservation.state == Reservation.State.ACTIVE) {
            reservation.state = Reservation.State.RELEASED
            reservedBytes -= reservation.bytes
        }
    }

    private fun release(charge: ResidentCharge) = synchronized(lock) {
        if (!charge.released) {
            charge.released = true
            residentBytes -= charge.bytes
            check(residentBytes >= 0) { "resident image budget underflow" }
        }
    }

    private fun release(admission: CacheAdmission) = synchronized(lock) {
        if (!admission.released) {
            admission.released = true
            cachedBytes -= admission.bytes
            check(cachedBytes >= 0) { "cached image budget underflow" }
        }
    }

    class Reservation internal constructor(
        private val budget: ScopedImageBudget,
        internal val bytes: Long,
    ) : AutoCloseable {
        internal enum class State { ACTIVE, COMMITTED, RELEASED }
        internal var state: State = State.ACTIVE

        /** Atomically exchanges the upper-bound reservation for the actual bitmap allocation. */
        fun commit(actualBytes: Long): ResidentCharge? = budget.commit(this, actualBytes)
        override fun close() = budget.release(this)
    }

    class ResidentCharge internal constructor(
        private val budget: ScopedImageBudget,
        internal val bytes: Long,
    ) : AutoCloseable {
        internal var released: Boolean = false
        override fun close() = budget.release(this)
    }

    class CacheAdmission internal constructor(
        private val budget: ScopedImageBudget,
        internal val bytes: Long,
    ) : AutoCloseable {
        internal var released: Boolean = false
        override fun close() = budget.release(this)
    }

    companion object {
        const val DEFAULT_MAX_RESIDENT_BYTES: Long = 24L * 1024 * 1024
        const val DEFAULT_MAX_CACHE_BYTES: Long = 8L * 1024 * 1024
        const val DEFAULT_MAX_CONCURRENT_DECODES: Int = 2
    }
}
