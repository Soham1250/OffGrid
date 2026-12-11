package dev.relay.crypto

import com.nimbusds.jose.EncryptionMethod
import com.nimbusds.jose.JWEAlgorithm
import com.nimbusds.jose.JWEHeader
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.RSADecrypter
import com.nimbusds.jose.crypto.RSAEncrypter
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.crypto.RSASSAVerifier
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

const val MAX_TEXT_BYTES = 2048
private const val MAX_FRAME_BYTES = 4096
private const val RSA_BITS = 3072
private const val VERSION: Byte = 1

class SecureProtocolException : Exception("Encrypted session data could not be verified.")

/** Fresh encryption and signing keys for a single direct connection. */
class DirectKeys constructor(
    private val encryption: KeyPair,
    private val signing: KeyPair,
) {
    fun privateEncoding(): String = listOf(encryption, signing).joinToString(".") {
        Base64.getEncoder().encodeToString(it.private.encoded)
    }

    fun offer(): ByteArray {
        val first = encryption.public.encoded
        val second = signing.public.encoded
        return ByteBuffer.allocate(3 + first.size + second.size)
            .put(VERSION).putShort(first.size.toShort()).put(first).put(second).array()
    }

    fun pairWith(remoteOffer: ByteArray): DirectEncryption = checked {
        require(remoteOffer.size in 801..1024)
        val input = ByteBuffer.wrap(remoteOffer)
        require(input.get() == VERSION)
        val firstSize = input.short.toInt()
        require(firstSize in 400..512 && input.remaining() - firstSize in 400..512)
        val remoteEncryption = readPublicKey(ByteArray(firstSize).also { input.get(it) })
        val remoteSigning = readPublicKey(ByteArray(input.remaining()).also { input.get(it) })
        require(remoteEncryption.modulus != remoteSigning.modulus)
        val localOffer = offer()
        require(!localOffer.contentEquals(remoteOffer))
        val fingerprint = MessageDigest.getInstance("SHA-256").run {
            // A canonical order and length prefixes give both peers the same transcript.
            for (offer in listOf(localOffer, remoteOffer).sortedBy { Base64.getEncoder().encodeToString(it) }) {
                update(ByteBuffer.allocate(4).putInt(offer.size).array())
                update(offer)
            }
            digest().joinToString("") { "%02X".format(it) }.chunked(8).joinToString(" ")
        }
        DirectEncryption(encryption, signing, remoteEncryption, remoteSigning, fingerprint)
    }

    companion object {
        fun restore(encoded: String): DirectKeys {
            val factory = KeyFactory.getInstance("RSA")
            val pairs = encoded.split('.').map {
                val key = factory.generatePrivate(java.security.spec.PKCS8EncodedKeySpec(Base64.getDecoder().decode(it))) as java.security.interfaces.RSAPrivateCrtKey
                KeyPair(factory.generatePublic(java.security.spec.RSAPublicKeySpec(key.modulus, key.publicExponent)), key)
            }
            require(pairs.size == 2)
            return DirectKeys(pairs.first(), pairs.last())
        }

        fun generate(): DirectKeys = checked {
            val generator = KeyPairGenerator.getInstance("RSA").apply { initialize(RSA_BITS) }
            DirectKeys(generator.generateKeyPair(), generator.generateKeyPair())
        }

        private fun readPublicKey(encoded: ByteArray): RSAPublicKey {
            val key = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(encoded)) as RSAPublicKey
            require(key.modulus.bitLength() == RSA_BITS && key.publicExponent == BigInteger.valueOf(65_537))
            require(encoded.contentEquals(key.encoded))
            return key
        }
    }
}

/** Signed JWE with a connection-local counter. Sequence zero confirms the matched fingerprints. */
class DirectEncryption internal constructor(
    private val encryption: KeyPair,
    private val signing: KeyPair,
    private val remoteEncryption: RSAPublicKey,
    private val remoteSigning: RSAPublicKey,
    val fingerprint: String,
) {
    fun seal(sequence: Long, text: ByteArray): ByteArray = checked {
        requirePayload(sequence, text)
        val payload = ByteBuffer.allocate(8 + text.size).putLong(sequence).put(text).array()
        val jwe = JWEObject(encryptionHeader, Payload(payload)).apply {
            encrypt(RSAEncrypter(remoteEncryption))
        }.serialize()
        val signature = JWSObject(signatureHeader, Payload(jwe)).apply {
            sign(RSASSASigner(signing.private))
        }.serialize(true)
        "$signature\n$jwe".encodeToByteArray().also { require(it.size <= MAX_FRAME_BYTES) }
    }

    fun open(packet: ByteArray, sequence: Long): ByteArray = checked {
        require(packet.size in 1..MAX_FRAME_BYTES)
        val parts = packet.decodeToString(throwOnInvalidSequence = true).split('\n', limit = 2)
        require(parts.size == 2 && parts[0].split('.').let { it.size == 3 && it[1].isEmpty() })
        val signature = JWSObject.parse(parts[0], Payload(parts[1]))
        require(signature.header.toJSONObject() == signatureHeader.toJSONObject())
        require(signature.verify(RSASSAVerifier(remoteSigning)))

        val jwe = JWEObject.parse(parts[1])
        require(jwe.header.toJSONObject() == encryptionHeader.toJSONObject())
        jwe.decrypt(RSADecrypter(encryption.private))
        val payload = jwe.payload.toBytes()
        require(payload.size in 8..(8 + MAX_TEXT_BYTES))
        val input = ByteBuffer.wrap(payload)
        require(input.long == sequence)
        ByteArray(input.remaining()).also { input.get(it); requirePayload(sequence, it) }
    }

    private fun requirePayload(sequence: Long, text: ByteArray) {
        require(sequence >= 0 && if (sequence == 0L) text.isEmpty() else text.size in 1..MAX_TEXT_BYTES)
        if (sequence > 0) text.decodeToString(throwOnInvalidSequence = true)
    }

    private companion object {
        val encryptionHeader = JWEHeader(JWEAlgorithm.RSA_OAEP_256, EncryptionMethod.A256GCM)
        val signatureHeader = JWSHeader(JWSAlgorithm.RS256)
    }
}

private inline fun <T> checked(block: () -> T): T = try {
    block()
} catch (_: Exception) {
    throw SecureProtocolException()
}
