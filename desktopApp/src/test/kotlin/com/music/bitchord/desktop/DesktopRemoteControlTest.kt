package com.music.bitchord.desktop

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopRemoteControlTest {

    @Test
    fun aBareRelayHostnameIsTlsOn443() {
        val address = DesktopRemoteRelay.parseAddress("remote.gaspol.men")
        assertEquals("remote.gaspol.men", address.host)
        assertEquals(443, address.port)
        assertEquals(true, address.useTls)
    }

    @Test
    fun aPastedBrowserUrlParsesToItsHost() {
        val address = DesktopRemoteRelay.parseAddress("https://remote.gaspol.men/r/token/")
        assertEquals("remote.gaspol.men", address.host)
        assertEquals(443, address.port)
        assertEquals(true, address.useTls)
    }

    @Test
    fun aWsAddressDialsPlaintextAndHonoursItsPort() {
        val address = DesktopRemoteRelay.parseAddress("ws://192.168.1.20:8890")
        assertEquals("192.168.1.20", address.host)
        assertEquals(8890, address.port)
        assertEquals(false, address.useTls)
    }

    @Test
    fun anEmptyAddressFallsBackToTheDefaults() {
        val address = DesktopRemoteRelay.parseAddress("ws://")
        assertEquals("remote.gaspol.men", address.host)
        assertEquals(443, address.port)
        assertEquals(true, address.useTls)
    }

    @Test
    fun muxFramesRoundTrip() {
        val payload = "hello".toByteArray()
        val decoded = DesktopRemoteRelay.muxDecode(
            DesktopRemoteRelay.muxEncode(0x01020304, DesktopRemoteRelay.MUX_DATA, payload),
        )
        assertEquals(0x01020304, decoded?.id)
        assertEquals(DesktopRemoteRelay.MUX_DATA, decoded?.type)
        assertContentEquals(payload, decoded?.payload)
        assertNull(DesktopRemoteRelay.muxDecode(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun theCustomPinWinsThenTheSavedOne() {
        assertEquals("1234", pickRemotePin(custom = "1234", persistent = true, saved = "9999"))
        assertEquals("9999", pickRemotePin(custom = "", persistent = true, saved = "9999"))
        assertNull(pickRemotePin(custom = "", persistent = false, saved = "9999"))
        assertNull(pickRemotePin(custom = "", persistent = true, saved = ""))
    }

    @Test
    fun namesAreTrimmedCappedAndNeverEmpty() {
        assertEquals("Guest", sanitizeRemoteName(null))
        assertEquals("Guest", sanitizeRemoteName("   "))
        assertEquals("Dion", sanitizeRemoteName("  Dion  "))
        assertEquals(24, sanitizeRemoteName("x".repeat(40)).length)
    }

    @Test
    fun attributionConsumesDuplicatesInOrderAndDropsTheGone() {
        val (labels, kept) = attributeRemoteIds(
            queueIds = listOf("a", "b", "a"),
            entries = listOf("a" to "Dion", "gone" to "Irene", "a" to "Irene"),
        )
        assertEquals(listOf("Dion", null, "Irene"), labels)
        assertEquals(listOf("a" to "Dion", "a" to "Irene"), kept)
    }

    @Test
    fun browseKindsResolveByKindThenPrefix() {
        assertEquals("artist", resolveRemoteBrowseKind("UC123", ""))
        assertEquals("album", resolveRemoteBrowseKind("VLOLAK5uy_x", ""))
        assertEquals("album", resolveRemoteBrowseKind("MPREb_x", ""))
        assertEquals("playlist", resolveRemoteBrowseKind("VLPL123", ""))
        assertEquals("artist", resolveRemoteBrowseKind("VLPL123", "artist"))
    }
}
