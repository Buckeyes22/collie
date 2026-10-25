package com.lateapex.collie

import com.lateapex.collie.data.StartupMigrationStep
import com.lateapex.collie.data.DurableIntentJournal
import com.lateapex.collie.data.reconcileStartupMigration
import com.lateapex.collie.ui.NativePanePins
import com.lateapex.collie.ui.PluginReceiptStore

/** Production startup installs every mandatory reconciliation before exposing credentials. */
internal fun createStartupMigrationSteps(container: AppContainer): List<StartupMigrationStep>? = buildStartupMigrationSteps(container)

/** One binding per durable store; missing or unavailable reconciliation holds recovery. */
internal fun buildStartupMigrationSteps(container: AppContainer): List<StartupMigrationStep> {
    val pins = NativePanePins(container.appContext, container.startupCipher("com.lateapex.collie.pane-pins-migration.v1",
        "collie-pane-pins-migration-v1".encodeToByteArray()))
    val plugins = PluginReceiptStore(container.appContext, migrationCipher = container.startupCipher("com.lateapex.collie.plugin-receipts-migration.v1",
        "collie-plugin-receipts-migration-v1".encodeToByteArray()))
    val chat = DurableIntentJournal(container.appContext, container.startupCipher("com.lateapex.collie.durable-intents.v1"))
    return listOf(
        StartupMigrationStep("retained-content", container.nativePreferences.offlineContentStore::reconcileLegacyExact),
        StartupMigrationStep("legacy-drafts", container.nativePreferences::reconcileLegacyDraftsExact),
        pins.startupMigrationStep(),
        container.queuedSendAttemptStore.startupMigrationStep(),
        StartupMigrationStep("durable-chat", chat::reconcileStartupMigration),
        StartupMigrationStep("launch-intents", container.launchIntentStore::reconcileStartupMigration),
        StartupMigrationStep("layout-intents", container.paneLayoutIntentStore::reconcileStartupMigration),
        StartupMigrationStep("machine-rules") { container.machineRuleAttemptStore.reconcileStartupMigration(it) },
        StartupMigrationStep("agent-custody", container.agentAutomationCustody::reconcileStartupMigration),
        container.scopedControlReceiptStore.startupMigrationStep(),
        plugins.startupMigrationStep(),
        StartupMigrationStep("proxy-identity", container.proxyIdentityStore::reconcileLegacyExact),
        StartupMigrationStep("native-push", container::reconcileNativePushStartup),
        StartupMigrationStep("presentation", container.nativePreferences::reconcilePresentationExact),
    )
}
