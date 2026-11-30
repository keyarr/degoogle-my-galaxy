package dev.degoogle.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.serialization.json.Json

class CompatibilityEngineTest {

    private fun facts(
        fingerprint: String = "samsung/e3qxxx/e3q:16/UP1A.231005.007/S928BXXU1AXK1:user/release-keys",
        capabilities: Map<Capability, CapabilityResult> = allPassCapabilities(),
    ) = SystemFacts(
        rootOk = true,
        rootManager = "KernelSU",
        profileId = "samsung_sm-s928b",
        profileMatch = true,
        manufacturer = "samsung",
        model = "SM-S928B",
        device = "e3q",
        product = "e3qxxx",
        androidSdk = "36",
        androidRelease = "16",
        fingerprint = fingerprint,
        selinux = "Enforcing",
        abi = "arm64-v8a",
        gmsPath = "/product/priv-app/GmsCore/GmsCore.apk",
        gmsVersion = "stock",
        gmsVersionCode = "1",
        gmsUid = "10123",
        gmsFlags = "PRIVILEGED SYSTEM",
        gmsPrivileged = true,
        gsfPath = "/system_ext/priv-app/GoogleServicesFramework/GoogleServicesFramework.apk",
        storePath = "/product/priv-app/Phonesky/Phonesky.apk",
        storeVersion = "stock",
        mountGms = false,
        mountGmsIsOurs = false,
        mountGsf = false,
        mountGsfIsOurs = false,
        mountStore = false,
        mountStoreIsOurs = false,
        mountGmsSource = null,
        backupPresent = false,
        finalizeDone = false,
        shellState = DeviceState.STOCK,
        buildId = "UP1A.231005.007",
        oneUiVersion = "8.5",
        capabilityResults = capabilities,
    )

    @Test
    fun `match exato mais capabilities pass gera SUPPORTED`() {
        val decision = CompatibilityEngine.evaluate(facts())
        assertEquals(DeviceCompatibility.SUPPORTED, decision.compatibility)
        assertTrue(decision.canExecuteNormally)
    }

    @Test
    fun `updates em data app não transformam match exato em UNSUPPORTED`() {
        val gmsUpdate = "/data/app/~~gms/com.google.android.gms-1/base.apk"
        val storeUpdate = "/data/app/~~store/com.android.vending-1/base.apk"
        val decision = CompatibilityEngine.evaluate(
            facts().copy(
                gmsPath = gmsUpdate,
                gmsPackage = SystemPackageInfo(
                    packageName = "com.google.android.gms",
                    activeCodePath = gmsUpdate,
                    hasDataUpdate = true,
                ),
                storePath = storeUpdate,
                storePackage = SystemPackageInfo(
                    packageName = "com.android.vending",
                    activeCodePath = storeUpdate,
                    hasDataUpdate = true,
                ),
            ),
        )
        assertTrue(decision.knownGood.level == KnownGoodMatch.EXACT_MATCH)
        assertTrue(decision.compatibility != DeviceCompatibility.UNSUPPORTED)
    }

    @Test
    fun `GSF ausente sob máscara conhecida não invalida estado ativo`() {
        val decision = CompatibilityEngine.evaluate(
            facts().copy(
                gmsPath = "/product/priv-app/GmsCore/GmsCore.apk",
                gsfPath = null,
                storePath = "/product/priv-app/Phonesky/Companion.apk",
                mountGms = true,
                mountGmsIsOurs = true,
                mountGsf = true,
                mountGsfIsOurs = true,
                mountStore = true,
                mountStoreIsOurs = true,
            ),
        )
        assertEquals(DeviceCompatibility.SUPPORTED, decision.compatibility)
        assertTrue(decision.reasons.none { it.startsWith("gsf: expected=") })
    }

