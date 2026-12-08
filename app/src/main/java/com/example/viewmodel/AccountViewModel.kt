package com.example.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.core.AppleAccount
import com.example.core.SimulationControls
import kotlinx.coroutines.flow.flowOf
import com.example.core.LogLevel
import com.example.core.SessionRestoreStatus
import com.example.core.SideloadCore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class AnisetteTestStatus {
    IDLE,
    TESTING,
    SUCCESS,
    FAILED
}

data class AccountUiState(
    val isLoading: Boolean = false,
    val account: AppleAccount? = null,
    val isLoggingIn: Boolean = false,
    val isRestoringSession: Boolean = false,
    val showTwoFactorPrompt: Boolean = false,
    val anisetteUrl: String = "https://ani.iloader.app",
    val anisetteStatus: AnisetteTestStatus = AnisetteTestStatus.IDLE,
    val anisetteMessage: String? = null,
    val logLevel: LogLevel = LogLevel.INFO,
    val simulateRandomErrors: Boolean = true,
    val isBusyAdvancedAction: Boolean = false
)

class AccountViewModel(
    private val core: SideloadCore,
    private val sim: SimulationControls? = core as? SimulationControls
) : ViewModel() {

    private val _isLoggingIn = MutableStateFlow(false)
    private val _showTwoFactor = MutableStateFlow(false)
    private val _anisetteStatus = MutableStateFlow(AnisetteTestStatus.IDLE)
    private val _anisetteMsg = MutableStateFlow<String?>(null)
    private val _isBusyAdvanced = MutableStateFlow(false)
    private val restoreStatus = core as? SessionRestoreStatus

    private val _events = MutableSharedFlow<String>()
    val events: SharedFlow<String> = _events.asSharedFlow()

    private var pendingTwoFactorDeferred: CompletableDeferred<String>? = null

    private val anisetteFlow = combine(
        core.anisetteUrl,
        _anisetteStatus,
        _anisetteMsg
    ) { url, status, msg ->
        Triple(url, status, msg)
    }

    val uiState: StateFlow<AccountUiState> = combine(
        core.account,
        _isLoggingIn,
        _showTwoFactor,
        anisetteFlow,
        core.logLevel,
    ) { account, loggingIn, twoFactor, ani, logLevel ->
        AccountUiState(
            isLoading = false,
            account = account,
            isLoggingIn = loggingIn,
            showTwoFactorPrompt = twoFactor,
            anisetteUrl = ani.first,
            anisetteStatus = ani.second,
            anisetteMessage = ani.third,
            logLevel = logLevel
        )
    }.combine(sim?.simulateRandomErrors ?: flowOf(false)) { state, simErrors ->
        state.copy(simulateRandomErrors = simErrors)
    }.combine(_isBusyAdvanced) { state, busy ->
        state.copy(isBusyAdvancedAction = busy)
    }.combine(restoreStatus?.isRestoringSession ?: flowOf(false)) { state, restoring ->
        state.copy(isRestoringSession = restoring)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = AccountUiState(isLoading = true)
    )

    fun login(email: String, password: String) {
        viewModelScope.launch {
            _isLoggingIn.value = true
            val result = core.login(
                email = email,
                password = password,
                onTwoFactor = {
                    val deferred = CompletableDeferred<String>()
                    pendingTwoFactorDeferred = deferred
                    _showTwoFactor.value = true
                    deferred.await()
                }
            )
            _showTwoFactor.value = false
            _isLoggingIn.value = false
            result.onSuccess { acc ->
                _events.emit("Accesso eseguito come ${acc.email}")
            }.onFailure { err ->
                _events.emit(err.message ?: "Accesso fallito")
            }
        }
    }

    fun submitTwoFactorCode(code: String) {
        _showTwoFactor.value = false
        pendingTwoFactorDeferred?.complete(code)
        pendingTwoFactorDeferred = null
    }

    fun cancelTwoFactor() {
        _showTwoFactor.value = false
        pendingTwoFactorDeferred?.complete("")
        pendingTwoFactorDeferred = null
    }

    fun logout() {
        viewModelScope.launch {
            core.logout()
            _events.emit("Sessione Apple ID disconnessa")
        }
    }

    fun testAnisette(url: String) {
        viewModelScope.launch {
            _anisetteStatus.value = AnisetteTestStatus.TESTING
            val res = core.testAnisette(url.trim())
            res.onSuccess {
                core.setAnisetteUrl(url.trim())
                _anisetteStatus.value = AnisetteTestStatus.SUCCESS
                _anisetteMsg.value = "Server Anisette v3 operativo"
            }.onFailure { err ->
                _anisetteStatus.value = AnisetteTestStatus.FAILED
                _anisetteMsg.value = err.message ?: "Connessione fallita"
                _events.emit(err.message ?: "Test Anisette fallito")
            }
        }
    }

    fun setLogLevel(level: LogLevel) {
        viewModelScope.launch { core.setLogLevel(level) }
    }

    fun setSimulateRandomErrors(enabled: Boolean) {
        sim?.setSimulateRandomErrors(enabled)
    }

    fun clearCache() {
        viewModelScope.launch {
            _isBusyAdvanced.value = true
            val freed = core.clearCache().getOrDefault(0)
            _isBusyAdvanced.value = false
            _events.emit("Cache svuotata ($freed MB liberati)")
        }
    }

    fun regenerateCertificate() {
        viewModelScope.launch {
            _isBusyAdvanced.value = true
            val res = core.regenerateCertificate()
            _isBusyAdvanced.value = false
            res.onSuccess {
                _events.emit("Certificato di sviluppo rigenerato (7 giorni)")
            }.onFailure { err ->
                _events.emit(err.message ?: "Errore rigenerazione certificato")
            }
        }
    }

    fun resetPairingFiles() {
        viewModelScope.launch {
            _isBusyAdvanced.value = true
            core.resetPairingFiles()
            _isBusyAdvanced.value = false
            _events.emit("File di associazione ripristinati")
        }
    }
}
