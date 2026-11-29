package com.elewashy.nexa.feature.update.domain

import android.content.Context
import android.content.pm.PackageManager
import com.elewashy.nexa.BuildConfig
import com.elewashy.nexa.core.storage.AppPreferences
import com.elewashy.nexa.feature.update.data.UpdateRepository
import com.elewashy.nexa.feature.update.domain.model.ReleaseInfo
import com.elewashy.nexa.feature.update.domain.model.UpdateInstallationMode
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ManagerUpdateRepository @Inject constructor(
    private val repository: UpdateRepository,
    private val preferences: AppPreferences,
    @param:ApplicationContext private val context: Context,
) {
    private val mutex = Mutex()
    private var cachedPolicy: Pair<Boolean, UpdateInstallationMode>? = null
    private val _choices = MutableStateFlow<List<ReleaseInfo>>(emptyList())
    val choices = _choices.asStateFlow()
    private val _releasedAt = MutableStateFlow<Instant?>(null)
    private val _version = MutableStateFlow<String?>(null)
    private val _hasUpdate = MutableStateFlow(false)
    val releasedAt = _releasedAt.asStateFlow()
    val version = _version.asStateFlow()
    val hasUpdate = _hasUpdate.asStateFlow()
    suspend fun invalidate() = mutex.withLock {
        cachedPolicy = null
        _choices.value = emptyList()
        _version.value = null
        _releasedAt.value = null
        _hasUpdate.value = false
    }

    suspend fun getUpdateOrNull(refetch: Boolean = false, assetName: String? = null): ReleaseInfo? = mutex.withLock {
        if (BuildConfig.DEBUG) return null
        val settings = preferences.settings.first()
        val standalone = BuildConfig.UPDATE_CHANNEL == "prerelease-standalone"
        val include = standalone || settings.includePreReleaseUpdates
        val mode = if (standalone) UpdateInstallationMode.SeparateApp
            else UpdateInstallationMode.fromStoredValue(settings.preReleaseInstallationMode)
        val policy = include to mode
        if (refetch || policy != cachedPolicy) {
            val candidates = repository.getInstallableReleases(include, mode)
                .filter { !standalone || it.targetPackage == context.packageName }
                .sortedWith { a, b -> compareVersions(b.version, a.version) }
            val installed = candidates.map { it.targetPackage }.distinct().associateWith(::installedVersion)
            _choices.value = candidates.filter { release ->
                val current = installed[release.targetPackage]
                current == null || compareVersions(release.version, current) > 0
            }
            val latest = _choices.value.firstOrNull() ?: candidates.firstOrNull()
            _version.value = latest?.version
            _releasedAt.value = latest?.createdAt
            _hasUpdate.value = _choices.value.isNotEmpty()
            cachedPolicy = policy
        }
        if (assetName == null) _choices.value.firstOrNull() else _choices.value.firstOrNull { it.assetName == assetName }
    }

    @Suppress("DEPRECATION")
    private fun installedVersion(packageName: String): String? = try {
        context.packageManager.getPackageInfo(packageName, 0).versionName
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    companion object {
        internal fun compareVersions(latestVersion: String, currentVersion: String): Int {
            fun core(value: String) = value.removePrefix("v").substringBefore('-').split('.')
            val latest = core(latestVersion)
            val current = core(currentVersion)
            for (index in 0 until maxOf(latest.size, current.size)) {
                val a = latest.getOrNull(index)?.toIntOrNull() ?: 0
                val b = current.getOrNull(index)?.toIntOrNull() ?: 0
                if (a != b) return a.compareTo(b)
            }
            fun stage(value: String) = value.substringAfter("-beta.", "").toIntOrNull() ?: Int.MAX_VALUE
            return stage(latestVersion).compareTo(stage(currentVersion))
        }
    }
}
