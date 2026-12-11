package dev.relay.database

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.relay.crypto.DirectKeys
import dev.relay.mesh.*
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private fun bytes64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
private fun decode64(value: String) = Base64.getDecoder().decode(value)

internal class MeshIdentity(context: Context, existingAddress: Long?) : MeshSecurity {
    private val prefs = context.getSharedPreferences("mesh_identity", Context.MODE_PRIVATE)
    private val keys: DirectKeys
    private val storageKey: SecretKey
    init {
        val vault = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "offgrid.mesh.wrap.v1"
        val key = vault.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").setKeySize(256).build())
            generateKey()
        }
        storageKey = key
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val saved = prefs.getString("identity", null)
        keys = if (saved == null) {
            val fresh = DirectKeys.generate()
            cipher.init(Cipher.ENCRYPT_MODE, key)
            check(prefs.edit().putString("identity", bytes64(cipher.iv + cipher.doFinal(fresh.privateEncoding().encodeToByteArray()))).commit())
            fresh
        } else {
            val bytes = decode64(saved)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes.copyOfRange(0,12)))
            DirectKeys.restore(cipher.doFinal(bytes,12,bytes.size-12).decodeToString())
        }
    }
    private fun addressOf(offer: ByteArray): Long {
        val digest = MessageDigest.getInstance("SHA-256").digest(offer)
        return java.nio.ByteBuffer.wrap(digest).long.and(Long.MAX_VALUE).coerceAtLeast(1L)
    }

    val address = existingAddress ?: addressOf(keys.offer())
    val card = nodeLabel(address) + ":" + bytes64(keys.offer())
    fun fingerprint(value: String) = bytes64(MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()))
    fun trust(value: String) {
        require(value.length <= 1500)
        val id = value.substringBefore(':').toLong(16)
        require(validNode(id) && id != address && value.startsWith(nodeLabel(id) + ":"))
        val offer = decode64(value.substringAfter(':'))
        require(id <= 0xffff_ffffL || id == addressOf(offer))
        keys.pairWith(offer)
        val old = prefs.getString(nodeLabel(id), null)
        require(old == value || (old == null && prefs.all.size < 129))
        check(prefs.edit().putString(nodeLabel(id), value).commit())
    }
    fun contacts() = prefs.all.keys.mapNotNull { it.toLongOrNull(16) }.sorted()

    override fun sealLocal(id: java.util.UUID, text: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, storageKey)
        cipher.updateAAD("OffGrid.chat/$id".encodeToByteArray())
        return bytes64(cipher.iv + cipher.doFinal(text.encodeToByteArray()))
    }

    fun sentText(entry: Entry): String? {
        val sealed = entry.localBody ?: return null
        return try {
            val bytes = decode64(sealed)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, storageKey, GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
            cipher.updateAAD("OffGrid.chat/${entry.packet.id}".encodeToByteArray())
            cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString()
        } catch (_: java.security.GeneralSecurityException) { null }
    }

    fun known(id: Long) = prefs.contains(nodeLabel(id))
    private fun session(peer: Long) = keys.pairWith(decode64(requireNotNull(prefs.getString(nodeLabel(peer), null)).substringAfter(':')))
    private fun prefix(p: Packet) = "OffGrid.mesh.v1/" + bytes64(p.copy(hops=0, sealed="").encode()) + "/"
    override fun seal(packet: Packet, text: String): String {
        require(text.encodeToByteArray().size in 1..1024)
        return session(packet.destination).seal(1,(prefix(packet)+text).encodeToByteArray()).decodeToString()
    }
    override fun open(packet: Packet): String? = try {
        val content = session(packet.source).open(packet.sealed.encodeToByteArray(),1).decodeToString()
        val expected = prefix(packet)
        if (content.startsWith(expected)) content.removePrefix(expected).takeIf { it.encodeToByteArray().size in 1..1024 } else null
    } catch (_: Exception) { null }
}
