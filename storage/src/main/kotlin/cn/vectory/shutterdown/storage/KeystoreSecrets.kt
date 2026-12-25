// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.storage

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** No per-operation authentication: the foreground content lock is separate from authorized background work. */
internal class KeystoreSecrets {
    private val alias = "cn.vectory.shutterdown.credentials.v1"
    @Synchronized private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).setUserAuthenticationRequired(false).build())
        }.generateKey()
    }
    fun encrypt(secret: CharArray): SecretRow {
        val id = UUID.randomUUID().toString()
        val buffer = StandardCharsets.UTF_8.encode(CharBuffer.wrap(secret))
        val bytes = ByteArray(buffer.remaining()).also(buffer::get)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()); updateAAD(id.toByteArray(StandardCharsets.UTF_8)) }
            SecretRow(id, cipher.iv, cipher.doFinal(bytes))
        } finally { bytes.fill(0); if (buffer.hasArray()) buffer.array().fill(0) }
    }
    fun <T> withDecrypted(row: SecretRow, block: (CharArray) -> T): T {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, row.iv)); updateAAD(row.id.toByteArray(StandardCharsets.UTF_8))
        }
        val bytes = cipher.doFinal(row.ciphertext)
        val decoded = StandardCharsets.UTF_8.decode(java.nio.ByteBuffer.wrap(bytes))
        val chars = CharArray(decoded.remaining()).also(decoded::get)
        return try { block(chars) } finally { bytes.fill(0); chars.fill('\u0000'); if (decoded.hasArray()) decoded.array().fill('\u0000') }
    }
}
