package com.opentune.data.account

import com.opentune.data.SecretSealer
import java.security.KeyStoreException
import java.util.Base64
import javax.crypto.AEADBadTagException

/**
 * Stands in for the AndroidKeyStore, which Robolectric doesn't have. [key] is the
 * key's generation: another value is another phone's key, null is no key at all.
 * [unavailable] is a keystore that refuses every operation.
 */
class FakeSealer(var key: Int? = 1) : SecretSealer {
    var unavailable = false
    var forgotten = 0

    private fun mask(bytes: ByteArray, k: Int) = ByteArray(bytes.size) { (bytes[it].toInt() xor (k * 37 + 11)).toByte() }

    override fun seal(plain: String): String {
        if (unavailable) throw KeyStoreException("keystore unavailable")
        val k = key ?: 1.also { key = it }
        return "k$k:" + Base64.getEncoder().encodeToString(mask(plain.toByteArray(), k))
    }

    override fun open(sealed: String): String {
        if (unavailable) throw KeyStoreException("keystore unavailable")
        val k = key ?: throw java.security.KeyException("no key")
        if (!sealed.startsWith("k$k:")) throw AEADBadTagException()
        return String(mask(Base64.getDecoder().decode(sealed.substringAfter(':')), k))
    }

    override fun forget() { key = null; forgotten++ }
}