    @Test
    fun `maskable com update ativo é WARN e não UNKNOWN`() {
        val gmsUpdate = "/data/app/~~gms/com.google.android.gms-1/base.apk"
        val matrix = CapabilityEngine.evaluate(
            facts(capabilities = emptyMap()).copy(
                gmsPath = gmsUpdate,
                gmsPackage = SystemPackageInfo(
                    packageName = "com.google.android.gms",
                    activeCodePath = gmsUpdate,
                    hasDataUpdate = true,
                ),
            ),
        )
        assertEquals(CapabilityStatus.WARN, matrix[Capability.GMS_MASKABLE].status)
    }

    @Test
    fun `fingerprint fora da base não bloqueia runtime aprovado`() {
        val decision = CompatibilityEngine.evaluate(
            facts(fingerprint = "samsung/e3qxxx/e3q:16/NEW_BUILD:user/release-keys"),
        )
        assertEquals(DeviceCompatibility.SUPPORTED, decision.compatibility)
        assertTrue(decision.canExecuteNormally)
    }

    @Test
    fun `fabricante e modelo desconhecidos passam quando runtime passa`() {
        val decision = CompatibilityEngine.evaluate(
            facts(fingerprint = "google/akita/akita:16/NEW_BUILD:user/release-keys").copy(
                manufacturer = "Google",
                model = "Pixel 8a",
                device = "akita",
                product = "akita",
            ),
        )

        assertEquals(KnownGoodMatch.NO_MATCH, decision.knownGood.level)
        assertEquals(DeviceCompatibility.SUPPORTED, decision.compatibility)
        assertTrue(decision.canExecuteNormally)
    }

    @Test
    fun `signature spoofing desconhecido não bloqueia operação`() {
        val capabilities = allPassCapabilities().toMutableMap()
        capabilities[Capability.SIGNATURE_SPOOFING] = CapabilityResult.unknown("fixture sem prova")
        val decision = CompatibilityEngine.evaluate(facts(capabilities = capabilities))
        assertEquals(DeviceCompatibility.SUPPORTED, decision.compatibility)
        assertTrue(decision.canExecuteNormally)
    }

    @Test
    fun `critical capability UNKNOWN gera REQUIRES_PROFILE e bloqueia`() {
        val capabilities = allPassCapabilities().toMutableMap()
        capabilities[Capability.SYSTEM_GMS_FOUND] = CapabilityResult.unknown("GMS não observado")
        val decision = CompatibilityEngine.evaluate(facts(capabilities = capabilities))
        assertEquals(CapabilityStatus.UNKNOWN, decision.matrix[Capability.SYSTEM_GMS_FOUND].status)
        assertEquals(DeviceCompatibility.REQUIRES_PROFILE, decision.compatibility)
        assertFalse(decision.canExecuteNormally)
    }

    @Test
    fun `falha de restore torna ambiente unsafe`() {
        val capabilities = allPassCapabilities().toMutableMap()
        capabilities[Capability.SAFE_RESTORE] = CapabilityResult.fail("fixture sem rollback")
        val decision = CompatibilityEngine.evaluate(facts(capabilities = capabilities))
        assertEquals(DeviceCompatibility.UNSAFE, decision.compatibility)
    }

    @Test
    fun `SELinux permissive é aviso e não falha`() {
        val capabilities = allPassCapabilities().toMutableMap()
        capabilities.remove(Capability.SELINUX_ENFORCING)
        val decision = CompatibilityEngine.evaluate(
            facts(capabilities = capabilities).copy(selinux = "Permissive"),
        )
        assertEquals(CapabilityStatus.WARN, decision.matrix[Capability.SELINUX_ENFORCING].status)
        assertEquals(DeviceCompatibility.PROBABLY_SUPPORTED, decision.compatibility)
    }

