package com.wristai.data.settings

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 设置文件（含 API Key）用 AndroidKeyStore 里的 AES-GCM 密钥加密。
 * 密钥不可导出，卸载 App 即销毁。格式：[1 字节版本][12 字节 IV][密文]。
 * 极少数系统 KeyStore 不可用时退回明文（版本字节 0），保证 App 能用。
 */
object KeyVault {
    private const val ALIAS = "wristai_settings"
    private const val V_PLAIN: Byte = 0
    private const val V_GCM: Byte = 1

    private fun key(): SecretKey? = try {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey) ?: KeyGenerator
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
    } catch (t: Throwable) {
        Log.e("WristAI", "KeyStore 不可用，设置将以明文保存", t)
        null
    }

    fun encrypt(plain: ByteArray): ByteArray {
        val k = key() ?: return byteArrayOf(V_PLAIN) + plain
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, k)
        return byteArrayOf(V_GCM) + c.iv + c.doFinal(plain)
    }

    fun decrypt(data: ByteArray): ByteArray {
        require(data.isNotEmpty())
        return when (data[0]) {
            V_PLAIN -> data.copyOfRange(1, data.size)
            V_GCM -> {
                val k = key() ?: error("KeyStore 不可用")
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, data, 1, 12))
                c.doFinal(data, 13, data.size - 13)
            }
            else -> error("未知的设置文件格式")
        }
    }
}
