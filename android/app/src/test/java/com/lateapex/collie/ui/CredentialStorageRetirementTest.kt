package com.lateapex.collie.ui

import android.content.Context
import android.content.SharedPreferences
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.AppContainer
import com.lateapex.collie.R
import com.lateapex.collie.data.AuthorityInvalidation
import com.lateapex.collie.data.CipherEnvelope
import com.lateapex.collie.data.CollieRepository
import com.lateapex.collie.data.ConnectionStore
import com.lateapex.collie.data.CredentialRetirementFailure
import com.lateapex.collie.data.EncryptedConnectionStore
import com.lateapex.collie.data.SecretCipher
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.atomic.AtomicInteger

class CredentialStorageRetirementFixtureApplication : com.lateapex.collie.LegacyCompatibilityTestApplication() {
    private val faultCipher = CredentialRetirementFaultCipher()
    private val failRegistryCommit = AtomicBoolean(false)
    private var wrappedRegistryPreferences: SharedPreferences? = null
    private val noEgressClient = OkHttpClient.Builder().addInterceptor {
        throw IOException("Credential retirement response fixture must not open the network")
    }.build()

    override fun createContainer(): AppContainer = AppContainer(this, faultCipher, noEgressClient)

    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        val delegate = super.getSharedPreferences(name, mode)
        if (name != com.lateapex.collie.data.EncryptedServerRegistryStore.PREFERENCES) return delegate
        return wrappedRegistryPreferences ?: synchronized(this) {
            wrappedRegistryPreferences ?: CommitFailurePreferences(delegate, failRegistryCommit).also {
                wrappedRegistryPreferences = it
            }
        }
    }

    internal fun failNextRegistryEncryption() = faultCipher.failNextEncrypt.set(true)
    internal fun failNextRegistryCommit() = failRegistryCommit.set(true)
}

private class CredentialRetirementFaultCipher : SecretCipher {
    private val delegate = com.lateapex.collie.data.AgentFixtureCipher()
    val failNextEncrypt = AtomicBoolean(false)
    override fun encrypt(plaintext: ByteArray): CipherEnvelope {
        if (failNextEncrypt.compareAndSet(true, false)) throw IllegalStateException("fixture registry cipher unavailable")
        return delegate.encrypt(plaintext)
    }
    override fun decrypt(envelope: CipherEnvelope): ByteArray = delegate.decrypt(envelope)
}

private class CommitFailurePreferences(
    private val delegate: SharedPreferences,
    private val failNextCommit: AtomicBoolean,
) : SharedPreferences by delegate {
    override fun edit(): SharedPreferences.Editor = CommitFailureEditor(delegate.edit(), failNextCommit)
}

private class CommitFailureEditor(
    private val delegate: SharedPreferences.Editor,
    private val failNextCommit: AtomicBoolean,
) : SharedPreferences.Editor {
    override fun putString(key: String?, value: String?) = chain { putString(key, value) }
    override fun putStringSet(key: String?, values: MutableSet<String>?) = chain { putStringSet(key, values) }
    override fun putInt(key: String?, value: Int) = chain { putInt(key, value) }
    override fun putLong(key: String?, value: Long) = chain { putLong(key, value) }
    override fun putFloat(key: String?, value: Float) = chain { putFloat(key, value) }
    override fun putBoolean(key: String?, value: Boolean) = chain { putBoolean(key, value) }
    override fun remove(key: String?) = chain { remove(key) }
    override fun clear() = chain { clear() }
    override fun apply() = delegate.apply()
    override fun commit(): Boolean = if (failNextCommit.compareAndSet(true, false)) false else delegate.commit()
    private inline fun chain(action: SharedPreferences.Editor.() -> SharedPreferences.Editor): SharedPreferences.Editor {
        delegate.action()
        return this
    }
}

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = CredentialStorageRetirementFixtureApplication::class)
class CredentialStorageRetirementTest {
    private lateinit var legacyActivityFixture: LegacyActivityFixture
    @org.junit.Before fun installLegacyActivityDestinationFixture() {
        legacyActivityFixture = LegacyActivityFixture(androidx.test.core.app.ApplicationProvider.getApplicationContext<com.lateapex.collie.CollieApplication>())
    }
    @org.junit.After fun releaseLegacyActivityDestinationFixture() { legacyActivityFixture.close() }

    private val app = ApplicationProvider.getApplicationContext<CollieApplication>()
    private val address = PaneAddress(Scope(), "w1:p1")

