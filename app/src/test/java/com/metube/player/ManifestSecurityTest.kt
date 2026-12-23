package com.metube.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ManifestSecurityTest {
    @Test
    fun testManifestHardening() {
        val candidates = listOf(
            File("app/src/main/AndroidManifest.xml"),
            File("src/main/AndroidManifest.xml"),
            File("../app/src/main/AndroidManifest.xml")
        )
        val file = candidates.firstOrNull { it.exists() } ?: return
        val text = file.readText()
        assertFalse(text.contains("android:debuggable=\"true\""))
        assertTrue(text.contains("android:allowBackup=\"false\""))
        assertTrue(text.contains("android:usesCleartextTraffic=\"false\""))
        assertTrue(text.contains("android:dataExtractionRules"))
        assertTrue(text.contains("android:networkSecurityConfig"))
        assertFalse(text.contains("WRITE_EXTERNAL_STORAGE"))
        assertFalse(text.contains("MANAGE_EXTERNAL_STORAGE"))
    }
}
