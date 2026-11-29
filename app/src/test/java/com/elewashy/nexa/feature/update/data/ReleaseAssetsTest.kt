package com.elewashy.nexa.feature.update.data

import com.elewashy.nexa.feature.update.data.dto.GitHubAssetDto
import com.elewashy.nexa.feature.update.data.dto.GitHubReleaseDto
import com.elewashy.nexa.feature.update.domain.model.UpdateInstallationMode.MainApp
import com.elewashy.nexa.feature.update.domain.model.UpdateInstallationMode.SeparateApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReleaseAssetsTest {
    private val main = "Nexa_V1.4.3-beta.1-pre.apk"
    private val separate = "Nexa_V1.4.3-beta.1-pre-standalone.apk"
    private fun release(vararg names: String) = GitHubReleaseDto(
        "v1.4.3-beta.1", null, null, "", null, true, false,
        names.map { GitHubAssetDto(it, "https://example.org/$it", 100) },
    )

    @Test fun eachModeSelectsItsOwnPackageAndChecksum() {
        val preview = release(separate, main, "$separate.sha256", "$main.sha256")
        val replacement = requireNotNull(preview.toReleaseInfo(MainApp))
        val independent = requireNotNull(preview.toReleaseInfo(SeparateApp))
        assertEquals("com.elewashy.nexa", replacement.targetPackage)
        assertEquals("com.elewashy.nexa.prerelease", independent.targetPackage)
        assertEquals("https://example.org/$main.sha256", replacement.checksumUrl)
        assertEquals("https://example.org/$separate.sha256", independent.checksumUrl)
    }

    @Test fun missingAssetNeverFallsBackToOtherIdentity() {
        assertNull(release(main).toReleaseInfo(SeparateApp))
        assertNull(release(separate).toReleaseInfo(MainApp))
    }

    @Test fun promotionRequiresStableTagAndMatchingStableAsset() {
        assertNull(release(main).copy(prerelease = false).toReleaseInfo(MainApp))
        val final = release("Nexa_V1.4.3.apk").copy(tagName = "v1.4.3", prerelease = false)
        assertEquals("com.elewashy.nexa", final.toReleaseInfo(SeparateApp)?.targetPackage)
    }
}
