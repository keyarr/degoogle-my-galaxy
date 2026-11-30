package dev.degoogle.app.microg

import android.content.Context
import android.text.format.Formatter
import android.util.Log
import dev.degoogle.app.R
import dev.degoogle.app.root.BackendRunner
import dev.degoogle.app.domain.OperationMode
import dev.degoogle.app.root.RootExecutor
import java.io.File

/**
 * Orchestrates the microG flow using the shell backend. Each step is reported
 * through [onStep], and the flow aborts (without touching the system) if any check
 * fails.
 */
class MicrogManager(
    private val context: Context,
    private val executor: RootExecutor,
    private val backend: BackendRunner,
    private val validator: ApkValidator,
    private val releases: ReleaseRepository,
    private val onStep: (String) -> Unit = {},
) {

    var lastPostBootReason: String? = null
        private set

    var lastFailureDetail: String? = null
        private set

    companion object {
        private const val TAG = "DeGoogle.MicroG"
    }

    /** Readable label: versionName when trusted (F-Droid), otherwise versionCode. */
    private fun label(r: Release): String =
        if (r.sha256.isNotEmpty() && r.versionName.isNotEmpty()) "v${r.versionName}" else "v${r.versionCode}"

    data class PrepareResult(
        val succeeded: Boolean,
        val gmsRelease: Release?,
        val companionRelease: Release?,
        val message: String,
    )

    suspend fun prepareNewSession(): PrepareResult {
        lastFailureDetail = null
        Log.i(TAG, "starting prepareNewSession")
        onStep(context.getString(R.string.op_querying_repo))
        // GmsCore + Companion (FakeStore) must always come from the same source; never
        // mix GitHub and F-Droid in the same pair.
        val pair = releases.latestPair()
        val gms = pair?.gms
            ?: return PrepareResult(false, null, null, context.getString(R.string.op_repo_error)).also {
                Log.e(TAG, "failed to query GmsCore release")
            }
        Log.i(TAG, "GmsCore: v${gms.versionCode} ${gms.apkName} sha256=${gms.sha256.take(16)}…")
        onStep(context.getString(R.string.op_gms_release, label(gms)))

        val companion = pair.companion
        Log.i(TAG, "Companion: v${companion.versionCode} ${companion.apkName}")
        onStep(context.getString(R.string.op_companion_release, label(companion)))

        val downloads = File(context.filesDir, "downloads").apply { mkdirs() }

        val gmsApk = File(downloads, gms.downloadFileName)
        val companionApk = File(downloads, companion.downloadFileName)

        if (!isCachedReleaseValid(gmsApk, gms)) {
            val gmsLabel = context.getString(R.string.op_downloading_gms)
            onStep(gmsLabel)
            if (!downloadWithProgress(gmsLabel, gms, gmsApk)) {
                gmsApk.delete()
                return PrepareResult(false, gms, companion, context.getString(R.string.op_download_gms_failed))
            }
        }

        if (!isCachedReleaseValid(companionApk, companion)) {
            val companionLabel = context.getString(R.string.op_downloading_companion)
            onStep(companionLabel)
            if (!downloadWithProgress(companionLabel, companion, companionApk)) {
                companionApk.delete()
                return PrepareResult(false, gms, companion, context.getString(R.string.op_download_companion_failed))
            }
        }

        onStep(context.getString(R.string.op_validating_apks))
        val v1 = validator.validate(
            file = gmsApk,
            expectedPackage = MicrogPackages.GMS,
            expectedVersionCode = gms.versionCode,
            expectedVersionName = gms.versionName,
            expectedSha256 = gms.sha256,
            expectedCertSha256 = gms.certSha256,
        )
        if (v1 !is ApkValidator.ValidationResult.Ok) {
            gmsApk.delete()
            val reason = (v1 as? ApkValidator.ValidationResult.Failed)?.reason.orEmpty()
            return PrepareResult(false, gms, companion, context.getString(R.string.op_invalid_gms, reason))
        }
        val v2 = validator.validate(
            file = companionApk,
            expectedPackage = MicrogPackages.VENDING,
            expectedVersionCode = companion.versionCode,
            expectedVersionName = companion.versionName,
            expectedSha256 = companion.sha256,
            expectedCertSha256 = companion.certSha256,
        )
        if (v2 !is ApkValidator.ValidationResult.Ok) {
            companionApk.delete()
            val reason = (v2 as? ApkValidator.ValidationResult.Failed)?.reason.orEmpty()
            return PrepareResult(false, gms, companion, context.getString(R.string.op_invalid_companion, reason))
        }

        onStep(context.getString(R.string.op_preflight))
        val preflight = backend.preflight(OperationMode.MICROG)
        if (!preflight.succeeded) {
            return PrepareResult(
                false,
                gms,
                companion,
                context.getString(
                    R.string.op_preflight_blocked,
                    preflight.exitCode,
                    preflight.stderr.trim().takeLast(400),
                ),
            )
        }

        onStep(context.getString(R.string.op_applying_masks))
        val r = backend.prepare(
            gmsApk.absolutePath,
            companionApk.absolutePath,
            gms.sha256,
            companion.sha256,
        )
        if (!r.succeeded) {
            Log.e(TAG, "prepare failed exit=${r.exitCode}: ${r.stderr.lineSequence().lastOrNull()}")
            return PrepareResult(
                false, gms, companion,
                context.getString(
                    R.string.op_prepare_failed,
                    r.exitCode,
                    r.stderr.trim().takeLast(400),
                ),
            )
        }
        Log.i(TAG, "prepare ok")
        onStep(context.getString(R.string.op_prepared_success))
        return PrepareResult(true, gms, companion, "ok")
    }

    suspend fun finalize(): Boolean {
        lastFailureDetail = null
        onStep(context.getString(R.string.op_validating_post_boot))
        val r = backend.finalize()
        if (!r.succeeded) {
            val detail = context.getString(
                R.string.op_finalize_command_failed,
                r.exitCode,
                r.stderr.lineSequence().lastOrNull().orEmpty(),
            )
            lastFailureDetail = detail
            onStep(detail)
            return false
        }
        val postBoot = backend.postBootValidate()
        if (!postBoot.succeeded) {
            val reason = postBoot.facts.postBootReason?.takeIf { it.isNotBlank() }
                ?: postBoot.stderr.lineSequence().map(String::trim).lastOrNull(String::isNotEmpty)
            lastPostBootReason = reason
            val detail = if (reason.isNullOrBlank()) {
                context.getString(R.string.op_post_boot_failed)
            } else {
                "${context.getString(R.string.op_post_boot_failed)}: $reason"
            }
            lastFailureDetail = detail
            onStep(detail)
            return false
        }
        lastPostBootReason = null
        lastFailureDetail = null
        onStep(context.getString(R.string.op_post_boot_success))
        return true
    }

    suspend fun createBackup(): Boolean {
        lastFailureDetail = null
        onStep(context.getString(R.string.op_creating_backup))
        val r = backend.backup()
        if (!r.succeeded) {
            val detail = context.getString(
                R.string.op_backup_command_failed,
                r.exitCode,
                r.stderr.lineSequence().lastOrNull().orEmpty(),
            )
            lastFailureDetail = detail
            onStep(detail)
            return false
        }
        onStep(context.getString(R.string.op_backup_success))
        return true
    }

    suspend fun restoreBackup(): Boolean {
        lastFailureDetail = null
        onStep(context.getString(R.string.op_restoring_backup))
        val r = backend.restoreBackup()
        if (!r.succeeded) {
            val detail = context.getString(
                R.string.op_restore_backup_command_failed,
                r.exitCode,
                r.stderr.lineSequence().lastOrNull().orEmpty(),
            )
            lastFailureDetail = detail
            onStep(detail)
            return false
        }
        onStep(context.getString(R.string.op_restore_success))
        return true
    }

    suspend fun restoreStock(wipeData: Boolean = true): Boolean {
        lastFailureDetail = null
        onStep(context.getString(R.string.op_rollback_starting))
        val r = backend.restoreStock(wipeData)
        if (!r.succeeded) {
            val detail = context.getString(
                R.string.op_restore_stock_command_failed,
                r.exitCode,
                r.stderr.lineSequence().lastOrNull().orEmpty(),
            )
            lastFailureDetail = detail
            onStep(detail)
            return false
        }
        onStep(context.getString(R.string.op_rollback_prepared))
        return true
    }

    suspend fun reindexStock(): Boolean {
        lastFailureDetail = null
        onStep(context.getString(R.string.op_reindex_starting))
        val r = backend.reindexStock()
        if (!r.succeeded) {
            val detail = context.getString(
                R.string.op_reindex_failed,
                r.exitCode,
                r.stderr.lineSequence().lastOrNull().orEmpty(),
            )
            lastFailureDetail = detail
            onStep(detail)
            return false
        }
        onStep(context.getString(R.string.op_reindex_success))
        return true
    }

    suspend fun softReboot(): Boolean {
        lastFailureDetail = null
        onStep(context.getString(R.string.op_soft_reboot_requesting_log))
        val r = backend.softReboot()
        return r.succeeded
    }

    private fun isCachedReleaseValid(file: File, release: Release): Boolean =
        file.exists() && validator.validate(
            file = file,
            expectedPackage = release.packageName,
            expectedVersionCode = release.versionCode,
            expectedVersionName = release.versionName,
            expectedSha256 = release.sha256,
            expectedCertSha256 = release.certSha256,
        ) is ApkValidator.ValidationResult.Ok

    private fun downloadWithProgress(baseLabel: String, release: Release, targetFile: File): Boolean {
        val startMs = System.currentTimeMillis()
        var lastEmittedPercent = -1
        return releases.download(release, targetFile) { bytesRead, totalBytes ->
            val now = System.currentTimeMillis()
            val elapsedSec = ((now - startMs) / 1000.0).coerceAtLeast(0.1)
            val speedBytesPerSec = (bytesRead / elapsedSec).toLong()

            val percent = if (totalBytes > 0) ((bytesRead * 100) / totalBytes).toInt().coerceIn(0, 100) else 0
            val etaStr = if (totalBytes > 0 && speedBytesPerSec > 0) {
                val remainingBytes = (totalBytes - bytesRead).coerceAtLeast(0)
                val etaSec = remainingBytes / speedBytesPerSec
                formatDuration(etaSec)
            } else {
                "--:--"
            }

            val downloadedStr = Formatter.formatShortFileSize(context, bytesRead)
            val totalStr = if (totalBytes > 0) Formatter.formatShortFileSize(context, totalBytes) else "?"
            val speedStr = "${Formatter.formatShortFileSize(context, speedBytesPerSec)}/s"

            if (percent != lastEmittedPercent || bytesRead == totalBytes) {
                lastEmittedPercent = percent
                val progressText = context.getString(
                    R.string.op_download_progress,
                    baseLabel.removeSuffix("…").removeSuffix("..."),
                    percent,
                    downloadedStr,
                    totalStr,
                    speedStr,
                    etaStr,
                )
                onStep(progressText)
            }
        }
    }

    private fun formatDuration(seconds: Long): String {
        val m = seconds / 60
        val s = seconds % 60
        return "%02d:%02d".format(m, s)
    }
}
