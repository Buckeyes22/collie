package com.lateapex.collie.auth

import android.content.Context
import android.content.SharedPreferences
import com.lateapex.collie.AppContainer
import com.lateapex.collie.data.*
import com.lateapex.collie.domain.*
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.network.*
import com.lateapex.collie.ui.ProxyCallbackHandoff
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.*
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** The SAME actual container owns all calls/stores across committed A/B transitions. */
@RunWith(RobolectricTestRunner::class)
class OwnedProxyRetirementJoinTest {
    @Test fun actualContainerHeldOldACallbackCannotEraseFreshBTransactionNonceHandoffOrPinnedMutation() {
        Fixture().use { f ->
            val a = f.actor()
            f.ready(a)
            assertTrue(runBlocking { f.repository.snapshot(expectedContext = a) } is ApiResult.Success)
            // Force A's one-shot mutation to wait on its counted read-only nonce probe.
            f.interceptor.retire()
            val nonceEntered = CountDownLatch(1)
            val nonceRelease = CountDownLatch(1)
            f.holdHealth = nonceEntered to nonceRelease
            val oldResult = AtomicReference<ApiResult<ActionResponse>>()
            val oldDone = CountDownLatch(1)
            val oldThread = Thread {
                try { oldResult.set(runBlocking { f.repository.keys(PaneAddress(paneId = "pane"), listOf("Enter")) }) }
                finally { oldDone.countDown() }
            }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val failure = AtomicReference<Throwable?>()
            val captured = AtomicReference<AuthorityRetirement>()
            val hold = f.repository.onReadContextRetired { event ->
                if (event.affects(a)) {
                    captured.set(event)
                    try {
                        assertFalse(Thread.holdsLock(f.app.proxyIdentityStore))
                        assertFalse(Thread.holdsLock(f.lane.connectionStore))
                        entered.countDown()
                        assertTrue(release.await(5, TimeUnit.SECONDS))
                    } catch (error: Throwable) { failure.set(error) }
                }
            }
            @Suppress("UNCHECKED_CAST")
            val callbacks = field(f.repository, "readContextInvalidations") as CopyOnWriteArrayList<(AuthorityRetirement) -> Unit>
            val last = callbacks.removeAt(callbacks.lastIndex)
            callbacks.add(0, last) // Hold BEFORE the actual preexisting container callback.
            val handoffA = ProxyCallbackHandoff.put("com.lateapex.collie:/oauth2redirect?state=old&code=old", a)
            try {
                oldThread.start()
                assertTrue(nonceEntered.await(5, TimeUnit.SECONDS))
                f.replaceCredential(f.b)
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                val b = f.actor()
                assertTrue(f.repository.isActorRetired(a))
                assertTrue(f.repository.isCurrent(b))
                f.ready(b)
                assertTrue(runBlocking { f.repository.snapshot(expectedContext = b) } is ApiResult.Success)
                assertTrue(f.repository.writesAllowed())
                f.coordinator.begin(b)
                val record = f.record()!!
                val transaction = record.transaction!!
                val handoffB = ProxyCallbackHandoff.put("com.lateapex.collie:/oauth2redirect?state=fresh&code=fresh", b)
                val healthBefore = f.health.get()
                release.countDown()
                nonceRelease.countDown()
                assertTrue(oldDone.await(5, TimeUnit.SECONDS))
                f.awaitPublication()
                assertNull(failure.get())
                assertTrue(oldResult.get() is ApiResult.Failure)
                assertEquals(0, f.posts.get())
                val preserved = f.record()!!
                assertEquals(record.revision, preserved.revision)
                assertEquals(transaction.state, preserved.transaction!!.state)
                assertEquals(b.custodyVersion, preserved.custody)
                assertNull(ProxyCallbackHandoff.consume(handoffA))
                assertEquals(b, ProxyCallbackHandoff.consumeOwned(handoffB)?.actor)
                // The fresh nonce survives old retirement. The actual one-shot POST is sent once.
                assertTrue(runBlocking { f.repository.keys(PaneAddress(paneId = "pane"), listOf("Enter")) } is ApiResult.Success)
                assertEquals(1, f.posts.get())
                assertEquals(healthBefore, f.health.get())
                assertEquals(1, f.requests.count { it.method == "POST" })
                val post = f.requests.single { it.method == "POST" }
                assertNotNull(post.headers["DPoP"])
                assertEquals("Bearer paired-b", post.headers["Authorization"])
                assertTrue(post.headers["Collie-Proxy-Authorization"]!!.startsWith("DPoP "))
                assertFalse(f.app.proxyIdentityStore.retireOwned(captured.get(), removeRecord = true))
                assertTrue(f.repository.isCurrent(b))
            } finally { release.countDown(); nonceRelease.countDown(); hold.close(); oldThread.join(5000) }
        }
    }

