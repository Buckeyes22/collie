package com.lateapex.collie.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Handler
import android.os.Looper
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.ImageBlob
import com.lateapex.collie.network.FilesTarget
import com.lateapex.collie.network.RelativeFilePath
import java.net.URI
import java.nio.ByteBuffer
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

sealed interface ScopedImageResult {
    data class Ready(val lease: ScopedImageLease) : ScopedImageResult
    data class Refused(val message: String) : ScopedImageResult
    data object Unsupported : ScopedImageResult
}

/** A counted reference to a bitmap; close only after clearing every drawable that uses it. */
class ScopedImageLease internal constructor(
    val bitmap: Bitmap,
    private val onClose: () -> Unit,
    private val onRetain: () -> ScopedImageLease?,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    fun retain(): ScopedImageLease? = if (closed.get()) null else onRetain()
    override fun close() { if (closed.compareAndSet(false, true)) onClose() }
}

/** Authenticated, bounded journal image reader. It never resolves agent supplied host names. */
class ScopedImageLoader(
    private val repository: CollieRepository,
    private val maxCacheBytes: Int = 8 * 1024 * 1024,
    private val maxResidentBytes: Int = 24 * 1024 * 1024,
    private val sharedBudget: ScopedImageBudget = ScopedImageBudget(maxResidentBytes.toLong(), maxCacheBytes.toLong()),
) : AutoCloseable {
    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = linkedSetOf<Job>()
    private val jobActors = mutableMapOf<Job, ScopedReadContext>()
    private class ActorListener(val context: ScopedReadContext, val callback: () -> Unit) {
        val notified = AtomicBoolean(false)
        fun notifyRetired() { if (notified.compareAndSet(false, true)) callback() }
    }
    private val actorListeners = CopyOnWriteArrayList<ActorListener>()
    private val retirementListeners = CopyOnWriteArrayList<() -> Unit>()
    private val entries = mutableMapOf<CacheKey, CachedBitmap>()
    private val cache = LinkedHashMap<CacheKey, CachedBitmap>(16, 0.75f, true)
    private var residentBytes = 0
    private var cachedBytes = 0
    private var reservedBytes = 0L
    private var pendingDeliveries = 0
    private var retirementGeneration = 0L
    private val invalidation = repository.onReadContextInvalidated {
        retireOriginalActors()
        retirementListeners.forEach { listener -> runCatching(listener) }
    }
    private val storeObservation = repository.onCommittedConnectionChanged { retireOriginalActors() }
    @Volatile private var closed = false

    init {
        require(maxCacheBytes > 0 && maxResidentBytes >= maxCacheBytes)
        require(sharedBudget.maxResidentBytes >= maxResidentBytes && sharedBudget.maxCacheBytes >= maxCacheBytes)
    }

    fun onRetired(listener: () -> Unit): AutoCloseable {
        retirementListeners += listener
        return AutoCloseable { retirementListeners -= listener }
    }

    /** Only this original actor receives this callback; stale A never clears an active B card. */
    fun onRetired(context: ScopedReadContext?, listener: () -> Unit): AutoCloseable {
        if (context == null) return AutoCloseable { }
        val registration = ActorListener(context, listener)
        actorListeners += registration
        if (closed || repository.isActorRetired(context)) {
            try { registration.notifyRetired() } finally { actorListeners -= registration }
        }
        return AutoCloseable { actorListeners -= registration }
    }

    fun isCurrent(context: ScopedReadContext?): Boolean = !closed && context != null && repository.isCurrent(context)

    internal fun residentBytesForTest(): Long = synchronized(lock) { residentBytes.toLong() + reservedBytes }
    internal fun committedBitmapBytesForTest(): Long = synchronized(lock) { residentBytes.toLong() }
    internal fun pendingDeliveriesForTest(): Int = synchronized(lock) { pendingDeliveries }

    /** Local diagnostics remain useful while the injected budget reports the phone-wide total. */
    internal fun sharedResidentBytesForTest(): Long = sharedBudget.residentAndReservedBytesForTest()

    fun load(
        context: ScopedReadContext?,
        reference: String?,
        viewportWidth: Int,
        viewportHeight: Int,
        callback: (ScopedImageResult) -> Unit,
        expectedMimeType: String? = null,
        fileRequest: FileImageRequest? = null,
    ): AutoCloseable {
        val requestRetirementGeneration = synchronized(lock) { retirementGeneration.takeUnless { closed } }
        if (context == null || (reference == null) == (fileRequest == null) || (reference?.length ?: 0) > MAX_REFERENCE_CHARS || requestRetirementGeneration == null || !repository.isCurrent(context)) {
            callback(ScopedImageResult.Refused("Image reference is unavailable or outside this connection"))
            return AutoCloseable { }
        }
        val width = viewportWidth.coerceAtLeast(1)
        val height = viewportHeight.coerceAtLeast(1)
        val cancelled = AtomicBoolean(false)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var pendingReadyLease: ScopedImageLease? = null
            fun ready(lease: ScopedImageLease) = ScopedImageResult.Ready(lease).also { pendingReadyLease = lease }
            val result = try {
                sharedBudget.withDecodePermit {
                    if (!isGenerationCurrent(requestRetirementGeneration)) throw StaleImage()
                    val parsed = fileRequest?.let { ImageReference.File(it) } ?: parse(reference!!, context) ?: throw RefusedImage()
                    if (!isGenerationCurrent(requestRetirementGeneration) || !repository.isCurrent(context)) throw StaleImage()
                    val declaredMime = expectedMimeType?.substringBefore(';')?.trim()?.lowercase()
                    if (declaredMime != null && declaredMime !in SUPPORTED_MIME) throw UnsupportedImage()
                    val key = CacheKey(context.key, context.navigationGeneration, parsed.key, width, height)
                    var cacheAllowed = parsed !is ImageReference.File || (parsed.request.sourceSize != null && parsed.request.sourceMtimeMs != null)
                    val existing = synchronized(lock) { if (closed || !cacheAllowed) null else cache[key] ?: entries[key] }
                    if (existing != null) {
                        if (declaredMime != null && existing.mime != declaredMime) throw UnsupportedImage()
                        val retained = acquire(key, existing) ?: throw StaleImage()
                        ready(retained)
                    } else {
                        var responseMime: String? = null
                        val bytes = when (parsed) {
                            is ImageReference.Inline -> parsed.bytes
                            is ImageReference.Blob -> when (val response = repository.imageBlob(context, parsed.sha256)) {
                                is ApiResult.Success -> {
                                    responseMime = response.value.contentType
                                    response.value.bytes
                                }
                                is ApiResult.Failure -> if (response.error is com.lateapex.collie.network.ApiFailure.Http && response.error.status == 404) {
                                    throw MissingImage()
                                } else throw ImageUnavailable()
                                is ApiResult.NotModified -> throw ImageUnavailable()
                            }
                            is ImageReference.File -> when (val response = repository.fileImage(context, parsed.request.target, parsed.request.path)) {
                                is ApiResult.Success -> {
                                    responseMime = response.value.contentType
                                    cacheAllowed = cacheAllowed && response.value.size == parsed.request.sourceSize && response.value.mtimeMs == parsed.request.sourceMtimeMs
                                    response.value.bytes
                                }
                                is ApiResult.Failure -> if (response.error is com.lateapex.collie.network.ApiFailure.Http && response.error.status == 404) throw MissingImage() else throw ImageUnavailable()
                                is ApiResult.NotModified -> throw ImageUnavailable()
                            }
                        }
                        val mime = sniff(bytes) ?: throw UnsupportedImage()
                        if ((declaredMime != null && declaredMime != mime) || (responseMime != null && responseMime != mime)) throw UnsupportedImage()
                        val bounds = dimensions(bytes)
                        val sample = sampleSize(bounds.first, bounds.second, width, height)
                        if (!isGenerationCurrent(requestRetirementGeneration) || !repository.isCurrent(context)) throw StaleImage()
                        val reservation = reserveBytes(estimateBytes(bounds.first, bounds.second, sample)) ?: throw MemoryBudgetExceeded()
                        val bitmap = try { decode(bytes, mime, sample) }
                        catch (error: Throwable) { reservation.release(); throw error }
                            ?: run { reservation.release(); throw UnsupportedImage() }
                        try {
                            if (!isGenerationCurrent(requestRetirementGeneration) || !repository.isCurrent(context)) {
                                bitmap.recycle()
                                reservation.release()
                                throw StaleImage()
                            }
                            val committed = try {
                                synchronized(lock) {
                                    if (closed || cancelled.get() || retirementGeneration != requestRetirementGeneration || !repository.isCurrent(context)) {
                                        null
                                    } else if (bitmap.allocationByteCount.toLong() > reservation.bytes) {
                                        null
                                    } else {
                                        val existingAfterDecode = if (cacheAllowed) entries[key] else null
                                        if (existingAfterDecode != null) {
                                            if (existingAfterDecode.retired || existingAfterDecode.mime != mime) null else {
                                                if (existingAfterDecode.cached) {
                                                    cache.remove(key)
                                                    leaveCache(existingAfterDecode)
                                                }
                                                existingAfterDecode.references++
                                                lease(key, existingAfterDecode) to false
                                            }
                                        } else {
                                            // Atomically exchange the conservative reservation for
                                            // actual resident accounting before exposing this bitmap.
                                            val charge = reservation.commitLocked(bitmap.allocationByteCount.toLong())
                                            if (charge == null) null else {
                                                var publishedKey: CacheKey? = null
                                                var publishedEntry: CachedBitmap? = null
                                                var localCounted = false
                                                try {
                                                    val effectiveKey = if (cacheAllowed) key else key.copy(content = "${key.content}:uncached:${java.util.UUID.randomUUID()}")
                                                    val entry = CachedBitmap(bitmap, mime, bitmap.allocationByteCount, references = 1, cacheable = cacheAllowed, actor = context, charge = charge)
                                                    val result = lease(effectiveKey, entry) to true
                                                    publishedKey = effectiveKey
                                                    publishedEntry = entry
                                                    entries[effectiveKey] = entry
                                                    residentBytes += entry.bytes
                                                    localCounted = true
                                                    result
                                                } catch (error: Throwable) {
                                                    if (publishedKey != null && publishedEntry != null && entries.remove(publishedKey, publishedEntry) && localCounted) {
                                                        residentBytes -= publishedEntry.bytes
                                                    }
                                                    // The budget charge follows the allocation: recycle first,
                                                    // then release the token, even on publication failure.
                                                    if (!bitmap.isRecycled) bitmap.recycle()
                                                    charge.close()
                                                    throw error
                                                }
                                            }
                                        }
                                    }
                                }
                            } catch (error: Throwable) {
                                bitmap.recycle()
                                reservation.release()
                                throw error
                            }
                            if (committed == null) {
                                bitmap.recycle()
                                reservation.release()
                                if (!isGenerationCurrent(requestRetirementGeneration) || !repository.isCurrent(context)) throw StaleImage()
                                throw MemoryBudgetExceeded()
                            }
                            if (!committed.second) {
                                // A second concurrent decode found an existing cache entry. Keep
                                // its reservation charged until its duplicate allocation is gone.
                                bitmap.recycle()
                                reservation.release()
                            }
                            ready(committed.first)
                        } finally {
                            reservation.release()
                        }
                    }
                }
            } catch (_: CancellationException) {
                pendingReadyLease?.close()
                return@launch
            }
            catch (_: RefusedImage) { ScopedImageResult.Refused("Image reference is unavailable or outside this connection") }
            catch (_: MissingImage) { ScopedImageResult.Refused("Image is no longer available") }
            catch (_: StaleImage) { ScopedImageResult.Refused("Image access changed; reload the transcript") }
            catch (_: UnsupportedImage) { ScopedImageResult.Unsupported }
            catch (_: MemoryBudgetExceeded) { ScopedImageResult.Refused("Too many journal images are currently open") }
            catch (_: Exception) { ScopedImageResult.Refused("Image could not be loaded") }
            finally { synchronized(lock) { jobs.remove(coroutineContext[Job]); jobActors.remove(coroutineContext[Job]) } }
            synchronized(lock) { pendingDeliveries++ }
            val deliver = Runnable {
                try {
                    val allowed = !cancelled.get() && isGenerationCurrent(requestRetirementGeneration) && repository.isCurrent(context)
                    if (!allowed) (result as? ScopedImageResult.Ready)?.lease?.close()
                    else try { callback(result) }
                    catch (error: Throwable) {
                        (result as? ScopedImageResult.Ready)?.lease?.close()
                        throw error
                    }
                } finally {
                    synchronized(lock) { pendingDeliveries-- }
                }
            }
            if (!main.post(deliver)) {
                synchronized(lock) { pendingDeliveries-- }
                (result as? ScopedImageResult.Ready)?.lease?.close()
            }
        }
        val keep = synchronized(lock) {
            if (closed) false else { jobs += job; jobActors[job] = context; true }
        }
        job.invokeOnCompletion { synchronized(lock) { jobs.remove(job); jobActors.remove(job) } }
        // Cancellation never borrows the image lock; close the registration/publication race.
        if (!keep || repository.isActorRetired(context)) job.cancel()
        job.start()
        return AutoCloseable {
            cancelled.set(true)
            job.cancel()
        }
    }

    /** Files images use this loader's actor checks, byte/pixel caps and bitmap leases. */
    fun loadFile(
        context: ScopedReadContext?,
        target: FilesTarget,
        path: RelativeFilePath,
        sourceSize: Long?,
        sourceMtimeMs: Double?,
        viewportWidth: Int,
        viewportHeight: Int,
        callback: (ScopedImageResult) -> Unit,
        expectedMimeType: String? = null,
    ): AutoCloseable = load(context, null, viewportWidth, viewportHeight, callback, expectedMimeType,
        FileImageRequest(target, path, sourceSize, sourceMtimeMs))

    data class FileImageRequest(
        val target: FilesTarget,
        val path: RelativeFilePath,
        val sourceSize: Long?,
        val sourceMtimeMs: Double?,
    )

    /** Mark retired entries before callbacks; clear drawables before their final lease can recycle.
     * Snapshot and actor checks, cancellation and Main ACKs never hold the image/store/admission lock. */
    private fun retireOriginalActors(all: Boolean = false) {
        val actors = synchronized(lock) { entries.values.map { it.actor } + jobActors.values.toList() } +
            actorListeners.map { it.context }
        val retired = actors.filter { all || repository.isActorRetired(it) }.toSet()
        val work = synchronized(lock) {
            entries.forEach { (key, entry) ->
                if (entry.actor in retired) {
                    entry.retired = true
                    if (entry.cached) {
                        cache.remove(key)
                        leaveCache(entry)
                    }
                }
            }
            jobActors.filterValues { it in retired }.keys.toList()
        }
        work.forEach(Job::cancel)
        actorListeners.filter { it.context in retired }.forEach { registration ->
            try { registration.notifyRetired() } catch (_: Exception) { }
            finally { actorListeners -= registration }
        }
        synchronized(lock) {
            entries.toList().forEach { (key, entry) ->
                if (entry.retired && entry.references == 0) removeEntry(key, entry)
            }
        }
    }

    /** Explicit loader lifecycle teardown remains global; connection retirement is actor-specific. */
    fun retire() {
        synchronized(lock) { retirementGeneration++ }
        retireOriginalActors(all = true)
        retirementListeners.forEach { listener -> runCatching(listener) }
    }

    override fun close() {
        synchronized(lock) { closed = true }
        storeObservation.close()
        retire()
        invalidation.close()
        scope.coroutineContext[Job]?.cancel()
    }

    private fun parse(raw: String, context: ScopedReadContext): ImageReference? {
        val data = DATA_URI.matchEntire(raw)
        if (data == null) {
            val declaredDataMime = DATA_IMAGE_MIME.find(raw)?.groupValues?.getOrNull(1)?.lowercase()
            if (declaredDataMime != null && declaredDataMime !in SUPPORTED_MIME) throw UnsupportedImage()
        }
        if (data != null) {
            val mime = data.groupValues[1].lowercase()
            val encoded = data.groupValues[2]
            if (encoded.length > MAX_BASE64_CHARS || encoded.length % 4 != 0) return null
            val decoded = try { android.util.Base64.decode(encoded, android.util.Base64.NO_WRAP) } catch (_: IllegalArgumentException) { return null }
            if (decoded.isEmpty() || decoded.size > ImageBlob.MAX_BYTES || sniff(decoded) != mime) return null
            return ImageReference.Inline("data:$mime:${sha256(decoded)}", decoded)
        }
        val uri = try { URI(raw) } catch (_: Exception) { return null }
        if (uri.isAbsolute || uri.rawAuthority != null || uri.rawFragment != null || uri.rawUserInfo != null) return null
        val path = uri.rawPath ?: return null
        val match = BLOB_PATH.matchEntire(path) ?: return null
        val query = uri.rawQuery
        if (query != null) {
            val values = query.split('&').map { item ->
                val pair = item.split('=', limit = 2)
                if (pair.size != 2) return null
                if (pair[0] !in setOf("host", "session") || '+' in pair[1]) return null
                try { pair[0] to java.net.URLDecoder.decode(pair[1], "UTF-8") } catch (_: Exception) { return null }
            }
            if (values.map { it.first }.toSet().size != values.size || values.any { it.first !in setOf("host", "session") }) return null
            val expected = listOfNotNull(context?.key?.host?.let { "host" to it }, context?.key?.session?.let { "session" to it }).toMap()
            if (values.toMap() != expected) return null
        }
        return ImageReference.Blob(match.groupValues[1].lowercase())
    }

    private fun dimensions(bytes: ByteArray): Pair<Int, Int> {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outWidth.toLong() * bounds.outHeight > MAX_PIXELS) throw UnsupportedImage()
        return bounds.outWidth to bounds.outHeight
    }

    private fun decode(bytes: ByteArray, mime: String, sample: Int): Bitmap? {
        val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            if (info.size.width.toLong() * info.size.height > MAX_PIXELS) throw UnsupportedImage()
            if (info.mimeType.lowercase() != mime) throw UnsupportedImage()
            decoder.setTargetSampleSize(sample)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }

    private fun sampleSize(sourceWidth: Int, sourceHeight: Int, targetWidth: Int, targetHeight: Int): Int {
        val ratio = maxOf(sourceWidth / targetWidth.coerceAtLeast(1), sourceHeight / targetHeight.coerceAtLeast(1)).coerceAtLeast(1)
        return Integer.highestOneBit(ratio)
    }

    private fun estimateBytes(sourceWidth: Int, sourceHeight: Int, sample: Int): Long {
        val width = (sourceWidth.toLong() + sample - 1) / sample
        val height = (sourceHeight.toLong() + sample - 1) / sample
        // ImageDecoder may keep the embedded wide-gamut color space as RGBA_F16 (8 bytes/pixel).
        // Reserve against that upper bound before allocation; actual allocationByteCount is
        // still checked and charged after decode.
        val rowBytes = ((width * MAX_BYTES_PER_PIXEL + ROW_ALIGNMENT_BYTES - 1) / ROW_ALIGNMENT_BYTES) * ROW_ALIGNMENT_BYTES
        return rowBytes * height
    }

    private fun reserveBytes(bytes: Long): LocalReservation? = synchronized(lock) {
        if (closed || bytes <= 0 || bytes > maxResidentBytes.toLong()) return@synchronized null
        var admitted: LocalReservation? = null
        while (admitted == null) {
            val localAtCapacity = residentBytes.toLong() + reservedBytes + bytes > maxResidentBytes
            val reservation = if (localAtCapacity) null else sharedBudget.reserve(bytes)
            if (reservation != null) {
                reservedBytes += bytes
                admitted = LocalReservation(bytes, reservation)
                continue
            }
            // A local zero-reference bitmap can be dropped to make room under the aggregate cap.
            // Another loader's cache stays untouched; no cross-owner callback or eviction is needed.
            val victim = cache.entries.firstOrNull { it.value.references == 0 } ?: return@synchronized null
            cache.remove(victim.key)
            leaveCache(victim.value)
            removeEntry(victim.key, victim.value)
        }
        admitted
    }

    private inner class LocalReservation(
        val bytes: Long,
        private val budgetReservation: ScopedImageBudget.Reservation,
    ) {
        private var held = true

        fun release() = synchronized(lock) { releaseLocked() }

        fun releaseLocked() {
            if (held) {
                held = false
                reservedBytes -= bytes
                budgetReservation.close()
            }
        }

        /** Caller holds the loader lock, preserving the loader → budget lock order. */
        fun commitLocked(actualBytes: Long): ScopedImageBudget.ResidentCharge? {
            if (!held) return null
            val charge = budgetReservation.commit(actualBytes)
            held = false
            reservedBytes -= bytes
            return charge
        }
    }

    private fun isGenerationCurrent(expected: Long): Boolean = synchronized(lock) {
        !closed && retirementGeneration == expected
    }

    private fun leaveCache(entry: CachedBitmap) {
        if (entry.cached) {
            entry.cached = false
            cachedBytes -= entry.bytes
            entry.cacheAdmission?.close()
            entry.cacheAdmission = null
        }
    }

    /** Make local LRU room before requesting aggregate admission, as the legacy cache did. */
    private fun makeLocalCacheRoom(incomingBytes: Int) {
        while (cachedBytes.toLong() + incomingBytes > maxCacheBytes && cache.isNotEmpty()) {
            val eldest = cache.entries.first()
            cache.remove(eldest.key)
            leaveCache(eldest.value)
            if (eldest.value.references == 0) removeEntry(eldest.key, eldest.value)
        }
    }

    private fun removeEntry(key: CacheKey, entry: CachedBitmap) {
        if (entries.remove(key, entry)) {
            check(entry.references == 0) { "cannot remove a bitmap while a view lease is active" }
            residentBytes -= entry.bytes
            if (!entry.bitmap.isRecycled) entry.bitmap.recycle()
            check(entry.bitmap.isRecycled) { "bitmap must be recycled before releasing its resident charge" }
            entry.charge.close()
        }
        if (entry.cached) {
            cache.remove(key)
            leaveCache(entry)
        }
    }

    private fun lease(key: CacheKey, entry: CachedBitmap): ScopedImageLease = ScopedImageLease(
        bitmap = entry.bitmap,
        onClose = { release(key, entry) },
        onRetain = { retain(key, entry) },
    )

    private fun acquire(key: CacheKey, entry: CachedBitmap): ScopedImageLease? = synchronized(lock) {
        if (closed || entry.retired || entries[key] !== entry) return@synchronized null
        if (entry.cached) {
            cache.remove(key)
            leaveCache(entry)
        }
        entry.references++
        lease(key, entry)
    }

    private fun retain(key: CacheKey, entry: CachedBitmap): ScopedImageLease? = synchronized(lock) {
        if (closed || entry.retired || entries[key] !== entry) return@synchronized null
        entry.references++
        lease(key, entry)
    }

    private fun release(key: CacheKey, entry: CachedBitmap) = synchronized(lock) {
        if (entries[key] !== entry) return@synchronized
        if (entry.references > 0) entry.references--
        if (entry.references == 0 && !entry.cached) {
            if (!entry.retired && entry.cacheable && entry.bytes <= maxCacheBytes) {
                makeLocalCacheRoom(entry.bytes)
                val admission = sharedBudget.tryAdmitCache(entry.bytes.toLong())
                if (admission != null) {
                    entry.cacheAdmission = admission
                    entry.cached = true
                    cache[key] = entry
                    cachedBytes += entry.bytes
                } else {
                    removeEntry(key, entry)
                }
            } else removeEntry(key, entry)
        }
    }

    private fun sniff(bytes: ByteArray): String? = when {
        bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(PNG) -> "image/png"
        bytes.size >= 3 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte() -> "image/jpeg"
        bytes.size >= 6 && String(bytes, 0, 6, Charsets.US_ASCII) in setOf("GIF87a", "GIF89a") -> "image/gif"
        bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" && String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP" -> "image/webp"
        bytes.size >= 16 && String(bytes, 4, 4, Charsets.US_ASCII) == "ftyp" &&
            (String(bytes, 8, 4, Charsets.US_ASCII) in setOf("avif", "avis") ||
                (12 until bytes.size.coerceAtMost(64) step 4).any { String(bytes, it, 4, Charsets.US_ASCII) in setOf("avif", "avis") }) -> "image/avif"
        else -> null
    }

    private fun sha256(bytes: ByteArray): String = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private sealed interface ImageReference {
        val key: String
        data class Blob(val sha256: String) : ImageReference { override val key get() = "blob:$sha256" }
        data class Inline(override val key: String, val bytes: ByteArray) : ImageReference
        data class File(val request: FileImageRequest) : ImageReference {
            override val key get() = "file:${if (request.target is FilesTarget.Pane) "pane" else "workspace"}:${request.target.id}:${request.path.value}:${request.sourceSize}:${request.sourceMtimeMs}"
        }
    }
    private data class CacheKey(val actor: ScopedRequestKey, val navigationGeneration: Long, val content: String, val width: Int, val height: Int)
    private class CachedBitmap(
        val bitmap: Bitmap,
        val mime: String,
        val bytes: Int,
        var references: Int,
        var cached: Boolean = false,
        var retired: Boolean = false,
        val cacheable: Boolean = true,
        val actor: ScopedReadContext,
        val charge: ScopedImageBudget.ResidentCharge,
        var cacheAdmission: ScopedImageBudget.CacheAdmission? = null,
    )
    private class MissingImage : Exception()
    private class ImageUnavailable : Exception()
    private class StaleImage : Exception()
    private class UnsupportedImage : Exception()
    private class MemoryBudgetExceeded : Exception()
    private class RefusedImage : Exception()

    companion object {
        private const val MAX_PIXELS = 16_000_000L
        private const val MAX_BYTES_PER_PIXEL = 8L
        private const val ROW_ALIGNMENT_BYTES = 64L
        private const val MAX_REFERENCE_CHARS = 14 * 1024 * 1024
        private const val MAX_BASE64_CHARS = ((ImageBlob.MAX_BYTES + 2) / 3) * 4
        private val SUPPORTED_MIME = setOf("image/png", "image/jpeg", "image/gif", "image/webp", "image/avif")
        private val BLOB_PATH = Regex("/api/blobs/([0-9a-fA-F]{64})")
        private val DATA_URI = Regex("data:(image/(?:png|jpeg|gif|webp));base64,([A-Za-z0-9+/]*={0,2})", RegexOption.IGNORE_CASE)
        private val DATA_IMAGE_MIME = Regex("^data:(image/[^;,]+);base64,", RegexOption.IGNORE_CASE)
        private val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
    }
}
