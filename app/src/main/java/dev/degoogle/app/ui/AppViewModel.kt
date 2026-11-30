package dev.degoogle.app.ui

import android.app.Application
import java.io.File
import java.util.UUID
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.degoogle.app.backup.BackupManager
import dev.degoogle.app.data.Prefs
import dev.degoogle.app.domain.DeviceState
import dev.degoogle.app.domain.OperationMode
import dev.degoogle.app.domain.CompatibilityEngine
import dev.degoogle.app.domain.KnownGoodDatabase
import dev.degoogle.app.domain.TransactionJournalStore
import dev.degoogle.app.domain.TransactionReconciliation
import dev.degoogle.app.domain.TransactionState
import dev.degoogle.app.domain.StateDetector
import dev.degoogle.app.domain.SystemFacts
import dev.degoogle.app.microg.ApkValidator
import dev.degoogle.app.microg.MicrogManager
import dev.degoogle.app.microg.ReleaseRepository
import dev.degoogle.app.reboot.BackendRebootController
import dev.degoogle.app.reboot.RebootController
import dev.degoogle.app.reboot.SoftRebootFailure
import dev.degoogle.app.reboot.SoftRebootResult
import dev.degoogle.app.root.BackendInstaller
import dev.degoogle.app.root.BackendRunner
import dev.degoogle.app.root.SuRootExecutor
import dev.degoogle.app.security.SignatureSpoofingProbe
import dev.degoogle.app.domain.Capability
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import dev.degoogle.app.R
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private val CHECK_CAPABILITIES = CheckResolver.CHECK_CAPABILITIES

/**
 * ViewModel central. O estado da UI é sempre derivado do estado REAL do
 * sistema (via `probe`); nenhuma flag interna vira fonte de verdade.
 */
class AppViewModel(private val app: Application) : AndroidViewModel(app) {

    private val prefs = Prefs(app)
    private val transactionJournal = TransactionJournalStore.forAppFiles(app.filesDir)
    private val knownGoodDatabase: KnownGoodDatabase = runCatching {
        app.assets.open("compatibility/known_good.json").bufferedReader().use {
            KnownGoodDatabase.fromJson(it.readText())
        }
    }.getOrElse { KnownGoodDatabase.fallback() }

    private val executor = SuRootExecutor()
    private val signatureSpoofingProbe = SignatureSpoofingProbe(app.packageManager)
    private val backendPath = BackendInstaller(app).ensureInstalled()

    private val backend = backendPath?.let {
        BackendRunner(
            executor = executor,
            backendPath = it.absolutePath,
            transactionBase = File(app.filesDir, "transaction").absolutePath,
            operationId = { activeOperationId ?: transactionJournal.read()?.operationId },
            onProgress = ::appendOperationLog,
            onCheckProgress = ::updateCheckProgress,
        )
    }
    private val microg = backend?.let {
        MicrogManager(
            context = app,
            executor = executor,
            backend = it,
            validator = ApkValidator(app),
            releases = ReleaseRepository(),
            onStep = ::appendOperationLog,
        )
    }
    private val backupManager = backend?.let { BackupManager(executor) }
    private val reboot: RebootController? = backend?.let { BackendRebootController(it) }

    private val _ui = MutableStateFlow(UiState.INITIAL)
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private var activeOperationId: String? = null

    private fun clearOperationError() = _ui.update {
        it.copy(error = null, errorDetail = null)
    }

