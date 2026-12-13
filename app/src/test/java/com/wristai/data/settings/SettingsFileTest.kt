package com.wristai.data.settings

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SettingsFileTest {
    @get:Rule val folder = TemporaryFolder()

    private fun settings(model: String) = AppSettings(model = model)

    @Test fun failedReadBacksUpOriginalAndRestoresItOnceReadable() {
        val file = folder.newFile("settings.bin").apply { writeText("old") }
        val bad = java.io.File(folder.root, "settings.bad")
        val store = SettingsFile(file)
        // 读取失败：原文件挪到 settings.bad 保留，之后照常可以保存（不会永久锁死）
        assertThrows(IllegalStateException::class.java) { store.load { error("locked") } }
        assertEquals("old", bad.readText())
        store.save { "defaults".toByteArray() }
        assertEquals("defaults", file.readText())
        // 再次失败不能覆盖第一份备份
        assertThrows(IllegalStateException::class.java) { SettingsFile(file).load { error("still locked") } }
        assertEquals("old", bad.readText())
        // 恢复可读后：还原原设置
        file.writeText("defaults")
        val restored = SettingsFile(file).load { settings(it.decodeToString()) }
        assertEquals("old", restored?.model)
        assertEquals("old", file.readText())
        assertFalse(bad.exists())
    }

    @Test fun encryptedFileNeverDowngradesToPlaintext() {
        val file = folder.newFile("settings.bin")
        val enc = byteArrayOf(1, 9, 9)
        file.writeBytes(enc)
        val store = SettingsFile(file)
        store.load { settings("x") }
        var allowPlainSeen: Boolean? = null
        assertThrows(IllegalStateException::class.java) {
            store.save { before -> allowPlainSeen = !before; error("encryption failed") }
        }
        assertEquals(false, allowPlainSeen)
        assertArrayEquals(enc, file.readBytes())
    }

    @Test fun legacyPlaintextStillLoadsAndMayStayPlain() {
        val file = folder.newFile("settings.bin")
        val old = byteArrayOf(0) + """{"model":"custom"}""".toByteArray()
        file.writeBytes(old)
        val store = SettingsFile(file)
        val loaded = store.load {
            SettingsRepo.JSON.decodeFromString(AppSettings.serializer(), KeyVault.decrypt(it).decodeToString()).migrated()
        }
        assertEquals("custom", loaded?.model)
        var encryptedBefore: Boolean? = null
        store.save { before -> encryptedBefore = before; byteArrayOf(0) + "new".toByteArray() }
        assertEquals(false, encryptedBefore)
    }

    @Test fun disabledProviderCannotSupplyMainAuxOrSharedKey() {
        val disabled = Presets.defaultProviders().first().copy(enabled = false, apiKey = "secret")
        val settings = AppSettings(providers = listOf(disabled), auxProviderId = disabled.id, auxModel = "aux")
        assertNull(settings.provider)
        assertNull(settings.auxTarget())
        assertEquals("", settings.deepseekKey)
    }
}
