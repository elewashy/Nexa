package com.elewashy.nexa.feature.update.data

import com.elewashy.nexa.feature.update.domain.model.ReleaseHistoryEntry
import com.elewashy.nexa.feature.update.domain.model.UpdateInstallationMode
import com.elewashy.nexa.feature.update.domain.model.ReleaseInfo

interface UpdateRepository {
    suspend fun getInstallableReleases(
        includePrereleases: Boolean = false,
        installationMode: UpdateInstallationMode = UpdateInstallationMode.MainApp,
    ): List<ReleaseInfo>
    suspend fun getReleases(includePrereleases: Boolean = false): List<ReleaseHistoryEntry>
}
