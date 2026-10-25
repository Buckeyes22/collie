package com.lateapex.collie.data

import android.content.Context
import android.util.AtomicFile
import android.util.Base64
import java.io.File
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Small local journal with actual file read-back. No SharedPreferences memory map is authority. */
internal class VerifiedEncryptedStateFile<T>(
    context: Context,
    name: String,
    private val cipher: SecretCipher,
    private val serializer: KSerializer<T>,
    private val validate: (T) -> Unit,
) {
    private val file = AtomicFile(File(context.noBackupFilesDir, name))
    val lock: Any = synchronized(locks) { locks.getOrPut(file.baseFile.absolutePath) { Any() } }
    private val json = Json { encodeDefaults = true; explicitNulls = false; ignoreUnknownKeys = false }
    @Volatile internal var beforeCommitForTesting: () -> Unit = {}

    fun read(): T? = synchronized(lock) {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return@synchronized null
        val bytes = file.openRead().use { it.readNBytes(MAX_BYTES + 1) }
        require(bytes.size in 1..MAX_BYTES) { "Encrypted startup state size is invalid" }
        val envelope = json.decodeFromString(Envelope.serializer(), bytes.decodeToString(throwOnInvalidSequence = true))
        require(envelope.schema == 1 && envelope.iv.length in 1..128 && envelope.ciphertext.length in 1..MAX_BYTES)
        val iv = Base64.decode(envelope.iv, Base64.NO_WRAP)
        val encrypted = Base64.decode(envelope.ciphertext, Base64.NO_WRAP)
        require(iv.size in 1..64 && encrypted.size in 1..MAX_CLEAR_BYTES)
        require(Base64.encodeToString(iv, Base64.NO_WRAP) == envelope.iv && Base64.encodeToString(encrypted, Base64.NO_WRAP) == envelope.ciphertext)
        val clear = cipher.decrypt(CipherEnvelope(iv, encrypted))
        require(clear.size <= MAX_CLEAR_BYTES)
        json.decodeFromString(serializer, clear.decodeToString(throwOnInvalidSequence = true)).also(validate)
    }

    fun write(value: T) = synchronized(lock) {
        validate(value)
        val canonical = json.encodeToString(serializer, value)
        val clear = canonical.encodeToByteArray()
        require(clear.size <= MAX_CLEAR_BYTES - 64)
        val encrypted = cipher.encrypt(clear)
        require(encrypted.iv.size in 1..64 && encrypted.ciphertext.size <= MAX_CLEAR_BYTES)
        val bytes = json.encodeToString(Envelope.serializer(), Envelope(1,
            Base64.encodeToString(encrypted.iv, Base64.NO_WRAP), Base64.encodeToString(encrypted.ciphertext, Base64.NO_WRAP))).encodeToByteArray()
        require(bytes.size <= MAX_BYTES)
        beforeCommitForTesting()
        val stream = file.startWrite()
        try { stream.write(bytes); file.finishWrite(stream) }
        catch (failure: Exception) { file.failWrite(stream); throw failure }
        val actual = requireNotNull(read()) { "Encrypted startup state disappeared after commit" }
        check(json.encodeToString(serializer, actual) == canonical) { "Encrypted startup state read-back mismatch" }
    }

    @Serializable private data class Envelope(val schema: Int, val iv: String, val ciphertext: String)
    companion object {
        private const val MAX_CLEAR_BYTES = 256 * 1024
        private const val MAX_BYTES = 384 * 1024
        private val locks = mutableMapOf<String, Any>()
    }
}
