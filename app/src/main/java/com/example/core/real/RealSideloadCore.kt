package com.example.core.real

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.util.Log
import com.example.core.AccountType
import com.example.core.AppleAccount
import com.example.core.ConnectionType
import com.example.core.Device
import com.example.core.IpaApp
import com.example.core.IpaEdits
import com.example.core.InstallStage
import com.example.core.InstallStep
import com.example.core.LogLevel
import com.example.core.RefreshEvent
import com.example.core.RefreshStatus
import com.example.core.RenewalHistoryItem
import com.example.core.SessionRestoreStatus
import com.example.core.SideloadCore
import com.example.core.StepState
import com.example.core.real.uniffi.AppleAccountInfo
import com.example.core.real.uniffi.DeviceHandle
import com.example.core.real.uniffi.DeviceInfo
import com.example.core.real.uniffi.InternalException
import com.example.core.real.uniffi.SidekickException
import com.example.core.real.uniffi.TwoFactorBridge
import com.example.core.real.uniffi.appleLogin
import com.example.core.real.uniffi.appleLogout
import com.example.core.real.uniffi.appleRestoreSession
import com.example.core.real.uniffi.appleTestAnisette
import com.example.core.real.uniffi.coreVersion
import com.example.core.real.uniffi.openDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The real core: iOS devices over USB via the Rust sidekick-core crate
 * (UniFFI bindings in `com.example.core.real.uniffi`).
 *
 * M1 scope — real behaviour:
 *  - device discovery (startup enumeration + ATTACH/DETACH broadcasts),
 *  - USB permission handling (system dialog on attach),
 *  - pairing with the "Trust" tap (~60 s window, record persisted by Rust),
 *  - device info (name/model/iOS/UDID/storage/developer mode — honest
 *    sentinels when a value is not available),
 *  - revealDeveloperMode, disconnectDevice, resetPairingFiles.
 *
 * M2 scope — real behaviour:
 *  - Apple login (SRP/GrandSlam) with 2FA through the TwoFactorBridge
 *    callback, session blob encrypted at rest by [SessionVault],
 *  - session restore at startup (background; the blob survives failures),
 *  - anisette URL setting + connectivity test, logout.
 *
 * Everything else in the contract is an explicit STUB: it fails with
 * "Non ancora implementato", never fakes success.
 *
 * Threading: every FFI call blocks, so all device work runs on
 * Dispatchers.IO; the broadcast receiver only schedules work.
 */
class RealSideloadCore(context: Context) : SideloadCore, SessionRestoreStatus {

    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager

    /** App-lifetime scope for device work (the core lives as long as the app). */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Directory for pairing records (Rust writes <udid>.plist, 0600). */
    private val pairingDir: File =
        File(appContext.filesDir, "pairing").apply { mkdirs() }

    /** Directory where Rust persists the anisette state (files 0600). */
    private val appleDir: File =
        File(appContext.filesDir, "apple").apply { mkdirs() }

    /** The Apple session blob, encrypted at rest (Keystore AES-GCM). */
    private val sessionVault = SessionVault(appContext)

    /** Anisette URL persistence (the Rust core receives it per call). */
    private val prefs = appContext.getSharedPreferences("sidekick", Context.MODE_PRIVATE)

    // ---- observable state ----

    private val _devices = MutableStateFlow<List<Device>>(emptyList())
    override val devices: Flow<List<Device>> = _devices.asStateFlow()

    override val apps: StateFlow<List<IpaApp>> = MutableStateFlow(emptyList())

    private val _account = MutableStateFlow<AppleAccount?>(null)
    override val account: StateFlow<AppleAccount?> = _account.asStateFlow()

    override val renewalHistory: StateFlow<List<RenewalHistoryItem>> = MutableStateFlow(emptyList())

    private val _anisetteUrl = MutableStateFlow(loadAnisetteUrl())
    override val anisetteUrl: StateFlow<String> = _anisetteUrl.asStateFlow()

    private val _logLevel = MutableStateFlow(LogLevel.INFO)
    override val logLevel: StateFlow<LogLevel> = _logLevel.asStateFlow()

    private val _isRestoringSession = MutableStateFlow(false)
    override val isRestoringSession: StateFlow<Boolean> = _isRestoringSession.asStateFlow()

    // ---- open device sessions ----