    private fun launchGuarded(block: suspend () -> Unit) =
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { block() }.onFailure { t ->
                if (t is CancellationException) throw t
                val detail = t.message?.takeIf { it.isNotBlank() } ?: t::class.java.simpleName
                _ui.update {
                    it.copy(
                        operationInProgress = false,
                        refreshing = false,
                        error = app.getString(R.string.error_unexpected),
                        errorDetail = detail,
                    )
                }
                appendOperationLog(false, detail)
            }
        }

    private fun updateCheckProgress(id: String, status: String) {
        val checkStatus = when (status) {
            "CONFIRMED" -> CheckStatus.CONFIRMED
            "FAILED" -> CheckStatus.FAILED
            else -> return
        }
        _ui.update { ui ->
            ui.copy(checks = ui.checks.map { if (it.id == id) it.copy(status = checkStatus) else it })
        }
    }

    private fun failPendingChecks() {
        _ui.update { ui ->
            ui.copy(checks = ui.checks.map {
                if (it.status == CheckStatus.PENDING) it.copy(status = CheckStatus.FAILED) else it
            })
        }
    }

    /**
     * Continua a mesma transação depois de o processo/app ser recriado. Um
     * rollback ou uma validação pós-boot não pode receber um operationId vazio
     * só porque o ViewModel perdeu a memória volátil.
     */
    private fun operationIdForCurrentTransaction(): String {
        activeOperationId?.takeIf { it.isNotBlank() }?.let { return it }
        val persisted = transactionJournal.read()?.operationId?.takeIf { it.isNotBlank() }
        val id = persisted ?: UUID.randomUUID().toString()
        activeOperationId = id
        return id
    }

    init {
        launchGuarded {
            _ui.update { it.copy(selectedMode = prefs.selectedMode.firstOrNull()) }
        }
        refresh(clearError = true)
    }

    /**
     * Re-deriva o estado real do sistema. Chamar após qualquer operação.
     * Por padrão PRESERVA o [UiState.error] da operação anterior (para o
     * usuário ver o que falhou); use [clearError] = true no arranque.
     */
    fun refresh(clearError: Boolean = false) {
        if (clearError) clearOperationError()
        _ui.update {
            it.copy(
                refreshing = true,
                resultCurrent = false,
                checks = INITIAL_DEVICE_CHECKS,
            )
        }
        launchGuarded {
            if (!executor.isRootAvailable()) {
                failPendingChecks()
                _ui.update { it.copy(refreshing = false) }
                return@launchGuarded
            }
            val backend = backend ?: run {
                failPendingChecks()
                _ui.update {
                    it.copy(
                        refreshing = false,
                        error = app.getString(R.string.error_backend_not_installed),
                    )
                }
                return@launchGuarded
            }

            val probe = backend.probe()
            if (!probe.raw.succeeded) {
                failPendingChecks()
                _ui.update {
                    it.copy(
                        refreshing = false,
                        error = app.getString(
                            R.string.error_probe_failed,
                            probe.raw.stderr,
                        ),
                    )
                }
                return@launchGuarded
            }
            val facts = probe.facts.copy(
                // O backend detecta módulos e emite evidência, mas a prova
                // decisiva precisa ocorrer via PackageManager no processo do
                // app, que é o caminho efetivamente usado pelas aplicações.
                capabilityResults = if (probe.facts.operationMode == OperationMode.PURE) {
                    probe.facts.capabilityResults
                } else {
                    probe.facts.capabilityResults + (
                        Capability.SIGNATURE_SPOOFING to signatureSpoofingProbe.check(
                            probe.facts.capabilityResults[Capability.SIGNATURE_SPOOFING],
                        )
                    )
                },
            )
            var journal = transactionJournal.read()
            val detectedState = StateDetector.detect(facts, profile = null)
            val modeConflict = journal?.let {
                it.operationMode == OperationMode.PURE && facts.operationMode == null ||
                    it.operationMode != null && facts.operationMode != null && it.operationMode != facts.operationMode
            } == true
            val state = if (modeConflict) DeviceState.ERROR else detectedState
            val compatibility = CompatibilityEngine.evaluate(
                facts,
                knownGoodDatabase,
                allowFallbackReboot = _ui.value.fallbackRebootOptIn,
            )

            var validationSucceeded = false
            var reconciliationSucceeded = true
            var postBootValidationSucceeded: Boolean? = null
            var failureDetail: String? = null
            val pureValidationPending = journal?.let { it.operationMode == OperationMode.PURE &&
                it.state in setOf(
                    TransactionState.PREFLIGHT_OK,
                    TransactionState.BACKUP_STARTED,
                    TransactionState.BACKUP_COMPLETE,
                    TransactionState.GMS_MASKED,
                    TransactionState.GSF_MASKED,
                    TransactionState.STORE_MASKED,
                    TransactionState.REBOOT_REQUESTED,
                    TransactionState.POST_BOOT_VALIDATING,
                ) } == true && state == DeviceState.DEGOOGLE_PREPARED &&
                facts.gmsPath.isNullOrBlank() && facts.gsfPath.isNullOrBlank() && facts.storePath.isNullOrBlank()
            if (TransactionReconciliation.shouldCommitActiveState(journal, state) || pureValidationPending) {
                // O processo pode ter chegado a MICROG_ACTIVE antes de a
                // Activity conseguir registrar COMMITTED. A validação completa
                // é obrigatória antes de fechar o journal; não basta confiar no
                // estado derivado pelo primeiro probe.
                val postBoot = backend.postBootValidate(streamProgress = false)
                if (postBoot.succeeded) {
                    val current = journal
                    if (current != null && transactionJournal.update(
                            operationId = current.operationId,
                            fingerprint = facts.fingerprint,
                            state = TransactionState.COMMITTED,
                            detail = if (journal?.operationMode == OperationMode.PURE) {
                                "post-boot validation confirmed active pure DeGoogle state"
                            } else {
                                "post-boot validation confirmed active microG state"
                            },
                        )
                    ) {
                        prefs.clearPendingOperation()
                        journal = transactionJournal.read()
                        validationSucceeded = true
                        postBootValidationSucceeded = true
                    } else {
                        reconciliationSucceeded = false
                        postBootValidationSucceeded = false
                    }
                } else {
                    reconciliationSucceeded = false
                    postBootValidationSucceeded = false
                    val current = journal
                    failureDetail = postBoot.facts.postBootReason?.takeIf { it.isNotBlank() }
                        ?: postBoot.stderr.lineSequence().map(String::trim).lastOrNull(String::isNotEmpty)
                        ?: "post-boot validation failed (exit ${postBoot.exitCode})"
                    if (current != null) {
                        val journalUpdated = transactionJournal.update(
                            operationId = current.operationId,
                            fingerprint = facts.fingerprint,
                            state = TransactionState.ROLLBACK_REQUIRED,
                            detail = failureDetail,
                        )
                        reconciliationSucceeded = reconciliationSucceeded && journalUpdated
                        journal = transactionJournal.read()
                    }
                    prefs.clearPendingOperation()
                }
            }
            var stockRestored = false
            val confirmedOperationId = facts.stockConfirmationOperationId
                ?.takeIf { it.isNotBlank() && it != "unknown" }
            if (TransactionReconciliation.shouldMarkStockRestored(
                    journal = journal,
                    state = state,
                    backendConfirmed = facts.stockRestoreConfirmed,
                    backendOperationId = facts.stockConfirmationOperationId,
                )
            ) {
                val stockJournalUpdated = transactionJournal.update(
                    operationId = journal?.operationId ?: confirmedOperationId ?: operationIdForCurrentTransaction(),
                    fingerprint = facts.fingerprint,
                    state = TransactionState.RESTORED,
                    detail = "stock state confirmed after rollback",
                    operationMode = journal?.operationMode ?: facts.operationMode,
                )
                reconciliationSucceeded = reconciliationSucceeded && stockJournalUpdated
                if (stockJournalUpdated) {
                    prefs.setSelectedMode(null)
                    prefs.clearPendingOperation()
                }
                journal = transactionJournal.read()
                stockRestored = stockJournalUpdated
            }
            // STORE_MASKED/PREPARED é o estado normal entre a preparação e o
            // soft reboot. Uma tentativa de reboot recusada não desfaz as
            // máscaras; portanto não pode transformar PREPARED em "transação
            // incompleta" só porque o journal registrou a recusa.
            val currentJournal = journal ?: transactionJournal.read()
            val journalDetail = currentJournal?.detail?.takeIf { it.isNotBlank() }

            // Um reboot de Rescue Party derruba root e mounts. Se o estado
            // derivado ainda prova a instalação do microG, o ambiente foi
            // reconstruído e validado: mostra um aviso dispensável, não um
            // erro que pede restauração do stock.
            val rescuePartyOnlyFailure = TransactionReconciliation.isRescuePartyOnlyFailure(
                journal = currentJournal,
                state = state,
                gmsPrivileged = facts.gmsPrivileged,
                gsfAbsent = facts.gsfPath.isNullOrEmpty(),
                finalizeDone = facts.finalizeDone,
            )
            val rescuePartyNoticeDismissed = currentJournal?.operationId?.let { operationId ->
                prefs.dismissedRescuePartyOperation.firstOrNull() == operationId
            } ?: false
            val rescuePartyNotice = rescuePartyOnlyFailure && !rescuePartyNoticeDismissed

            val pendingPreparation = when (state) {
                DeviceState.PREPARED -> journal?.state in setOf(
                    TransactionState.PREFLIGHT_OK,
                    TransactionState.BACKUP_STARTED,
                    TransactionState.BACKUP_COMPLETE,
                    TransactionState.GMS_MASKED,
                    TransactionState.GSF_MASKED,
                    TransactionState.STORE_MASKED,
                    TransactionState.REBOOT_REQUESTED,
                    TransactionState.POST_BOOT_VALIDATING,
                )
                DeviceState.DEGOOGLE_PREPARED -> journal?.let { it.operationMode == OperationMode.PURE &&
                    it.state in setOf(
                        TransactionState.PREFLIGHT_OK,
                        TransactionState.BACKUP_STARTED,
                        TransactionState.BACKUP_COMPLETE,
                        TransactionState.GMS_MASKED,
                        TransactionState.GSF_MASKED,
                        TransactionState.STORE_MASKED,
                        TransactionState.REBOOT_REQUESTED,
                        TransactionState.POST_BOOT_VALIDATING,
                    ) } == true
                DeviceState.RESTORE_PREPARED -> facts.stockReindexPending && journal?.state in setOf(
                    TransactionState.REBOOT_REQUESTED,
                    TransactionState.REINDEX_PENDING,
                )
                else -> false
            }
            val recoveryRequired = transactionJournal.requiresRecovery() &&
                !pendingPreparation &&
                !rescuePartyOnlyFailure

            val recoveryDetail = if (recoveryRequired) journalDetail else null
            val recoveryMessage = if (recoveryRequired) {
                when {
                    journalDetail?.contains("rescueparty", ignoreCase = true) == true ||
                    journalDetail?.contains("Rescue Party", ignoreCase = true) == true ->
                        app.getString(R.string.home_recovery_rescue_party)
                    journalDetail?.startsWith("boot reason") == true ||
                    journalDetail?.contains("post-boot validation", ignoreCase = true) == true ->
                        app.getString(R.string.home_recovery_post_boot_failed)
                    else -> null
                }
            } else null

            // Auxiliar: prompt de configuração na primeira instalação.
            val promptSeen = prefs.setupPromptSeen.firstOrNull() ?: false
            val needsPrompt = state == DeviceState.MICROG_ACTIVE && !facts.backupPresent && !promptSeen
            val selectedMode = if (stockRestored) {
                null
            } else if (state != DeviceState.STOCK) {
                journal?.operationMode ?: facts.operationMode
            } else {
                prefs.selectedMode.firstOrNull()
            }

            val completedChecks = CheckResolver.resolveChecks(
                checks = _ui.value.checks,
                decision = compatibility,
                overrides = mapOf(
                    "post_boot_validation" to if (postBootValidationSucceeded == false) {
                        CheckStatus.FAILED
                    } else {
                        CheckStatus.CONFIRMED
                    },
                    "transaction_reconciliation" to if (reconciliationSucceeded) {
                        CheckStatus.CONFIRMED
                    } else {
                        CheckStatus.FAILED
                    },
                ),
            )
            val resultCanBeCurrent = reconciliationSucceeded &&
                completedChecks.filterNot { it.id in CHECK_CAPABILITIES || it.id == "compatibility" }
                    .none { it.status == CheckStatus.FAILED }

            _ui.update {
                val resolvedError = if (validationSucceeded || stockRestored) null else it.error
                if (resultCanBeCurrent) {
                    it.copy(
                        refreshing = false,
                        hasResult = true,
                        resultCurrent = true,
                        checks = completedChecks,
                        facts = facts,
                        state = state,
                        compatibility = compatibility,
                        recoveryRequired = recoveryRequired,
                        recoveryMessage = recoveryMessage,
                        recoveryDetail = recoveryDetail,
                        rescuePartyNotice = rescuePartyNotice,
                        needsSetupPrompt = needsPrompt,
                        selectedMode = selectedMode,
                        modeDialogVisible = if (stockRestored) false else it.modeDialogVisible,
                        error = resolvedError,
                        errorDetail = if (resolvedError == null) null else it.errorDetail ?: failureDetail,
                    )
                } else {
                    it.copy(
                        refreshing = false,
                        resultCurrent = false,
                        checks = completedChecks,
                        compatibility = compatibility,
                        error = it.error ?: app.getString(R.string.error_refresh_incomplete),
                        errorDetail = if (it.error != null) {
                            it.errorDetail ?: failureDetail
                        } else {
                            completedChecks.filter { check -> check.status == CheckStatus.FAILED }
                                .joinToString("; ") { check -> "${check.id}: ${check.detail}" }
                                .ifBlank { failureDetail }
                        },
                    )
                }
            }
        }
    }

    fun openModeDialog() {
        val current = _ui.value
        if (!current.resultCurrent || current.refreshing || current.state != DeviceState.STOCK || current.operationInProgress || current.recoveryRequired) return
        _ui.update { it.copy(modeDialogVisible = true) }
    }

    fun dismissModeDialog() = _ui.update { it.copy(modeDialogVisible = false) }

    fun allowFallbackReboot() {
        if (!_ui.value.resultCurrent || _ui.value.refreshing) return
        _ui.update { it.copy(fallbackRebootOptIn = true) }
        backend?.setFallbackRebootOptIn(true)
        refresh()
    }

    fun selectMode(mode: OperationMode) {
        val current = _ui.value
        if (!current.resultCurrent || current.refreshing || current.state != DeviceState.STOCK || current.operationInProgress || current.recoveryRequired) return
        _ui.update { it.copy(selectedMode = mode, modeDialogVisible = false) }
        viewModelScope.launch(Dispatchers.IO) { prefs.setSelectedMode(mode) }
    }

    /** Executes the selected operation after explicit slider confirmation. */
    fun degoogle() {
        val initial = _ui.value
        if (!initial.resultCurrent || initial.refreshing || initial.state != DeviceState.STOCK || initial.operationInProgress || initial.recoveryRequired) return
        val mode = initial.selectedMode ?: return
        val backend = backend ?: return
        val decision = _ui.value.compatibility
        if (!decision.canExecuteNormally) {
            val message = when {
                decision.compatibility == dev.degoogle.app.domain.DeviceCompatibility.SUPPORTED ->
                    app.getString(R.string.compat_err_preflight_blocked)
                else ->
                    app.getString(
                        R.string.compat_err_execution_blocked,
                        decision.compatibility.name,
                        decision.reasons.take(3).joinToString("; "),
                    )
            }
            val reasons = decision.reasons.take(3).joinToString("; ")
            _ui.update {
                it.copy(
                    error = message,
                    errorDetail = reasons.takeIf {
                        decision.compatibility == dev.degoogle.app.domain.DeviceCompatibility.SUPPORTED
                    },
                    steps = listOf(StepLog(false, message)),
                )
            }
            return
        }
        launchGuarded {
            clearOperationError()
            activeOperationId = UUID.randomUUID().toString()
            transactionJournal.update(
                operationId = operationIdForCurrentTransaction(),
                fingerprint = _ui.value.facts.fingerprint,
                state = TransactionState.PREFLIGHT_OK,
                detail = "compatibility engine authorized; backend preflight pending",
                operationMode = mode,
            )
            _ui.update {
                it.copy(
                    operationInProgress = true,
                    steps = listOf(StepLog(null, app.getString(R.string.op_preparing_env))),
                )
            }
            val result = if (mode == OperationMode.PURE) {
                appendOperationLog(app.getString(R.string.op_preflight))
                val preflight = backend.preflight(OperationMode.PURE)
                if (!preflight.succeeded) {
                    PurePrepareResult(
                        false,
                        app.getString(
                            R.string.op_preflight_blocked,
                            preflight.exitCode,
                            preflight.stderr.trim().takeLast(400),
                        ),
                    )
                } else {
                    val prepared = backend.preparePure()
                    PurePrepareResult(
                        prepared.succeeded,
                        if (prepared.succeeded) "ok" else app.getString(
                            R.string.op_prepare_failed,
                            prepared.exitCode,
                            prepared.stderr.trim().takeLast(400),
                        ),
                    )
                }
            } else {
                val manager = microg
                if (manager == null) PurePrepareResult(false, app.getString(R.string.error_backend_not_installed))
                else manager.prepareNewSession().let { PurePrepareResult(it.succeeded, it.message) }
            }
            transactionJournal.update(
                operationId = operationIdForCurrentTransaction(),
                fingerprint = _ui.value.facts.fingerprint,
                state = if (result.succeeded) TransactionState.STORE_MASKED else TransactionState.FAILED,
                detail = result.message,
                operationMode = mode,
            )
            _ui.update {
                it.copy(
                    operationInProgress = false,
                    steps = it.steps.plusUnlessDuplicate(StepLog(
                        result.succeeded,
                        if (result.succeeded) {
                            app.getString(R.string.op_prepared_success)
                        } else {
                            result.message
                        },
                    )).takeLast(MAX_OPERATION_LOG_LINES),
                    error = if (result.succeeded) null else result.message,
                    errorDetail = null,
                )
            }
            refresh()
        }
    }

    private data class PurePrepareResult(val succeeded: Boolean, val message: String)

    /** Executa a fase final pós-boot (MICROG_BOOTED → ativo). */
    fun finalizeIfNeeded() {
        if (!_ui.value.resultCurrent || _ui.value.refreshing) return
        if (_ui.value.facts.operationMode == OperationMode.PURE) return
        val m = microg ?: return
        launchGuarded {
            clearOperationError()
            _ui.update {
                it.copy(
                    operationInProgress = true,
                    steps = listOf(StepLog(null, app.getString(R.string.op_validating_post_boot))),
                )
            }
            // Como no install do MicroG Session, restaura os dados antes dos
            // grants/appops. Isso mantém o GMS parado enquanto a identidade FCM
            // é recolocada e evita finalizar uma instalação sem o backup.
            val probe = backend?.probe()
            val hasBackup = probe?.raw?.succeeded == true && probe.facts.backupPresent
            val restoreOk = !hasBackup || m.restoreBackup()
            val ok = restoreOk && m.finalize()
            val detail = if (ok) {
                "post-boot validation completed"
            } else {
                m.lastPostBootReason ?: "finalize or post-boot validation failed"
            }
            transactionJournal.update(
                operationId = operationIdForCurrentTransaction(),
                fingerprint = _ui.value.facts.fingerprint,
                state = if (ok) TransactionState.COMMITTED else TransactionState.ROLLBACK_REQUIRED,
                detail = detail,
            )
            _ui.update {
                it.copy(
                    operationInProgress = false,
                    steps = it.steps.plusUnlessDuplicate(StepLog(
                        ok,
                        when {
                            !restoreOk -> app.getString(R.string.op_restore_backup_failed)
                            !ok -> app.getString(R.string.op_post_boot_failed)
                            else -> app.getString(R.string.op_post_boot_success)
                        },
                    )).takeLast(MAX_OPERATION_LOG_LINES),
                    error = when {
                        !restoreOk -> app.getString(R.string.op_restore_backup_failed)
                        !ok -> app.getString(R.string.op_finalize_failed)
                        else -> null
                    },
                    errorDetail = if (ok) null else m.lastFailureDetail ?: detail,
                )
            }
            refresh()
        }
    }

    fun createBackup() {
        if (!_ui.value.resultCurrent || _ui.value.refreshing) return
        if (isPureModeActive()) return
        val m = microg ?: return
        launchGuarded {
            clearOperationError()
            _ui.update {
                it.copy(
                    operationInProgress = true,
                    steps = listOf(StepLog(null, app.getString(R.string.op_creating_backup))),
                )
            }
            val ok = m.createBackup()
            _ui.update {
                it.copy(
                    operationInProgress = false,
                    steps = it.steps.plusUnlessDuplicate(StepLog(
                        ok,
                        if (ok) {
                            app.getString(R.string.op_backup_success)
                        } else {
                            app.getString(R.string.op_backup_failed)
                        },
                    )).takeLast(MAX_OPERATION_LOG_LINES),
                    error = if (ok) null else app.getString(R.string.op_backup_failed),
                    errorDetail = if (ok) null else m.lastFailureDetail,
                )
            }
            refresh()
        }
    }

    /** Restaura manualmente o backup local no formato do MicroG Session. */
    fun restoreBackup() {
        if (!_ui.value.resultCurrent || _ui.value.refreshing) return
        if (isPureModeActive()) return
        val m = microg ?: return
        launchGuarded {
            clearOperationError()
            _ui.update {
                it.copy(
                    operationInProgress = true,
                    steps = listOf(StepLog(null, app.getString(R.string.op_restoring_backup))),
                )
            }
            val ok = m.restoreBackup()
            _ui.update {
                it.copy(
                    operationInProgress = false,
                    steps = it.steps.plusUnlessDuplicate(StepLog(
                        ok,
                        if (ok) {
                            app.getString(R.string.op_restore_success)
                        } else {
                            app.getString(R.string.op_restore_backup_failed)
                        },
                    )).takeLast(MAX_OPERATION_LOG_LINES),
                    error = if (ok) null else app.getString(R.string.op_restore_backup_failed),
                    errorDetail = if (ok) null else m.lastFailureDetail,
                )
            }
            refresh()
        }
    }

    /**
     * Recuperação do estado ERROR com GMS/vending em /data/app: remove os
     * updates (volta ao base).
     */
    fun removeGmsUpdate() {
        if (!_ui.value.resultCurrent || _ui.value.refreshing) return
        val b = backend ?: return
        launchGuarded {
            clearOperationError()
            _ui.update {
                it.copy(
                    operationInProgress = true,
                    steps = listOf(StepLog(null, app.getString(R.string.op_removing_updates))),
                )
            }
            val res = b.cleanup()
            val ok = res.succeeded
            _ui.update {
                it.copy(
                    operationInProgress = false,
                    steps = it.steps.plusUnlessDuplicate(StepLog(
                        ok,
                        if (ok) app.getString(R.string.op_updates_removed) else app.getString(R.string.op_updates_remove_failed),
                    )).takeLast(MAX_OPERATION_LOG_LINES),
                    error = if (ok) null else app.getString(R.string.op_updates_remove_failed),
                    errorDetail = if (ok) null else app.getString(
                        R.string.op_command_failed_detail,
                        res.exitCode,
                        res.stderr.trim().takeLast(400),
                    ),
                )
            }
            refresh()
        }
    }

    fun deleteBackup() {
        if (!_ui.value.resultCurrent || _ui.value.refreshing) return
        val bm = backupManager ?: return
        launchGuarded {
            clearOperationError()
            _ui.update {
                it.copy(
                    operationInProgress = true,
                    steps = listOf(StepLog(null, app.getString(R.string.op_deleting_backup))),
                )
            }
            val ok = bm.delete()
            _ui.update {
                it.copy(
                    operationInProgress = false,
                    steps = it.steps.plusUnlessDuplicate(StepLog(
                        ok,
                        if (ok) app.getString(R.string.op_backup_deleted) else app.getString(R.string.op_delete_backup_failed),
                    )).takeLast(MAX_OPERATION_LOG_LINES),
                    error = if (ok) null else app.getString(R.string.op_delete_backup_failed),
                    errorDetail = if (ok) null else app.getString(
                        R.string.op_command_failed_detail,
                        bm.lastFailureExitCode,
                        bm.lastFailureDetail.orEmpty(),
                    ),
                )
            }
            refresh()
        }
    }

    /** Libera o lock órfão do backend caso tenha restado de uma operação interrompida. */
    fun unlock() {
        if (!_ui.value.resultCurrent || _ui.value.refreshing) return
        val b = backend ?: return
        launchGuarded {
            clearOperationError()
            _ui.update {
                it.copy(
                    operationInProgress = true,
                    steps = listOf(StepLog(null, app.getString(R.string.op_unlocking))),
                )
            }
            val res = b.unlock()
            val ok = res.succeeded
            _ui.update {
                it.copy(
                    operationInProgress = false,
                    steps = it.steps.plusUnlessDuplicate(StepLog(
                        ok,
                        if (ok) app.getString(R.string.op_unlock_success) else app.getString(R.string.op_unlock_failed),
                    )).takeLast(MAX_OPERATION_LOG_LINES),
                    error = if (ok) null else app.getString(R.string.op_unlock_failed),
                    errorDetail = if (ok) null else app.getString(
                        R.string.op_command_failed_detail,
                        res.exitCode,
                        res.stderr.trim().takeLast(400),
                    ),
                )
            }
            refresh()
        }
    }

    fun restoreGoogle(wipeData: Boolean = true) {
        if (!_ui.value.resultCurrent || _ui.value.refreshing) return
        val m = microg ?: return
        launchGuarded {
            clearOperationError()
            _ui.update {
                it.copy(
                    operationInProgress = true,
                    steps = listOf(StepLog(null, app.getString(R.string.op_rollback_starting))),
                )
            }
            val ok = m.restoreStock(wipeData)
            transactionJournal.update(
                operationId = operationIdForCurrentTransaction(),
                fingerprint = _ui.value.facts.fingerprint,
                state = if (ok) TransactionState.REINDEX_PENDING else TransactionState.ROLLBACK_REQUIRED,
                detail = if (ok) {
                    "rollback prepared; Package Manager will reindex after reboot"
                } else {
                    "restore-stock failed"
                },
            )
            _ui.update {
                it.copy(
                    operationInProgress = false,
                    steps = it.steps.plusUnlessDuplicate(StepLog(
                        ok,
                        if (ok) app.getString(R.string.op_rollback_prepared) else app.getString(R.string.op_rollback_failed),
                    )).takeLast(MAX_OPERATION_LOG_LINES),
                    error = if (ok) null else app.getString(R.string.op_rollback_failed),
                    errorDetail = if (ok) null else m.lastFailureDetail,
                )
            }
            refresh()
        }
    }

    private fun isPureModeActive(): Boolean {
        val current = _ui.value
        return !current.facts.stockRestoreConfirmed && (
            current.facts.operationMode == OperationMode.PURE ||
                current.state == DeviceState.STOCK && current.selectedMode == OperationMode.PURE
            )
    }

    /**
     * Pos-boot: reindexa pacotes stock quando o PM continua stale apos o
     * restore-stock + reboot. Binder so aqui, nunca no restore pre-reboot.
     */
    fun reindexStock() {
        val current = _ui.value
        if (!current.resultCurrent || current.refreshing || current.operationInProgress ||
            current.state != DeviceState.RESTORE_PREPARED || !current.facts.stockReindexReady
        ) return
        val m = microg ?: return
        launchGuarded {
            clearOperationError()
            _ui.update {
                it.copy(
                    operationInProgress = true,
                    steps = listOf(StepLog(null, app.getString(R.string.op_reindex_starting))),
                )
            }
            val ok = m.reindexStock()
            _ui.update {
                it.copy(
                    operationInProgress = false,
                    steps = it.steps.plusUnlessDuplicate(StepLog(
                        ok,
                        if (ok) app.getString(R.string.op_reindex_success) else app.getString(R.string.op_rollback_failed),
                    )).takeLast(MAX_OPERATION_LOG_LINES),
                    error = if (ok) null else app.getString(R.string.op_rollback_failed),
                    errorDetail = if (ok) null else m.lastFailureDetail,
                )
            }
            refresh()
        }
    }

    /**
     * Soft reboot (userspace) — o único reboot permitido. Aparelhos com root
     * via exploit perdem root e microG num kernel reboot; por isso NUNCA há
     * fallback para reboot completo aqui.
     */
    fun softReboot() {
        if (!_ui.value.resultCurrent || _ui.value.refreshing) return
        val r = reboot ?: return
        launchGuarded {
            clearOperationError()
            val stateBeforeReboot = _ui.value.state
            val reindexPendingBeforeReboot = _ui.value.facts.stockReindexPending
            val journalStateBeforeReboot = transactionJournal.read()?.state
            _ui.update {
                it.copy(
                    operationInProgress = true,
                    steps = listOf(StepLog(null, app.getString(R.string.op_soft_reboot_started_log))),
                )
            }
            prefs.markOperationPending("finalize")
            transactionJournal.update(
                operationId = operationIdForCurrentTransaction(),
                fingerprint = _ui.value.facts.fingerprint,
                state = TransactionState.REBOOT_REQUESTED,
                detail = "soft reboot requested; do not assume success until post-boot",
            )
            val result = r.softReboot()
            val ok = result.succeeded
            if (!ok) {
                val stateAfterRefusal = when {
                    stateBeforeReboot == DeviceState.PREPARED -> TransactionState.STORE_MASKED
                    stateBeforeReboot == DeviceState.RESTORE_PREPARED && reindexPendingBeforeReboot ->
                        TransactionState.REINDEX_PENDING
                    journalStateBeforeReboot != null && journalStateBeforeReboot != TransactionState.REBOOT_REQUESTED ->
                        journalStateBeforeReboot
                    else -> TransactionState.FAILED
                }
                transactionJournal.update(
                    operationId = operationIdForCurrentTransaction(),
                    fingerprint = _ui.value.facts.fingerprint,
                    state = stateAfterRefusal,
                    detail = "soft reboot refused",
                )
                // A refused request never started a reboot. Do not leave a
                // stale finalize notification pending for the next boot.
                prefs.clearPendingOperation()
            }
            _ui.update {
                it.copy(
                    operationInProgress = false,
                    steps = it.steps.plusUnlessDuplicate(StepLog(
                        ok,
                        if (ok) {
                            app.getString(R.string.op_soft_reboot_requested_log)
                        } else {
                            softRebootFailureMessage(result)
                        },
                    )).takeLast(MAX_OPERATION_LOG_LINES),
                    softRebootSupported = when (result.failure) {
                        SoftRebootFailure.UNSUPPORTED -> false
                        else -> if (ok) true else it.softRebootSupported
                    },
                )
            }
            if (!ok) {
                _ui.update {
                    it.copy(
                        error = app.getString(R.string.op_soft_reboot_failed_log),
                        errorDetail = softRebootFailureMessage(result),
                    )
                }
            }
            refresh()
        }
    }

    private fun softRebootFailureMessage(result: SoftRebootResult): String {
        return when (result.failure) {
            SoftRebootFailure.COOLDOWN -> app.getString(R.string.op_soft_reboot_cooldown_log)
            SoftRebootFailure.UNSUPPORTED -> app.getString(R.string.op_soft_reboot_unsupported_log)
            SoftRebootFailure.FAILED, null -> {
                val detail = result.detail.lineSequence()
                    .map(String::trim)
                    .lastOrNull(String::isNotEmpty)
                if (detail.isNullOrBlank()) {
                    app.getString(R.string.op_soft_reboot_failed_log)
                } else {
                    app.getString(R.string.op_soft_reboot_failed_detail_log, detail)
                }
            }
        }
    }

    fun dismissSetupPrompt() {
        viewModelScope.launch(Dispatchers.IO) { prefs.markSetupPromptSeen() }
        _ui.update { it.copy(needsSetupPrompt = false) }
    }

    /** Fecha o aviso de Rescue Party; a operação lembrada não o reexibe. */
    fun dismissRescuePartyNotice() {
        _ui.update { it.copy(rescuePartyNotice = false) }
        val operationId = transactionJournal.read()?.operationId ?: return
        viewModelScope.launch(Dispatchers.IO) {
            prefs.markRescuePartyNoticeDismissed(operationId)
        }
    }

    fun clearError() = clearOperationError()

    private fun appendOperationLog(text: String) = appendOperationLog(null, text)

    private fun appendOperationLog(ok: Boolean?, text: String) {
        val line = localizeProgressLine(text.trim().replace('\u0000', ' '))
            .takeIf { it.isNotBlank() } ?: return
        _ui.update { current ->
            val previous = current.steps.filter { it.text == line }
            // backend stream + onStep + wrapper final costumam emitir o
            // mesmo marco (ex.: "PREPARE CONCLUÍDO" vira op_prepared_success
            // e o manager/viewmodel repetem). Qualquer repetição no log da
            // operação vira uma única linha na posição mais recente.
            if (previous.isNotEmpty()) {
                val refinedOk = ok ?: previous.lastOrNull { it.ok != null }?.ok
                return@update current.copy(
                    steps = (current.steps.filterNot { it.text == line } + StepLog(refinedOk, line))
                        .takeLast(MAX_OPERATION_LOG_LINES),
                )
            }

            val last = current.steps.lastOrNull()
            val isProgressUpdate = ok == null &&
                line.contains(" • ") &&
                last?.let {
                    it.ok == null && (
                        it.text.startsWith(line.substringBefore('(').trim()) ||
                        it.text.contains(" • ")
                    )
                } == true

            val newSteps = if (isProgressUpdate) {
                current.steps.dropLast(1) + StepLog(ok, line)
            } else {
                current.steps + StepLog(ok, line)
            }
            current.copy(
                steps = newSteps.takeLast(MAX_OPERATION_LOG_LINES),
            )
        }
    }

    fun logStep(ok: Boolean?, text: String) = appendOperationLog(ok, text)

    /**
     * Append que remove marcos repetidos na operação. Os wrappers finais
     * repetem o que backend stream + onStep já emitiram (ex.: restore com
     * sucesso aparece 3x); aqui vira no máximo uma linha com status refinado.
     */
    private fun List<StepLog>.plusUnlessDuplicate(entry: StepLog): List<StepLog> {
        val previous = filter { it.text == entry.text }
        val refinedOk = entry.ok ?: previous.lastOrNull { it.ok != null }?.ok
        return (filterNot { it.text == entry.text } + StepLog(refinedOk, entry.text))
            .takeLast(MAX_OPERATION_LOG_LINES)
    }

    private fun localizeProgressLine(raw: String): String {
        if (raw.isBlank()) return raw
        val normalized = raw.trim()

        // O backend também é executável diretamente pelo root e, por isso,
        // ainda emite algumas mensagens históricas em português. Normalize os
        // marcos operacionais em recursos do app para que o live log respeite
        // o idioma selecionado e não duplique textos em caixa alta.
        when {
            normalized.startsWith("PREPARE CONCLUÍDO") || normalized.startsWith("PREPARE COMPLETE") ->
                return app.getString(R.string.op_prepared_success)
            normalized.startsWith("FINALIZE CONCLUÍDO") || normalized.startsWith("FINALIZE COMPLETE") ->
                return app.getString(R.string.op_post_boot_success)
            normalized == "BACKUP CONCLUÍDO." || normalized == "BACKUP COMPLETE." ->
                return app.getString(R.string.op_backup_success)
            normalized == "RESTAURAÇÃO CONCLUÍDA." || normalized == "RESTORE COMPLETE." ->
                return app.getString(R.string.op_restore_success)
            normalized.startsWith("RESTORE-STOCK PREPARADO") || normalized.startsWith("RESTORE-STOCK PREPARED") ->
                return app.getString(R.string.op_rollback_prepared)
            normalized.startsWith("Resíduos conhecidos das máscaras removidos") ||
                normalized.startsWith("Known mask residue removed") ->
                return app.getString(R.string.op_auto_recovery_success_log)
            normalized.startsWith("Solicitando soft reboot") ||
                normalized.startsWith("Requesting userspace reboot") ->
                return app.getString(R.string.op_soft_reboot_requesting_log)
            normalized.startsWith("[1/3] Aplicando máscaras") ||
                normalized.startsWith("[1/3] Applying masks") ->
                return app.getString(R.string.op_applying_masks)
            normalized.startsWith("[2/3] SELinux") ->
                return app.getString(R.string.backend_selinux_restorecon)
            normalized.startsWith("[3/3] Verificação") ||
                normalized.startsWith("[3/3] Verification") ->
                return app.getString(R.string.backend_verification)
            normalized.startsWith("mascarado:") ||
                normalized.startsWith("masked:") ->
                return app.getString(
                    R.string.backend_masked_target,
                    normalized.substringAfter(':').trim(),
                )
            normalized.contains("já mascarado por nós") ||
                normalized.contains("already masked by us") ->
                return app.getString(
                    R.string.backend_already_masked,
                    normalized.substringBefore(" já mascarado").substringBefore(" already masked").trim(),
                )
            normalized.startsWith("contexto GMS ok:") ||
                normalized.startsWith("GMS context ok:") ||
                normalized.startsWith("GMS context OK:") ->
                return app.getString(
                    R.string.backend_gms_context_ok,
                    normalized.substringAfter(':').trim(),
                )
            normalized.startsWith("GSF : mascarado (vazio)") ||
                normalized.startsWith("GSF : masked (empty)") ->
                return app.getString(R.string.backend_gsf_masked_empty)
            normalized.startsWith("GMS :") ->
                return app.getString(
                    R.string.backend_gms_listing,
                    normalized.substringAfter(':').trim(),
                )
            normalized.startsWith("Store:") ->
                return app.getString(
                    R.string.backend_store_listing,
                    normalized.substringAfter(':').trim(),
                )
        }

        val language = app.resources.configuration.locales[0].language
        if (language.startsWith("pt")) return raw

        return when {
            normalized.contains("já houve um soft reboot automático recentemente") ->
                app.getString(R.string.op_soft_reboot_cooldown_log)
            normalized.contains("soft reboot não é suportado nesta build") ->
                app.getString(R.string.op_soft_reboot_unsupported_log)
            normalized.startsWith("ERRO: cleanup do ambiente falhou") ->
                app.getString(R.string.backend_cleanup_failed)
            normalized.startsWith("AVISO:") ->
                normalized.replaceFirst("AVISO:", "WARNING:")
            normalized.startsWith("ERRO:") ->
                normalized.replaceFirst("ERRO:", "ERROR:")
            normalized.startsWith("FALHA:") ->
                normalized.replaceFirst("FALHA:", "FAILURE:")
            else -> raw
        }
    }

    private companion object {
        const val MAX_OPERATION_LOG_LINES = 24
    }
}
