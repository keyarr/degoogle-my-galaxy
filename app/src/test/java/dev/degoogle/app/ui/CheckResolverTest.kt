package dev.degoogle.app.ui

import dev.degoogle.app.domain.Capability
import dev.degoogle.app.domain.CapabilityMatrix
import dev.degoogle.app.domain.CapabilityResult
import dev.degoogle.app.domain.CompatibilityDecision
import dev.degoogle.app.domain.DeviceCompatibility
import dev.degoogle.app.domain.DeviceFacts
import dev.degoogle.app.domain.KnownGoodMatch
import dev.degoogle.app.domain.KnownGoodMatchResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CheckResolverTest {

    @Test
    fun `GMS_MASKABLE FAIL gera check FAILED com detail mesmo com package_locations CONFIRMED`() {
        val checks = listOf(
            DeviceCheck("package_locations", CheckStatus.CONFIRMED),
            DeviceCheck("gms_maskable", CheckStatus.CONFIRMED),
        )
        val decision = decision(
            capabilities = mapOf(
                Capability.GMS_MASKABLE to CapabilityResult.fail(
                    "target outside allowed roots",
                    "/data/local/tmp/foo",
                ),
            ),
        )

        val resolved = CheckResolver.resolveChecks(checks, decision)

        assertEquals(CheckStatus.CONFIRMED, resolved[0].status)
        assertEquals(CheckStatus.FAILED, resolved[1].status)
        assertTrue(resolved[1].detail.contains("target outside allowed roots"))
        assertTrue(resolved[1].detail.contains("/data/local/tmp/foo"))
    }

    @Test
    fun `resultados do matrix mapeiam para WARNING UNKNOWN e CONFIRMED`() {
        val checks = listOf(
            DeviceCheck("system_gms_found", CheckStatus.PENDING),
            DeviceCheck("gms_maskable", CheckStatus.PENDING),
            DeviceCheck("root", CheckStatus.PENDING),
            DeviceCheck("safe_restore", CheckStatus.PENDING),
        )
        val decision = decision(
            capabilities = mapOf(
                Capability.SYSTEM_GMS_FOUND to CapabilityResult.pass("GMS: /system/priv-app"),
                Capability.GMS_MASKABLE to CapabilityResult.warn(
                    "update in /data/app",
                    "/data/app/~~x/GmsCore",
                ),
                Capability.ROOT to CapabilityResult.unknown("root not observed"),
                Capability.SAFE_RESTORE to CapabilityResult.fail("rollback unavailable"),
            ),
        )

        val resolved = CheckResolver.resolveChecks(checks, decision)

        assertEquals(CheckStatus.CONFIRMED, resolved[0].status)
        assertEquals("", resolved[0].detail)
        assertEquals(CheckStatus.WARNING, resolved[1].status)
        assertTrue(resolved[1].detail.contains("update in /data/app"))
        assertTrue(resolved[1].detail.contains("/data/app/~~x/GmsCore"))
        assertEquals(CheckStatus.UNKNOWN, resolved[2].status)
        assertTrue(resolved[2].detail.contains("root not observed"))
        assertEquals(CheckStatus.FAILED, resolved[3].status)
    }

    @Test
    fun `check compatibility so e CONFIRMED quando canExecuteNormally`() {
        val check = DeviceCheck("compatibility", CheckStatus.CONFIRMED)

        val allowed = CheckResolver.resolveCompatibility(
            check,
            decision(canExecuteNormally = true),
        )
        assertEquals(CheckStatus.CONFIRMED, allowed.status)
        assertEquals("", allowed.detail)

        val blocked = CheckResolver.resolveCompatibility(
            check,
            decision(
                compatibility = DeviceCompatibility.UNSUPPORTED,
                canExecuteNormally = false,
                reasons = listOf("GMS_MASKABLE: failed", "SAFE_RESTORE: failed"),
            ),
        )
        assertEquals(CheckStatus.FAILED, blocked.status)
        assertEquals("GMS_MASKABLE: failed; SAFE_RESTORE: failed", blocked.detail)

        val fallbackOptIn = CheckResolver.resolveCompatibility(
            check,
            decision(
                compatibility = DeviceCompatibility.PROBABLY_SUPPORTED,
                canExecuteNormally = true,
                reasons = listOf("SAFE_SOFT_REBOOT: warning"),
            ),
        )
        assertEquals(CheckStatus.CONFIRMED, fallbackOptIn.status)
    }

    @Test
    fun `canStartOperation exige resultado atual e gate de execucao aberto`() {
        DeviceCompatibility.values().filter { it != DeviceCompatibility.SUPPORTED }.forEach { verdict ->
            assertFalse(
                CheckResolver.canStartOperation(
                    ui(decision(compatibility = verdict, canExecuteNormally = false)),
                ),
            )
        }
        assertTrue(CheckResolver.canStartOperation(ui(decision())))
        assertFalse(CheckResolver.canStartOperation(ui(decision(), resultCurrent = false)))
        assertFalse(CheckResolver.canStartOperation(ui(decision(), refreshing = true)))
        assertTrue(
            CheckResolver.canStartOperation(
                ui(decision(compatibility = DeviceCompatibility.PROBABLY_SUPPORTED, canExecuteNormally = true)),
            ),
        )
    }

    private fun decision(
        capabilities: Map<Capability, CapabilityResult> = emptyMap(),
        compatibility: DeviceCompatibility = DeviceCompatibility.SUPPORTED,
        canExecuteNormally: Boolean = compatibility == DeviceCompatibility.SUPPORTED,
        reasons: List<String> = emptyList(),
    ) = CompatibilityDecision(
        compatibility = compatibility,
        knownGood = KnownGoodMatchResult(KnownGoodMatch.EXACT_MATCH),
        matrix = CapabilityMatrix(capabilities),
        device = DeviceFacts(),
        rebootStrategy = null,
        canExecuteNormally = canExecuteNormally,
        reasons = reasons,
    )

    private fun ui(
        decision: CompatibilityDecision,
        resultCurrent: Boolean = true,
        refreshing: Boolean = false,
    ) = UiState(
        resultCurrent = resultCurrent,
        refreshing = refreshing,
        compatibility = decision,
    )
}
