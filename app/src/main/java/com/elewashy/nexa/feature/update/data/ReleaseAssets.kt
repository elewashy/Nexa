package com.elewashy.nexa.feature.update.data

import com.elewashy.nexa.feature.update.data.dto.GitHubReleaseDto
import com.elewashy.nexa.feature.update.domain.model.ReleaseInfo
import com.elewashy.nexa.feature.update.domain.model.UpdateInstallationMode
import java.time.Instant

internal fun GitHubReleaseDto.toReleaseInfo(installationMode: UpdateInstallationMode): ReleaseInfo? {
    val version = tagName.removePrefix("v")
    if (!Regex("""[0-9]+(?:\.[0-9]+){1,2}(?:-beta\.[1-9][0-9]*)?""").matches(version) ||
        prerelease != ('-' in version)
    ) return null
    val suffix = when {
        !prerelease -> ""
        installationMode == UpdateInstallationMode.SeparateApp -> "-pre-standalone"
        else -> "-pre"
    }
    val expectedName = "Nexa_V$version$suffix.apk"
    val apkAsset = assets.firstOrNull { asset ->
        asset.name.equals(expectedName, ignoreCase = true)
    } ?: return null
    // Prefer the per-APK checksum file, then the generic multi-entry files.
    val checksumAsset = assets.firstOrNull { asset ->
        asset.name.equals("${apkAsset.name}.sha256", ignoreCase = true)
    } ?: assets.firstOrNull { asset ->
        asset.name.equals("checksums.txt", ignoreCase = true) ||
            asset.name.equals("SHA256SUMS", ignoreCase = true)
    }
    return ReleaseInfo(
        version = version,
        downloadUrl = apkAsset.browserDownloadUrl,
        releaseNotes = body.orEmpty(),
        createdAt = releaseDate(),
        fileSize = apkAsset.size,
        checksumUrl = checksumAsset?.browserDownloadUrl,
        targetPackage = if (suffix == "-pre-standalone") "com.elewashy.nexa.prerelease" else "com.elewashy.nexa",
        assetName = apkAsset.name,
    )
}

internal fun GitHubReleaseDto.releaseDate(): Instant? =
    runCatching { Instant.parse(publishedAt) }.getOrNull()
        ?: runCatching { Instant.parse(createdAt) }.getOrNull()