    @Test
    fun `fallback de reboot exige opt-in e mantém recovery crítico`() {
        val capabilities = allPassCapabilities().toMutableMap()
        capabilities[Capability.SAFE_SOFT_REBOOT] = CapabilityResult.warn("fallback selected")
        val facts = facts(capabilities = capabilities).copy(
            rebootStrategy = RebootStrategy(method = "ZYGOTE_RESTART"),
        )
        assertFalse(CompatibilityEngine.evaluate(facts).canExecuteNormally)
        assertTrue(CompatibilityEngine.evaluate(facts, allowFallbackReboot = true).canExecuteNormally)

        capabilities[Capability.SAFE_RESTORE] = CapabilityResult.fail("restore unavailable")
        assertFalse(
            CompatibilityEngine.evaluate(facts.copy(capabilityResults = capabilities), allowFallbackReboot = true)
                .canExecuteNormally,
        )
    }

    @Test
    fun `path fora das raízes permitido não passa no locator`() {
        val info = PackageLocator.parse(
            packageName = "com.google.android.gms",
            pmPathOutput = "package:/data/local/tmp/foo/base.apk\n",
        )
        assertFalse(info.safeTarget)
        val capabilities = allPassCapabilities().toMutableMap()
        capabilities[Capability.GMS_MASKABLE] = CapabilityResult.fail("target outside allowed roots")
        val decision = CompatibilityEngine.evaluate(facts(capabilities = capabilities))
        assertEquals(DeviceCompatibility.UNSUPPORTED, decision.compatibility)
    }

    @Test
    fun `sem root continua bloqueado`() {
        val decision = CompatibilityEngine.evaluate(
            facts(capabilities = emptyMap()).copy(
                rootOk = false,
                manufacturer = "",
                model = "",
                fingerprint = "",
            ),
        )
        assertEquals(DeviceCompatibility.UNSUPPORTED, decision.compatibility)
        assertFalse(decision.canExecuteNormally)
    }

    @Test
    fun `reboot WARN blocks preparation pending validation`() {
        val capabilities = allPassCapabilities().toMutableMap()
        capabilities[Capability.SAFE_SOFT_REBOOT] = CapabilityResult.warn(
            "strategy exists, but firmware is unhomologated",
            "KSUD_SOFT_REBOOT",
        )
        val decision = CompatibilityEngine.evaluate(
            facts(
                fingerprint = "samsung/e3qxxx/e3q:16/BP4A.251205.006/S928BXXS6DZG1:user/release-keys",
                capabilities = capabilities,
            ).copy(
                rebootStrategy = RebootStrategy(RootBackendType.KERNELSU, "KSUD_SOFT_REBOOT", Confidence.LOW, false),
            ),
        )
        assertEquals(KnownGoodMatch.FIRMWARE_FAMILY_MATCH, decision.knownGood.level)
        assertEquals(DeviceCompatibility.PROBABLY_SUPPORTED, decision.compatibility)
        assertFalse(decision.canExecuteNormally)
    }

    @Test
    fun `unknown model still uses runtime requirements`() {
        val capabilities = allPassCapabilities().toMutableMap()
        capabilities[Capability.SAFE_SOFT_REBOOT] = CapabilityResult.warn(
            "strategy exists, but firmware is unhomologated",
            "SYS_POWERCTL_USERSPACE",
        )
        val decision = CompatibilityEngine.evaluate(
            facts(
                fingerprint = "samsung/pa3qxxx/pa3q:16/BP4A.251205.006/S938BXXSBCZG3:user/release-keys",
                capabilities = capabilities,
            ).copy(
                model = "SM-S938B",
                device = "pa3q",
                product = "pa3qxxx",
                rebootStrategy = RebootStrategy(RootBackendType.KERNELSU, "SYS_POWERCTL_USERSPACE", Confidence.LOW, false),
            ),
        )
        assertEquals(KnownGoodMatch.NO_MATCH, decision.knownGood.level)
        assertEquals(DeviceCompatibility.PROBABLY_SUPPORTED, decision.compatibility)
        assertFalse(decision.canExecuteNormally)
    }

