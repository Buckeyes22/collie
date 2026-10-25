package com.lateapex.collie.data

/**
 * Serializes final visible push publication against saved-credential retirement. Credential
 * mutation enters this fence before the registry backend; notification publication never enters
 * repository/coordinator/runtime locks from inside it. In particular, callers may already hold a
 * repository admission lock while clearing an authoritative pairing denial.
 */
internal object CredentialPublicationFence {
    private val lock = Any()
    fun <T> withLock(action: () -> T): T = synchronized(lock) { action() }
}