    @Test
    fun actualCipherAndCommitFailuresRetireViewsAndFreezeRetainedCurrentCredentials() {
        for (fault in listOf("cipher", "commit")) {
            if (fault == "commit") {
                legacyActivityFixture.close()
                legacyActivityFixture = LegacyActivityFixture(app)
            }
            val f = Fixture()
            val owner = install(f.repository)
            val intent = AgentIdentityActivity.intent(app, address)
            owner.envelope(NavigationTarget(NavigationTargetKind.AGENT, address.scope, subjectId = address.paneId)).putOn(intent)
            val controller = Robolectric.buildActivity(AgentIdentityActivity::class.java,
                intent).create().start().resume().visible()
            val repository = LegacyFixtureDependencies.activityBoundRepository(app.container, owner, controller.get())
            val acknowledgements = AtomicInteger()
            val registration = repository.onAuthorityInvalidated { acknowledgements.incrementAndGet() }
            try {
                val activity = controller.get()
                shadowOf(activity.mainLooper).idle()
                assertTrue(text(activity.window.decorView).contains("private-current"))
                assertTrue(runBlocking { repository.snapshot() } is ApiResult.Success)
                assertTrue(repository.writesAllowed())
                if (fault == "cipher") (app as CredentialStorageRetirementFixtureApplication).failNextRegistryEncryption()
                else (app as CredentialStorageRetirementFixtureApplication).failNextRegistryCommit()
                f.refusal = true
                assertTrue(runBlocking { repository.config() } is ApiResult.Failure)
                shadowOf(activity.mainLooper).idle()
                assertEquals(1, acknowledgements.get())
                assertFalse(text(activity.window.decorView).contains("private-current"))
                assertTrue(text(activity.window.decorView).contains(activity.getString(R.string.pairing_storage_retained)))
                assertEquals(CredentialRetirementFailure.PERSISTENCE_FAILED, repository.credentialRetirementFailure)
                assertSame("failed registry retirement retains the exact original saved credential", f.old,
                    app.container.serverRegistry.find(owner.serverId)?.activeConnection)
                assertFalse(repository.writesAllowed())
                assertFalse(repository.readSource.value is ReadSourceState.Live)
                assertNull(repository.readContext())
                assertTrue(runBlocking { repository.keys(address, listOf("Enter")) } is ApiResult.Failure)
                f.fault = null
                assertEquals(f.old.token, app.container.serverRegistry.find(owner.serverId)?.activeConnection?.token)
                assertTrue("a new optimistic snapshot cannot resurrect a known retired credential", runBlocking { repository.snapshot() } is ApiResult.Failure)
                assertEquals(0, f.posts.get())
            } finally {
                registration.close()
                controller.destroy()
            }
        }
    }