    @Test
    fun `S25 com update não cai em UNKNOWN quando shell diz UNKNOWN`() {
        val gmsUpdate = "/data/app/~~x/com.google.android.gms-1/base.apk"
        val storeUpdate = "/data/app/~~y/com.android.vending-1/base.apk"
        val capabilities = allPassCapabilities().toMutableMap()
        capabilities[Capability.GMS_MASKABLE] = CapabilityResult.unknown("GMS: ambiguous original system path")
        capabilities[Capability.STORE_MASKABLE] = CapabilityResult.unknown("STORE: ambiguous original system path")
        capabilities[Capability.SAFE_SOFT_REBOOT] = CapabilityResult.warn(
            "strategy exists, but firmware is unhomologated",
            "KSUD_SOFT_REBOOT",
        )
        val decision = CompatibilityEngine.evaluate(
            facts(
                fingerprint = "samsung/pa3qxxx/pa3q:16/BP4A.251205.006/S938BXXSBCZG3_OXMBCZG3:user/release-keys",
                capabilities = capabilities,
            ).copy(
                model = "SM-S938B",
                device = "pa3q",
                product = "pa3qxxx",
                gmsPath = gmsUpdate,
                gmsPackage = SystemPackageInfo(
                    packageName = "com.google.android.gms",
                    activeCodePath = gmsUpdate,
                    originalSystemPath = null,
                    targetDirectory = "/data/app/~~x/com.google.android.gms-1",
                    hasDataUpdate = true,
                ),
                gsfPath = "/system_ext/priv-app/GoogleServicesFramework/GoogleServicesFramework.apk",
                gsfPackage = SystemPackageInfo(
                    packageName = "com.google.android.gsf",
                    activeCodePath = "/system_ext/priv-app/GoogleServicesFramework/GoogleServicesFramework.apk",
                    originalSystemPath = "/system_ext/priv-app/GoogleServicesFramework/GoogleServicesFramework.apk",
                    targetDirectory = "/system_ext/priv-app/GoogleServicesFramework",
                ),
                storePath = storeUpdate,
                storePackage = SystemPackageInfo(
                    packageName = "com.android.vending",
                    activeCodePath = storeUpdate,
                    originalSystemPath = null,
                    targetDirectory = "/data/app/~~y/com.android.vending-1",
                    hasDataUpdate = true,
                ),
            ),
        )
        assertEquals(KnownGoodMatch.NO_MATCH, decision.knownGood.level)
        assertEquals(CapabilityStatus.WARN, decision.matrix[Capability.GMS_MASKABLE].status)
        assertEquals(CapabilityStatus.WARN, decision.matrix[Capability.STORE_MASKABLE].status)
        assertEquals(DeviceCompatibility.PROBABLY_SUPPORTED, decision.compatibility)
        assertFalse(decision.canExecuteNormally)
    }

    @Test
    fun `target fora da allowlist sem update continua bloqueando`() {
        val badPath = "/data/local/tmp/foo/base.apk"
        val matrix = CapabilityEngine.evaluate(
            facts(capabilities = emptyMap()).copy(
                gmsPath = badPath,
                gmsPackage = SystemPackageInfo(
                    packageName = "com.google.android.gms",
                    activeCodePath = badPath,
                    originalSystemPath = null,
                    targetDirectory = "/data/local/tmp/foo",
                    hasDataUpdate = false,
                ),
            ),
        )
        assertEquals(CapabilityStatus.FAIL, matrix[Capability.GMS_MASKABLE].status)
    }

    @Test
    fun `compatibility report é serializável para diagnóstico`() {
        val facts = facts()
        val decision = CompatibilityEngine.evaluate(facts)
        val json = Json { encodeDefaults = true }.encodeToString(
            CompatibilityReport.serializer(),
            decision.report(facts),
        )

        assertTrue(json.contains("\"schemaVersion\""))
        assertTrue(json.contains("\"capabilities\""))
        assertTrue(json.contains("SUPPORTED"))
    }

    private fun allPassCapabilities(): Map<Capability, CapabilityResult> =
        CapabilityMatrix.CRITICAL_CAPABILITIES.associateWith { CapabilityResult.pass("fixture") }
}