    @Test fun actualPreexistingCoordinatorCancelsHeldAIssuerCallWhileHeldBIssuerCallFinishesAndPublishes() {
        Fixture().use { f ->
            val a = f.actor()
            f.ready(a)
            val aEntered = CountDownLatch(1); val aRelease = CountDownLatch(1)
            val bEntered = CountDownLatch(1); val bRelease = CountDownLatch(1)
            val oldDone = CountDownLatch(1); val freshDone = CountDownLatch(1)
            val old = AtomicReference<Boolean>(); val fresh = AtomicReference<Boolean>()
            val entered = CountDownLatch(1); val release = CountDownLatch(1)
            val failure = AtomicReference<Throwable?>()
            val hold = f.repository.onReadContextRetired { event ->
                if (event.affects(a)) {
                    entered.countDown()
                    try { assertTrue(release.await(5, TimeUnit.SECONDS)) } catch (error: Throwable) { failure.set(error) }
                }
            }
            @Suppress("UNCHECKED_CAST")
            val callbacks = field(f.repository, "readContextInvalidations") as CopyOnWriteArrayList<(AuthorityRetirement) -> Unit>
            callbacks.add(0, callbacks.removeAt(callbacks.lastIndex))
            val oldThread = Thread { try { old.set(runCatching { f.coordinator.begin(a) }.isSuccess) } finally { oldDone.countDown() } }
            var freshThread: Thread? = null
            try {
                f.holdDiscovery = aEntered to aRelease
                oldThread.start(); assertTrue(aEntered.await(5, TimeUnit.SECONDS))
                f.replaceCredential(f.b); assertTrue(entered.await(5, TimeUnit.SECONDS))
                val b = f.actor(); f.ready(b)
                f.holdDiscovery = bEntered to bRelease
                freshThread = Thread { try { fresh.set(runCatching { f.coordinator.begin(b) }.isSuccess) } finally { freshDone.countDown() } }
                freshThread.start(); assertTrue(bEntered.await(5, TimeUnit.SECONDS))
                release.countDown(); f.awaitPublication()
                assertTrue(oldDone.await(5, TimeUnit.SECONDS)); assertFalse(old.get())
                assertEquals(1L, freshDone.count)
                assertEquals(1L, bRelease.count)
                bRelease.countDown(); assertTrue(freshDone.await(5, TimeUnit.SECONDS))
                assertTrue(fresh.get()); assertNull(failure.get())
                assertEquals(b.custodyVersion, f.record()!!.transaction!!.custody)
                assertTrue(f.repository.isCurrent(b))
                assertEquals(0, f.posts.get())
                assertTrue(f.requests.filter { it.target!!.contains("openid-configuration") || it.target == "/jwks" }
                    .all { it.headers["Authorization"] == null && it.headers["Collie-Proxy-Authorization"] == null && it.headers["Cookie"] == null })
            } finally { release.countDown(); aRelease.countDown(); bRelease.countDown(); hold.close(); oldThread.join(5000); freshThread?.join(5000) }
        }
    }

    @Test fun sameOwnerFreshNavigationPromotedBeforeLateOldEventAndStaleCaptureCannotDowngradeIt() {
        Fixture().use { f ->
            val old = f.actor()
            f.ready(old)
            val event = AtomicReference<AuthorityRetirement>()
            val registration = f.repository.onAuthorityRetired { if (it.affects(old)) event.set(it) }
            try {
                f.repository.selectSubject(Scope(), "new-pane")
                val fresh = f.repository.readContext(Scope(), "new-pane")!!
                f.coordinator.credentials(fresh.connection, fresh)
                f.coordinator.begin(fresh)
                val record = f.record()!!
                assertFalse(event.get().affects(fresh))
                f.coordinator.retire(event.get())
                f.interceptor.retire(event.get())
                assertEquals(record.revision, f.record()!!.revision)
                assertNotNull(f.record()!!.transaction)
                try { f.app.proxyIdentityStore.captureOwned(old); fail("old navigation cannot demote owned record") }
                catch (_: IllegalStateException) { }
                assertEquals(record.revision, f.record()!!.revision)
                assertTrue(f.repository.isCurrent(fresh))
            } finally { registration.close() }
        }
    }