    @Test
    fun retirementCallbackCommittedSuccessorIsNotOverwrittenAndFreshActivityWorks() {
        val f = Fixture()
        val owner = install(f.repository)
        val intent = AgentIdentityActivity.intent(app, address)
        owner.envelope(NavigationTarget(NavigationTargetKind.AGENT, address.scope, subjectId = address.paneId)).putOn(intent)
        val controller = Robolectric.buildActivity(AgentIdentityActivity::class.java,
            intent).create().start().resume().visible()
        val repository = LegacyFixtureDependencies.activityBoundRepository(app.container, owner, controller.get())
        val replacement = Connection(f.old.origin, "phone", "replacement-fixture-token")
        val replacementResult = java.util.concurrent.atomic.AtomicReference<com.lateapex.collie.data.SavedCredentialReplacementResult?>()
        val callbacks = AtomicInteger()
        var successorOwner: SavedFixtureOwner? = null
        var successorController: org.robolectric.android.controller.ActivityController<AgentIdentityActivity>? = null
        val registration = repository.onReadContextInvalidated { reason ->
            if (reason == AuthorityInvalidation.PAIRING_RETIRED) {
                replacementResult.set(owner.replaceCredentialAfterPairingDemotion(replacement))
                callbacks.incrementAndGet()
            }
        }
        try {
            val activity = controller.get()
            shadowOf(activity.mainLooper).idle()
            assertTrue(text(activity.window.decorView).contains("private-current"))
            assertTrue(runBlocking { repository.snapshot() } is ApiResult.Success)
            f.refusal = true
            assertTrue(runBlocking { repository.config() } is ApiResult.Failure)
            assertEquals(1, callbacks.get())
            val committedSuccessor = requireNotNull(replacementResult.get())
            assertTrue(committedSuccessor.mutation is com.lateapex.collie.data.RegistryMutationResult.Committed)
            assertSame(replacement, app.container.serverRegistry.find(owner.serverId)?.activeConnection)
            assertFalse(text(activity.window.decorView).contains("private-current"))

            val successor = LegacyFixtureDependencies.captureCommittedSuccessor(
                app.container, owner, committedSuccessor, replacement, f.api,
            )
            successorOwner = successor
            // The original Activity proved refusal-triggered retirement. The independent explicit
            // successor Activity now exercises the healthy replacement credential.
            f.refusal = false
            val successorIntent = AgentIdentityActivity.intent(app, address)
            successor.envelope(NavigationTarget(NavigationTargetKind.AGENT, address.scope, subjectId = address.paneId)).putOn(successorIntent)
            val freshController = Robolectric.buildActivity(AgentIdentityActivity::class.java, successorIntent)
                .create().start().resume().visible()
            successorController = freshController
            val successorRepository = ActivityServerDestination.retain(freshController.get(), app.container).repository
            assertEquals("a new Activity explicitly resolves the exact committed successor incarnation",
                successor.credentialIncarnation, ActivityServerDestination.retain(freshController.get(), app.container).credentialIncarnation)
            assertTrue(runBlocking { successorRepository.snapshot() } is ApiResult.Success)
            val identity = runBlocking { successorRepository.paneAgentIdentity(address) }
            assertTrue(identity is ApiResult.Success)
            assertEquals("replacement-current", (identity as ApiResult.Success).value.agent)
            assertEquals(0, f.posts.get())
        } finally {
            registration.close()
            successorController?.pause()?.stop()?.destroy()
            runCatching { successorOwner?.remove() }
            controller.destroy()
        }
    }

    @Test
    fun originalCipherFailureAfterDurableReplacementDoesNotPublishTheOldFreezeOntoB() {
        val f = Fixture()
        val replacement = Connection(f.old.origin, "phone", "replacement-fixture-token")
        assertTrue(runBlocking { f.repository.snapshot() } is ApiResult.Success)
        assertTrue(f.repository.writesAllowed())
        f.onCipherFailure = {
            // The production serialization monitor is reentrant; this controlled cipher boundary
            // commits the external replacement before the original CAS failure reaches repository.
            f.fault = null
            f.store.save(replacement)
        }
        f.fault = "cipher"
        f.refusal = true
        assertTrue(runBlocking { f.repository.config() } is ApiResult.Failure)
        assertTrue(f.store.connection.value === replacement)
        assertNull(f.repository.credentialRetirementFailure)
        assertNull(f.repository.accessFailure)
        f.refusal = false
        assertTrue(runBlocking { f.repository.snapshot() } is ApiResult.Success)
        assertTrue(f.repository.writesAllowed())
        assertTrue(runBlocking { f.repository.paneAgentIdentity(address) } is ApiResult.Success)
        assertEquals(replacement.token, EncryptedConnectionStore(app, f.cipher, Json, app.container.originValidator).connection.value?.token)
        assertEquals(0, f.posts.get())
    }

    @Test
    fun currentOwnerUnsupportedCasSelfRevocationFreezesWithoutInventingPersistenceSuccess() {
        val f = Fixture()
        val state = MutableStateFlow<Connection?>(f.old)
        val unsupported = object : ConnectionStore {
            override val connection: StateFlow<Connection?> = state
            override fun save(connection: Connection) { state.value = connection }
            override fun clear() { state.value = null }
        }
        val repository = CollieRepository(f.api, unsupported, app.container.originValidator)
        val acknowledgements = AtomicInteger()
        val registration = repository.onReadContextInvalidated { acknowledgements.incrementAndGet() }
        try {
            assertTrue(runBlocking { repository.snapshot() } is ApiResult.Success)
            assertTrue(repository.writesAllowed())
            assertTrue(runBlocking { repository.revokeDevice("phone") } is ApiResult.Success)
            assertEquals("the successful current-owner revoke is dispatched once", 1, f.revocations.get())
            assertEquals(1, acknowledgements.get())
            assertTrue(state.value === f.old)
            assertEquals(CredentialRetirementFailure.UNSUPPORTED, repository.credentialRetirementFailure)
            assertFalse(repository.writesAllowed())
            assertNull(repository.readContext())
            assertTrue(runBlocking { repository.keys(address, listOf("Enter")) } is ApiResult.Failure)
            assertEquals(0, f.posts.get())
            val replacement = Connection(f.old.origin, "phone", "replacement-fixture-token")
            unsupported.save(replacement)
            assertTrue(runBlocking { repository.snapshot() } is ApiResult.Success)
            assertNull(repository.credentialRetirementFailure)
            assertTrue(repository.writesAllowed())
        } finally { registration.close() }
    }

