package dev.projectlink.prototype.protocol

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.SecureRandom

/**
 * Small, strictly validated PING/PONG message protocol for the Task 3.0 prototype.
 *
 * Security notes:
 * - Only accepts exact, versioned PING and PONG frames.
 * - Never executes arbitrary commands or strings received from a peer.
 * - Caps payload size at [MAX_PAYLOAD_BYTES], well below Nearby Connections' 32 KB BYTES limit.
 */
sealed class PrototypeMessage {
    data class Ping(
        val sessionId: String,
        val sequence: Long,
        val sentAtEpochMs: Long,
    ) : PrototypeMessage()

    data class Pong(
        val sessionId: String,
        val sequence: Long,
        val echoedSentAtEpochMs: Long,
        val respondedAtEpochMs: Long,
    ) : PrototypeMessage()
}

object PingPongProtocol {
    const val MAGIC: String = "LINKPROTO"
    const val VERSION: Int = 2
    const val SESSION_ID_LENGTH: Int = 16

    /** Hard ceiling documented by Google Nearby Connections for Payload.Type.BYTES. */
    const val NEARBY_HARD_LIMIT_BYTES: Int = 32_768

    /** Strict prototype application ceiling, well below Nearby's 32 KB limit. */
    const val MAX_PAYLOAD_BYTES: Int = 1_024

    private const val DELIMITER: Char = '|'
    private const val TYPE_PING: String = "PING"
    private const val TYPE_PONG: String = "PONG"
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val sessionRandom = SecureRandom()