    /**
     * One entry per physically attached Apple device, keyed by
     * [UsbDevice.getDeviceId]. `handle`/`session` are null while the device
     * is only waiting for the USB permission.
     */
    private class Entry(
        val usbDevice: UsbDevice,
        var snapshot: Device,
        var handle: DeviceHandle?,
        var session: UsbBridge.Session?,
    )

    private val entries = ConcurrentHashMap<Int, Entry>()

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = extractUsbDevice(intent) ?: return
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED ->
                    scope.launch { onAttach(device) }

                UsbManager.ACTION_USB_DEVICE_DETACHED ->
                    scope.launch { onDetach(device) }

                UsbBridge.ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(
                        UsbManager.EXTRA_PERMISSION_GRANTED, false
                    )
                    scope.launch { onPermissionResult(device, granted) }
                }
            }
        }
    }

    // ---- lifecycle ----

    init {
        // Bootstrap (background, never crashes the app): the smoke test
        // proves the native library loads and the FFI pipeline works, then
        // the saved Apple session is restored if present.
        scope.launch {
            try {
                Log.i(TAG, "sidekick-core versione: ${coreVersion()}")
            } catch (t: Throwable) {
                Log.e(TAG, "core nativo non disponibile", t)
            }
            restoreSavedSession()
        }

        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(UsbBridge.ACTION_USB_PERMISSION)
        }
        // All three actions are protected system broadcasts; the flag is
        // still required by the runtime on API 33+ when targeting 34+.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            appContext.registerReceiver(usbReceiver, filter)
        }

        // Devices already attached when the app starts (or was killed).
        scope.launch {
            for (device in usbManager.deviceList.values) {
                if (UsbBridge.isAppleDevice(device)) onAttach(device)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun extractUsbDevice(intent: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }

    // ---- USB lifecycle ----

    private fun onAttach(device: UsbDevice) {
        if (!UsbBridge.isAppleDevice(device)) return
        if (entries.containsKey(device.deviceId)) return // already tracked
        Log.i(TAG, "attach: ${device.deviceName} (vid=0x${Integer.toHexString(device.vendorId)})")
        if (usbManager.hasPermission(device)) {
            openAndTrack(device)
        } else {
            // Show the device while the system permission dialog is up;
            // USB_PERMISSION completes the flow.
            trackPlaceholder(device)
            usbManager.requestPermission(
                device,
                UsbBridge.permissionPendingIntent(usbManager, device, appContext)
            )
        }
    }

    private fun onPermissionResult(device: UsbDevice, granted: Boolean) {
        if (!granted) {
            Log.w(TAG, "permesso USB negato per ${device.deviceName}")
            return
        }
        // Replace the placeholder (if any) with the real opened session.
        openAndTrack(device)
    }

    private fun onDetach(device: UsbDevice) {
        val entry = entries.remove(device.deviceId) ?: return
        Log.i(TAG, "detach: ${device.deviceName}")
        closeEntry(entry)
        publish()
    }

    /** Opens the Rust side over the raw fd and tracks the device. */
    private fun openAndTrack(device: UsbDevice) {
        val session = UsbBridge.open(usbManager, device)
        if (session == null) {
            Log.e(TAG, "impossibile aprire ${device.deviceName} per il mux USB")
            entries.remove(device.deviceId)
            publish()
            return
        }
        try {
            val handle = openDevice(
                fd = session.fd,
                epIn = session.epIn,
                epOut = session.epOut,
                maxPacketSize = session.maxPacketSize,
                pairingDir = pairingDir.path,
                serialNumber = session.serialNumber,
            )
            val info = handle.getDeviceInfo()
            entries[device.deviceId] = Entry(
                usbDevice = device,
                snapshot = toDevice(device, info, permissionGranted = true),
                handle = handle,
                session = session,
            )
            publish()
            Log.i(TAG, "dispositivo pronto: udid=${info.udid} paired=${info.paired}")
        } catch (t: Throwable) {
            // The fd is ours: always release the session when Rust refuses.
            Log.e(TAG, "apertura core fallita per ${device.deviceName}", t)
            session.close()
            entries.remove(device.deviceId)
            publish()
        }
    }

    /** Entry shown while the USB permission dialog is pending. */
    private fun trackPlaceholder(device: UsbDevice) {
        val snapshot = Device(
            id = "usb-${device.deviceId}",
            name = "Dispositivo iOS",
            model = "N/D",
            iosVersion = "N/D",
            udid = "",
            totalStorageGb = 0f,
            usedStorageGb = 0f,
            connectionType = ConnectionType.USB,
            isConnected = true,
            isPaired = false,
            usbPermissionGranted = false,
            developerModeEnabled = false,
            isOnline = true,
            lastSeenText = "Connesso ora",
            lastAddress = "USB OTG",
            autoRefreshEnabled = false,
            ecid = "N/D",
            serialNumber = "N/D",
            architecture = "N/D",
            batteryPercent = -1,
        )
        entries[device.deviceId] = Entry(device, snapshot, null, null)
        publish()
    }

    private fun closeEntry(entry: Entry) {
        // Order matters: stop the Rust mux first, then release the fd.
        try {
            // `shutdown`, not `close`: uniffi reserves `close()` for the
            // generated AutoCloseable (object destruction).
            entry.handle?.shutdown()
        } catch (t: Throwable) {
            Log.w(TAG, "chiusura handle fallita", t)
        }
        try {
            entry.session?.close()
        } catch (t: Throwable) {
            Log.w(TAG, "chiusura sessione USB fallita", t)
        }
    }

    // ---- mapping: Rust DeviceInfo -> contract Device (honest values only) ----

    private fun toDevice(device: UsbDevice, info: DeviceInfo, permissionGranted: Boolean): Device {
        val totalGb = info.totalBytes.toFloat() / 1_000_000_000f
        val availableGb = info.availableBytes.toFloat() / 1_000_000_000f
        val usedGb = if (totalGb > 0f) (totalGb - availableGb).coerceAtLeast(0f) else 0f
        val model = when {
            info.productType.isEmpty() -> "N/D"
            info.friendlyName.isEmpty() -> info.productType
            else -> "${info.friendlyName} • ${info.productType}"
        }
        val iosVersion = when {
            info.osVersion.isEmpty() -> "N/D"
            info.productType.startsWith("iPad") -> "iPadOS ${info.osVersion}"
            else -> "iOS ${info.osVersion}"
        }
        return Device(
            id = info.udid.ifEmpty { "usb-${device.deviceId}" },
            name = info.name.ifEmpty { "Dispositivo iOS" },
            model = model,
            iosVersion = iosVersion,
            udid = info.udid,
            totalStorageGb = totalGb,
            usedStorageGb = usedGb,
            connectionType = ConnectionType.USB,
            isConnected = true,
            isPaired = info.paired,
            usbPermissionGranted = permissionGranted,
            developerModeEnabled = info.developerMode,
            isOnline = true,
            lastSeenText = "Connesso ora",
            lastAddress = "USB OTG",
            autoRefreshEnabled = false,
            ecid = info.ecid,
            serialNumber = info.serialNumber,
            architecture = "N/D",
            batteryPercent = -1,
        )
    }

    /** Re-reads device info after a state change (pairing, dev mode, ...). */
    private fun refreshSnapshot(entry: Entry) {
        val handle = entry.handle ?: return
        try {
            val info = handle.getDeviceInfo()
            entry.snapshot = toDevice(entry.usbDevice, info, permissionGranted = true)
            publish()
        } catch (t: Throwable) {
            // Keep the previous snapshot; the UI stays consistent.
            Log.w(TAG, "refresh info dispositivo fallito", t)
        }
    }

    private fun findEntry(deviceId: String): Entry? =
        entries.values.firstOrNull {
            it.snapshot.id == deviceId || it.snapshot.udid == deviceId
        }

    private fun publish() {
        _devices.value = entries.values.map { it.snapshot }
    }

    // ---- M1 real actions ----

    override suspend fun pair(deviceId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val entry = findEntry(deviceId)
            ?: return@withContext failure("Dispositivo non connesso")
        val handle = entry.handle
            ?: return@withContext failure(
                "Concedi il permesso USB al dispositivo, poi riprova l'abbinamento."
            )
        try {
            if (!handle.isPaired()) {
                // Blocks up to ~60 s waiting for the Trust tap on the device.
                handle.pair()
            }
            refreshSnapshot(entry)
            Result.success(Unit)
        } catch (e: SidekickException) {
            Log.w(TAG, "pairing fallito", e)
            failure(e.italianMessage())
        } catch (e: InternalException) {
            Log.e(TAG, "panic del core durante il pairing", e)
            failure("Errore interno del core. Riprova.")
        }
    }

    override suspend fun disconnectDevice(deviceId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val entry = findEntry(deviceId)
                ?: return@withContext failure("Dispositivo non connesso")
            // Closes the session only; the pairing record stays on disk and
            // the next attach restores it.
            entries.remove(entry.usbDevice.deviceId)
            closeEntry(entry)
            publish()
            Result.success(Unit)
        }

    override suspend fun revealDeveloperMode(deviceId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val entry = findEntry(deviceId)
                ?: return@withContext failure("Dispositivo non connesso")
            val handle = entry.handle
                ?: return@withContext failure("Dispositivo non connesso")
            try {
                handle.revealDeveloperModeOption()
                refreshSnapshot(entry)
                Result.success(Unit)
            } catch (e: SidekickException) {
                Log.w(TAG, "reveal developer mode fallito", e)
                failure(e.italianMessage())
            } catch (e: InternalException) {
                Log.e(TAG, "panic del core durante revealDeveloperMode", e)
                failure("Errore interno del core. Riprova.")
            }
        }

    override suspend fun resetPairingFiles(): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            var deleted = 0
            pairingDir.listFiles()?.forEach { file ->
                if (file.isFile && file.delete()) deleted++
            }
            Log.i(TAG, "reset pairing: rimossi $deleted record")
            Result.success(Unit)
        } catch (t: Throwable) {
            Log.e(TAG, "reset pairing fallito", t)
            failure("Impossibile cancellare i record di abbinamento.")
        }
    }

    // ---- STUBS: explicit failure, never fake success ----

    /** Contract convention: the failure message is shown to the user as is. */
    private fun <T> failure(message: String): Result<T> =
        Result.failure(IllegalStateException(message))

    private fun <T> notImplemented(): Result<T> = failure("Non ancora implementato")

    override suspend fun importIpa(uri: Uri): Result<IpaApp> = notImplemented()

    override suspend fun editIpa(id: String, edits: IpaEdits): Result<IpaApp> = notImplemented()

    // ---- M2 real actions: Apple account ----

    /**
     * Loads the saved anisette URL. The previous default
     * (`ani.sidestore.io`) can no longer complete provisioning (Apple-side
     * 401), so it is migrated to the current default. A URL the user chose
     * explicitly is kept untouched.
     */
    private fun loadAnisetteUrl(): String {
        val stored = prefs.getString(KEY_ANISETTE_URL, DEFAULT_ANISETTE_URL) ?: DEFAULT_ANISETTE_URL
        val normalized = normalizeAnisetteUrl(stored)
        if (normalized == LEGACY_DEFAULT_ANISETTE_URL) {
            prefs.edit().putString(KEY_ANISETTE_URL, DEFAULT_ANISETTE_URL).apply()
            return DEFAULT_ANISETTE_URL
        }
        return normalized
    }

    /**
     * Restores the saved Apple session at startup (background). The blob
     * stays on disk even when the restore fails (the user retries or signs
     * in again): no silent defaults, no automatic retries against Apple.
     */
    private suspend fun restoreSavedSession() {
        val blob = try {
            sessionVault.load()
        } catch (t: Throwable) {
            Log.e(TAG, "lettura sessione salvata fallita", t)
            return
        } ?: return // no saved session

        _isRestoringSession.value = true
        try {
            val info = appleRestoreSession(blob, _anisetteUrl.value, appleDir.path)
            _account.value = info.toAppleAccount(isSignedIn = true)
            Log.i(TAG, "sessione Apple ripristinata")
        } catch (e: SidekickException) {
            // Honest failure: stay signed out, keep the blob.
            Log.w(TAG, "ripristino sessione Apple fallito (blob conservato): ${e.italianMessage()}")
        } catch (e: InternalException) {
            Log.e(TAG, "panic del core durante il ripristino (blob conservato)", e)
        } catch (t: Throwable) {
            Log.e(TAG, "ripristino sessione inatteso (blob conservato)", t)
        } finally {
            _isRestoringSession.value = false
        }
    }

    /** Maps the Rust info to the contract account (every value is real). */
    private fun AppleAccountInfo.toAppleAccount(isSignedIn: Boolean) = AppleAccount(
        email = email,
        displayName = displayName,
        accountType = if (isFreeAccount) AccountType.FREE else AccountType.DEVELOPER,
        teamId = teamId,
        certificateExpiryDays = certificateExpiryDays,
        certificateExpiryDate = certificateExpiryDate,
        isSignedIn = isSignedIn,
        // u32 (UInt) -> Int: the values are small counters (quota <= 10).
        weeklyAppIdsUsed = weeklyAppIdsUsed.toInt(),
        weeklyAppIdsMax = weeklyAppIdsMax.toInt(),
    )

    override suspend fun login(
        email: String,
        password: String,
        onTwoFactor: suspend () -> String
    ): Result<AppleAccount> = withContext(Dispatchers.IO) {
        if (email.isBlank() || password.isEmpty()) {
            return@withContext failure("Inserisci email e password dell'Apple ID.")
        }

        // The 2FA callback runs synchronously on the FFI thread that blocks
        // in `appleLogin`; the contract's prompt is suspend, so it is driven
        // with runBlocking on that (already blocked) thread. It MUST NEVER
        // throw: any failure cancels the login (empty string).
        val bridge = object : TwoFactorBridge {
            override fun onTwoFactor(): String = try {
                runBlocking { onTwoFactor() }
            } catch (t: Throwable) {
                Log.w(TAG, "richiesta codice 2FA fallita: login annullato")
                ""
            }
        }

        try {
            val info = appleLogin(email, password, _anisetteUrl.value, appleDir.path, bridge)
            val account = info.toAppleAccount(isSignedIn = true)
            try {
                sessionVault.save(info.sessionBlob)
            } catch (t: Throwable) {
                // Login succeeded but the blob could not be persisted: the
                // next start asks for the password again. Never fail the
                // login for this.
                Log.e(TAG, "salvataggio sessione cifrata fallito", t)
            }
            _account.value = account
            Log.i(TAG, "login Apple riuscito")
            Result.success(account)
        } catch (e: SidekickException) {
            // No credentials in the log: the Rust side classifies only.
            Log.w(TAG, "login Apple fallito: ${e.italianMessage()}")
            failure(e.italianMessage())
        } catch (e: InternalException) {
            Log.e(TAG, "panic del core durante il login", e)
            failure("Errore interno del core. Riprova.")
        }
    }

    override fun install(appId: String, deviceId: String): Flow<InstallStep> = flow {
        emit(
            InstallStep(
                stage = InstallStage.APPLE_LOGIN,
                state = StepState.ERROR,
                message = "Non ancora implementato"
            )
        )
    }

    override suspend fun setAppActive(appId: String, active: Boolean): Result<Unit> =
        notImplemented()

    override fun refreshAll(): Flow<RefreshEvent> = flow {
        // Honest STUB: a single FAILED event so the UI reports it instead of
        // waiting forever. M5 will replace this with the real refresh loop.
        emit(
            RefreshEvent(
                deviceId = "",
                deviceName = "Sistema",
                appName = "Rinnovo automatico",
                status = RefreshStatus.FAILED,
                message = "Non ancora implementato",
                timestamp = "Adesso"
            )
        )
    }

    override suspend fun scanWirelessDevices(): List<Device> = emptyList() // M5

    override suspend fun testAnisette(url: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (url.isBlank()) {
                return@withContext failure("Inserisci un URL del servizio anisette.")
            }
            try {
                appleTestAnisette(normalizeAnisetteUrl(url))
                Result.success(Unit)
            } catch (e: SidekickException) {
                Log.w(TAG, "test anisette fallito: ${e.italianMessage()}")
                failure(e.italianMessage())
            } catch (e: InternalException) {
                Log.e(TAG, "panic del core durante testAnisette", e)
                failure("Errore interno del core. Riprova.")
            }
        }

    override suspend fun setDeviceAutoRefresh(deviceId: String, enabled: Boolean): Result<Unit> =
        notImplemented()

    override suspend fun addManualWirelessDevice(name: String, ipAddress: String): Result<Device> =
        notImplemented()

    override suspend fun signOnlyApp(appId: String): Result<IpaApp> = notImplemented()

    override suspend fun deleteApp(appId: String): Result<Unit> = notImplemented()

    override suspend fun resetAppToOriginal(appId: String): Result<IpaApp> = notImplemented()

    override suspend fun logout(): Result<Unit> = withContext(Dispatchers.IO) {
        // Kotlin owns the session blob + UI state; Rust clears the local
        // anisette state (best-effort: a cleanup failure never blocks the
        // logout, the state files are inert without the session).
        try {
            sessionVault.clear()
        } catch (t: Throwable) {
            Log.w(TAG, "cancellazione sessione salvata fallita", t)
        }
        try {
            appleLogout(appleDir.path)
        } catch (t: Throwable) {
            Log.w(TAG, "pulizia stato anisette fallita", t)
        }
        _account.value = null
        Log.i(TAG, "logout Apple completato")
        Result.success(Unit)
    }

    override suspend fun setAnisetteUrl(url: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val trimmed = normalizeAnisetteUrl(url)
            if (trimmed.isEmpty()) {
                return@withContext failure("L'URL del servizio anisette non può essere vuoto.")
            }
            prefs.edit().putString(KEY_ANISETTE_URL, trimmed).apply()
            _anisetteUrl.value = trimmed
            Result.success(Unit)
        }

    override suspend fun setLogLevel(level: LogLevel): Result<Unit> = notImplemented()

    override suspend fun regenerateCertificate(): Result<Unit> = notImplemented()

    override suspend fun clearCache(): Result<Int> = notImplemented()

    private companion object {
        const val TAG = "SideKickCore"
        const val KEY_ANISETTE_URL = "anisette_url"

        /**
         * SPEC default. `https://ani.sidestore.io` can no longer complete
         * anisette provisioning (Apple-side 401, 2026-12-08); iloader's
         * server provisions successfully (verified on host and on device).
         */
        const val DEFAULT_ANISETTE_URL = "https://ani.iloader.app"

        /** Old default, migrated on load; kept only to recognise it. */
        const val LEGACY_DEFAULT_ANISETTE_URL = "https://ani.sidestore.io"
    }
}

