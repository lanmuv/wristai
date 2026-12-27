package com.wristai.data.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class ProviderRemovalTest {
    @Test fun deletingAuxiliaryKeepsMainAndClearsBothFields() {
        val providers = Presets.providerTemplates().take(2)
        val s = AppSettings(providers = providers, auxProviderId = providers.last().id, auxModel = "aux")
        val result = s.withoutProvider(providers.last().id)
        assertEquals(s.provider, result.provider)
        assertEquals("", result.auxProviderId)
        assertEquals("", result.auxModel)
        assertEquals("aux", s.withoutProvider(s.providerId).auxModel)
    }
}
