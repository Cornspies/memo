package memo.ios

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import memo.backend.Json
import memo.backend.StoredAccount
import memo.backend.jsonObj
import memo.ui.BackendException
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFTypeRef
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanTrue
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnData
import platform.Security.kSecValueData

/**
 * Signed-in account credentials stored in the iOS Keychain, device-only (excluded from iCloud
 * Keychain backups, matching Android's `noBackupFilesDir` + Keystore).
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosAccountStore {
    fun read(): StoredAccount? =
        memScoped {
            val retained = mutableListOf<CFTypeRef>()
            val query = CFDictionaryCreateMutable(null, 5, null, null) ?: return@memScoped null
            try {
                CFDictionaryAddValue(query, kSecClass, kSecClassGenericPassword)
                CFDictionaryAddValue(query, kSecAttrService, retain(SERVICE, retained))
                CFDictionaryAddValue(query, kSecAttrAccount, retain(ACCOUNT, retained))
                CFDictionaryAddValue(query, kSecReturnData, kCFBooleanTrue)
                CFDictionaryAddValue(query, kSecMatchLimit, kSecMatchLimitOne)

                val out = alloc<CFTypeRefVar>()
                val status = SecItemCopyMatching(query, out.ptr)
                if (status != errSecSuccess) return@memScoped null
                val data = out.value?.let { CFBridgingRelease(it) } as? NSData ?: return@memScoped null
                val json = Json.parseObj(data.toByteArray().decodeToString())
                StoredAccount(
                    json.reqStr("server"),
                    json.reqStr("username"),
                    json.reqStr("user_id"),
                    json.reqStr("token"),
                    json.reqObj("secrets"),
                )
            } catch (_: Exception) {
                null
            } finally {
                CFRelease(query)
                retained.forEach { CFRelease(it) }
            }
        }

    fun write(account: StoredAccount) {
        delete()
        val payload =
            jsonObj(
                "server" to account.server,
                "username" to account.username,
                "user_id" to account.userId,
                "token" to account.token,
                "secrets" to account.secrets,
            ).stringify().encodeToByteArray().toNSData()

        val retained = mutableListOf<CFTypeRef>()
        val item = CFDictionaryCreateMutable(null, 5, null, null) ?: throw notSaved()
        try {
            CFDictionaryAddValue(item, kSecClass, kSecClassGenericPassword)
            CFDictionaryAddValue(item, kSecAttrService, retain(SERVICE, retained))
            CFDictionaryAddValue(item, kSecAttrAccount, retain(ACCOUNT, retained))
            CFDictionaryAddValue(item, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
            CFDictionaryAddValue(item, kSecValueData, retain(payload, retained))
            if (SecItemAdd(item, null) != errSecSuccess) throw notSaved()
        } finally {
            CFRelease(item)
            retained.forEach { CFRelease(it) }
        }
    }

    fun delete() {
        val retained = mutableListOf<CFTypeRef>()
        val query = CFDictionaryCreateMutable(null, 3, null, null) ?: return
        try {
            CFDictionaryAddValue(query, kSecClass, kSecClassGenericPassword)
            CFDictionaryAddValue(query, kSecAttrService, retain(SERVICE, retained))
            CFDictionaryAddValue(query, kSecAttrAccount, retain(ACCOUNT, retained))
            SecItemDelete(query)
        } finally {
            CFRelease(query)
            retained.forEach { CFRelease(it) }
        }
    }

    private fun notSaved() = BackendException("keychain", "The account cannot be saved on this device.")

    private fun retain(value: Any, list: MutableList<CFTypeRef>): CFTypeRef? =
        CFBridgingRetain(value)?.also { list.add(it) }

    private companion object {
        const val SERVICE = "memo.app"
        const val ACCOUNT = "account"
    }
}
