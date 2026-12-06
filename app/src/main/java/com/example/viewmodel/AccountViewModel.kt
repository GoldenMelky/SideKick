package com.example.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.core.AppleAccount
import com.example.core.FakeSideloadCore
import com.example.core.LogLevel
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
    val showTwoFactorPrompt: Boolean = false,
    val anisetteUrl: String = "https://ani.sidestore.io",
    val anisetteStatus: AnisetteTestStatus = AnisetteTestStatus.IDLE,
    val anisetteMessage: String? = null,
    val logLevel: LogLevel = LogLevel.INFO,
    val simulateRandomErrors: Boolean = true,
    val isBusyAdvancedAction: Boolean = false
)

class AccountViewModel(
    private val core: SideloadCore,
    private val fakeCore: FakeSideloadCore
) : ViewModel() {

    private val _isLoggingIn = MutableStateFlow(false)
    private val _showTwoFactor = MutableStateFlow(false)
    private val _anisetteStatus = MutableStateFlow(AnisetteTestStatus.IDLE)
    private val _anisetteMsg = MutableStateFlow<String?>(null)
    private val _isBusyAdvanced = MutableStateFlow(false)

    private val _events = MutableSharedFlow<String>()
    val events: SharedFlow<String> = _events.asSharedFlow()

    private var pendingTwoFactorDeferred: CompletableDeferred<String>? = null

    private val anisetteFlow = combine(
        fakeCore.anisetteUrl,
        _anisetteStatus,
        _anisetteMsg
    ) { url, status, msg ->
        Triple(url, status, msg)
    }

    val uiState: StateFlow<AccountUiState> = combine(
        fakeCore.account,
        _isLoggingIn,
        _showTwoFactor,
        anisetteFlow,
        fakeCore.logLevel,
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
    }.combine(fakeCore.simulateRandomErrors) { state, simErrors ->
        state.copy(simulateRandomErrors = simErrors)
    }.combine(_isBusyAdvanced) { state, busy ->
        state.copy(isBusyAdvancedAction = busy)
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
        fakeCore.logout()
        viewModelScope.launch {
            _events.emit("Sessione Apple ID disconnessa")
        }
    }

    fun testAnisette(url: String) {
        viewModelScope.launch {
            _anisetteStatus.value = AnisetteTestStatus.TESTING
            val res = core.testAnisette(url.trim())
            res.onSuccess {
                _anisetteStatus.value = AnisetteTestStatus.SUCCESS
                _anisetteMsg.value = "Server Anisette v3 operativo (latenza 42ms)"
            }.onFailure { err ->
                _anisetteStatus.value = AnisetteTestStatus.FAILED
                _anisetteMsg.value = err.message ?: "Connessione fallita"
                _events.emit(err.message ?: "Test Anisette fallito")
            }
        }
    }

    fun setLogLevel(level: LogLevel) {
        fakeCore.setLogLevel(level)
    }

    fun setSimulateRandomErrors(enabled: Boolean) {
        fakeCore.setSimulateRandomErrors(enabled)
    }

    fun clearCache() {
        viewModelScope.launch {
            _isBusyAdvanced.value = true
            val freed = fakeCore.clearCache()
            _isBusyAdvanced.value = false
            _events.emit("Cache svuotata ($freed MB liberati)")
        }
    }

    fun regenerateCertificate() {
        viewModelScope.launch {
            _isBusyAdvanced.value = true
            val res = fakeCore.regenerateCertificate()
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
            fakeCore.resetPairingFiles()
            _isBusyAdvanced.value = false
            _events.emit("File di associazione ripristinati")
        }
    }
}
