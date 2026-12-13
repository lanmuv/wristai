package com.wristai.data.settings

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 设置文件（含 API Key）用 AndroidKeyStore 里的 AES-GCM 密钥加密。
 * 密钥不可导出，卸载 App 即销毁。格式：[1 字节版本][12 字节 IV][密文]。
 * 旧版明文（版本字节 0）只读兼容，之后的写入一律加密。
 */
object KeyVault {
    private const val ALIAS = "wristai_settings"
    private const val V_PLAIN: Byte = 0
    private const val V_GCM: Byte = 1

    private fun key(create: Boolean): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        // 解密时绝不重新生成同名密钥，保留稍后恢复的机会。
        check(create && !ks.containsAlias(ALIAS)) { "无法读取设置密钥" }
        return KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply {
                init(
                    KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build(),
                )
            }.generateKey()
    }

    /**
     * [allowPlain]：原文件本来就是明文（或首次安装）时，KeyStore 不可用仍退回明文，保证这类设备能继续保存设置；
     * 原文件已经加密时绝不降级成明文。
     */
    fun encrypt(plain: ByteArray, allowPlain: Boolean = false): ByteArray {
        val k = try {
            key(create = true)
        } catch (e: Exception) {
            if (!allowPlain) throw e
            android.util.Log.w("WristAI", "KeyStore 不可用，设置以明文保存：${e.javaClass.simpleName}")
            return byteArrayOf(V_PLAIN) + plain
        }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, k)
        return byteArrayOf(V_GCM) + c.iv + c.doFinal(plain)
    }

    fun isEncrypted(data: ByteArray?): Boolean = data != null && data.isNotEmpty() && data[0] == V_GCM

    fun decrypt(data: ByteArray): ByteArray {
        require(data.isNotEmpty())
        return when (data[0]) {
            V_PLAIN -> data.copyOfRange(1, data.size)
            V_GCM -> {
                val k = key(create = false)
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, data, 1, 12))
                c.doFinal(data, 13, data.size - 13)
            }
            else -> error("未知的设置文件格式")
        }
    }
}
