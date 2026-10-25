package com.lateapex.collie.ui

import com.lateapex.collie.data.custodyOwner

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.data.*
import kotlinx.serialization.Serializable

@Serializable private data class DraftMigrationTarget(val legacyKey: String, val sourceDigest: String,
    val textDigest: String, val expiresAt: Long)
@Serializable private data class DraftMigrationProof(val binding: String, val receipt: StartupMigrationStepReceipt,
    val targets: List<DraftMigrationTarget>)
@Serializable private data class PresentationMigrationProof(val binding: String, val receipt: StartupMigrationStepReceipt,
    val sourceDigest: String, val targetDigest: String)

/** Device-local presentation and interaction preferences for the native client. */
class NativePreferences(
    context: Context,
    offlineStoreOverride: com.lateapex.collie.data.OfflineContentStore? = null,
    migrationCipher: SecretCipher = AndroidKeystoreCipher("com.lateapex.collie.preferences-migration.v1"),
    private val now: () -> Long = System::currentTimeMillis,
) {
    enum class ThemeMode(val storedValue: String, val delegateMode: Int) {
        SYSTEM("system", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM),
        LIGHT("light", AppCompatDelegate.MODE_NIGHT_NO),
        DARK("dark", AppCompatDelegate.MODE_NIGHT_YES),
    }

    enum class UiTypeface(val storedValue: String) {
        SYSTEM("system"),
        GROTESK("grotesk"),
        ALDRICH("aldrich"),
    }

    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES,
        Context.MODE_PRIVATE,
    )
    private val draftMigrationProof = VerifiedEncryptedStateFile(context, "draft-startup-migration-v1", migrationCipher,
        DraftMigrationProof.serializer()) { require(it.targets.size <= 64) }
    private val presentationMigrationProof = VerifiedEncryptedStateFile(context, "presentation-startup-migration-v1", migrationCipher,
        PresentationMigrationProof.serializer()) { require(it.receipt.stepId == "presentation") }

    internal fun reconcileLegacyDraftsExact(source: StartupMigrationSource): StartupMigrationStepResult = synchronized(sensitiveContentLock) {
        try {
            val binding = migrationDigest(source.migrationId, source.sourceProof.envelopeDigest,
                source.importedRoute?.routeHash.orEmpty(), source.originalOwner?.storageIdentity.orEmpty())
            val route = source.importedRoute
            var proof = draftMigrationProof.read()
            if (proof == null) {
                val keys = preferences.all.keys.filter { it.startsWith(PANE_DRAFT_PREFIX) }.sorted()
                require(keys.size <= 64)
                val sourceDigests = mutableListOf<String>()
                val targets = mutableListOf<DraftMigrationTarget>()
                for (stored in keys) {
                    val key = stored.removePrefix(PANE_DRAFT_PREFIX)
                    val text = preferences.getString(stored, null) ?: error("Invalid legacy draft")
                    val owner = preferences.getString("$PANE_DRAFT_OWNER_PREFIX$key", null)
                    val savedAt = preferences.getLong("$PANE_DRAFT_SAVED_PREFIX$key", 0)
                    val digest = migrationDigest(key, text, owner.orEmpty(), savedAt.toString())
                    sourceDigests += digest
                    val scope = legacyDraftScope(key, source)
                    if (route == null || scope == null || owner != route.ownerHash || !offlineContentStore.draftsEnabled ||
                        !fitsPaneDraftStore(text) || savedAt <= 0 || savedAt > now() || now() - savedAt >= PANE_DRAFT_TTL_MS ||
                        !offlineContentStore.legacyDraftAllowed(scope)) continue
                    val mapped = scope.copy(savedServerRoute = route)
                    val mappedKey = migratedPaneDraftStorageKey(key, route)
                    val expiresAt = Math.addExact(savedAt, PANE_DRAFT_TTL_MS)
                    when (offlineContentStore.importLegacyDraftExact(mappedKey, text, mapped, expiresAt, migrationDigest(binding, digest))) {
                        RetainedReadDatabase.DraftImportResult.Quarantined -> continue
                        RetainedReadDatabase.DraftImportResult.Unavailable -> error("Legacy draft import requires recovery")
                        RetainedReadDatabase.DraftImportResult.Imported -> Unit
                    }
                    check(offlineContentStore.draft(mappedKey, mapped.owner, mapped) == text)
                    targets += DraftMigrationTarget(key, digest, migrationDigest(text), expiresAt)
                }
                val receipt = StartupMigrationStepReceipt("legacy-drafts", targets.size, keys.size - targets.size,
                    migrationDigest(*sourceDigests.toTypedArray()), migrationDigest(*targets.map { it.legacyKey + it.textDigest }.toTypedArray()))
                proof = DraftMigrationProof(binding, receipt, targets)
                draftMigrationProof.write(proof)
            }
            require(proof.binding == binding)
            for (target in proof.targets) {
                val scope = requireNotNull(legacyDraftScope(target.legacyKey, source)).copy(savedServerRoute = requireNotNull(route))
                if (now() < target.expiresAt) {
                    val text = requireNotNull(offlineContentStore.draft(migratedPaneDraftStorageKey(target.legacyKey, route), scope.owner, scope))
                    require(migrationDigest(text) == target.textDigest)
                }
                val key = target.legacyKey
                val stored = "$PANE_DRAFT_PREFIX$key"
                val ownerKey = "$PANE_DRAFT_OWNER_PREFIX$key"
                val savedKey = "$PANE_DRAFT_SAVED_PREFIX$key"
                val before = listOf(stored, ownerKey, savedKey).associateWith { preferences.all[it] }
                if (before[stored] != null) {
                    val text = before[stored] as? String ?: error("Invalid legacy draft")
                    val owner = before[ownerKey] as? String
                    val savedAt = before[savedKey] as? Long ?: 0L
                    require(migrationDigest(key, text, owner.orEmpty(), savedAt.toString()) == target.sourceDigest)
                } else {
                    require(before[ownerKey] == null || before[ownerKey] == route.ownerHash)
                    require(before[savedKey] == null || before[savedKey] == target.expiresAt - PANE_DRAFT_TTL_MS)
                }
                // Retry needs a successful disk ACK even after a failed commit altered the
                // process preferences map to look empty.
                val committed = try { preferences.edit().remove(stored).remove(ownerKey).remove(savedKey).commit() } catch (_: Exception) { false }
                if (!committed) {
                    val restore = preferences.edit()
                    before.forEach { (name, value) -> when (value) {
                        null -> restore.remove(name)
                        is String -> restore.putString(name, value)
                        is Long -> restore.putLong(name, value)
                        else -> error("Invalid legacy draft metadata")
                    } }
                    try { restore.commit() } catch (_: Exception) { /* Retain failure for a later exact retry. */ }
                    error("Legacy draft cleanup refused")
                }
                require(listOf(stored, ownerKey, savedKey).none(preferences::contains))
            }
            require(draftMigrationProof.read() == proof)
            StartupMigrationStepResult.Reconciled(proof.receipt)
        } catch (_: Exception) { StartupMigrationStepResult.Unavailable }
    }

    internal fun reconcilePresentationExact(source: StartupMigrationSource): StartupMigrationStepResult = synchronized(sensitiveContentLock) {
        try {
            val binding = migrationDigest(source.migrationId, source.sourceProof.envelopeDigest,
                source.importedRoute?.routeHash.orEmpty(), source.originalOwner?.storageIdentity.orEmpty())
            val names = listOf(OPERATOR_TYPEFACE_FAMILY, OPERATOR_TYPEFACE_BASENAME, OPERATOR_TYPEFACE_OWNER,
                OPERATOR_TYPEFACE_SERVER, OPERATOR_TYPEFACE_INCARNATION, OPERATOR_TYPEFACE_HOST,
                OPERATOR_TYPEFACE_SESSION, OPERATOR_TYPEFACE_VIEW_ALL)
            fun snapshot(): Map<String, Any?> = names.associateWith { preferences.all[it] }
            fun digest(values: Map<String, Any?>): String = migrationDigest(*names.map { name ->
                val value = values[name]; "$name:${value?.javaClass?.name.orEmpty()}:${value ?: "<absent>"}"
            }.toTypedArray())
            val prior = presentationMigrationProof.read()
            if (prior != null) {
                require(prior.binding == binding && digest(snapshot()) == prior.targetDigest)
                return@synchronized StartupMigrationStepResult.Reconciled(prior.receipt)
            }
            val before = snapshot()
            val choice = operatorTypefaceSelection
            val route = source.importedRoute
            val matches = choice != null && route != null && choice.ownerFingerprint == route.ownerHash &&
                (choice.serverId == null && choice.credentialIncarnation == null ||
                    choice.serverId == route.serverId.value && choice.credentialIncarnation == route.credentialIncarnation)
            val normalized = if (matches) before + mapOf(OPERATOR_TYPEFACE_SERVER to null, OPERATOR_TYPEFACE_INCARNATION to null) else before
            val sourceDigest = digest(normalized)
            if (matches) {
                val exactRoute = requireNotNull(route)
                val committed = try { preferences.edit().putString(OPERATOR_TYPEFACE_SERVER, exactRoute.serverId.value)
                        .putString(OPERATOR_TYPEFACE_INCARNATION, exactRoute.credentialIncarnation).commit() } catch (_: Exception) { false }
                if (!committed) {
                    val restore = preferences.edit()
                    listOf(OPERATOR_TYPEFACE_SERVER, OPERATOR_TYPEFACE_INCARNATION).forEach { name ->
                        val value = before[name] as? String
                        if (value == null) restore.remove(name) else restore.putString(name, value)
                    }
                    try { restore.commit() } catch (_: Exception) { /* Next retry still needs a fresh ACK. */ }
                    error("Operator font migration refused")
                }
                require(operatorTypefaceSelection?.serverId == exactRoute.serverId.value &&
                    operatorTypefaceSelection?.credentialIncarnation == exactRoute.credentialIncarnation)
            }
            val targetDigest = digest(snapshot())
            val receipt = StartupMigrationStepReceipt("presentation", if (matches) 1 else 0,
                if (!matches && before.values.any { it != null }) 1 else 0, sourceDigest, targetDigest)
            val proof = PresentationMigrationProof(binding, receipt, sourceDigest, targetDigest)
            presentationMigrationProof.write(proof)
            require(presentationMigrationProof.read() == proof)
            StartupMigrationStepResult.Reconciled(receipt)
        } catch (_: Exception) { StartupMigrationStepResult.Unavailable }
    }

    val offlineContentStore: com.lateapex.collie.data.OfflineContentStore by lazy {
        offlineStoreOverride ?: com.lateapex.collie.data.OfflineContentStore.shared(context.applicationContext)
    }
    init {
        val originalPreferences = preferences
        offlineContentStore.registerDraftTargetConsumer(originalPreferences) { scope, blocked ->
            retirePasswordDraftTarget(originalPreferences, scope, blocked)
        }
    }
    internal fun onPasswordDraftsRetired(listener: (com.lateapex.collie.data.PasswordDraftRetirement) -> Unit): AutoCloseable {
        passwordDraftListeners += listener; return AutoCloseable { passwordDraftListeners -= listener }
    }

    /** Local clear notifications carry a revision cutoff, never draft text. Callbacks/ACK are
     * outside both storage and preference locks; an edit committed later survives that event. */
    fun onDraftsCleared(listener: (Long) -> Unit): AutoCloseable {
        draftClearListeners += listener
        return AutoCloseable { draftClearListeners -= listener }
    }
    fun draftRevision(key: String, scope: com.lateapex.collie.data.RetainedReadScope? = null): Long =
        synchronized(sensitiveContentLock) { volatileDraftRevisions[routeDraftKey(key, scope)] ?: 0 }

    fun clearRetainedDrafts(): Boolean {
        val cutoff = draftRevisionClock.get()
        if (!offlineContentStore.clearDrafts()) return false
        synchronized(sensitiveContentLock) {
            volatileDraftRevisions.filterValues { it <= cutoff }.keys.toList().forEach { key ->
                volatileDrafts.remove(key); volatileDraftOwners.remove(key); volatileDraftTimes.remove(key); volatileDraftTargets.remove(key); volatileDraftRoutes.remove(key)
                volatileDraftRevisions.remove(key)
            }
        }
        draftClearListeners.forEach { it(cutoff) }
        return true
    }

    /** Only disambiguates the editable pairing label; never derived from a device identifier. */
    val pairingLabelSuffix: String
        get() = preferences.getString("pairing_label_suffix", null)
            ?: java.util.UUID.randomUUID().toString().takeLast(4).also {
                preferences.edit().putString("pairing_label_suffix", it).apply()
            }

    var themeMode: ThemeMode
        get() {
            val stored = preferences.getString(THEME_MODE, null)
            return ThemeMode.entries.firstOrNull { it.storedValue == stored } ?: ThemeMode.SYSTEM
        }
        set(value) {
            preferences.edit().putString(THEME_MODE, value.storedValue).apply()
        }

    var hapticsEnabled: Boolean
        get() = preferences.getBoolean(HAPTICS_ENABLED, true)
        set(value) {
            preferences.edit().putBoolean(HAPTICS_ENABLED, value).apply()
        }

    /** Gates [com.lateapex.collie.diagnostics.DiagnosticsRecorder]; capture is opt-in because
     * network bodies include terminal content. Existing explicit preferences are preserved. */
    var diagnosticsEnabled: Boolean
        get() = preferences.getBoolean(DIAGNOSTICS_ENABLED, false)
        set(value) {
            preferences.edit().putBoolean(DIAGNOSTICS_ENABLED, value).apply()
        }

    var terminalFontSize: Int
        get() = preferences.getInt(TERMINAL_FONT_SIZE, 10).coerceIn(9, 16)
        set(value) {
            preferences.edit().putInt(TERMINAL_FONT_SIZE, value.coerceIn(9, 16)).apply()
        }

    var draftFontSize: Int
        get() = preferences.getInt(DRAFT_FONT_SIZE, 14).coerceIn(13, 16)
        set(value) {
            preferences.edit().putInt(DRAFT_FONT_SIZE, value.coerceIn(13, 16)).apply()
        }

    var uiTypeface: UiTypeface
        get() = UiTypeface.entries.firstOrNull { it.storedValue == preferences.getString(UI_TYPEFACE, null) }
            ?: UiTypeface.ALDRICH
        set(value) { preferences.edit().putString(UI_TYPEFACE, value.storedValue).apply() }

    data class OperatorTypefaceSelection(
        val family: String, val basename: String, val ownerFingerprint: String,
        val serverId: String? = null, val credentialIncarnation: String? = null,
        val scope: com.lateapex.collie.domain.Scope = com.lateapex.collie.domain.Scope(),
    ) {
        fun matches(actor: com.lateapex.collie.data.ScopedReadContext): Boolean =
            ownerFingerprint == actor.custodyOwner.storageIdentity && scope == actor.requestScope &&
                (if (serverId == null) actor.committedServerId == null && credentialIncarnation == null
                else actor.committedServerId?.value == serverId && actor.connectionIncarnation == credentialIncarnation)
    }

    val operatorTypefaceSelection: OperatorTypefaceSelection?
        get() {
            return synchronized(operatorTypefaceLock) {
                val family = preferences.getString(OPERATOR_TYPEFACE_FAMILY, null) ?: return@synchronized null
                val basename = preferences.getString(OPERATOR_TYPEFACE_BASENAME, null) ?: return@synchronized null
                val owner = preferences.getString(OPERATOR_TYPEFACE_OWNER, null) ?: return@synchronized null
                OperatorTypefaceSelection(family, basename, owner,
                    preferences.getString(OPERATOR_TYPEFACE_SERVER, null), preferences.getString(OPERATOR_TYPEFACE_INCARNATION, null),
                    com.lateapex.collie.domain.Scope(preferences.getString(OPERATOR_TYPEFACE_HOST, null),
                        preferences.getString(OPERATOR_TYPEFACE_SESSION, null), preferences.getBoolean(OPERATOR_TYPEFACE_VIEW_ALL, false)),
                ).takeIf { validOperatorTypefaceSelection(it) }
            }
        }

    fun selectOperatorTypeface(family: String, basename: String, ownerFingerprint: String,
        serverId: String? = null, credentialIncarnation: String? = null,
        scope: com.lateapex.collie.domain.Scope = com.lateapex.collie.domain.Scope(),
    ): Boolean {
        val selection = OperatorTypefaceSelection(family, basename, ownerFingerprint, serverId, credentialIncarnation, scope)
        if (!validOperatorTypefaceSelection(selection)) return false
        return synchronized(operatorTypefaceLock) { preferences.edit()
            .putString(OPERATOR_TYPEFACE_FAMILY, family)
            .putString(OPERATOR_TYPEFACE_BASENAME, basename)
            .putString(OPERATOR_TYPEFACE_OWNER, ownerFingerprint)
            .putString(OPERATOR_TYPEFACE_SERVER, serverId).putString(OPERATOR_TYPEFACE_INCARNATION, credentialIncarnation)
            .putString(OPERATOR_TYPEFACE_HOST, scope.host).putString(OPERATOR_TYPEFACE_SESSION, scope.session)
            .putBoolean(OPERATOR_TYPEFACE_VIEW_ALL, scope.viewAll)
            .commit() }
    }

    fun clearOperatorTypeface() {
        synchronized(operatorTypefaceLock) { preferences.edit().remove(OPERATOR_TYPEFACE_FAMILY).remove(OPERATOR_TYPEFACE_BASENAME)
            .remove(OPERATOR_TYPEFACE_OWNER).remove(OPERATOR_TYPEFACE_SERVER).remove(OPERATOR_TYPEFACE_INCARNATION)
            .remove(OPERATOR_TYPEFACE_HOST).remove(OPERATOR_TYPEFACE_SESSION).remove(OPERATOR_TYPEFACE_VIEW_ALL).apply() }
    }

    /** Cold local cleanup requires the persisted original route, never the current font owner. */
    internal fun retireSavedServerPresentation(route: SavedServerCustodyRoute): Boolean {
        var retiredSelection: OperatorTypefaceSelection? = null
        return try {
            retireSavedServerContent(route)
            synchronized(operatorTypefaceLock) {
                fun matchesOriginal(): Boolean =
                    preferences.getString(OPERATOR_TYPEFACE_SERVER, null) == route.serverId.value &&
                        preferences.getString(OPERATOR_TYPEFACE_INCARNATION, null) == route.credentialIncarnation &&
                        preferences.getString(OPERATOR_TYPEFACE_OWNER, null) == route.ownerHash
                val nonce = java.util.UUID.randomUUID().toString()
                val editor = preferences.edit().putString(PRESENTATION_RETIREMENT_ACK, nonce)
                if (matchesOriginal()) {
                    retiredSelection = operatorTypefaceSelection
                    listOf(OPERATOR_TYPEFACE_FAMILY, OPERATOR_TYPEFACE_BASENAME, OPERATOR_TYPEFACE_OWNER,
                        OPERATOR_TYPEFACE_SERVER, OPERATOR_TYPEFACE_INCARNATION, OPERATOR_TYPEFACE_HOST,
                        OPERATOR_TYPEFACE_SESSION, OPERATOR_TYPEFACE_VIEW_ALL).forEach(editor::remove)
                }
                // A fresh bounded value forces a real write even after a previous false/throw
                // applied removals to SharedPreferences memory. Missing keys alone are no ACK.
                check(editor.commit()) { "Saved presentation cleanup needs storage recovery" }
                check(preferences.getString(PRESENTATION_RETIREMENT_ACK, null) == nonce && !matchesOriginal())
            }
            true
        } catch (_: Exception) { false }
        finally { retiredSelection?.let(PreferredTypeface::clearLoadedOperatorForSelection) }
    }

    var handsFreeEnabled: Boolean
        get() = preferences.getBoolean(HANDS_FREE_ENABLED, false)
        set(value) {
            preferences.edit().putBoolean(HANDS_FREE_ENABLED, value).apply()
        }

    var dashboardRecentOpen: Boolean
        get() = preferences.getBoolean(DASHBOARD_RECENT_OPEN, true)
        set(value) { preferences.edit().putBoolean(DASHBOARD_RECENT_OPEN, value).apply() }

    var dashboardRecentNewest: Boolean
        get() = preferences.getString(DASHBOARD_RECENT_SORT, "newest") != "oldest"
        set(value) {
            preferences.edit().putString(DASHBOARD_RECENT_SORT, if (value) "newest" else "oldest").apply()
        }

    var dashboardSpacesOpen: Boolean?
        get() = if (preferences.contains(DASHBOARD_SPACES_OPEN)) {
            preferences.getBoolean(DASHBOARD_SPACES_OPEN, true)
        } else {
            null
        }
        set(value) {
            val editor = preferences.edit()
            if (value == null) editor.remove(DASHBOARD_SPACES_OPEN) else editor.putBoolean(DASHBOARD_SPACES_OPEN, value)
            editor.apply()
        }

    /** Bounded Changes discovery depth; the bridge supports values 1 through 4. */
    var changesDepth: Int
        get() = preferences.getInt(CHANGES_DEPTH, 2).coerceIn(1, 4)
        set(value) { preferences.edit().putInt(CHANGES_DEPTH, value.coerceIn(1, 4)).apply() }

    /** Include nested repositories in Changes discovery. */
    var changesNested: Boolean
        get() = preferences.getBoolean(CHANGES_NESTED, true)
        set(value) { preferences.edit().putBoolean(CHANGES_NESTED, value).apply() }

    var dashboardLaunchOpen: Boolean?
        get() = if (preferences.contains(DASHBOARD_LAUNCH_OPEN)) {
            preferences.getBoolean(DASHBOARD_LAUNCH_OPEN, true)
        } else {
            null
        }
        set(value) {
            val editor = preferences.edit()
            if (value == null) editor.remove(DASHBOARD_LAUNCH_OPEN) else editor.putBoolean(DASHBOARD_LAUNCH_OPEN, value)
            editor.apply()
        }

    var dashboardShellsOpen: Boolean?
        get() = if (preferences.contains(DASHBOARD_SHELLS_OPEN)) {
            preferences.getBoolean(DASHBOARD_SHELLS_OPEN, true)
        } else {
            null
        }
        set(value) {
            val editor = preferences.edit()
            if (value == null) editor.remove(DASHBOARD_SHELLS_OPEN) else editor.putBoolean(DASHBOARD_SHELLS_OPEN, value)
            editor.apply()
        }

    var paneStripsVisible: Boolean
        get() = preferences.getBoolean(PANE_STRIPS_VISIBLE, true)
        set(value) {
            preferences.edit().putBoolean(PANE_STRIPS_VISIBLE, value).apply()
        }

    var dashboardScope: Scope
        get() {
            val viewAll = preferences.getBoolean(DASHBOARD_SCOPE_VIEW_ALL, false)
            return Scope(
                host = preferences.getString(DASHBOARD_SCOPE_HOST, null)?.takeIf(String::isNotBlank),
                session = preferences.getString(DASHBOARD_SCOPE_SESSION, null)
                    ?.takeIf(String::isNotBlank)
                    ?.takeUnless { viewAll },
                viewAll = viewAll,
            )
        }
        set(value) {
            preferences.edit().apply {
                if (value.host == null) remove(DASHBOARD_SCOPE_HOST)
                else putString(DASHBOARD_SCOPE_HOST, value.host)
                if (value.session == null || value.viewAll) remove(DASHBOARD_SCOPE_SESSION)
                else putString(DASHBOARD_SCOPE_SESSION, value.session)
                putBoolean(DASHBOARD_SCOPE_VIEW_ALL, value.viewAll)
            }.apply()
        }

    fun paneDraft(key: String, owner: com.lateapex.collie.data.ScopedCustodyOwner? = null,
        scope: com.lateapex.collie.data.RetainedReadScope? = null, localIdentity: String? = null): String = synchronized(sensitiveContentLock) {
        val custodyKey = routeDraftKey(key, scope)
        val identity = owner?.storageIdentity ?: localIdentity
        if (custodyKey in passwordBlockedKeys || scope?.target?.let { it in passwordBlockedTargets } == true) return@synchronized ""
        // Retirement may come through another facade while process-global draft copies remain.
        // Consult durable custody before exposing RAM, not only when persisting a new draft.
        if (scope?.savedServerRoute != null && (owner != scope.owner || !offlineContentStore.draftTargetAllowed(scope))) return@synchronized ""
        val savedOwner = volatileDraftOwners[custodyKey]
        if (savedOwner != null && identity != null && savedOwner != identity) return@synchronized ""
        volatileDrafts[custodyKey]?.let {
            if (scope != null && volatileDraftTargets[custodyKey] != scope.target) return@synchronized ""
            val time = volatileDraftTimes[custodyKey] ?: now()
            if (now() >= time && now() - time <= PANE_DRAFT_TTL_MS) return@synchronized it
            volatileDrafts.remove(custodyKey); volatileDraftOwners.remove(custodyKey); volatileDraftTimes.remove(custodyKey); volatileDraftTargets.remove(custodyKey); volatileDraftRoutes.remove(custodyKey)
        }
        if (owner != null && scope != null) offlineContentStore.draft(custodyKey, owner, scope)?.let { return@synchronized it }
        // Existing plaintext is not silently migrated or destroyed by installing this release.
        // Its exact old key remains readable; owned mismatches never become a successor's draft.
        val legacyOwner = preferences.getString("$PANE_DRAFT_OWNER_PREFIX$custodyKey", null)
        if (scope?.savedServerRoute != null || custodyKey in passwordRetiredLegacyKeys || scope != null && !offlineContentStore.legacyDraftAllowed(scope)) return@synchronized ""
        if (identity != null && legacyOwner != null && legacyOwner != identity) return@synchronized ""
        val savedAt = preferences.getLong("$PANE_DRAFT_SAVED_PREFIX$custodyKey", 0L)
        if (savedAt != 0L && (now() < savedAt || now() - savedAt > PANE_DRAFT_TTL_MS)) return@synchronized ""
        preferences.getString("$PANE_DRAFT_PREFIX$custodyKey", "").orEmpty()
    }

    fun savePaneDraft(
        key: String, value: String, owner: com.lateapex.collie.data.ScopedCustodyOwner? = null,
        scope: com.lateapex.collie.data.RetainedReadScope? = null, localIdentity: String? = null,
        current: () -> Boolean = { true },
    ) = synchronized(sensitiveContentLock) {
        val custodyKey = routeDraftKey(key, scope)
        if (!current()) return@synchronized
        if (scope?.savedServerRoute != null && owner != scope.owner) return@synchronized
        if (value.isNotBlank() && (custodyKey in passwordBlockedKeys || scope?.target?.let { it in passwordBlockedTargets } == true ||
            scope != null && !offlineContentStore.draftTargetAllowed(scope))) return@synchronized
        volatileDraftRevisions[custodyKey] = draftRevisionClock.incrementAndGet()
        if (value.isBlank()) {
            volatileDrafts.remove(custodyKey); volatileDraftOwners.remove(custodyKey); volatileDraftTimes.remove(custodyKey); volatileDraftTargets.remove(custodyKey); volatileDraftRoutes.remove(custodyKey)
            if (owner != null) offlineContentStore.removeDraft(custodyKey, owner, scope?.savedServerRoute)
            // Editing/clearing this exact legacy entry is an explicit user action, not migration.
            preferences.edit().remove("$PANE_DRAFT_PREFIX$custodyKey").remove("$PANE_DRAFT_SAVED_PREFIX$custodyKey").remove("$PANE_DRAFT_OWNER_PREFIX$custodyKey").commit()
            return@synchronized
        }
        volatileDrafts[custodyKey] = value; volatileDraftTimes[custodyKey] = now()
        val identity = owner?.storageIdentity ?: localIdentity
        if (identity == null) volatileDraftOwners.remove(custodyKey) else volatileDraftOwners[custodyKey] = identity
        if (scope == null) volatileDraftTargets.remove(custodyKey) else volatileDraftTargets[custodyKey] = scope.target
        if (scope?.savedServerRoute == null) volatileDraftRoutes.remove(custodyKey) else volatileDraftRoutes[custodyKey] = scope.savedServerRoute
        if (owner != null && fitsPaneDraftStore(value) && offlineContentStore.draftsEnabled &&
            offlineContentStore.saveDraft(custodyKey, value, owner, scope, current)) {
            // New writes are ciphertext only. A failed disk ACK never deletes a legacy source.
            preferences.edit().remove("$PANE_DRAFT_PREFIX$custodyKey").remove("$PANE_DRAFT_SAVED_PREFIX$custodyKey").remove("$PANE_DRAFT_OWNER_PREFIX$custodyKey").commit()
        }
    }

    val legacyDraftCount: Int get() = preferences.all.keys.count { it.startsWith(PANE_DRAFT_PREFIX) }

    /** Explicit consent migrates only entries whose existing owner matches this original owner.
     * Unknown legacy ownership remains intact for a separate deliberate discard choice. */
    fun migrateLegacyDrafts(
        owner: com.lateapex.collie.data.ScopedCustodyOwner,
        scope: com.lateapex.collie.data.RetainedReadScope? = null,
        current: () -> Boolean,
    ): Boolean = synchronized(sensitiveContentLock) {
        if (!offlineContentStore.draftsEnabled || !current() || scope == null || scope.owner != owner || scope.subject == null || scope.viewAll || scope.savedServerRoute != null) return@synchronized false
        if (!offlineContentStore.legacyDraftAllowed(scope)) return@synchronized false
        val components = listOf(owner.origin, owner.pairedDeviceIdentity, scope.host.orEmpty(), scope.session.orEmpty(), requireNotNull(scope.subject))
        // Unknown old formats, hashes or ambiguous delimiters do not prove a pane target.
        if (components.any { it.contains('|') }) return@synchronized false
        val exactKey = components.joinToString("|")
        var success = true
        for (storedKey in preferences.all.keys.filter { it.startsWith(PANE_DRAFT_PREFIX) }) {
            val key = storedKey.removePrefix(PANE_DRAFT_PREFIX)
            if (key != exactKey) continue
            if (preferences.getString("$PANE_DRAFT_OWNER_PREFIX$key", null) != owner.storageIdentity) continue
            val value = preferences.getString(storedKey, null) ?: continue
            val savedAt = preferences.getLong("$PANE_DRAFT_SAVED_PREFIX$key", now())
            if (!fitsPaneDraftStore(value) || savedAt > now() || now() - savedAt > PANE_DRAFT_TTL_MS) continue
            if (!offlineContentStore.saveDraft(key, value, owner, scope, current)) { success = false; continue }
            if (!preferences.edit().remove(storedKey).remove("$PANE_DRAFT_SAVED_PREFIX$key").remove("$PANE_DRAFT_OWNER_PREFIX$key").commit()) success = false
        }
        success
    }

    fun discardLegacyDrafts(): Boolean = synchronized(sensitiveContentLock) {
        val editor = preferences.edit()
        preferences.all.keys.filter { it.startsWith(PANE_DRAFT_PREFIX) || it.startsWith(PANE_DRAFT_SAVED_PREFIX) || it.startsWith(PANE_DRAFT_OWNER_PREFIX) }.forEach(editor::remove)
        editor.commit()
    }

    /** Explicit clear retires encrypted and volatile content; cosmetic preferences survive. */
    fun clearSensitiveContent() {
        check(offlineContentStore.clearDrafts()) { "Unable to clear encrypted drafts" }
        synchronized(sensitiveContentLock) {
        check(discardLegacyDrafts()) { "Unable to clear legacy drafts" }
        volatileDrafts.clear(); volatileDraftOwners.clear(); volatileDraftTimes.clear(); volatileDraftTargets.clear(); volatileDraftRoutes.clear()
        }
    }

    fun retireSensitiveContent(owner: com.lateapex.collie.data.ScopedCustodyOwner) {
        check(offlineContentStore.retireOwner(owner)) { "Unable to retire encrypted content" }
        synchronized(sensitiveContentLock) {
        val identity = owner.storageIdentity
        val diskKeys = preferences.all.keys.filter { it.startsWith(PANE_DRAFT_PREFIX) }.map { it.removePrefix(PANE_DRAFT_PREFIX) }
        val retired = (diskKeys + volatileDrafts.keys).filter { key ->
            val stored = volatileDraftOwners[key] ?: preferences.getString("$PANE_DRAFT_OWNER_PREFIX$key", null)
            volatileDraftRoutes[key] == null && (stored == null || stored == identity)
        }.toSet()
        val editor = preferences.edit()
        retired.forEach { key -> editor.remove("$PANE_DRAFT_PREFIX$key").remove("$PANE_DRAFT_SAVED_PREFIX$key").remove("$PANE_DRAFT_OWNER_PREFIX$key") }
        check(editor.commit()) { "Unable to retire original-owner pane drafts" }
        retired.forEach { volatileDrafts.remove(it); volatileDraftOwners.remove(it); volatileDraftTimes.remove(it); volatileDraftTargets.remove(it) }
        }
    }

    /** Retires only process-local draft copies that carry the exact saved-server route. */
    fun retireSavedServerContent(route: com.lateapex.collie.data.SavedServerCustodyRoute) {
        check(offlineContentStore.retireSavedServer(route)) { "Unable to retire saved-server content" }
        val routePrefix = "draft:server-route:v1:${route.routeHash}:${route.ownerHash}:"
        synchronized(sensitiveContentLock) {
            val keys = (preferences.all.keys.filter { it.startsWith(PANE_DRAFT_PREFIX) }
                .map { it.removePrefix(PANE_DRAFT_PREFIX) } + volatileDrafts.keys)
                .filter { volatileDraftRoutes[it] == route || it.startsWith(routePrefix) }.toSet()
            val editor = preferences.edit()
            keys.forEach { key ->
                editor.remove("$PANE_DRAFT_PREFIX$key").remove("$PANE_DRAFT_SAVED_PREFIX$key").remove("$PANE_DRAFT_OWNER_PREFIX$key")
                volatileDrafts.remove(key); volatileDraftOwners.remove(key); volatileDraftTimes.remove(key)
                volatileDraftTargets.remove(key); volatileDraftRoutes.remove(key); volatileDraftRevisions.remove(key)
            }
            check(editor.commit()) { "Unable to retire saved-server volatile drafts" }
        }
    }

    fun fitsPaneDraftStore(value: String): Boolean = value.length <= MAX_PERSISTED_DRAFT_CHARS

    fun applyTheme() {
        AppCompatDelegate.setDefaultNightMode(themeMode.delegateMode)
    }

    companion object {
        internal const val PREFERENCES = "collie_native_preferences"
        internal const val THEME_MODE = "theme_mode"
        internal const val HAPTICS_ENABLED = "haptics_enabled"
        internal const val DIAGNOSTICS_ENABLED = "diagnostics_enabled"
        internal const val TERMINAL_FONT_SIZE = "terminal_font_size"
        internal const val DRAFT_FONT_SIZE = "draft_font_size"
        internal const val UI_TYPEFACE = "ui_typeface"
        internal const val OPERATOR_TYPEFACE_FAMILY = "operator_typeface_family"
        internal const val OPERATOR_TYPEFACE_BASENAME = "operator_typeface_basename"
        internal const val OPERATOR_TYPEFACE_OWNER = "operator_typeface_owner"
        internal const val OPERATOR_TYPEFACE_SERVER = "operator_typeface_server"
        internal const val OPERATOR_TYPEFACE_INCARNATION = "operator_typeface_incarnation"
        internal const val OPERATOR_TYPEFACE_HOST = "operator_typeface_host"
        internal const val OPERATOR_TYPEFACE_SESSION = "operator_typeface_session"
        internal const val OPERATOR_TYPEFACE_VIEW_ALL = "operator_typeface_view_all"
        private const val PRESENTATION_RETIREMENT_ACK = "saved_presentation_retirement_ack"
        private val operatorTypefaceLock = Any()
        internal const val HANDS_FREE_ENABLED = "hands_free_enabled"
        internal const val PANE_DRAFT_PREFIX = "pane_draft:"
        internal const val PANE_DRAFT_SAVED_PREFIX = "pane_draft_saved:"
        internal const val MAX_PERSISTED_DRAFT_CHARS = 8_192
        internal const val PANE_DRAFT_TTL_MS = 48L * 60L * 60L * 1_000L
        internal const val DASHBOARD_RECENT_OPEN = "dashboard_recent_open"
        internal const val DASHBOARD_RECENT_SORT = "dashboard_recent_sort"
        internal const val DASHBOARD_SPACES_OPEN = "dashboard_spaces_open"
        internal const val CHANGES_DEPTH = "changes_depth"
        internal const val CHANGES_NESTED = "changes_nested"
        internal const val DASHBOARD_LAUNCH_OPEN = "dashboard_launch_open"
        internal const val DASHBOARD_SHELLS_OPEN = "dashboard_shells_open"
        internal const val PANE_STRIPS_VISIBLE = "pane_strips_visible"
        internal const val DASHBOARD_SCOPE_HOST = "dashboard_scope_host"
        internal const val DASHBOARD_SCOPE_SESSION = "dashboard_scope_session"
        internal const val DASHBOARD_SCOPE_VIEW_ALL = "dashboard_scope_view_all"
        private val sensitiveContentLock = Any()
        private val volatileDraftOwners = mutableMapOf<String, String>()
        private const val PANE_DRAFT_OWNER_PREFIX = "pane_draft_owner:"
        private val volatileDrafts = mutableMapOf<String, String>()
        private val volatileDraftTimes = mutableMapOf<String, Long>()
        private val volatileDraftTargets = mutableMapOf<String, String>()
        private val volatileDraftRoutes = mutableMapOf<String, com.lateapex.collie.data.SavedServerCustodyRoute>()
        private val passwordBlockedTargets = mutableSetOf<String>()
        private val passwordBlockedKeys = mutableSetOf<String>()
        private val passwordRetiredLegacyKeys = mutableSetOf<String>()
        private val passwordDraftListeners = java.util.concurrent.CopyOnWriteArrayList<(com.lateapex.collie.data.PasswordDraftRetirement) -> Unit>()
        private val volatileDraftRevisions = mutableMapOf<String, Long>()
        private val draftRevisionClock = java.util.concurrent.atomic.AtomicLong()
        private val draftClearListeners = java.util.concurrent.CopyOnWriteArrayList<(Long) -> Unit>()

        private fun retirePasswordDraftTarget(preferences: android.content.SharedPreferences,
            scope: com.lateapex.collie.data.RetainedReadScope, blocked: Boolean): Boolean {
            val identity = scope.owner.storageIdentity
            val components = listOf(scope.owner.origin, scope.owner.pairedDeviceIdentity, scope.host.orEmpty(), scope.session.orEmpty(), scope.subject.orEmpty())
            val exactKey = components.takeIf { scope.savedServerRoute == null && scope.subject != null && it.none { value -> value.contains('|') } }?.joinToString("|")
            var legacyDeleted = true
            val cutoff = synchronized(sensitiveContentLock) {
                if (!blocked) {
                    passwordBlockedTargets.remove(scope.target); exactKey?.let(passwordBlockedKeys::remove)
                    return true
                }
                passwordBlockedTargets += scope.target
                exactKey?.let { passwordBlockedKeys += it; passwordRetiredLegacyKeys += it }
                val keys = volatileDrafts.keys.filter { key -> volatileDraftOwners[key] == identity &&
                    (volatileDraftTargets[key] == scope.target || key == exactKey) }
                keys.forEach { key -> volatileDrafts.remove(key); volatileDraftOwners.remove(key); volatileDraftTimes.remove(key); volatileDraftTargets.remove(key); volatileDraftRoutes.remove(key) }
                if (exactKey != null && preferences.getString("$PANE_DRAFT_OWNER_PREFIX$exactKey", null) == identity) {
                    // Only this proved original legacy key is retired; failure is quarantined by
                    // the durable target legacy-retired flag and cannot resurrect after clean read.
                    legacyDeleted = preferences.edit().remove("$PANE_DRAFT_PREFIX$exactKey").remove("$PANE_DRAFT_SAVED_PREFIX$exactKey")
                        .remove("$PANE_DRAFT_OWNER_PREFIX$exactKey").commit()
                }
                draftRevisionClock.get()
            }
            val event = com.lateapex.collie.data.PasswordDraftRetirement(scope, cutoff)
            passwordDraftListeners.forEach { it(event) } // ACK/cancel never under RAM/storage locks.
            return legacyDeleted
        }
    }

    private fun validOperatorTypefaceSelection(value: OperatorTypefaceSelection): Boolean =
        value.family.matches(Regex("^[A-Za-z0-9][A-Za-z0-9 ._-]{0,63}$")) &&
            value.family.lowercase() !in setOf("serif", "sans-serif", "monospace", "cursive", "fantasy", "system-ui", "math", "inherit", "initial", "unset", "revert", "revert-layer") &&
            value.basename.length in 1..128 && !value.basename.startsWith(".") && value.basename.endsWith(".woff2") &&
            value.basename.none { it == '/' || it == '\\' || it == '\u0000' } && value.ownerFingerprint.matches(Regex("[0-9a-f]{64}")) &&
            (if (value.serverId == null) value.credentialIncarnation == null else
                runCatching { com.lateapex.collie.domain.ServerId.parse(value.serverId) }.isSuccess &&
                    value.credentialIncarnation?.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) == true) &&
            listOf(value.scope.host, value.scope.session).all { it == null || it.length in 1..512 && it.none(Char::isISOControl) }

    private fun routeDraftKey(key: String, scope: com.lateapex.collie.data.RetainedReadScope?): String =
        scope?.savedServerRoute?.let { "draft:server-route:v1:${it.routeHash}:${it.ownerHash}:$key" } ?: key
}
