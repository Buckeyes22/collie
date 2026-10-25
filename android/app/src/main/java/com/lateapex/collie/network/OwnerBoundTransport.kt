package com.lateapex.collie.network

import com.lateapex.collie.auth.ProxySignInCoordinator
import com.lateapex.collie.data.AuthorityRetirement
import com.lateapex.collie.data.LaneOwner
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.data.ServerConnectionStore
import com.lateapex.collie.domain.Connection
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient

/** Immutable runtime binding shared by its API client and proxy coordinator. */
internal class OwnerBoundTransportBinding internal constructor(
    val owner: LaneOwner,
    private val connection: Connection,
    private val projection: ServerConnectionStore,
    private val actorProvider: () -> ScopedReadContext?,
    private val actorValidator: (ScopedReadContext) -> Boolean,
) {
    init {
        require(projection.serverId == owner.serverId)
        require(projection.normalizedBaseUrl == connection.origin)
        require(currentConnection() === connection) { "Owner projection does not match the captured connection" }
    }

    /** Exact committed projection lookup. It never reads the dashboard's selected connection. */
    fun currentConnection(): Connection? = runCatching {
        val committed = projection.captureServerCommitted()
        connection.takeIf {
            committed.serverId == owner.serverId &&
                committed.credentialIncarnationId == owner.credentialIncarnation &&
                committed.connection === connection
        }
    }.getOrNull()

    fun isCurrent(actor: ScopedReadContext): Boolean =
        actor.connection === connection &&
            actor.publicationLease()?.owner == owner &&
            currentConnection() === connection &&
            actorValidator(actor)

    fun currentActor(): ScopedReadContext? = actorProvider()?.takeIf(::isCurrent)

    internal fun accepts(event: AuthorityRetirement): Boolean =
        event.custodyVersion?.connectionIncarnation == owner.credentialIncarnation
}

/** Derives an owner-scoped API/proxy client while retaining the shared OkHttp resources. */
internal class OwnerBoundTransport private constructor(
    val binding: OwnerBoundTransportBinding,
    private val interceptor: ProxyIdentityInterceptor,
    val httpClient: OkHttpClient,
    val api: CollieApi,
) {
    /** An event can cancel only calls tagged with this transport's captured saved owner. */
    fun retire(event: AuthorityRetirement) {
        if (binding.accepts(event)) interceptor.retire(event, binding.owner)
    }

    fun interface CoordinatorFactory {
        fun create(binding: OwnerBoundTransportBinding): ProxySignInCoordinator
    }

    companion object {
        fun create(
            owner: LaneOwner,
            connection: Connection,
            projection: ServerConnectionStore,
            actorProvider: () -> ScopedReadContext?,
            actorValidator: (ScopedReadContext) -> Boolean,
            sharedClient: OkHttpClient,
            json: Json,
            coordinatorFactory: CoordinatorFactory,
        ): OwnerBoundTransport {
            val binding = OwnerBoundTransportBinding(owner, connection, projection, actorProvider, actorValidator)
            // Construct the coordinator from the same immutable owner/projection policy used by
            // the interceptor. This prevents a picker callback from being an authority source.
            val coordinator = coordinatorFactory.create(binding)
            val interceptor = ProxyIdentityInterceptor(
                coordinator,
                binding::currentConnection,
                binding::isCurrent,
                requireScopedActor = true,
            )
            val client = sharedClient.newBuilder()
                .addInterceptor(interceptor)
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
            return OwnerBoundTransport(binding, interceptor, client, CollieApiClient(client, json, binding::isCurrent))
        }
    }
}
