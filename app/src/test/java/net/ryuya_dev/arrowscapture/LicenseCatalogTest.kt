package net.ryuya_dev.arrowscapture

import java.io.File
import java.security.MessageDigest
import net.ryuya_dev.arrowscapture.ui.LicenseCatalog
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LicenseCatalogTest {
    private val assets = File("src/main/assets")
    private val entries = LicenseCatalog.entries

    @Test
    fun catalogCoversReleaseRuntimeAndProject() {
        val modules = checkNotNull(System.getProperty("releaseModules")).split(',')
        val expected = modules.map { if (it.startsWith("androidx.")) "androidx.*" else it }.toSet()
        val project = "${BuildConfig.APPLICATION_ID}:${BuildConfig.VERSION_NAME}"
        assertEquals((expected + project).sorted(), entries.map { it.coordinate }.sorted())
    }

    @Test
    fun everyEntryOpensItsBundledLicense() {
        val specialAssets = mapOf(
            BuildConfig.APPLICATION_ID to "PROJECT-MIT.txt",
            "dev.ryuya.xposedkit:xposed-runtime-kit" to "XPOSED-RUNTIME-KIT-0.2.2.txt",
            "org.luckypray:dexkit" to "DEXKIT-2.3.1.txt",
            "dev.rikka.ndk.thirdparty:cxx" to "LIBCXX-1.2.0.txt",
            "org.jetbrains.kotlin:kotlin-stdlib" to "KOTLIN-2.5.0.txt",
        )
        for (entry in entries) {
            val file = specialAssets[entry.module] ?: "APACHE-2.0.txt"
            assertEquals(entry.module, "legal/$file", entry.asset)
            val asset = assets.resolve(entry.asset)
            assertTrue(entry.asset, asset.isFile && asset.length() > 0)
        }
    }

    @Test
    fun bundledTextsMatchOriginalBytes() {
        assertArrayEquals(File("../LICENSE").readBytes(), assets.resolve("legal/PROJECT-MIT.txt").readBytes())
        // 見出しだけ残った場合や、条文の途中が欠けた場合も原文との差を検出する。
        val hashes = mapOf(
            "APACHE-2.0.txt" to "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30",
            "DEXKIT-2.3.1.txt" to "41d5f455fd3514b0f0ff15412a8b3252821d59981cc797a23ff817958b16bde3",
            "KOTLIN-2.5.0.txt" to "a6927dcb7f5e8fc82bae9c40a30d5b273b11ab1ea1c57281d99c83ce1c4c7c89",
            "LIBCXX-1.2.0.txt" to "539dd7aed86e8a4f12cbdd0e6c50c189c7d74847e4fecc64ce2c6ee3a01da38b",
            "XPOSED-RUNTIME-KIT-0.2.2.txt" to "a7f6ff4d3a3e4145b02457b7ad2cddc8d4b7c63a45914f6a85d39bb4b34a8fe5",
        )
        for ((file, expected) in hashes) {
            val bytes = assets.resolve("legal/$file").readBytes()
            assertEquals(file, expected, MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())
        }
    }

    @Test
    fun dexKitIncludesApacheAndBothVersionThreeGnuLicenses() {
        val text = assets.resolve("legal/DEXKIT-2.3.1.txt").readText()
        assertTrue(text.contains(assets.resolve("legal/APACHE-2.0.txt").readText()))
        for (name in listOf("GNU LESSER GENERAL PUBLIC LICENSE", "GNU GENERAL PUBLIC LICENSE")) {
            assertTrue(name, Regex("$name\\s+Version 3, 29 June 2007").containsMatchIn(text))
        }
        assertTrue(text.contains("6. Revised Versions of the GNU Lesser General Public License."))
        assertTrue(text.contains("17. Interpretation of Sections 15 and 16."))
    }

    @Test
    fun llvmExceptionAndKotlinThirdPartyTermsAreIncluded() {
        val llvm = assets.resolve("legal/LIBCXX-1.2.0.txt").readText()
        assertTrue(llvm.contains("LLVM Exceptions to the Apache 2.0 License"))
        assertTrue(llvm.contains("with the conditions of Sections 4(a), 4(b) and 4(d) of the License."))
        val kotlin = assets.resolve("legal/KOTLIN-2.5.0.txt").readText()
        assertTrue(kotlin.contains("Neither the name of JSR-310 nor the names of its contributors"))
        assertTrue(kotlin.contains("Boost Software License - Version 1.0"))
    }

    @Test
    fun mitLicensesRetainTheirOwnNoticesAndPermissionText() {
        val project = assets.resolve("legal/PROJECT-MIT.txt").readText()
        val kit = assets.resolve("legal/XPOSED-RUNTIME-KIT-0.2.2.txt").readText()
        assertTrue(project.contains("Copyright (c) 2026 ryuya0124 (GalaxyCaptureTools)"))
        assertTrue(kit.contains("Copyright (c) 2026 ryuya0124\n"))
        for (text in listOf(project, kit)) {
            assertTrue(text.startsWith("MIT License"))
            assertTrue(text.contains("Permission is hereby granted, free of charge"))
            assertTrue(text.contains("THE SOFTWARE IS PROVIDED \"AS IS\""))
        }
    }
}