    /** Generates a fresh 16-character lowercase hex session ID for a temporary session. */
    fun generateSessionId(): String {
        val bytes = ByteArray(SESSION_ID_LENGTH / 2)
        sessionRandom.nextBytes(bytes)
        val out = CharArray(SESSION_ID_LENGTH)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    fun isValidSessionId(raw: String): Boolean {
        return raw.length == SESSION_ID_LENGTH &&
            raw.all { it in '0'..'9' || it in 'a'..'f' }
    }

    fun encode(message: PrototypeMessage): ByteArray {
        val wire = when (message) {
            is PrototypeMessage.Ping -> {
                require(isValidSessionId(message.sessionId)) {
                    "PING sessionId must be $SESSION_ID_LENGTH lowercase hex characters."
                }
                require(message.sequence >= 0L) { "PING sequence must be non-negative." }
                require(message.sentAtEpochMs >= 0L) { "PING timestamp must be non-negative." }
                listOf(MAGIC, VERSION, TYPE_PING, message.sessionId, message.sequence, message.sentAtEpochMs)
                    .joinToString(DELIMITER.toString())
            }
            is PrototypeMessage.Pong -> {
                require(isValidSessionId(message.sessionId)) {
                    "PONG sessionId must be $SESSION_ID_LENGTH lowercase hex characters."
                }
                require(message.sequence >= 0L) { "PONG sequence must be non-negative." }
                require(message.echoedSentAtEpochMs >= 0L) { "PONG echoed timestamp must be non-negative." }
                require(message.respondedAtEpochMs >= 0L) { "PONG response timestamp must be non-negative." }
                listOf(
                    MAGIC,
                    VERSION,
                    TYPE_PONG,
                    message.sessionId,
                    message.sequence,
                    message.echoedSentAtEpochMs,
                    message.respondedAtEpochMs,
                ).joinToString(DELIMITER.toString())
            }
        }

        val bytes = wire.toByteArray(StandardCharsets.UTF_8)
        require(bytes.size <= MAX_PAYLOAD_BYTES) {
            "Encoded message exceeds prototype payload limit of $MAX_PAYLOAD_BYTES bytes."
        }
        return bytes
    }

    fun decode(bytes: ByteArray): Result<PrototypeMessage> {
        if (bytes.isEmpty()) {
            return Result.failure(IllegalArgumentException("Empty payload rejected."))
        }
        if (bytes.size > NEARBY_HARD_LIMIT_BYTES) {
            return Result.failure(
                IllegalArgumentException("Payload exceeds Nearby BYTES limit (${bytes.size} bytes).")
            )
        }
        if (bytes.size > MAX_PAYLOAD_BYTES) {
            return Result.failure(
                IllegalArgumentException("Payload exceeds prototype limit of $MAX_PAYLOAD_BYTES bytes.")
            )
        }

        val text = try {
            StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (ex: CharacterCodingException) {
            return Result.failure(IllegalArgumentException("Invalid UTF-8 payload rejected.", ex))
        }

        if (text.any { it == '\n' || it == '\r' || it == '\u0000' }) {
            return Result.failure(IllegalArgumentException("Control characters rejected in payload."))
        }

        val parts = text.split(DELIMITER)
        if (parts.size < 3 || parts[0] != MAGIC) {
            return Result.failure(IllegalArgumentException("Unexpected protocol header."))
        }

        val version = parts[1].toIntOrNull()
            ?: return Result.failure(IllegalArgumentException("Invalid protocol version."))
        if (version != VERSION) {
            return Result.failure(IllegalArgumentException("Unsupported protocol version: $version."))
        }

        return when (parts[2]) {
            TYPE_PING -> decodePing(parts)
            TYPE_PONG -> decodePong(parts)
            else -> Result.failure(IllegalArgumentException("Unsupported message type: ${parts[2]}."))
        }
    }

    private fun decodePing(parts: List<String>): Result<PrototypeMessage.Ping> {
        if (parts.size != 6) {
            return Result.failure(IllegalArgumentException("Malformed PING frame."))
        }
        val sessionId = parts[3]
        if (!isValidSessionId(sessionId)) {
            return Result.failure(IllegalArgumentException("Invalid PING session ID."))
        }
        val seq = parseNonNegativeLong(parts[4])
            ?: return Result.failure(IllegalArgumentException("Invalid PING sequence."))
        val sentAt = parseNonNegativeLong(parts[5])
            ?: return Result.failure(IllegalArgumentException("Invalid PING timestamp."))
        return Result.success(
            PrototypeMessage.Ping(
                sessionId = sessionId,
                sequence = seq,
                sentAtEpochMs = sentAt,
            )
        )
    }

    private fun decodePong(parts: List<String>): Result<PrototypeMessage.Pong> {
        if (parts.size != 7) {
            return Result.failure(IllegalArgumentException("Malformed PONG frame."))
        }
        val sessionId = parts[3]
        if (!isValidSessionId(sessionId)) {
            return Result.failure(IllegalArgumentException("Invalid PONG session ID."))
        }
        val seq = parseNonNegativeLong(parts[4])
            ?: return Result.failure(IllegalArgumentException("Invalid PONG sequence."))
        val echoedSentAt = parseNonNegativeLong(parts[5])
            ?: return Result.failure(IllegalArgumentException("Invalid PONG echoed timestamp."))
        val respondedAt = parseNonNegativeLong(parts[6])
            ?: return Result.failure(IllegalArgumentException("Invalid PONG response timestamp."))
        return Result.success(
            PrototypeMessage.Pong(
                sessionId = sessionId,
                sequence = seq,
                echoedSentAtEpochMs = echoedSentAt,
                respondedAtEpochMs = respondedAt,
            )
        )
    }

    private fun parseNonNegativeLong(raw: String): Long? {
        if (raw.isEmpty() || !raw.all { it in '0'..'9' }) {
            return null
        }
        return raw.toLongOrNull()
    }
}

/**
 * Generates an ephemeral, non-identifying display name for temporary prototype sessions.
 * Does not use device model, serial number, MAC address, or user account info.
 */
object TemporaryDeviceName {
    private const val PREFIX = "LINK-Temp-"
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private const val SUFFIX_LENGTH = 4
    private val random = SecureRandom()

    fun generate(): String {
        val suffix = CharArray(SUFFIX_LENGTH) {
            ALPHABET[random.nextInt(ALPHABET.length)]
        }
        return PREFIX + String(suffix)
    }
}
