package com.metube.player

import com.metube.player.data.local.AndroidKeystoreKeyProvider
import com.metube.player.data.local.CryptoUnavailableException
import com.metube.player.data.local.KeyProvider
import com.metube.player.data.local.LocalCrypto
import com.metube.player.data.local.SafeAtomicFile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

class KeystoreRecoveryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testKey: SecretKey = SecretKeySpec(ByteArray(32) { 0x33 }, "AES")
    private var simulateOutage = false

    @Before
    fun setUp() {
        simulateOutage = false
        LocalCrypto.keyProvider = object : KeyProvider {
            override fun key(): SecretKey {
                if (simulateOutage) {
                    throw CryptoUnavailableException("Simulated transient Keystore outage")
                }
                return testKey
            }
        }
    }

    @After
    fun tearDown() {
        LocalCrypto.keyProvider = AndroidKeystoreKeyProvider
    }

    @Test
    fun `transient Keystore outage returns Unavailable without corrupting or losing index`() {
        val dir = tempFolder.newFolder("studio")
        val indexFile = File(dir, "studio_exports.json")
        val originalJson = "[{\"id\":\"exp1\",\"title\":\"Clip 1\"}]"

        // 1. Persist encrypted index while Keystore is healthy
        val encrypted = LocalCrypto.encrypt(originalJson, "metube_studio_exports")
        assertTrue(SafeAtomicFile.writeBytes(indexFile, encrypted))

        // 2. Simulate Keystore outage
        simulateOutage = true
        val rawDuringOutage = SafeAtomicFile.readBytes(indexFile)
        val strictRes = LocalCrypto.decryptStrictResult(rawDuringOutage, "metube_studio_exports")
        val migrateRes = LocalCrypto.decryptOrMigrateResult(rawDuringOutage, "metube_studio_exports")

        assertTrue(strictRes is LocalCrypto.DecryptResult.Unavailable)
        assertTrue(migrateRes is LocalCrypto.DecryptResult.Unavailable)
        assertTrue("Index must still exist during outage", indexFile.exists())
        val corruptFiles = dir.listFiles { _, name -> name.contains(".corrupt.") } ?: emptyArray()
        assertEquals("Outage must not quarantine index", 0, corruptFiles.size)

        // 3. Keystore recovers -> index decrypts cleanly
        simulateOutage = false
        val recovered = LocalCrypto.decryptStrictResult(
            SafeAtomicFile.readBytes(indexFile),
            "metube_studio_exports"
        )
        assertTrue(recovered is LocalCrypto.DecryptResult.Ok)
        assertEquals(originalJson, (recovered as LocalCrypto.DecryptResult.Ok).text)
    }
}
