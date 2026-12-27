package dev.projectlink.prototype.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class PingPongProtocolTest {

    @Test
    fun encodeAndDecodePing_roundTrips() {
        val ping = PrototypeMessage.Ping(sequence = 7L, sentAtEpochMs = 1_700_000_000_000L)
        val encoded = PingPongProtocol.encode(ping)

        assertTrue(encoded.size <= PingPongProtocol.MAX_PAYLOAD_BYTES)
        val decoded = PingPongProtocol.decode(encoded)
        assertTrue(decoded.isSuccess)
        assertEquals(ping, decoded.getOrThrow())
    }

    @Test
    fun encodeAndDecodePong_roundTrips() {
        val pong = PrototypeMessage.Pong(
            sequence = 42L,
            echoedSentAtEpochMs = 1_700_000_000_100L,
            respondedAtEpochMs = 1_700_000_000_125L,
        )
        val encoded = PingPongProtocol.encode(pong)

        assertTrue(encoded.size <= PingPongProtocol.MAX_PAYLOAD_BYTES)
        val decoded = PingPongProtocol.decode(encoded)
        assertTrue(decoded.isSuccess)
        assertEquals(pong, decoded.getOrThrow())
    }

    @Test
    fun decode_rejectsEmptyPayload() {
        assertTrue(PingPongProtocol.decode(ByteArray(0)).isFailure)
    }

    @Test
    fun decode_rejectsOversizedPayload() {
        val oversized = ByteArray(PingPongProtocol.MAX_PAYLOAD_BYTES + 1) { 'A'.code.toByte() }
        assertTrue(PingPongProtocol.decode(oversized).isFailure)

        val aboveNearbyLimit = ByteArray(PingPongProtocol.NEARBY_HARD_LIMIT_BYTES + 1) { 'A'.code.toByte() }
        assertTrue(PingPongProtocol.decode(aboveNearbyLimit).isFailure)
    }

    @Test
    fun decode_rejectsInvalidUtf8() {
        val invalidUtf8 = byteArrayOf(0xC3.toByte(), 0x28.toByte())
        assertTrue(PingPongProtocol.decode(invalidUtf8).isFailure)
    }

    @Test
    fun decode_rejectsUnknownCommandType() {
        val raw = "LINKPROTO|1|EXEC|rm -rf /".toByteArray(StandardCharsets.UTF_8)
        assertTrue(PingPongProtocol.decode(raw).isFailure)
    }

    @Test
    fun decode_rejectsWrongVersion() {
        val raw = "LINKPROTO|99|PING|1|12345".toByteArray(StandardCharsets.UTF_8)
        assertTrue(PingPongProtocol.decode(raw).isFailure)
    }

    @Test
    fun decode_rejectsControlCharacters() {
        val raw = "LINKPROTO|1|PING|1|12345\n".toByteArray(StandardCharsets.UTF_8)
        assertTrue(PingPongProtocol.decode(raw).isFailure)
    }

    @Test
    fun decode_rejectsNegativeOrMalformedNumbers() {
        assertTrue(PingPongProtocol.decode("LINKPROTO|1|PING|-1|100".toByteArray()).isFailure)
        assertTrue(PingPongProtocol.decode("LINKPROTO|1|PING|abc|100".toByteArray()).isFailure)
        assertTrue(PingPongProtocol.decode("LINKPROTO|1|PING|1|100|extra".toByteArray()).isFailure)
        assertTrue(PingPongProtocol.decode("LINKPROTO|1|PONG|1|100".toByteArray()).isFailure)
    }

    @Test
    fun temporaryDeviceName_matchesExpectedNonIdentifyingFormat() {
        val name = TemporaryDeviceName.generate()
        assertTrue(name.startsWith("LINK-Temp-"))
        assertEquals("LINK-Temp-XXXX".length, name.length)
        assertFalse(name.contains(" "))
    }
}
