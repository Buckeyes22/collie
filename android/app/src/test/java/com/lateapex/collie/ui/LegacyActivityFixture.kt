package com.lateapex.collie.ui

import com.lateapex.collie.CollieApplication
import com.lateapex.collie.LegacyCompatibilityTestApplication
import com.lateapex.collie.data.CollieRepository
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.network.ApiFailure
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.CollieApi
import java.lang.reflect.Proxy

/**
 * Historical class name retained so existing UI tests can migrate incrementally. It now creates
 * one real committed saved owner and adds a first-creation address envelope for raw test Intents.
 * All server-owned Activities still resolve their repository, stores and actor through production.
 */
internal class LegacyActivityFixture(private val app: CollieApplication) : AutoCloseable {
    private var capturedOwner: SavedFixtureOwner? = null
    val owner: SavedFixtureOwner
        get() = checkNotNull(capturedOwner ?: LegacyFixtureDependencies.currentOwner(app.container)) {
            "A fixture owner is captured only after an explicit repository or first render Activity"
        }
    val repository: CollieRepository
        get() = checkNotNull(LegacyFixtureDependencies.repository(app.container, owner)) {
            "The exact saved fixture owner has no published destination repository"
        }

    private val unavailableApi = CollieApi::class.java.cast(Proxy.newProxyInstance(
        CollieApi::class.java.classLoader, arrayOf(CollieApi::class.java),
    ) { proxy, method, args ->
        when (method.name) {
            "toString" -> "UnavailableSavedOwnerUiFixtureApi"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.firstOrNull()
            else -> ApiResult.Failure(ApiFailure.Network("Controlled fixture has no response"))
        }
    })

    init {
        require(app is LegacyCompatibilityTestApplication) {
            "Saved UI fixture adapter is available only in LegacyCompatibilityTestApplication"
        }
        require(app.container.serverOwnedEntryPointsEnabled) { "Test application must finish real startup migration" }
        val renderConnection = Connection(
            CollieOrigin("https://render-${java.util.UUID.randomUUID()}.fixture.invalid/"),
            "Render fixture", "controlled-render-only-token",
        )
        LegacyFixtureDependencies.configureRenderFixture(app.container, renderConnection, unavailableApi)
        LegacyFixtureDependencies.arm(app.container)
    }

    /** The repository contributes only an explicit fixture connection and response provider. */
    fun installRepository(repository: CollieRepository): SavedFixtureOwner {
        val connection = repository.connection.value
            ?: throw IllegalArgumentException("A UI response fixture must supply its intended paired connection")
        val api = fixtureApi(repository)
        val existing = capturedOwner ?: LegacyFixtureDependencies.currentOwner(app.container)
        val captured = if (existing == null) LegacyFixtureDependencies.captureOwner(app.container, connection, api)
            else {
                check(existing.connection === connection) { "A fixture cannot retarget to a different saved owner" }
                existing
            }
        check(captured.connection === connection) { "A fixture cannot retarget to a different saved owner" }
        LegacyFixtureDependencies.installResponseProvider(app.container, captured, api)
        LegacyFixtureDependencies.arm(app.container)
        capturedOwner = captured
        return captured
    }

    fun intent(target: NavigationTarget) = owner.envelope(target)

    override fun close() = LegacyFixtureDependencies.close(app.container)

    private fun fixtureApi(repository: CollieRepository): CollieApi {
        val field = CollieRepository::class.java.getDeclaredField("api").apply { isAccessible = true }
        return CollieApi::class.java.cast(field.get(repository))
    }
}
