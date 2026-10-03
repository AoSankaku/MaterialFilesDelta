/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.storageanalysis

import android.app.AppOpsManager
import android.app.Application
import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.Process
import android.os.storage.StorageManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.compat.getDescriptionCompat
import me.zhanghai.android.files.compat.isPrimaryCompat
import me.zhanghai.android.files.compat.pathCompat
import me.zhanghai.android.files.compat.storageVolumesCompat

data class AnalysisStorage(val id: String, val label: String, val path: String)
data class AppStorageEntry(val packageName: String, val label: String, val bytes: Long)
data class AppStorageResult(
    val entries: List<AppStorageEntry>,
    val permissionRequired: Boolean,
    val apkOnlyEstimate: Boolean,
    val unavailableCount: Int = 0
)
data class StorageAnalysisState(
    val isRunning: Boolean = false,
    val progress: ScanProgress? = null,
    val result: StorageScanResult? = null,
    val applications: AppStorageResult? = null,
    val error: String? = null,
    val activeStorage: AnalysisStorage? = null
)

class StorageAnalysisViewModel(application: Application) : AndroidViewModel(application) {
    private val _state = MutableStateFlow(StorageAnalysisState())
    val state: StateFlow<StorageAnalysisState> = _state.asStateFlow()
    private val scanner = StorageAnalysisScanner()
    private var scanJob: Job? = null
    private var scanCancellation: ScanCancellation? = null
    private var generation = 0

