@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package com.kmp.filetransfer

import kotlinx.cinterop.*
import platform.CoreFoundation.*
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Security.*

actual fun createSecretStore(): SecretStore = IosKeychainStore()

/**
 * iOS 端机密存储：Keychain（kSecClassGenericPassword，按 service+account 定位）。
 *
 * 使用 CoreFoundation 字典直接调用 SecItem API；写入采用 delete+add 保证幂等。
 */
internal class IosKeychainStore : SecretStore {

    override fun read(key: String): String? = memScoped {
        val query = CFDictionaryCreateMutable(null, 6, null, null) ?: return@memScoped null
        val service = createCFString(SERVICE)
        val account = createCFString(key)
        try {
            CFDictionarySetValue(query, kSecClass, kSecClassGenericPassword)
            CFDictionarySetValue(query, kSecAttrService, service)
            CFDictionarySetValue(query, kSecAttrAccount, account)
            CFDictionarySetValue(query, kSecReturnData, kCFBooleanTrue)
            CFDictionarySetValue(query, kSecMatchLimit, kSecMatchLimitOne)

            val out = alloc<CFTypeRefVar>()
            out.value = null
            if (SecItemCopyMatching(query, out.ptr) != errSecSuccess) return@memScoped null
            val cfData = out.value ?: return@memScoped null
            try {
                val dataRef: CFDataRef = cfData.reinterpret()
                val length = CFDataGetLength(dataRef)
                val bytes = CFDataGetBytePtr(dataRef) ?: return@memScoped null
                NSString.create(
                    bytes = bytes,
                    length = length.convert(),
                    encoding = NSUTF8StringEncoding,
                ) as String?
            } finally {
                CFRelease(cfData)
            }
        } finally {
            service?.let { CFRelease(it) }
            account?.let { CFRelease(it) }
            CFRelease(query)
        }
    }

    override fun write(key: String, value: String) {
        delete(key)

        val query = CFDictionaryCreateMutable(null, 6, null, null)
            ?: error("Keychain 写入失败：无法创建查询字典")
        val service = createCFString(SERVICE)
        val account = createCFString(key)
        val data = value.encodeToByteArray().toCFData()
        try {
            CFDictionarySetValue(query, kSecClass, kSecClassGenericPassword)
            CFDictionarySetValue(query, kSecAttrService, service)
            CFDictionarySetValue(query, kSecAttrAccount, account)
            CFDictionarySetValue(query, kSecValueData, data)
            CFDictionarySetValue(query, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlock)
            // 必须检查返回值：签名/权限异常时 SecItemAdd 会失败（如 errSecMissingEntitlement），
            // 静默忽略会让上层误以为已保存，重启后配置丢失且无任何提示。
            val status = SecItemAdd(query, null)
            if (status != errSecSuccess) {
                error("Keychain 写入失败（OSStatus=$status）")
            }
        } finally {
            data?.let { CFRelease(it) }
            service?.let { CFRelease(it) }
            account?.let { CFRelease(it) }
            CFRelease(query)
        }
    }

    override fun clear(key: String) {
        delete(key)
    }

    private fun delete(key: String) {
        val query = CFDictionaryCreateMutable(null, 3, null, null) ?: return
        val service = createCFString(SERVICE)
        val account = createCFString(key)
        try {
            CFDictionarySetValue(query, kSecClass, kSecClassGenericPassword)
            CFDictionarySetValue(query, kSecAttrService, service)
            CFDictionarySetValue(query, kSecAttrAccount, account)
            SecItemDelete(query)
        } finally {
            service?.let { CFRelease(it) }
            account?.let { CFRelease(it) }
            CFRelease(query)
        }
    }

    private fun createCFString(value: String): CFStringRef? =
        CFStringCreateWithCString(null, value, kCFStringEncodingUTF8)

    private fun ByteArray.toCFData(): CFDataRef? {
        if (isEmpty()) return CFDataCreate(null, null, 0)
        return usePinned { pinned ->
            CFDataCreate(null, pinned.addressOf(0).reinterpret(), size.convert())
        }
    }

    private companion object {
        const val SERVICE = "com.kmp.filetransfer.agent-secrets"
    }
}