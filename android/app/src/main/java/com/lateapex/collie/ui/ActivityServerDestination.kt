package com.lateapex.collie.ui

import android.content.Intent
import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.lateapex.collie.AppContainer
import com.lateapex.collie.data.CollieRepository
import com.lateapex.collie.data.ScopedImageLoader
import com.lateapex.collie.auth.ProxySignInCoordinator

/** One independent screen lane, retained over configuration change, never serialized as authority. */
internal class ActivityServerDestination private constructor(
    private val container: AppContainer,
    intent: Intent,
) : ViewModel() {
    private var cleared = false
    private var transactionRetainers = 0
    private val resolved: ServerDestinationResolution.Resolved?
    val target: NavigationTarget? get() = resolved?.destination?.target
    val serverId get() = resolved?.destination?.serverId
    val credentialIncarnation get() = resolved?.destination?.currentCredentialIncarnation
    val displayName: String? get() = serverId?.let { container.serverRegistry.find(it)?.savedServer?.friendlyName }
    val normalizedEndpoint: String? get() = resolved?.context?.connection?.origin?.value
    val ownerDisplayName: String? get() = displayName?.let { name -> normalizedEndpoint?.let { "$name · $it" } ?: name }
    val dashboardReturn get() = resolved?.destination?.dashboardReturn

    init {
        val address = (runCatching { ServerNavigationEnvelope.fromIntent(intent) }.getOrNull() as? NavigationDecodeResult.Valid)?.envelope
        resolved = if (container.serverOwnedEntryPointsEnabled && address != null)
            runCatching { container.serverDestinationResolver.resolve(address.toBundle()) }
                .getOrNull() as? ServerDestinationResolution.Resolved else null
        // Freeze the original resolved incarnation while retaining recovery mode and every
        // inert address field. A fresh address is not a successor-following existing task.
        resolved?.destination?.let { owner ->
            address?.copy(expectedCredentialIncarnation = owner.currentCredentialIncarnation)?.putOn(intent)
        }
    }

    val hasLane: Boolean get() = resolved != null
    val available: Boolean get() = resolved?.lane?.repository?.readContext() != null
    val repository: CollieRepository get() = checkNotNull(resolved).lane.repository
    val imageLoader: ScopedImageLoader get() = checkNotNull(checkNotNull(resolved).lane.imageLoader)
    val proxyCoordinator: ProxySignInCoordinator get() = checkNotNull(checkNotNull(resolved).lane.proxyCoordinator)

    /** Every child retains the exact original saved incarnation, including ordinary addresses. */
    fun putOn(intent: Intent, target: NavigationTarget): Intent {
        val owner = checkNotNull(resolved).destination
        return ServerNavigationEnvelope(owner.serverId, target, owner.currentCredentialIncarnation,
            dashboardReturn = owner.dashboardReturn).putOn(intent)
    }

    fun showUnavailable(activity: AppCompatActivity) {
        activity.setSafeContentView(TextView(activity).apply {
            setText(com.lateapex.collie.R.string.server_destination_unavailable)
            setPadding(24, 24, 24, 24)
            accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
        })
    }

    /** A pending browser transaction owns this exact lane independently of its presenting screen. */
    @Synchronized fun retainTransaction(): AutoCloseable {
        check(!cleared)
        transactionRetainers++
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        return AutoCloseable {
            if (released.compareAndSet(false, true)) {
                val close = synchronized(this) { transactionRetainers--; cleared && transactionRetainers == 0 }
                if (close) dispose()
            }
        }
    }

    override fun onCleared() {
        val close = synchronized(this) { cleared = true; transactionRetainers == 0 }
        if (close) dispose()
    }

    private fun dispose() {
        resolved?.let { container.serverRuntimeManager.dispose(it.lane) }
    }

    companion object {
        fun retain(activity: AppCompatActivity, container: AppContainer): ActivityServerDestination =
            ViewModelProvider(activity, object : ViewModelProvider.Factory {
                override fun <T : ViewModel> create(modelClass: Class<T>): T = checkNotNull(modelClass.cast(
                    ActivityServerDestination(container, activity.intent)))
            })[ActivityServerDestination::class.java]
    }
}
