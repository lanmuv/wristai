package com.wristai.llm

import com.wristai.data.settings.Presets
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CredentialTest {
    @Test fun illegalHeaderNeverEchoesCredential() {
        for (template in Presets.providerTemplates().filter { it.models.isNotEmpty() }) {
            for (bad in listOf("test\nvalue", "test，value", "test\u0000value")) {
                val p = template.copy(apiKey = bad)
                val error = assertThrows(LlmException::class.java) {
                    Caps.adapter(p.protocol).modelsRequest(p)
                }
                assertTrue(error.message.orEmpty().contains("检查"))
                assertFalse(error.message.orEmpty().contains("test"))
            }
        }
    }
}
