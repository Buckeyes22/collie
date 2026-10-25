package com.lateapex.collie.ui

import com.lateapex.collie.CollieApplication
import com.lateapex.collie.AppContainer
import com.lateapex.collie.data.AgentFixtureCipher
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.multiserver.MultiEndpointHttpsFixture

/** Intentional migration-source fixture only; callers must seed before real startup runs. */
internal fun seedLegacyMigrationSource(application: CollieApplication, connection: Connection) {
    check(application.container.startupState == com.lateapex.collie.data.StartupMigrationState.Dormant) {
        "Legacy migration input must be seeded before startup migration"
    }
    application.container.legacyMigrationSource.save(connection)
}

/** Historical call sites now verify the Ready graph's original authenticated fixture cipher. */
internal fun installControlReceiptFixtureCipher(container: com.lateapex.collie.AppContainer) {
    check(container.startupState is com.lateapex.collie.data.StartupMigrationState.Ready)
}

/**
 * A real Ready application graph constructed with its controlled HTTPS client before startup.
 * This app deliberately does not install the compatibility Activity envelope/response adapter:
 * wire tests must provide an explicit owner envelope and use the production lane API/transport.
 */
class ControlledHttpsFixtureApplication : CollieApplication() {
    internal val https by lazy { MultiEndpointHttpsFixture() }
    override fun createContainer(): AppContainer = AppContainer(this, AgentFixtureCipher(), https.client)
}
