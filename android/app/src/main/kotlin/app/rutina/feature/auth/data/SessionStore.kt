package app.rutina.feature.auth.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val FILE_NAME = "rutina-session"
private const val FILE_VERSION = 1
private const val KEY_STORE = "AndroidKeyStore"
private const val KEY_ALIAS = "rutina.auth-session"
private const val KEY_SIZE_BITS = 256
private const val CIPHER = "AES/GCM/NoPadding"
private const val IV_LENGTH_BYTES = 12
private const val TAG_LENGTH_BITS = 128
private const val CIPHERTEXT_LENGTH_BYTES = TOKEN_LENGTH + TAG_LENGTH_BITS / Byte.SIZE_BITS

internal data class LocalSession(
    val accountId: Long? = null,
    val token: String? = null,
) {
    override fun toString(): String = "LocalSession(accountId=$accountId)"
}

internal class SessionStore(
    private val file: Path,
    private val readKey: () -> SecretKey?,
    private val createKey: () -> SecretKey,
) {
    constructor(context: Context) : this(
        File(context.noBackupFilesDir, FILE_NAME).toPath(),
        ::readAndroidKey,
        ::createAndroidKey,
    )

    @Synchronized
    fun read(): LocalSession {
        val input =
            try {
                Files.newInputStream(file)
            } catch (_: NoSuchFileException) {
                return LocalSession()
            }
        return DataInputStream(input).use { reader ->
            if (reader.readInt() != FILE_VERSION) throw IOException("Unknown session file version")
            val accountId = reader.readLong()
            if (accountId <= 0) throw IOException("Invalid account binding")

            val token =
                if (reader.readBoolean()) {
                    val iv = ByteArray(IV_LENGTH_BYTES).also(reader::readFully)
                    val ciphertext = ByteArray(CIPHERTEXT_LENGTH_BYTES).also(reader::readFully)
                    decrypt(accountId, iv, ciphertext)
                } else {
                    null
                }
            if (reader.read() != -1) throw IOException("Unexpected session file data")
            LocalSession(accountId, token)
        }
    }

    @Synchronized
    fun save(session: LoginResponse): Boolean {
        val boundAccount = read().accountId
        if (boundAccount != null && boundAccount != session.accountId) return false

        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, readKey() ?: createKey())
        cipher.updateAAD(bindingBytes(session.accountId))
        val encrypted = cipher.doFinal(session.token.toByteArray())
        if (cipher.iv.size != IV_LENGTH_BYTES || encrypted.size != CIPHERTEXT_LENGTH_BYTES) {
            throw GeneralSecurityException("Unexpected encrypted session size")
        }

        write(session.accountId, cipher.iv + encrypted)
        return true
    }

    @Synchronized
    fun invalidate(expectedToken: String) {
        val session = read()
        val accountId = session.accountId ?: return
        if (session.token == expectedToken) write(accountId, encryptedToken = null)
    }

    private fun write(
        accountId: Long,
        encryptedToken: ByteArray?,
    ) {
        replaceSessionFile(file) { stream ->
            val writer = DataOutputStream(stream)
            writer.writeInt(FILE_VERSION)
            writer.writeLong(accountId)
            writer.writeBoolean(encryptedToken != null)
            encryptedToken?.let(writer::write)
            writer.flush()
        }
    }

    private fun decrypt(
        accountId: Long,
        iv: ByteArray,
        ciphertext: ByteArray,
    ): String? {
        val key = readKey() ?: return null
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_LENGTH_BITS, iv))
        cipher.updateAAD(bindingBytes(accountId))
        return try {
            cipher.doFinal(ciphertext).decodeToString().takeIf(TOKEN_PATTERN::matches)
        } catch (_: AEADBadTagException) {
            null
        }
    }

    private fun bindingBytes(accountId: Long): ByteArray = ByteBuffer.allocate(Long.SIZE_BYTES).putLong(accountId).array()
}

private fun readAndroidKey(): SecretKey? = KeyStore.getInstance(KEY_STORE).apply { load(null) }.getKey(KEY_ALIAS, null) as? SecretKey

private fun createAndroidKey(): SecretKey {
    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEY_STORE)
    generator.init(
        KeyGenParameterSpec
            .Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(KEY_SIZE_BITS)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build(),
    )
    return generator.generateKey()
}