/**
 * Normalizes a user-entered anisette base URL: trims whitespace and every
 * trailing slash. The provider appends `/v3/...` to the base, so a trailing
 * slash produced a double slash on device (`https://ani.sidestore.io//v3/...`)
 * and the request failed. Rust normalizes too (defense in depth).
 */
private fun normalizeAnisetteUrl(raw: String): String = raw.trim().trimEnd('/')

/** Maps Rust error variants to Italian user-facing messages (payload-free by design). */
private fun SidekickException.italianMessage(): String = when (this) {
    is SidekickException.UsbException ->
        "Errore di comunicazione USB: controlla cavo e adattatore OTG, poi riprova."
    is SidekickException.LockdownException ->
        "Errore di comunicazione con il dispositivo (lockdown). Ricollegalo e riprova."
    is SidekickException.NotPaired ->
        "Dispositivo non abbinato: premi \"Abbinare\" e tocca \"Affidati\" (Trust) sull'iPad."
    is SidekickException.TrustPending ->
        "Tempo scaduto in attesa del consenso: tocca \"Affidati\" (Trust) sull'iPad durante la finestra di pairing, poi riprova."
    is SidekickException.TrustDenied ->
        "Consenso (Trust) rifiutato sull'iPad: l'abbinamento non può procedere."
    is SidekickException.PasswordProtected ->
        "Il dispositivo è protetto da un codice: sbloccalo e riprova l'abbinamento."
    is SidekickException.Timeout ->
        "Operazione scaduta. Riprova."
    is SidekickException.Unsupported ->
        "Operazione non supportata da questa versione di iOS o dal dispositivo."
    is SidekickException.AuthException ->
        "Accesso Apple rifiutato: controlla email e password (e il codice di verifica in due passaggi). Troppi tentativi possono bloccare temporaneamente l'account."
    is SidekickException.NetworkException ->
        "Connessione a Apple non riuscita: controlla la rete e riprova."
    is SidekickException.NotSignedIn ->
        "Nessun account Apple connesso: accedi prima di procedere."
    is SidekickException.AnisetteException ->
        "Servizio anisette non raggiungibile o non valido: controlla l'URL nelle impostazioni e riprova."
    is SidekickException.Internal ->
        "Errore interno del core: consulta i log per i dettagli."
}