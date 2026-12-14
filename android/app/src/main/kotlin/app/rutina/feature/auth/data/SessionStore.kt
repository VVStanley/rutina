package app.rutina.feature.auth.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val FILE_NAME = "rutina-session"
private const val LEGACY_FILE_VERSION = 1
private const val OFFLINE_FILE_VERSION = 2
private const val PURCHASE_BLOCK_FILE_VERSION = 3
private const val FAMILY_OFFLINE_FILE_VERSION = 4
private const val CATEGORY_OFFLINE_FILE_VERSION = 5
private const val TASK_OFFLINE_FILE_VERSION = 6
private const val FILE_VERSION = 7
private const val NOT_LOADED = 0
private const val OFFLINE_ALLOWED = 1
private const val PURCHASES_BLOCKED = 2
private const val FAMILY_OFFLINE_ALLOWED = 4
private const val CATEGORY_OFFLINE_ALLOWED = 8
private const val TASK_OFFLINE_ALLOWED = 16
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
    val homeId: Long? = null,
    val offlineAllowed: Boolean = false,
    val purchasesBlocked: Boolean = false,
    val familyOfflineAllowed: Boolean = false,
    val categoryOfflineAllowed: Boolean = false,
    val taskOfflineAllowed: Boolean = false,
    val generation: UUID? = null,
) {
    override fun toString(): String = "LocalSession(accountId=$accountId)"
}

