package com.lateapex.collie.data

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.domain.*
import com.lateapex.collie.network.*
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient

/** Only a default implementation for unused methods in explicit repository unit fixtures. */
internal fun explicitRepositoryTestApi(): CollieApi = CollieApiClient(OkHttpClient(), Json { ignoreUnknownKeys = true })

/** Real encrypted saved-owner authority and isolated pairing, without application selection. */
internal class ExplicitSavedPairingFixture(
    api: CollieApi,
    val cipher: SecretCipher = AgentFixtureCipher(),
) : AutoCloseable {
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val namespace = "explicit-pairing-${UUID.randomUUID()}"
    val context = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir() = File(base.noBackupFilesDir, namespace).apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int) = base.getSharedPreferences("$namespace-$name", mode)
    }
    val registry = EncryptedServerRegistryStore(context, cipher, Json, OriginValidator())
    val markers = PairingAttemptMarkerStore(context, AgentFixtureCipher())
    var ready = true
    val service = IsolatedServerPairingService(registry, markers, OriginValidator(),
        PairingBootstrapTransport { origin, code, label -> api.pair(origin, code, label) },
        isReady = { ready },
        completeSelection = { PairingSelectionResult(PairingSelectionCompletion.NOT_REQUESTED) },
        verifySaved = { _, _ -> PairingVerificationResult.VERIFIED })
    fun insert(connection: Connection, id: ServerId = ServerId.random()): ServerRegistryRecord {
        val saved = SavedServer(id, connection.label, connection, sortOrder = registry.capture().records.size)
        return (registry.insert(saved) as RegistryMutationResult.Committed).capture.find(id)!!
    }
    fun input(connection: Connection, mode: ServerPairingMode = ServerPairingMode.Add(ServerId.random(), connection.label)) =
        ServerPairingInput(mode, connection.origin.value, connection.label, "ABCD-EF23")
    fun prepare(input: ServerPairingInput, repair: RepairPairingSnapshot? = null, admission: () -> Boolean = { true }) =
        service.prepare(input, admission, 1L, repair)
    fun witness(record: ServerRegistryRecord) = ServerConnectionWitness(record.serverId,
        record.credentialRevision, record.credentialIncarnationId, record.connection)
    override fun close() { context.noBackupFilesDir.deleteRecursively() }
}