    @Test fun encryptedPriorProcessNavigation500ReopensAtZeroWithoutStaleKnownOrNullEventRetiringAdoptedRecord() {
        Fixture().use { f ->
            val original = f.actor()
            f.ready(original)
            val prior = f.record()!!
            val oldProcess = "controlled-prior-process"
            val oldStamp = original.custodyVersion.copy(connectionGeneration = 500, navigationGeneration = 500, processIdentity = oldProcess)
            f.write(prior.copyCustody(custody = oldStamp))
            val freshLane = f.factory.openOwnedLane(f.currentRecord)!!
            val reopenedConnection = freshLane.connectionStore
            val freshRepository = freshLane.repository
            val fresh = freshRepository.readContext()!!
            assertEquals(0L, fresh.key.connectionGeneration)
            assertEquals(0L, fresh.navigationGeneration)
            assertEquals(original.connectionIncarnation, fresh.connectionIncarnation)
            val reopened = ProxyIdentityStore(f.context, f.cipher, Json, f.proxyPreferences)
            val coordinator = ProxySignInCoordinator(reopened, f.crypto.key, { reopenedConnection.connection.value },
                { freshRepository.readContext() }, f.crypto.client, actorCurrent = freshRepository::isCurrent)
            assertNotNull(coordinator.credentials(fresh.connection, fresh))
            val adopted = reopened.record(fresh)!!
            assertEquals(fresh.custodyVersion, adopted.custody)
            assertEquals(prior.profile, adopted.profile)
            assertEquals(prior.tokens!!.accessToken, adopted.tokens!!.accessToken)
            val knownOld = AuthorityRetirement(AuthorityInvalidation.SCOPE_CHANGED, original.custodyOwner, true,
                original.connection, original.connectionIncarnation, 500, 500, processIdentity = oldProcess)
            val nullOld = AuthorityRetirement(AuthorityInvalidation.ACCESS_FROZEN, original.custodyOwner, true,
                original.connection, original.connectionIncarnation, 500, 500, processIdentity = null)
            assertFalse(reopened.retireOwned(knownOld, true))
            assertFalse(reopened.retireOwned(nullOld, true))
            assertEquals(adopted.revision, reopened.record(fresh)!!.revision)
            val witness = ProxyBindingWitness(f.crypto.issuer, "operator", f.crypto.key.thumbprint, "owned-binding-abcdefghijkl", 7)
            assertTrue(reopened.commit(reopened.captureOwned(fresh).first, adopted.copyCustody(binding = witness)))
            val permanent = AuthorityRetirement(AuthorityInvalidation.DISCONNECTED, original.custodyOwner, true,
                original.connection, original.connectionIncarnation, 500, 500, processIdentity = oldProcess)
            assertTrue(reopened.retireOwned(permanent, true))
            assertNull(reopened.record(fresh))
            assertEquals(listOf(ProxyBindingRetirement(witness.bindingId, witness.revision, fresh.committedServerId!!.value, fresh.connectionIncarnation)), reopened.pendingRetirements())
            assertEquals(reopened.pendingRetirements(), ProxyIdentityStore(f.context, f.cipher, Json, f.proxyPreferences).pendingRetirements())
            assertTrue(freshRepository.isCurrent(fresh)) // Identity retirement grants no Collie admission.
        }
    }