    private inner class Fixture {
        val old = Connection(CollieOrigin("https://identity.fixture/"), "phone", "current-fixture-token")
        @Volatile var fault: String? = null
        @Volatile var refusal = false
        var onCipherFailure: (() -> Unit)? = null
        val posts = AtomicInteger()
        val revocations = AtomicInteger()
        val cipher = object : SecretCipher {
            override fun encrypt(plaintext: ByteArray): CipherEnvelope {
                if (fault == "cipher") {
                    onCipherFailure?.invoke()
                    throw IllegalStateException("fixture cipher unavailable")
                }
                return CipherEnvelope(byteArrayOf(7), plaintext.map { (it.toInt() xor 0x5a).toByte() }.toByteArray())
            }
            override fun decrypt(envelope: CipherEnvelope) = envelope.ciphertext.map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
        }
        val prefs = app.getSharedPreferences(EncryptedConnectionStore.PREFERENCES, Context.MODE_PRIVATE).apply { edit().clear().commit() }
        private val failingPrefs = object : SharedPreferences by prefs {
            override fun edit(): SharedPreferences.Editor {
                val editor = prefs.edit()
                return object : SharedPreferences.Editor by editor {
                    // Preserve the wrapper through chaining so real commit failure is injected.
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor { editor.putString(key, value); return this }
                    override fun remove(key: String?): SharedPreferences.Editor { editor.remove(key); return this }
                    override fun commit(): Boolean = if (fault == "commit") false else editor.commit()
                }
            }
        }
        val store = EncryptedConnectionStore(app, cipher, Json, app.container.originValidator, failingPrefs).apply { save(old) }
        val api = object : CollieApi by com.lateapex.collie.network.UnavailableFixtureApi {
            override suspend fun snapshot(connection: Connection, scope: Scope) = ApiResult.Success(
                SnapshotResponse("fixture", device = DeviceAuthorization(true, "phone", true), agents = emptyList(),
                    shellPanes = emptyList(), workspaces = emptyList(), tabs = emptyList(), ts = 1), 200)
            override suspend fun config(connection: Connection, scope: Scope): ApiResult<BridgeConfigResponse> =
                if (refusal) ApiResult.Failure(ApiFailure.Http(403, "fixture pairing expired", "pairing.expired",
                    source = FailureSource.COLLIE, factor = FailureFactor.PAIRING))
                else ApiResult.Success(BridgeConfigResponse(mux = MuxConfigResponse(capabilities = mapOf("agentIdentity" to true))), 200)
            override suspend fun paneAgentIdentity(connection: Connection, address: PaneAddress) = ApiResult.Success(
                AgentIdentityResponse(true, address.paneId, if (connection === old) "private-current" else "replacement-current",
                    AgentStatus.WORKING, null, AgentStateAuthority(false, null), null, null, null, null), 200)
            override suspend fun keys(connection: Connection, address: PaneAddress, keys: List<String>, expectedPrompt: String?): ApiResult<ActionResponse> {
                posts.incrementAndGet()
                return ApiResult.Success(ActionResponse(true), 200)
            }
            override suspend fun revokeDevice(connection: Connection, label: String): ApiResult<DevicesResponse> {
                revocations.incrementAndGet()
                return ApiResult.Success(DevicesResponse(enforced = true, current = "phone", devices = emptyList(), currentExpired = true), 200)
            }
        }
        val repository = CollieRepository(api, store, app.container.originValidator)
    }

    private fun install(repository: CollieRepository): SavedFixtureOwner {
        val owner = legacyActivityFixture.installRepository(repository)
        repository.dispose()
        return owner
    }
    private fun text(view: View): String = when (view) {
        is TextView -> view.text.toString()
        is ViewGroup -> (0 until view.childCount).joinToString(" ") { text(view.getChildAt(it)) }
        else -> ""
    }
}
