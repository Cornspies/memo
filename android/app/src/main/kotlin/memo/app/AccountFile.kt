package memo.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import memo.backend.Json
import memo.backend.StoredAccount
import memo.backend.jsonObj
import memo.ui.BackendException

/**
 * Signed-in account credentials stored in `noBackupFilesDir`, encrypted by Android Keystore
 * (`docs/crypto.md#account-flows`).
 */
class AccountFile(context: Context) {
    private val file = File(context.noBackupFilesDir, "account")

    fun read(): StoredAccount? {
        if (!file.exists()) return null
        return try {
            val bytes = file.readBytes()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV_LEN))
            val json = Json.parseObj(String(cipher.doFinal(bytes, IV_LEN, bytes.size - IV_LEN), Charsets.UTF_8))
            StoredAccount(
                json.reqStr("server"),
                json.reqStr("username"),
                json.reqStr("user_id"),
                json.reqStr("token"),
                json.reqObj("secrets"),
            )
        } catch (_: Exception) {
            // The Keystore key is gone (e.g. the device was reset): sign in again.
            null
        }
    }

    fun write(account: StoredAccount) {
        val json =
            jsonObj(
                "server" to account.server,
                "username" to account.username,
                "user_id" to account.userId,
                "token" to account.token,
                "secrets" to account.secrets,
            )
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val sealed = cipher.iv + cipher.doFinal(json.stringify().toByteArray())
        val tmp = File(file.path + ".tmp")
        tmp.writeBytes(sealed)
        if (!tmp.renameTo(file)) throw BackendException("storage", "The account cannot be saved on this device.")
    }

    fun delete() {
        file.delete()
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val ALIAS = "memo-account"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_LEN = 12
    }
}
