package fr.bonamy.sports.core

import com.google.gson.JsonParser
import java.util.Base64
import kotlin.test.*

class PortalPlayerTests {
    @Test fun `portal rejects tampering incomplete messages and invalid keys`() {
        val fixture = javaClass.getResourceAsStream("/streams/portal-player-case.json")!!.bufferedReader().use { JsonParser.parseReader(it).asJsonObject }
        val bytes = Base64.getDecoder().decode(fixture["responseBase64"].asString)
        val key = fixture["key"].asString
        assertEquals(fixture["expectedUrl"].asString, PortalPlayer.decode(bytes, key))
        for (invalid in listOf(ByteArray(0), bytes.copyOf(3), byteArrayOf(10, -1, -1, -1, -1, 127),
            bytes.copyOf().also { it[10] = (it[10].toInt() xor 1).toByte() }, bytes + bytes)) {
            assertFails { PortalPlayer.decode(invalid, key) }
        }
        assertFails { PortalPlayer.decode(bytes, "short") }
        assertFails { PortalPlayer.decode(bytes, "x".repeat(32)) }
    }
}
