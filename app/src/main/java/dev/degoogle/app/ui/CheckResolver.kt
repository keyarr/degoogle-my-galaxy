package dev.degoogle.app.ui

import dev.degoogle.app.domain.Capability
import dev.degoogle.app.domain.CapabilityResult
import dev.degoogle.app.domain.CapabilityStatus
import dev.degoogle.app.domain.CompatibilityDecision

object CheckResolver {
    val CHECK_CAPABILITIES: Map<String, Capability> = mapOf(
        "root" to Capability.ROOT,
        "mount_namespace" to Capability.GLOBAL_MOUNT_NAMESPACE,
        "bind_mount" to Capability.BIND_MOUNT,
        "selinux_context" to Capability.SELINUX_CONTEXT_CLONABLE,
        "signature_spoofing" to Capability.SIGNATURE_SPOOFING,
        "system_gms_found" to Capability.SYSTEM_GMS_FOUND,
        "system_gsf_found" to Capability.SYSTEM_GSF_FOUND,
        "system_store_found" to Capability.SYSTEM_STORE_FOUND,
        "gms_maskable" to Capability.GMS_MASKABLE,
        "gsf_maskable" to Capability.GSF_MASKABLE,
        "store_maskable" to Capability.STORE_MASKABLE,
        "selinux_enforcing" to Capability.SELINUX_ENFORCING,
        "safe_soft_reboot" to Capability.SAFE_SOFT_REBOOT,
        "safe_restore" to Capability.SAFE_RESTORE,
    )

    fun resolveChecks(
        checks: List<DeviceCheck>,
        decision: CompatibilityDecision,
        overrides: Map<String, CheckStatus> = emptyMap(),
    ): List<DeviceCheck> = checks.map { check ->
        overrides[check.id]?.let { status -> check.copy(status = status) }
            ?: when {
                check.id == "compatibility" -> resolveCompatibility(check, decision)
                check.id in CHECK_CAPABILITIES -> resolveCapability(check, decision)
                check.status == CheckStatus.PENDING -> check.copy(status = CheckStatus.FAILED)
                else -> check
            }
    }

    fun resolveCapability(check: DeviceCheck, decision: CompatibilityDecision): DeviceCheck {
        val capability = CHECK_CAPABILITIES[check.id] ?: return check
        val result = decision.matrix[capability]
        val status = when (result.status) {
            CapabilityStatus.PASS -> CheckStatus.CONFIRMED
            CapabilityStatus.WARN -> CheckStatus.WARNING
            CapabilityStatus.UNKNOWN -> CheckStatus.UNKNOWN
            CapabilityStatus.FAIL -> CheckStatus.FAILED
        }
        return check.copy(status = status, detail = detailFor(result))
    }

    fun resolveCompatibility(check: DeviceCheck, decision: CompatibilityDecision): DeviceCheck = check.copy(
        status = if (decision.canExecuteNormally) CheckStatus.CONFIRMED else CheckStatus.FAILED,
        detail = if (decision.canExecuteNormally) "" else decision.reasons.joinToString("; "),
    )

    fun canStartOperation(ui: UiState): Boolean =
        ui.resultCurrent && !ui.refreshing && ui.compatibility.canExecuteNormally

    private fun detailFor(result: CapabilityResult): String = if (result.status == CapabilityStatus.PASS) {
        ""
    } else {
        listOfNotNull(
            result.reason.takeIf { it.isNotBlank() },
            result.evidence.takeIf { it.isNotBlank() },
        ).joinToString("; ")
    }
}