    @Test fun sameActualContainerFreshBProfileActivityEditorReviewAndBrowserTransactionSurviveLateAAndStillWipeOnStop() {
        Fixture().use { f ->
            val application = androidx.test.core.app.ApplicationProvider.getApplicationContext<com.lateapex.collie.CollieApplication>()
            val originalContainer = application.container
            set(application, "container", f.app)
            val a = f.actor()
            f.ready(a)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val failed = AtomicReference<Throwable?>()
            val hold = f.repository.onReadContextRetired { event ->
                if (event.affects(a)) {
                    entered.countDown()
                    try { assertTrue(release.await(5, TimeUnit.SECONDS)) } catch (error: Throwable) { failed.set(error) }
                }
            }
            // Both explicit saved destinations use the production factory and original owner.
            val factory = com.lateapex.collie.ui.runtimeFactoryForFixture(f.app)
            set(factory, "sharedHttpClient", f.crypto.client)
            set(factory, "proxySigningKey", f.crypto.key)
            val oldController = org.robolectric.Robolectric.buildActivity(com.lateapex.collie.ui.ProxySignInActivity::class.java, f.intent())
                .create().start().resume()
            var freshController: org.robolectric.android.controller.ActivityController<com.lateapex.collie.ui.ProxySignInActivity>? = null
            try {
                val oldActivity = oldController.get()
                val oldEditor = field(oldActivity, "profile") as android.widget.EditText
                val oldDestination = com.lateapex.collie.ui.ActivityServerDestination.retain(oldActivity, f.app)
                val oldActor = oldDestination.repository.readContext()!!
                assertNotSame(f.repository, oldDestination.repository)
                oldEditor.setText("A-private-editor")
                f.replaceCredential(f.b)
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                // An old screen must refuse the replacement; deliberately opening B acquires
                // its own actual saved lane while the unrelated original A cleanup remains held.
                assertNull(oldDestination.repository.readContext())
                assertTrue(oldDestination.repository.isActorRetired(oldActor))
                // The original A projection callback remains held independently of B.
                // Stop independently acknowledges the old screen's private-copy wipe.
                oldController.pause().stop()
                assertEquals("", oldEditor.text.toString())
                val controller = org.robolectric.Robolectric.buildActivity(com.lateapex.collie.ui.ProxySignInActivity::class.java, f.intent())
                    .create().start().resume().also { freshController = it }
                val activity = controller.get()
                val destination = com.lateapex.collie.ui.ActivityServerDestination.retain(activity, f.app)
                val b = destination.repository.readContext()!!
                assertSame(f.b, b.connection)
                assertNotSame(oldDestination.repository, destination.repository)
                assertNotSame(f.repository, destination.repository)
                set(destination.proxyCoordinator, "credentialClient", f.crypto.client)
                f.ready(b, destination.proxyCoordinator)
                destination.proxyCoordinator.begin(b)
                val transaction = f.record()!!.transaction!!.state
                val editor = field(activity, "profile") as android.widget.EditText
                fun buttons(view: android.view.View): List<android.widget.Button> =
                    if (view is android.widget.Button) listOf(view)
                    else if (view is android.view.ViewGroup) (0 until view.childCount).flatMap { buttons(view.getChildAt(it)) }
                    else emptyList()
                buttons(activity.window.decorView).single { it.text.toString() == activity.getString(com.lateapex.collie.R.string.proxy_identity_copy_key) }.performClick()
                assertEquals("", editor.text.toString())
                editor.setText(f.crypto.rawProfile)
                (field(activity, "import") as android.widget.Button).performClick()
                val dialog = field(activity, "review") as androidx.appcompat.app.AlertDialog
                assertTrue(dialog.isShowing)
                editor.setText("B-private-editor")
                val baseline = f.requests.size
                release.countDown()
                val done = CountDownLatch(1)
                val subscription = f.lane.connectionStore.observeCommitted { done.countDown() }
                try {
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (done.count != 0L && System.nanoTime() < deadline) {
                        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.yield()
                    }
                    assertEquals(0L, done.count)
                } finally { subscription.close() }
                assertNull(failed.get())
                assertTrue(dialog.isShowing)
                assertEquals("B-private-editor", editor.text.toString())
                val presented = field(activity, "presentationActor") as ScopedReadContext
                assertSame(b.connection, presented.connection)
                assertEquals(b.connectionIncarnation, presented.connectionIncarnation)
                assertEquals(b.custodyOwner, presented.custodyOwner)
                assertEquals(b.custodyVersion, presented.custodyVersion)
                assertTrue(destination.repository.isCurrent(presented))
                val reviewedActor = field(field(activity, "reviewed")!!, "actor") as ScopedReadContext
                assertSame(presented, reviewedActor)
                assertSame(b.connection, reviewedActor.connection)
                assertEquals(b.custodyVersion, reviewedActor.custodyVersion)
                assertTrue(destination.repository.isCurrent(reviewedActor))
                assertEquals(transaction, f.record()!!.transaction!!.state)
                assertEquals(baseline, f.requests.size)
                controller.pause().stop()
                assertEquals("", editor.text.toString())
                assertFalse(dialog.isShowing)
                assertEquals(transaction, f.record()!!.transaction!!.state)
            } finally {
                release.countDown(); hold.close()
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                freshController?.destroy(); oldController.destroy(); set(application, "container", originalContainer)
            }
        }
    }

