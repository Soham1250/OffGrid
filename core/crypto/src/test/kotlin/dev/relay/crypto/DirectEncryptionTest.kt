package dev.relay.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectEncryptionTest {
    @Test
    fun peersAgreeOnFingerprintAndExchangeConfirmationAndMaximumText() {
        val left = alice.pairWith(bob.offer())
        val right = bob.pairWith(alice.offer())
        assertEquals(left.fingerprint, right.fingerprint)
        assertEquals(64, left.fingerprint.replace(" ", "").length)
        assertArrayEquals(byteArrayOf(), right.open(left.seal(0, byteArrayOf()), 0))
        assertArrayEquals(byteArrayOf(), left.open(right.seal(0, byteArrayOf()), 0))
        val sample = "🌍".repeat(MAX_TEXT_BYTES / 4).encodeToByteArray()
        val packet = left.seal(1, sample)
        assertTrue(packet.size <= 4096)
        assertFalse(packet.decodeToString().contains("🌍"))
        assertArrayEquals(sample, right.open(packet, 1))
        val reply = "café".encodeToByteArray()
        assertArrayEquals(reply, left.open(right.seal(1, reply), 1))
    }

    @Test
    fun rejectsTamperingWrongKeyAndReplay() {
        val left = alice.pairWith(bob.offer())
        val right = bob.pairWith(alice.offer())
        val other = mallory.pairWith(alice.offer())
        val packet = left.seal(1, "sample".encodeToByteArray())
        assertThrows(SecureProtocolException::class.java) { right.open(packet, 2) }
        assertThrows(SecureProtocolException::class.java) { other.open(packet, 1) }
        val tampered = packet.copyOf()
        val index = tampered.indexOf('\n'.code.toByte()) + 10
        tampered[index] = if (tampered[index] == 'A'.code.toByte()) 'B'.code.toByte() else 'A'.code.toByte()
        assertThrows(SecureProtocolException::class.java) { right.open(tampered, 1) }
    }

    @Test
    fun rejectsInvalidOffersAndPlaintextFrames() {
        assertThrows(SecureProtocolException::class.java) { alice.pairWith(alice.offer()) }
        assertThrows(SecureProtocolException::class.java) { alice.pairWith(ByteArray(1025)) }
        val right = bob.pairWith(alice.offer())
        assertThrows(SecureProtocolException::class.java) { right.open("plaintext".encodeToByteArray(), 1) }
        assertThrows(SecureProtocolException::class.java) { right.seal(1, ByteArray(MAX_TEXT_BYTES + 1)) }
    }

    private companion object {
        val alice by lazy { DirectKeys.generate() }
        val bob by lazy { DirectKeys.generate() }
        val mallory by lazy { DirectKeys.generate() }
    }
}