    fun start(storage: AnalysisStorage) {
        cancel()
        val scanGeneration = generation
        val cancellation = ScanCancellation()
        scanCancellation = cancellation
        _state.value = StorageAnalysisState(isRunning = true, activeStorage = storage)
        scanJob = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    scanner.scan(storage.path, cancellation) { progress ->
                        publishProgress(scanGeneration, progress)
                    }
                }
                cancellation.check()
                if (scanGeneration != generation) return@launch
                _state.value = _state.value.copy(result = result, progress = ScanProgress(
                    ScanPhase.SCANNING_APPLICATIONS, 0, result.directoriesVisited,
                    result.inaccessibleEntries, result.symbolicLinksSkipped, result.opaqueVaultsSkipped,
                    result.directoriesOmitted, result.duplicateCandidatesOmitted))
                val applications = withContext(Dispatchers.IO) {
                    scanApplications(getApplication(), storage, cancellation) { count ->
                        publishProgress(scanGeneration, ScanProgress(
                        ScanPhase.SCANNING_APPLICATIONS, result.filesVisited, result.directoriesVisited,
                        result.inaccessibleEntries, result.symbolicLinksSkipped, result.opaqueVaultsSkipped,
                        result.directoriesOmitted, result.duplicateCandidatesOmitted
                        ).copy(filesVisited = count.toLong()))
                    }
                }
                cancellation.check()
                if (scanGeneration != generation) return@launch
                _state.value = _state.value.copy(isRunning = false, result = result, applications = applications)
            } catch (_: CancellationException) {
                if (scanGeneration == generation) _state.value = _state.value.copy(isRunning = false, progress = null)
            } catch (_: Exception) {
                if (scanGeneration == generation) _state.value = _state.value.copy(isRunning = false,
                    progress = null, error = getApplication<Application>().getString(R.string.storage_analysis_error))
            } finally {
                if (scanGeneration == generation) {
                    scanCancellation = null
                    scanJob = null
                }
            }
        }
    }

    fun cancel() {
        generation++
        scanCancellation?.cancel()
        scanJob?.cancel()
        if (_state.value.isRunning) _state.value = _state.value.copy(isRunning = false, progress = null)
    }

    fun clearResultsForStorageSelection(storage: AnalysisStorage) {
        if (_state.value.isRunning) cancel()
        _state.value = StorageAnalysisState(activeStorage = storage)
    }

    fun retryApplications() {
        val storage = _state.value.activeStorage ?: return
        val result = _state.value.result ?: return
        if (_state.value.isRunning) return
        val scanGeneration = ++generation
        val cancellation = ScanCancellation()
        scanCancellation = cancellation
        _state.value = _state.value.copy(isRunning = true,
            progress = ScanProgress(ScanPhase.SCANNING_APPLICATIONS, result.filesVisited,
                result.directoriesVisited, result.inaccessibleEntries, result.symbolicLinksSkipped,
                result.opaqueVaultsSkipped, result.directoriesOmitted, result.duplicateCandidatesOmitted),
            error = null)
        scanJob = viewModelScope.launch {
            try {
                val applications = withContext(Dispatchers.IO) {
                    scanApplications(getApplication(), storage, cancellation) { count ->
                        val progress = ScanProgress(ScanPhase.SCANNING_APPLICATIONS, count.toLong(),
                            result.directoriesVisited, result.inaccessibleEntries,
                            result.symbolicLinksSkipped, result.opaqueVaultsSkipped,
                            result.directoriesOmitted, result.duplicateCandidatesOmitted)
                        publishProgress(scanGeneration, progress)
                    }
                }
                cancellation.check()
                if (scanGeneration != generation) return@launch
                _state.value = _state.value.copy(isRunning = false, applications = applications)
            } catch (_: CancellationException) {
                if (scanGeneration == generation) _state.value = _state.value.copy(isRunning = false, progress = null)
            } catch (_: Exception) {
                if (scanGeneration == generation) _state.value = _state.value.copy(isRunning = false,
                    progress = null, error = getApplication<Application>().getString(R.string.storage_analysis_error))
            } finally {
                if (scanGeneration == generation) {
                    scanCancellation = null
                    scanJob = null
                }
            }
        }
    }

    override fun onCleared() {
        cancel()
        super.onCleared()
    }

    /** Scanner callbacks run on Dispatchers.IO; marshal updates before touching generation or StateFlow. */
    private fun publishProgress(scanGeneration: Int, progress: ScanProgress) {
        viewModelScope.launch {
            if (scanGeneration == generation && _state.value.isRunning) {
                _state.value = _state.value.copy(progress = progress)
            }
        }
    }

    private fun scanApplications(
        context: Context,
        storage: AnalysisStorage,
        cancellation: ScanCancellation,
        onProgress: (Int) -> Unit
    ): AppStorageResult {
        val packageManager = context.packageManager
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            val entries = packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
                .mapNotNull { info ->
                    cancellation.check()
                    val bytes = apkSize(info)
                    if (bytes <= 0) null else AppStorageEntry(info.packageName, appLabel(packageManager, info), bytes)
                }.sortedByDescending { it.bytes }.take(MAX_APPS)
            return AppStorageResult(entries, permissionRequired = false, apkOnlyEstimate = true)
        }

        if (!hasUsageAccess(context)) return AppStorageResult(emptyList(), permissionRequired = true,
            apkOnlyEstimate = false)
        val manager = context.getSystemService(StorageStatsManager::class.java)
        val storageManager = context.getSystemService(StorageManager::class.java)
        val storageUuid = try {
            storageManager.getUuidForPath(File(storage.path))
        } catch (_: IOException) {
            return AppStorageResult(emptyList(), permissionRequired = false, apkOnlyEstimate = false,
                unavailableCount = 1)
        } catch (_: IllegalArgumentException) {
            return AppStorageResult(emptyList(), permissionRequired = false, apkOnlyEstimate = false,
                unavailableCount = 1)
        }
        val applications = packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
        val top = ArrayList<AppStorageEntry>(MAX_APPS + 1)
        var unavailable = 0
        for ((index, info) in applications.withIndex()) {
            cancellation.check()
            try {
                val stats = manager.queryStatsForPackage(storageUuid, info.packageName, Process.myUserHandle())
                val bytes = stats.appBytes + stats.dataBytes
                if (bytes > 0) {
                    top += AppStorageEntry(info.packageName, appLabel(packageManager, info), bytes)
                    if (top.size > MAX_APPS * 2) {
                        top.sortByDescending { it.bytes }
                        while (top.size > MAX_APPS) top.removeAt(top.lastIndex)
                    }
                }
            } catch (_: PackageManager.NameNotFoundException) {
                unavailable++
            } catch (_: IOException) {
                unavailable++
            } catch (_: SecurityException) {
                unavailable++
            }
            if (index % APP_PROGRESS_INTERVAL == 0) onProgress(index + 1)
        }
        top.sortByDescending { it.bytes }
        return AppStorageResult(top.take(MAX_APPS), permissionRequired = false,
            apkOnlyEstimate = false, unavailableCount = unavailable)
    }

    private fun hasUsageAccess(context: Context): Boolean {
        val appOps = context.getSystemService(AppOpsManager::class.java)
        return appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(),
            context.packageName) == AppOpsManager.MODE_ALLOWED
    }

    private fun apkSize(info: ApplicationInfo): Long {
        var size = File(info.sourceDir).length().coerceAtLeast(0L)
        info.splitPublicSourceDirs?.forEach { size += File(it).length().coerceAtLeast(0L) }
        return size
    }

    private fun appLabel(packageManager: PackageManager, info: ApplicationInfo): String =
        try { info.loadLabel(packageManager).toString().ifBlank { info.packageName } }
        catch (_: RuntimeException) { info.packageName }

    companion object {
        const val MAX_APPS = 100
        private const val APP_PROGRESS_INTERVAL = 20
    }
}

/** Currently mounted shared storage volumes only; never scans the filesystem root or SAF grants. */
fun availableAnalysisStorages(context: Context): List<AnalysisStorage> {
    val result = LinkedHashMap<String, AnalysisStorage>()
    val primary = Environment.getExternalStorageDirectory()
    result["primary"] = AnalysisStorage("primary", context.getString(R.string.storage_analysis_internal),
        primary.absolutePath)
    val manager = context.getSystemService(StorageManager::class.java)
    for (volume in manager.storageVolumesCompat) {
        if (volume.isPrimaryCompat || volume.state !in setOf(
                Environment.MEDIA_MOUNTED, Environment.MEDIA_MOUNTED_READ_ONLY)) continue
        val path = volume.pathCompat ?: continue
        result.putIfAbsent(path, AnalysisStorage(path, volume.getDescriptionCompat(context), path))
    }
    return result.values.toList()
}