    @Test fun ownedRetirementFailedCommitRetainsDiskAndClosesOriginalLeaseWithoutRemovingRecreatedB() = failedPersistence(false)
    @Test fun ownedRetirementFailedEncryptionRetainsDiskAndClosesOriginalLeaseWithoutRemovingRecreatedB() = failedPersistence(true)

    private fun failedPersistence(encryption: Boolean) {
        Fixture().use { f ->
            val actor = f.actor()
            f.ready(actor)
            // Lane-local cleanup preserves shared binding custody when no transaction exists.
            // Create genuine same-lane pending custody so this path must persist transaction removal.
            val pending = f.record()!!
            f.write(pending.copyCustody(transaction = ProxyTransaction(
                "pending-original", "nonce", "verifier", System.currentTimeMillis() + 60_000,
                actor.key.pairedDeviceIdentity, actor.key.connectionGeneration, "fixture-process", actor.custodyVersion)))
            val (lease, record) = f.app.proxyIdentityStore.captureOwned(actor)
            val event = AtomicReference<AuthorityRetirement>()
            val registration = f.repository.onAuthorityRetired { if (it.affects(actor)) event.set(it) }
            f.repository.selectSubject(Scope(), "retired")
            registration.close()
            // Restore the captured original envelope for a genuine failed original-owner ACK.
            f.write(record!!)
            val raw = f.proxyPreferences.getString(f.recordPreferenceKey(actor), null)
            val (failedLease, _) = f.app.proxyIdentityStore.captureOwned(f.actor())
            assertTrue(f.app.proxyIdentityStore.current(failedLease))
            if (encryption) f.cipher.fail = true else f.failCommit = true
            try { f.app.proxyIdentityStore.retireOwned(event.get(), removeRecord = !encryption); fail("persistence failure must propagate") }
            catch (_: IllegalStateException) { }
            assertEquals(raw, f.proxyPreferences.getString(f.recordPreferenceKey(actor), null))
            assertFalse(f.app.proxyIdentityStore.current(lease))
            assertFalse(f.app.proxyIdentityStore.current(failedLease))
            try { f.record(); fail("unavailable custody must refuse") }
            catch (_: IllegalStateException) { }
            f.cipher.fail = false; f.failCommit = false
            val recreated = ProxyIdentityStore(f.context, f.cipher, Json, f.proxyPreferences)
            assertEquals(record.revision, recreated.record(actor)!!.revision)
            val b = Connection(actor.connection.origin, "B", "paired-b")
            f.replaceCredential(b)
            val fresh = f.actor()
            val coordinator = ProxySignInCoordinator(recreated, f.crypto.key, { f.lane.connectionStore.connection.value }, { f.actor() }, f.client,
                actorCurrent = f.repository::isCurrent)
            coordinator.importProfile(f.crypto.rawProfile, fresh)
            val bRecord = recreated.record(fresh)!!
            // A has its own pending transaction in a distinct saved credential slot. Completing
            // that original local ACK is permitted; it must leave B's entire envelope exact.
            val bRaw = f.proxyPreferences.getString(f.recordPreferenceKey(fresh), null)
            assertTrue(recreated.retireOwned(event.get(), removeRecord = true))
            assertNull(recreated.record(actor)!!.transaction)
            assertEquals(bRaw, f.proxyPreferences.getString(f.recordPreferenceKey(fresh), null))
            assertEquals(bRecord.revision, recreated.record(fresh)!!.revision)
            assertEquals(bRecord.profile, recreated.record(fresh)!!.profile)
            assertEquals(bRecord.tokens?.accessToken, recreated.record(fresh)!!.tokens?.accessToken)
            assertEquals(bRecord.transaction?.state, recreated.record(fresh)!!.transaction?.state)
            assertEquals(bRecord.revision, ProxyIdentityStore(f.context, f.cipher, Json, f.proxyPreferences).record(fresh)!!.revision)
        }
    }

