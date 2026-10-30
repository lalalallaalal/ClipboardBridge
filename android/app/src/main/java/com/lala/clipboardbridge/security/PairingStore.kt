package com.lala.clipboardbridge.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Only wrapped bytes live in noBackupFilesDir; the wrapping key never leaves Android Keystore. */
class PairingStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "clipboard-pairing-v2.bin"))
    private val alias = "ClipboardBridge.clipboard-v2"
    private fun store() = KeyStore.getInstance("AndroidKeyStore").also { it.load(null) }
    fun load(): ByteArray? {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return null
        val bytes = file.readFully()
        require(bytes.size == 46 && bytes[0] == 1.toByte() && bytes[1] == 12.toByte())
        val key = store().getKey(alias, null) as? SecretKey ?: error("Pairing key unavailable")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes.copyOfRange(2, 14)))
        return cipher.doFinal(bytes.copyOfRange(14, bytes.size)).also { require(it.size == 16) }
    }
    fun save(secret: ByteArray) {
        require(secret.size == 16)
        val storage = store()
        val key = (storage.getKey(alias, null) as? SecretKey) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).setRandomizedEncryptionRequired(true).build())
            generateKey()
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val bytes = byteArrayOf(1, cipher.iv.size.toByte()) + cipher.iv + cipher.doFinal(secret)
        val output = file.startWrite()
        try { output.write(bytes); file.finishWrite(output) }
        catch (error: Exception) { file.failWrite(output); throw error }
    }
    fun clear() { file.delete(); store().deleteEntry(alias) }
}
