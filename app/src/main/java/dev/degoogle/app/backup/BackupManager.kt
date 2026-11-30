package dev.degoogle.app.backup

import dev.degoogle.app.root.RootExecutor
import dev.degoogle.app.root.RootResult

/**
 * Utility operations for backups in the MicroG Session format.
 *
 * Creation and restoration are handled by the shell backend; this class only handles
 * explicit deletion requested by the UI.
 */
class BackupManager(
    private val executor: RootExecutor,
) {

    var lastFailureDetail: String? = null
        private set

    var lastFailureExitCode: Int = -1
        private set

    /** Deletes the backup. The app asks for confirmation before calling this. */
    suspend fun delete(): Boolean {
        lastFailureDetail = null
        val r = executor.execute(
            listOf("rm", "-rf", "/data/local/tmp/microg-backup")
        )
        if (r.succeeded) return true
        lastFailureExitCode = r.exitCode
        lastFailureDetail = when (r) {
            is RootResult.Error -> r.message
            else -> r.stderr.trim().takeLast(400)
        }.ifBlank { "exit ${r.exitCode}" }
        return false
    }
}
