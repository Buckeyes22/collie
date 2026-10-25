package com.lateapex.collie.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.domain.DashboardSelection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.network.OriginValidator
import kotlinx.serialization.json.Json
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DashboardNavigationStoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val cipher = FixtureCipher()
    private val migrationId = "12345678-1234-4234-8234-123456789abc"

    @Before fun reset() {
        listOf("dashboard-navigation-v1", "dashboard-navigation-v1.bak", "dashboard-navigation-v1.new")
            .forEach { context.noBackupFilesDir.resolve(it).delete() }
        context.getSharedPreferences(EncryptedServerRegistryStore.PREFERENCES, Context.MODE_PRIVATE).edit().clear().commit()
        EncryptedServerRegistryStore.forgetBackendForTesting(
            context.getSharedPreferences(EncryptedServerRegistryStore.PREFERENCES, Context.MODE_PRIVATE),
        )
    }

    @Test fun selectionAndScopesUseRevisionCasAndSurviveReopen() {
        val store = DashboardNavigationStore(context, cipher)
        val a = ServerId.random()
        val b = ServerId.random()
        val seed = store.initializeIfAbsent(migrationId, a, Scope("host-a", "session-a"))
        assertEquals(DashboardSelection.OneServer(a), seed.selection)
        val selected = store.select(seed.revision, DashboardSelection.OneServer(b)) as NavigationMutationResult.Committed
        val scoped = store.rememberScope(selected.capture.revision, a, Scope("host-a2", "session-a2")) as NavigationMutationResult.Committed

        assertEquals(DashboardSelection.OneServer(b), scoped.capture.selection)
        assertEquals(Scope("host-a2", "session-a2"), scoped.capture.scopes[a])
        assertFalse(scoped.capture.scopes.containsKey(b))
        val reopened = DashboardNavigationStore(context, cipher).capture()
        assertEquals(scoped.capture, reopened)
    }

    @Test fun staleSelectionAndScopeWritesConflictWithoutOptimisticPublication() {
        val store = DashboardNavigationStore(context, cipher)
        val a = ServerId.random()
        val b = ServerId.random()
        val seed = store.initializeIfAbsent(migrationId, a, Scope())
        val revisions = mutableListOf<Long>()
        val registration = store.observe { revisions += it.revision }
        val selected = store.select(seed.revision, DashboardSelection.AllServers) as NavigationMutationResult.Committed

        assertTrue(store.select(seed.revision, DashboardSelection.OneServer(b)) is NavigationMutationResult.Conflict)
        assertTrue(store.rememberScope(seed.revision, a, Scope("stale")) is NavigationMutationResult.Conflict)
        assertEquals(DashboardSelection.AllServers, store.capture().selection)
        assertEquals(seed.scopes, store.capture().scopes)
        assertEquals(listOf(seed.revision, selected.capture.revision), revisions)
        registration.close()
    }

    @Test fun initializationRetryKeepsCommittedSelectionAndRejectsDifferentReceipt() {
        val store = DashboardNavigationStore(context, cipher)
        val a = ServerId.random()
        val b = ServerId.random()
        val seed = store.initializeIfAbsent(migrationId, a, Scope("host-a"))
        val changed = store.select(seed.revision, DashboardSelection.OneServer(b)) as NavigationMutationResult.Committed

        val retry = store.initializeIfAbsent(migrationId, a, Scope("old-seed"))

        assertEquals(changed.capture, retry)
        assertEquals(Scope("host-a"), retry.scopes[a])
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            store.initializeIfAbsent("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", a, Scope())
        }
    }

    @Test fun removedSelectedServerResolvesUnavailableWithoutFollowingAnotherRecord() {
        val registry = EncryptedServerRegistryStore(context, cipher, Json { ignoreUnknownKeys = false }, OriginValidator())
        val a = server("https://a.example/", "A")
        val b = server("https://b.example/", "B")
        registry.insert(a)
        registry.insert(b)
        val navigation = DashboardNavigationStore(context, cipher)
        val seed = navigation.initializeIfAbsent(migrationId, a.id, Scope("host-a"))
        val withBHint = navigation.rememberScope(seed.revision, b.id, Scope("host-b")) as NavigationMutationResult.Committed
        val controller = DashboardSelectionController(navigation, registry)
        assertTrue(controller.capture().second is DashboardSelectionState.OneServer)

        val selectedB = navigation.select(withBHint.capture.revision, DashboardSelection.OneServer(b.id)) as NavigationMutationResult.Committed
        val bRecord = registry.find(b.id)!!
        val witness = ServerConnectionWitness(b.id, bRecord.credentialRevision, bRecord.credentialIncarnationId, bRecord.connection)
        registry.remove(witness)

        val (current, state) = controller.capture()
        assertEquals(DashboardSelection.OneServer(b.id), current.selection)
        assertEquals(selectedB.capture.revision, current.revision)
        assertTrue(state is DashboardSelectionState.AllServersUnavailable)

        val reconciled = navigation.reconcileRemovedSelection(current.revision, b.id) as NavigationMutationResult.Committed
        assertEquals(DashboardSelection.AllServers, reconciled.capture.selection)
        assertFalse(reconciled.capture.scopes.containsKey(b.id))
        assertTrue(navigation.reconcileRemovedSelection(current.revision, b.id) is NavigationMutationResult.Conflict)
    }

    @Test fun removalReconciliationCannotOverwriteAConcurrentExplicitChoice() {
        val navigation = DashboardNavigationStore(context, cipher)
        val a = ServerId.random()
        val b = ServerId.random()
        val seed = navigation.initializeIfAbsent(migrationId, a, Scope())
        val selectedB = navigation.select(seed.revision, DashboardSelection.OneServer(b)) as NavigationMutationResult.Committed
        val selectedA = navigation.select(selectedB.capture.revision, DashboardSelection.OneServer(a)) as NavigationMutationResult.Committed

        assertTrue(navigation.reconcileRemovedSelection(selectedB.capture.revision, b) is NavigationMutationResult.Conflict)
        assertEquals(selectedA.capture, navigation.capture())
    }

    @Test fun competingStoreHandlesAllowOneNavigationCasWinnerAndNotifyOutsideLock() {
        val firstHandle = DashboardNavigationStore(context, cipher)
        val secondHandle = DashboardNavigationStore(context, cipher)
        val seed = firstHandle.initializeIfAbsent(migrationId, ServerId.random(), Scope())
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val done = CountDownLatch(2)
        val committed = AtomicInteger()
        val completedObserverReads = AtomicInteger()
        val registrations = listOf(firstHandle, secondHandle).map { observedHandle ->
            observedHandle.observe {
                val read = CountDownLatch(1)
                Thread { observedHandle.capture(); read.countDown() }.start()
                if (read.await(2, TimeUnit.SECONDS)) completedObserverReads.incrementAndGet()
            }
        }
        val outcomes = listOf(firstHandle, secondHandle).mapIndexed { index, handle ->
            Thread {
                ready.countDown()
                check(start.await(2, TimeUnit.SECONDS))
                val selection = if (index == 0) DashboardSelection.AllServers
                    else DashboardSelection.OneServer(ServerId.random())
                if (handle.select(seed.revision, selection) is NavigationMutationResult.Committed) committed.incrementAndGet()
                done.countDown()
            }.apply { start() }
        }
        assertTrue(ready.await(2, TimeUnit.SECONDS))
        start.countDown()
        assertTrue(done.await(2, TimeUnit.SECONDS))
        outcomes.forEach { it.join(2_000) }

        assertEquals(1, committed.get())
        assertEquals(seed.revision + 1, firstHandle.capture().revision)
        assertTrue("Observer could not acquire the navigation lock from another thread", completedObserverReads.get() >= 3)
        registrations.forEach { it.close() }
    }

    private fun server(url: String, name: String): SavedServer = SavedServer(
        ServerId.random(), name, Connection(OriginValidator().requireValid(url), "phone", "$name-token"),
    )

    @Test fun retiredNonselectedHintsFreeCapacityAndPreserveSiblingSelectionAndScope() {
        val navigation = DashboardNavigationStore(context, cipher)
        val ids = List(EncryptedServerRegistryStore.MAX_SERVERS) { ServerId.random() }
        var current = navigation.initializeIfAbsent(migrationId, ids.first(), Scope("retired-host"))
        ids.drop(1).forEachIndexed { index, id ->
            current = (navigation.rememberScope(current.revision, id, Scope("host-$index")) as NavigationMutationResult.Committed).capture
        }
        current = (navigation.select(current.revision, DashboardSelection.OneServer(ids.last())) as NavigationMutationResult.Committed).capture
        val original = current
        val receipt = retirement(ids.first(), current.revision)
        assertTrue(navigation.retireSavedServer(receipt))
        val cleaned = DashboardNavigationStore(context, cipher).capture()
        assertEquals(original.selection, cleaned.selection)
        assertEquals(original.scopes - ids.first(), cleaned.scopes)
        assertTrue(navigation.rememberScope(cleaned.revision, ServerId.random(), Scope("new-host")) is NavigationMutationResult.Committed)
    }

    @Test fun originalRemovalClearsOnlyExactSelectionAndColdRetryPreservesNewerChoice() {
        val navigation = DashboardNavigationStore(context, cipher)
        val a = ServerId.random()
        val b = ServerId.random()
        val seed = navigation.initializeIfAbsent(migrationId, a, Scope("a"))
        val receipt = retirement(a, seed.revision)
        assertTrue(navigation.retireSavedServer(receipt))
        assertEquals(DashboardSelection.AllServers, navigation.capture().selection)
        assertFalse(navigation.capture().scopes.containsKey(a))
        val chosen = (navigation.select(navigation.capture().revision, DashboardSelection.OneServer(b)) as NavigationMutationResult.Committed).capture
        val scoped = (navigation.rememberScope(chosen.revision, b, Scope("b", "session")) as NavigationMutationResult.Committed).capture
        // Simulate a restart after the NAV file commit but before registry step acknowledgement.
        assertTrue(DashboardNavigationStore(context, cipher).retireSavedServer(receipt))
        assertEquals(scoped, navigation.capture())
    }

    @Test fun newerAllChoiceIsPreservedAndRepairKeepsSameSavedIdHint() {
        val navigation = DashboardNavigationStore(context, cipher)
        val a = ServerId.random()
        val seed = navigation.initializeIfAbsent(migrationId, a, Scope("a", "session"))
        val connection = Connection(OriginValidator().requireValid("https://retire.fixture/mount/"), "phone", "fixture-token")
        val repair = retirement(a, null).copy(kind = "repair",
            replacementIncarnation = java.util.UUID.randomUUID().toString(),
            replacementOwner = removalOriginalOwner(connection, null))
        assertTrue(navigation.retireSavedServer(repair))
        assertEquals(seed, navigation.capture())
        val all = (navigation.select(seed.revision, DashboardSelection.AllServers) as NavigationMutationResult.Committed).capture
        assertTrue(navigation.retireSavedServer(retirement(a, seed.revision)))
        assertEquals(all.selection, navigation.capture().selection)
        assertTrue(navigation.capture().scopes.isEmpty())
    }

    @Test fun nullOriginalRevisionCannotClearSelectionAndFailedWriteCanRetryAfterSiblingCommit() {
        var fail = false
        val faulty = object : SecretCipher {
            override fun encrypt(plaintext: ByteArray): CipherEnvelope {
                check(!fail) { "Controlled encrypted navigation write failure" }
                return cipher.encrypt(plaintext)
            }
            override fun decrypt(envelope: CipherEnvelope) = cipher.decrypt(envelope)
        }
        val navigation = DashboardNavigationStore(context, faulty)
        val a = ServerId.random()
        val b = ServerId.random()
        val seed = navigation.initializeIfAbsent(migrationId, a, Scope("a"))
        val receipt = retirement(a, null)
        fail = true
        assertTrue(runCatching { navigation.retireSavedServer(receipt) }.isFailure)
        assertEquals(seed, navigation.capture())
        fail = false
        val second = DashboardNavigationStore(context, cipher)
        val sibling = (second.rememberScope(seed.revision, b, Scope("b")) as NavigationMutationResult.Committed).capture
        assertTrue(navigation.retireSavedServer(receipt))
        assertEquals(DashboardSelection.OneServer(a), navigation.capture().selection)
        assertEquals(sibling.scopes - a, navigation.capture().scopes)
        assertEquals(navigation.capture(), second.capture())
    }

    private fun retirement(id: ServerId, originalRevision: Long?) = SavedServerRemovalReceipt(
        operationId = java.util.UUID.randomUUID().toString(), serverId = id.value,
        credentialRevision = 0, credentialIncarnation = null, origin = "https://retire.fixture/mount/",
        friendlyName = "Retired", originalOwner = null, requiredSteps = listOf("dashboard-navigation"),
        originalNavigationRevision = originalRevision,
    )
}