internal class SessionStore(
    private val file: Path,
    private val readKey: () -> SecretKey?,
    private val createKey: () -> SecretKey,
    private val deleteKey: () -> Unit,
    private val writeFile: (Path, (FileOutputStream) -> Unit) -> Unit = ::replaceSessionFile,
) {
    private var rejectedToken: String? = null
    private var currentLogin: LoginResponse? = null

    constructor(context: Context) : this(
        File(context.noBackupFilesDir, FILE_NAME).toPath(),
        ::readAndroidKey,
        ::createAndroidKey,
        ::deleteAndroidKey,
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
            val version = reader.readInt()
            if (version !in LEGACY_FILE_VERSION..FILE_VERSION) throw IOException("Unknown session file version")
            val accountId = reader.readLong()
            if (accountId <= 0) throw IOException("Invalid account binding")
            val homeId = if (version >= OFFLINE_FILE_VERSION) reader.readLong().takeUnless { it == 0L } else null
            val storedAccess = if (version >= OFFLINE_FILE_VERSION) reader.readUnsignedByte() else NOT_LOADED
            val maxAccess =
                when (version) {
                    FILE_VERSION, TASK_OFFLINE_FILE_VERSION -> {
                        TASK_OFFLINE_ALLOWED or CATEGORY_OFFLINE_ALLOWED or FAMILY_OFFLINE_ALLOWED or PURCHASES_BLOCKED
                    }

                    CATEGORY_OFFLINE_FILE_VERSION -> {
                        CATEGORY_OFFLINE_ALLOWED or FAMILY_OFFLINE_ALLOWED or PURCHASES_BLOCKED
                    }

                    FAMILY_OFFLINE_FILE_VERSION -> {
                        FAMILY_OFFLINE_ALLOWED or PURCHASES_BLOCKED
                    }

                    PURCHASE_BLOCK_FILE_VERSION -> {
                        PURCHASES_BLOCKED
                    }

                    else -> {
                        OFFLINE_ALLOWED
                    }
                }
            val purchaseBits = storedAccess and (OFFLINE_ALLOWED or PURCHASES_BLOCKED)
            val generation = if (version >= FILE_VERSION && reader.readBoolean()) UUID(reader.readLong(), reader.readLong()) else null
            if ((homeId != null && homeId <= 0) || storedAccess > maxAccess || purchaseBits == (OFFLINE_ALLOWED or PURCHASES_BLOCKED) ||
                (homeId == null && (storedAccess != NOT_LOADED || generation != null))
            ) {
                throw IOException("Invalid home access")
            }

            val token =
                if (reader.readBoolean()) {
                    val iv = ByteArray(IV_LENGTH_BYTES).also(reader::readFully)
                    val ciphertext = ByteArray(CIPHERTEXT_LENGTH_BYTES).also(reader::readFully)
                    decrypt(bindingBytes(version, accountId, homeId, storedAccess, generation), iv, ciphertext)
                } else {
                    null
                }
            if (reader.read() != -1) throw IOException("Unexpected session file data")
            if (token == null || token == rejectedToken) {
                LocalSession(accountId = accountId)
            } else {
                currentLogin = LoginResponse(accountId, token)
                // Version 2 used the same value for a missing copy and a known refusal.
                val legacyRestriction = version == OFFLINE_FILE_VERSION && homeId != null && storedAccess == NOT_LOADED
                LocalSession(
                    accountId,
                    token,
                    homeId,
                    purchaseBits == OFFLINE_ALLOWED,
                    purchaseBits == PURCHASES_BLOCKED || legacyRestriction,
                    storedAccess and FAMILY_OFFLINE_ALLOWED != 0,
                    storedAccess and CATEGORY_OFFLINE_ALLOWED != 0,
                    storedAccess and TASK_OFFLINE_ALLOWED != 0,
                    generation,
                )
            }
        }
    }

    @Synchronized
    fun confirmGeneration(
        expected: LocalSession,
        generation: UUID,
    ): Boolean {
        val current = read()
        if (!current.matchesBinding(expected)) return false
        if (current.generation == generation) return true
        if (current.generation != expected.generation) return false
        saveAccess(
            current,
            current.copy(
                generation = generation,
                offlineAllowed = false,
                familyOfflineAllowed = false,
                categoryOfflineAllowed = false,
                taskOfflineAllowed = false,
            ),
            denying = true,
        )
        return read().matchesGeneration(expected.copy(generation = generation))
    }

    @Synchronized
    fun save(session: LoginResponse): Boolean {
        val boundAccount = read().accountId
        if (boundAccount != null && boundAccount != session.accountId) return false

        write(session.accountId, session.token)
        rejectedToken = null
        currentLogin = session
        return true
    }

    @Synchronized
    fun invalidate(
        expectedToken: String,
        onInvalidated: () -> Unit,
    ) {
        // Requests use a token read from this store. Revoke it even if the key cannot be read again.
        val login = currentLogin?.takeIf { it.token == expectedToken } ?: return
        rejectedToken = expectedToken
        currentLogin = null
        try {
            persistDenial(expectedToken) { write(login.accountId, token = null) }
        } finally {
            onInvalidated()
        }
    }

    @Synchronized
    fun confirmHome(
        token: String,
        accountId: Long,
        homeId: Long,
    ): Boolean {
        val session = read()
        if (session.token != token || session.accountId != accountId) return false
        if (session.homeId != homeId) write(accountId, token, homeId)
        return true
    }

    @Synchronized
    fun setOfflineAccess(
        expected: LocalSession,
        allowed: Boolean,
        purchasesBlocked: Boolean = false,
        includeCategories: Boolean = false,
    ): Boolean {
        val current = read()
        if (!current.matchesBinding(expected) || (allowed && !current.matchesGeneration(expected))) return false
        val blocked = !allowed && (purchasesBlocked || current.purchasesBlocked)
        val updated =
            current.copy(
                offlineAllowed = allowed,
                purchasesBlocked = blocked,
                familyOfflineAllowed = current.familyOfflineAllowed && allowed,
                categoryOfflineAllowed = allowed && (includeCategories || current.categoryOfflineAllowed),
                taskOfflineAllowed = current.taskOfflineAllowed && !blocked,
            )
        saveAccess(current, updated, denying = !allowed)
        return true
    }

    @Synchronized
    fun setFamilyOfflineAccess(
        expected: LocalSession,
        allowed: Boolean,
    ): Boolean {
        val current = read()
        if (!current.matchesBinding(expected) || (allowed && !current.matchesGeneration(expected))) return false
        saveAccess(current, current.copy(familyOfflineAllowed = allowed), denying = !allowed)
        return true
    }

    @Synchronized
    fun setTaskOfflineAccess(
        expected: LocalSession,
        allowed: Boolean,
    ): Boolean {
        val current = read()
        if (!current.matchesBinding(expected) || (allowed && !current.matchesGeneration(expected)) || current.purchasesBlocked) return false
        saveAccess(current, current.copy(taskOfflineAllowed = allowed), denying = !allowed)
        return true
    }

    private fun LocalSession.matchesBinding(expected: LocalSession): Boolean =
        token != null && accountId != null && homeId != null &&
            token == expected.token && accountId == expected.accountId && homeId == expected.homeId

    private fun LocalSession.matchesGeneration(expected: LocalSession): Boolean =
        matchesBinding(expected) && generation == expected.generation

    private fun saveAccess(
        current: LocalSession,
        updated: LocalSession,
        denying: Boolean,
    ) {
        if (current == updated) return
        val token = checkNotNull(current.token)
        val purchaseBits =
            when {
                updated.offlineAllowed -> OFFLINE_ALLOWED
                updated.purchasesBlocked -> PURCHASES_BLOCKED
                else -> NOT_LOADED
            }
        val familyBits = if (updated.familyOfflineAllowed) FAMILY_OFFLINE_ALLOWED else NOT_LOADED
        val categoryBits = if (updated.categoryOfflineAllowed) CATEGORY_OFFLINE_ALLOWED else NOT_LOADED
        val taskBits = if (updated.taskOfflineAllowed) TASK_OFFLINE_ALLOWED else NOT_LOADED
        val access = purchaseBits or familyBits or categoryBits or taskBits
        val save = { write(checkNotNull(current.accountId), token, current.homeId, access, updated.generation) }
        if (denying) persistDenial(token, save) else save()
    }

    private fun persistDenial(
        token: String,
        persist: () -> Unit,
    ) {
        try {
            persist()
        } catch (writeFailure: Exception) {
            if (writeFailure !is IOException && writeFailure !is GeneralSecurityException && writeFailure !is ProviderException) {
                throw writeFailure
            }
            // A new process must also reject the old session if its file could not be replaced.
            rejectedToken = token
            try {
                deleteKey()
            } catch (keyFailure: Exception) {
                keyFailure.addSuppressed(writeFailure)
                throw keyFailure
            }
        }
    }

    private fun write(
        accountId: Long,
        token: String?,
        homeId: Long? = null,
        offlineAccess: Int = NOT_LOADED,
        generation: UUID? = null,
    ) {
        val encryptedToken = token?.let { encrypt(it, bindingBytes(FILE_VERSION, accountId, homeId, offlineAccess, generation)) }
        writeFile(file) { stream ->
            val writer = DataOutputStream(stream)
            writer.writeInt(FILE_VERSION)
            writer.writeLong(accountId)
            writer.writeLong(homeId ?: 0L)
            writer.writeByte(offlineAccess)
            writer.writeBoolean(generation != null)
            if (generation != null) {
                writer.writeLong(generation.mostSignificantBits)
                writer.writeLong(generation.leastSignificantBits)
            }
            writer.writeBoolean(encryptedToken != null)
            encryptedToken?.let(writer::write)
            writer.flush()
        }
    }

    private fun encrypt(
        token: String,
        binding: ByteArray,
    ): ByteArray {
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, readKey() ?: createKey())
        cipher.updateAAD(binding)
        val encrypted = cipher.doFinal(token.toByteArray())
        if (cipher.iv.size != IV_LENGTH_BYTES || encrypted.size != CIPHERTEXT_LENGTH_BYTES) {
            throw GeneralSecurityException("Unexpected encrypted session size")
        }
        return cipher.iv + encrypted
    }

    private fun decrypt(
        binding: ByteArray,
        iv: ByteArray,
        ciphertext: ByteArray,
    ): String? {
        val key = readKey() ?: return null
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_LENGTH_BITS, iv))
        cipher.updateAAD(binding)
        return try {
            cipher.doFinal(ciphertext).decodeToString().takeIf(TOKEN_PATTERN::matches)
        } catch (_: AEADBadTagException) {
            null
        }
    }

    private fun bindingBytes(
        version: Int,
        accountId: Long,
        homeId: Long?,
        offlineAccess: Int,
        generation: UUID?,
    ): ByteArray =
        if (version == LEGACY_FILE_VERSION) {
            ByteBuffer.allocate(Long.SIZE_BYTES).putLong(accountId).array()
        } else {
            val generationSize = if (version >= FILE_VERSION) 1 + if (generation != null) 2 * Long.SIZE_BYTES else 0 else 0
            val binding =
                ByteBuffer
                    .allocate(Int.SIZE_BYTES + 2 * Long.SIZE_BYTES + 1 + generationSize)
                    .putInt(version)
                    .putLong(accountId)
                    .putLong(homeId ?: 0L)
                    .put(offlineAccess.toByte())
            if (version >= FILE_VERSION) binding.put(if (generation != null) 1 else 0)
            if (generation != null) binding.putLong(generation.mostSignificantBits).putLong(generation.leastSignificantBits)
            binding.array()
        }
}

private fun androidKeyStore(): KeyStore = KeyStore.getInstance(KEY_STORE).apply { load(null) }

private fun readAndroidKey(): SecretKey? = androidKeyStore().getKey(KEY_ALIAS, null) as? SecretKey

private fun deleteAndroidKey() = androidKeyStore().deleteEntry(KEY_ALIAS)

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
