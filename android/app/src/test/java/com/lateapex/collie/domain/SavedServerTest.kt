package com.lateapex.collie.domain

import com.lateapex.collie.network.OriginValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SavedServerTest {
    private val origins = OriginValidator()

    @Test
    fun serverIdIsCanonicalRandomUuidAndIndependentOfNameAndOrigin() {
        val firstId = ServerId.random()
        val secondId = ServerId.random()
        val origin = origins.requireValid("https://desktop.example/collie")
        val first = saved(firstId, "Desktop", origin, pairingLabel = "phone one")
        val renamed = saved(firstId, "Workstation", origin, pairingLabel = "phone one")

        assertEquals(firstId, ServerId.parse(firstId.value))
        assertNotEquals(firstId, secondId)
        assertEquals(first.id, renamed.id) // Same stable record identity, independent of its friendly name.
        assertEquals("Desktop", first.friendlyName)
        assertEquals("phone one", first.connection.label)
        assertEquals("Workstation", renamed.friendlyName)
        assertEquals(first.connection.label, renamed.connection.label)
        assertNotEquals(first, renamed)
    }

    @Test
    fun serverIdsAreUniqueAcrossManyFreshAllocationsAndRejectNonCanonicalValues() {
        val ids = List(1_000) { ServerId.random() }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.all { it.value.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) })
        assertEquals(ids.first(), ServerId.parse(ids.first().value))
        listOf("", "desktop", "00000000-0000-0000-0000-000000000000", ids.first().value.uppercase()).forEach {
            assertIllegalArgument { ServerId.parse(it) }
        }
    }

    @Test
    fun differentMountsOnOneHostAreDifferentServers() {
        val desktop = saved(ServerId.random(), "Desktop", origins.requireValid("https://example.test/collie"))
        val admin = saved(ServerId.random(), "Admin", origins.requireValid("https://example.test/admin"))

        assertNotEquals(desktop.normalizedBaseUrl, admin.normalizedBaseUrl)
        assertFalse(desktop.hasSameNormalizedBaseUrl(admin))
    }

    @Test
    fun normalizedEquivalentUrlsAreDuplicateCandidatesIncludingMountNormalization() {
        val firstOrigin = origins.requireValid(" HTTPS://EXAMPLE.test:443/collie ")
        val secondOrigin = origins.requireValid("https://example.test/collie/")
        val first = saved(ServerId.random(), "Desktop", firstOrigin)
        val candidate = saved(ServerId.random(), "Renamed candidate", secondOrigin)

        assertEquals(firstOrigin, secondOrigin)
        assertTrue(first.hasSameNormalizedBaseUrl(candidate))
    }

    @Test
    fun removingAndReAddingTheSameOriginUsesANewIdAndCannotReuseDestinationKeys() {
        val origin = origins.requireValid("https://example.test/collie")
        val old = saved(ServerId.random(), "Desktop", origin)
        val reAdded = saved(ServerId.random(), old.friendlyName, origin)
        val address = PaneAddress(Scope(host = "crew-a", session = "work"), "pane-1")

        assertEquals(old.normalizedBaseUrl, reAdded.normalizedBaseUrl)
        assertNotEquals(old.id, reAdded.id)
        assertNotEquals(
            OwnedPaneAddress(old.id, address).canonicalKey,
            OwnedPaneAddress(reAdded.id, address).canonicalKey,
        )
    }

    @Test
    fun ownedPaneAndWorkspaceKeysAreCanonicalCollisionResistantTuples() {
        val id = ServerId.random()
        val left = OwnedPaneAddress(
            id,
            PaneAddress(Scope(host = "a|b", session = "c"), paneId = "雪/🧪"),
        )
        val right = OwnedPaneAddress(
            id,
            PaneAddress(Scope(host = "a", session = "b|c"), paneId = "雪/🧪"),
        )
        val composedUnicode = OwnedPaneAddress(
            id,
            PaneAddress(Scope(host = "e\u0301", session = "東京|🧪"), paneId = "pane|\uD83D\uDE80"),
        )
        val precomposedUnicode = OwnedPaneAddress(
            id,
            PaneAddress(Scope(host = "é", session = "東京|🧪"), paneId = "pane|\uD83D\uDE80"),
        )
        val workspace = OwnedWorkspaceAddress(id, Scope(host = "a|b", session = "c"), "雪/🧪")

        assertNotEquals(left.canonicalKey, right.canonicalKey)
        assertNotEquals(composedUnicode.canonicalKey, precomposedUnicode.canonicalKey)
        assertNotEquals(left.canonicalKey, workspace.canonicalKey)
        assertEquals(left.canonicalKey, left.copy().canonicalKey)
    }

    @Test
    fun canonicalEncodingDistinguishesNullEmptyDelimitersAndUtf16Values() {
        assertNotEquals(CanonicalOwnedKey.encode("key", listOf(null)), CanonicalOwnedKey.encode("key", listOf("")))
        assertNotEquals(CanonicalOwnedKey.encode("key", listOf(null)), CanonicalOwnedKey.encode("key", listOf("null")))
        assertNotEquals(
            CanonicalOwnedKey.encode("key", listOf("a|b", "c")),
            CanonicalOwnedKey.encode("key", listOf("a", "b|c")),
        )
        assertNotEquals(
            CanonicalOwnedKey.encode("key", listOf("\uD800")),
            CanonicalOwnedKey.encode("key", listOf("\uDC00")),
        )
        assertNotEquals(
            CanonicalOwnedKey.encode("pane", listOf("雪", "🧪")),
            CanonicalOwnedKey.encode("workspace", listOf("雪", "🧪")),
        )
    }

    @Test
    fun savedServerDiagnosticsNeverPrintConnectionToken() {
        val server = saved(
            ServerId.random(),
            "Private workstation",
            origins.requireValid("https://private.example/collie"),
            pairingLabel = "Pixel",
            token = "bearer-secret-should-not-print",
        )

        assertFalse(server.toString().contains("bearer-secret-should-not-print"))
        assertTrue(server.toString().contains("connection=<redacted>"))
        assertFalse(DashboardSelection.OneServer(server.id).toString().contains("bearer-secret-should-not-print"))
    }

    private fun saved(
        id: ServerId,
        name: String,
        origin: CollieOrigin,
        pairingLabel: String = "phone",
        token: String? = "token",
    ) = SavedServer(id, name, Connection(origin, pairingLabel, token))

    private inline fun assertIllegalArgument(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // Expected.
        }
    }
}
