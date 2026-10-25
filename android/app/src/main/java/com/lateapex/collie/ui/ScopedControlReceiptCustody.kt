package com.lateapex.collie.ui

import android.os.Bundle
import com.lateapex.collie.data.*
import kotlinx.serialization.json.Json
import com.lateapex.collie.network.ApiFailure
import com.lateapex.collie.network.FailureSource
import com.lateapex.collie.network.FailureFactor
import com.lateapex.collie.network.mutationOutcomeUnknown

/** One screen's immutable owner. Saved state selects a durable receipt; it never restores an
 * actor. Unavailable/cross-target pending custody blocks fresh mutations and receipt borrowing. */
internal class ScopedControlReceiptCustody(
    private val store: ScopedControlReceiptStore,
    private val original: ScopedReadContext,
    kind: String,
    private val json: Json,
    private val statePrefix: String,
    saved: Bundle?,
    legacyRequiredKey: String,
    legacyRequestKey: String? = null,
) {
    val owner = ScopedControlReceiptOwner.from(original, kind)
    var pending: ScopedControlReceipt? = null
        private set
    var blocked = true
        private set
    var refusedRestoration = false
        private set

    init {
        reload()
        val restoredId = saved?.getString("$statePrefix.request") ?: legacyRequestKey?.let { saved?.getString(it) }
        val restoredRequired = saved?.getBoolean("$statePrefix.required") == true || saved?.getBoolean(legacyRequiredKey) == true
        if (restoredId != null || restoredRequired) {
            val encodedOwner = saved?.getString("$statePrefix.owner")
            val restoredOwner = encodedOwner?.takeIf { it.length <= 8192 }?.let {
                runCatching { json.decodeFromString(ScopedControlReceiptOwner.serializer(), it) }.getOrNull()
            }
            refusedRestoration = restoredOwner == null || restoredOwner != owner || pending?.requestId != restoredId || pending?.owner != restoredOwner
        }
    }

    fun reload() {
        val captured = owner
        when (val read = captured?.let(store::pending)) {
            is ScopedControlReceiptRead.Available -> {
                pending = read.rows.singleOrNull { it.owner == captured }
                blocked = read.rows.isNotEmpty()
            }
            else -> { pending = null; blocked = true }
        }
    }

    fun reserve(repository: CollieRepository, requestId: String, wireBody: ByteArray): ScopedControlReceipt? {
        val captured = owner ?: return null
        val proposed = ScopedControlReceipt(captured, original.custodyVersion, requestId, ScopedControlReceiptStore.bodySha256(wireBody))
        val result = store.reserve(repository, original, proposed)
        reload()
        return proposed.takeIf { result == ScopedControlReceiptReservation.Reserved }
    }

    fun acknowledge(repository: CollieRepository, expected: ScopedControlReceipt): Boolean {
        if (pending?.requestId != expected.requestId || expected.owner != owner) return false
        val acknowledged = store.acknowledgeTerminal(repository, original, expected)
        reload()
        return acknowledged
    }

    fun markUnknown() { pending?.let(store::markUnknown); reload() }

    suspend fun <T> dispatch(action: suspend () -> com.lateapex.collie.network.ApiResult<T>): com.lateapex.collie.network.ApiResult<T> = try {
        action()
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        markUnknown(); throw cancelled
    } catch (_: Exception) {
        markUnknown()
        com.lateapex.collie.network.ApiResult.Failure(ApiFailure.Protocol("The original control request outcome could not be confirmed"))
    }

    fun save(out: Bundle) {
        out.remove("$statePrefix.request"); out.remove("$statePrefix.owner")
        out.putBoolean("$statePrefix.required", blocked)
        pending?.let { original ->
            out.putString("$statePrefix.request", original.requestId)
            out.putString("$statePrefix.owner", json.encodeToString(ScopedControlReceiptOwner.serializer(), original.owner))
        }
    }
}

/** A gateway/unknown 4xx cannot prove that an original control write had no effect. */
internal fun ApiFailure.definiteScopedControlRefusal(): Boolean = this is ApiFailure.Http && source == FailureSource.COLLIE &&
    factor in setOf(FailureFactor.OPERATION, FailureFactor.CAPABILITY, FailureFactor.DEVICE, FailureFactor.IDENTITY,
        FailureFactor.PAIRING, FailureFactor.SCOPE) && status in 400..499 && !mutationOutcomeUnknown()
