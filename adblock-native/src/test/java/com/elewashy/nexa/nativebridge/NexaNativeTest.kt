package com.elewashy.nexa.nativebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NexaNativeTest {
    @Test
    fun `native library loads and reports expected ABI version`() {
        assertTrue("Expected libnexa_native to load on host JVM", NexaNative.isAvailable)
        assertEquals(NexaNative.EXPECTED_ABI_VERSION, NexaNative.abiVersion())
    }
}