    private class Cipher : SecretCipher {
        private val delegate = AgentFixtureCipher()
        var fail = false
        override fun encrypt(plaintext: ByteArray): CipherEnvelope {
            check(!fail) { "controlled encryption failure" }
            return delegate.encrypt(plaintext)
        }
        override fun decrypt(envelope: CipherEnvelope) = delegate.decrypt(envelope)
    }
    private class Fixture : AutoCloseable {
        val crypto = ProxyHttpsFixture()
        val cipher = Cipher()
        private val namespace = "saved-proxy-join-${java.util.UUID.randomUUID()}"
        val context = object : android.content.ContextWrapper(crypto.context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = crypto.context.getSharedPreferences("$namespace-$name", mode)
            override fun getNoBackupFilesDir() = java.io.File(crypto.context.noBackupFilesDir, namespace).apply { mkdirs() }
        }
        private val exactAccess by lazy { crypto.access() }
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        val posts = AtomicInteger()
        val health = AtomicInteger()
        @Volatile var holdHealth: Pair<CountDownLatch, CountDownLatch>? = null
        @Volatile var holdDiscovery: Pair<CountDownLatch, CountDownLatch>? = null
        var failCommit = false
        val proxyPreferences = context.getSharedPreferences("collie_proxy_identity_v1", Context.MODE_PRIVATE)
        val app: AppContainer
        val b: Connection
        val client: OkHttpClient
        val factory: com.lateapex.collie.ServerRuntimeFactory
        lateinit var lane: com.lateapex.collie.ServerRuntimeLane
            private set
        val repository get() = lane.repository
        val coordinator get() = lane.proxyCoordinator
        val interceptor get() = field(lane.transport, "interceptor") as ProxyIdentityInterceptor
        var currentRecord: ServerRegistryRecord
            private set
        private val lanes = mutableListOf<com.lateapex.collie.ServerRuntimeLane>()
        init {
            crypto.server.enqueue(MockResponse.Builder().body("{}").build())
            val certificate = crypto.client.newCall(Request.Builder().url(crypto.server.url("/fixture-certificate")).build()).execute().use {
                it.handshake!!.peerCertificates.first()
            }
            crypto.server.takeRequest(5, TimeUnit.SECONDS)
            client = crypto.client.newBuilder().certificatePinner(CertificatePinner.Builder().add("localhost", CertificatePinner.pin(certificate)).build())
                .callTimeout(12, TimeUnit.SECONDS).build()
            app = AppContainer(context, cipher, client)
            val guarded = object : SharedPreferences by proxyPreferences {
                override fun edit(): SharedPreferences.Editor {
                    val editor = proxyPreferences.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun putString(key: String?, value: String?): SharedPreferences.Editor { editor.putString(key, value); return this }
                        override fun remove(key: String?): SharedPreferences.Editor { editor.remove(key); return this }
                        override fun commit() = if (failCommit) false else editor.commit()
                    }
                }
            }
            set(app.proxyIdentityStore, "prefs", guarded)
            check(app.initializeStartupMigration() is StartupMigrationState.Ready)
            factory = com.lateapex.collie.ui.runtimeFactoryForFixture(app) as com.lateapex.collie.ServerRuntimeFactory
            set(factory, "proxySigningKey", crypto.key)
            factory.beforeLanePublicationForTesting = { opened -> set(opened.proxyCoordinator, "credentialClient", crypto.client) }
            crypto.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests.add(request)
                    if (request.method == "POST") posts.incrementAndGet()
                    val path = request.url!!.encodedPath
                    if (path.endsWith("api/health")) {
                        health.incrementAndGet()
                        holdHealth?.let { hold -> holdHealth = null; hold.first.countDown(); assertTrue(hold.second.await(5, TimeUnit.SECONDS)) }
                        return MockResponse.Builder().setHeader("DPoP-Nonce", "fresh-fixture-nonce").body("{}").build()
                    }
                    val body = when {
                        path.endsWith("openid-configuration") -> {
                            holdDiscovery?.let { hold -> holdDiscovery = null; hold.first.countDown(); assertTrue(hold.second.await(5, TimeUnit.SECONDS)) }
                            crypto.discovery()
                        }
                        path == "/jwks" -> crypto.jwks()
                        path.endsWith("api/snapshot") -> """{"ts":1,"bridge":"connected","agents":[],"shellPanes":[],"workspaces":[],"tabs":[],"device":{"enforced":true,"device":"fixture","authorized":true}}"""
                        else -> """{"ok":true}"""
                    }
                    return MockResponse.Builder().setHeader("Content-Type", "application/json").body(body).build()
                }
            }
            val a = Connection(crypto.connection.origin, "A", "paired-a")
            b = Connection(a.origin, "B", "paired-b")
            val saved = SavedServer(ServerId.random(), "fixture", a)
            currentRecord = (app.serverRegistry.insert(saved) as RegistryMutationResult.Committed).capture.find(saved.id)!!
            lane = factory.openOwnedLane(currentRecord)!!.also { lanes += it }
            actor(); awaitPublication()
        }
        /** Only the exact successful mutation result can open a deliberate new B fixture lane. */
        fun replaceCredential(replacement: Connection) {
            val original = currentRecord
            val witness = ServerConnectionWitness(original.serverId, original.credentialRevision,
                original.credentialIncarnationId, original.connection)
            val result = app.serverRegistry.replaceCredential(witness, replacement) as RegistryMutationResult.Committed
            val successor = result.capture.find(original.serverId)!!
            check(successor.connection === replacement && successor.credentialRevision > original.credentialRevision &&
                successor.credentialIncarnationId != original.credentialIncarnationId)
            currentRecord = successor
            lane = factory.openOwnedLane(successor)!!.also { lanes += it }
        }
        fun actor() = repository.readContext()!!
        fun record() = app.proxyIdentityStore.record(actor())
        /** Local fixture data is committed through the exact saved owner's actual store lease. */
        fun write(record: ProxyRecord) {
            check(record.serverId == currentRecord.serverId.value && record.credentialIncarnation == currentRecord.credentialIncarnationId)
            check(app.proxyIdentityStore.commit(app.proxyIdentityStore.captureOwned(actor()).first, record))
        }
        fun recordPreferenceKey(actor: ScopedReadContext): String {
            val id = actor.committedServerId!!.value
            val incarnation = actor.connectionIncarnation!!
            val bytes = (id.length.toString() + ":" + id + incarnation.length + ":" + incarnation).encodeToByteArray()
            return "record:" + java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        fun intent(): android.content.Intent = com.lateapex.collie.ui.ServerNavigationEnvelope(currentRecord.serverId,
            com.lateapex.collie.ui.NavigationTarget(com.lateapex.collie.ui.NavigationTargetKind.SERVER_SETTINGS),
            currentRecord.credentialIncarnationId).putOn(android.content.Intent())
        fun ready(actor: ScopedReadContext, coordinator: ProxySignInCoordinator = this.coordinator) {
            coordinator.importProfile(crypto.rawProfile, actor)
            val record = app.proxyIdentityStore.record(actor)!!
            check(app.proxyIdentityStore.commit(app.proxyIdentityStore.captureOwned(actor).first,
                record.copyCustody(tokens = ProxyTokens(exactAccess, "refresh", "operator", System.currentTimeMillis() + 120_000, crypto.key.thumbprint, "nonce"))))
        }
        fun awaitPublication() { lanes.toList().forEach { it.connectionStore.awaitPublicationForTesting() } }
        override fun close() {
            failCommit = false; cipher.fail = false
            factory.beforeLanePublicationForTesting = {}
            factory.closeOwnedLanes()
            val manager = field(app, "runtimeManagerDelegate") as Lazy<*>
            if (manager.isInitialized()) (manager.value as com.lateapex.collie.ServerRuntimeManager).close()
            client.dispatcher.executorService.shutdownNow(); client.connectionPool.evictAll()
            crypto.close(); ProxyCallbackHandoff.retire(); context.noBackupFilesDir.deleteRecursively()
        }
    }
    companion object {
        private fun field(owner: Any, name: String): Any = owner.javaClass.getDeclaredField(name).run { isAccessible = true; get(owner) }
        private fun set(owner: Any, name: String, value: Any) {
            val declaringClass = if (owner is com.lateapex.collie.CollieApplication && name == "container")
                com.lateapex.collie.CollieApplication::class.java else owner.javaClass
            declaringClass.getDeclaredField(name).apply { isAccessible = true }.set(owner, value)
        }
    }
}
