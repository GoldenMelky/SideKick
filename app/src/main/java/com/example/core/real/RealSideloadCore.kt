package com.example.core.real

import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.util.Base64
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.StringRes
import com.example.R
import com.example.background.RefreshSettingsStore
import com.example.core.AccountType
import com.example.core.AppleAccountSummary
import com.example.core.ImportedCertificate
import com.example.core.AppleAccount
import com.example.core.AppStatus
import com.example.core.ConnectionType
import com.example.core.Device
import com.example.core.ExportedIdentity
import com.example.core.RemoteCertificate
import com.example.core.IpaApp
import com.example.core.IpaEdits
import com.example.core.InstallStage
import com.example.core.InstallStep
import com.example.core.InstalledApp
import com.example.core.LogLevel
import com.example.core.RefreshEvent
import com.example.core.RefreshStatus
import com.example.core.RenewalHistoryItem
import com.example.core.SessionRestoreStatus
import com.example.core.SideloadCore
import com.example.core.StepState
import com.example.core.StoreApp
import com.example.core.StoreSource
import com.example.core.real.uniffi.AppleAccountInfo
import com.example.core.real.uniffi.DeviceHandle
import com.example.core.real.uniffi.DeviceInfo
import com.example.core.real.uniffi.InstallProgressBridge
import com.example.core.real.uniffi.InstallStep as RustInstallStep
import com.example.core.real.uniffi.InstalledApp as RustInstalledApp
import com.example.core.real.uniffi.InternalException
import com.example.core.real.uniffi.IpaEditSpec
import com.example.core.real.uniffi.SidekickException
import com.example.core.real.uniffi.ExportedIdentity as RustExportedIdentity
import com.example.core.real.uniffi.SigningIdentity
import com.example.core.real.uniffi.TwoFactorBridge
import com.example.core.real.uniffi.appleLogin
import com.example.core.real.uniffi.appleLogout
import com.example.core.real.uniffi.appleRestoreSession
import com.example.core.real.uniffi.appleTestAnisette
import com.example.core.real.uniffi.coreVersion
import com.example.core.real.uniffi.ipaEdit
import com.example.core.real.uniffi.ipaParse
import com.example.core.real.uniffi.openDevice
import com.example.core.real.uniffi.openDeviceTcp
import com.example.core.real.uniffi.setPairingCrypto
import com.example.core.real.uniffi.setLogLevel as rustSetLogLevel
import com.example.core.real.uniffi.exportSigningIdentity as rustExportSigningIdentity
import com.example.core.real.uniffi.signOnlyApp as rustSignOnlyApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.net.Socket
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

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
class RealSideloadCore(
    context: Context,
    private val refreshSettingsStore: RefreshSettingsStore? = null,
) : SideloadCore, SessionRestoreStatus {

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

    /**
     * Per-device preferences (M5.3): auto-refresh flag keyed by Device.id,
     * persisted across restarts. Loaded before any device is tracked.
     */
    private val devicePrefsFile: File = File(appContext.filesDir, "device_prefs.json")
    private val devicePrefs = ConcurrentHashMap<String, Boolean>()

    /**
     * M11: per-device cache of user-installed bundle IDs (UDID → set),
     * built exclusively from real installation_proxy lookups. Persisted so
     * the library badges survive restarts until the next refresh.
     */
    private val installedBundlesFile: File = File(appContext.filesDir, "installed_bundles.json")
    private val installedCache = ConcurrentHashMap<String, MutableSet<String>>()
    private val _installedBundles = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    override val installedBundles: StateFlow<Map<String, Set<String>>> =
        _installedBundles.asStateFlow()

    /**
     * M12: multi-account registry (accounts.json) + per-account namespaces
     * (session blob + Rust auth state dir, keyed by sha256 of the email).
     * The registry stores only emails and timestamps — never secrets.
     */
    private val accountsRegistryFile: File = File(appContext.filesDir, "accounts.json")
    private val accountSessionsDir: File =
        File(appContext.filesDir, "secure/accounts").apply { mkdirs() }
    private val accountRegistryLock = Any()
    private val accountRecords = mutableListOf<AccountRecord>()
    private var activeEmail: String? = null

    /**
     * Registry of known paired Wi-Fi devices (M5.3), persisted so the
     * Wireless screen and the background refresh can find them again after
     * a restart. Keyed by IP; only paired devices with a UDID are kept.
     */
    private val wirelessDevicesFile: File = File(appContext.filesDir, "wireless_devices.json")
    private val wirelessRecords = ConcurrentHashMap<String, WirelessRecord>()

    /** One persisted Wi-Fi device record. */
    private data class WirelessRecord(
        val name: String,
        val ip: String,
        val udid: String,
        val paired: Boolean,
    )

    /**
     * IPA library: one directory per app (`original.ipa`, optional
     * `edited.ipa`, `icon.png`, optional `custom_icon.png`) plus
     * `library.json` with the contract metadata.
     */
    private val ipaRoot: File =
        File(appContext.filesDir, "ipas").apply { mkdirs() }

    /** The Apple session blob, encrypted at rest (Keystore AES-GCM). */
    private val sessionVault = SessionVault(appContext)

    /** Keystore-backed storage backing isideload's SideloadingStorage (M4.3). */
    private val vaultStore = VaultStore(appContext)

    /** Anisette URL persistence (the Rust core receives it per call). */
    private val prefs = appContext.getSharedPreferences("sidekick", Context.MODE_PRIVATE)

    // ---- observable state ----

    private val _devices = MutableStateFlow<List<Device>>(emptyList())
    override val devices: Flow<List<Device>> = _devices.asStateFlow()

    private val _apps = MutableStateFlow<List<IpaApp>>(emptyList())
    override val apps: StateFlow<List<IpaApp>> = _apps.asStateFlow()

    private val _account = MutableStateFlow<AppleAccount?>(null)
    override val account: StateFlow<AppleAccount?> = _account.asStateFlow()
    // M12: registered accounts (emails only) for the account switcher.
    private val _accounts = MutableStateFlow<List<AppleAccountSummary>>(emptyList())
    override val accounts: StateFlow<List<AppleAccountSummary>> = _accounts.asStateFlow()

    // M12c: imported-certificate library. Index JSON (metadata only) plus
    // the encrypted payloads in the Keystore vault (imported/<id>/...).
    private val importedCertsFile: File = File(appContext.filesDir, "imported_certs.json")
    private val _importedCertificates = MutableStateFlow<List<ImportedCertificate>>(emptyList())
    override val importedCertificates: StateFlow<List<ImportedCertificate>> =
        _importedCertificates.asStateFlow()

    // M12d: the certificate picked for signing (null = automatic Apple flow).
    private val _selectedSigningCert = MutableStateFlow<String?>(null)
    override val selectedSigningCertificate: StateFlow<String?> =
        _selectedSigningCert.asStateFlow()

    // M12c/M12d: the certificate index must be declared BEFORE `init` runs
    // (init calls loadImportedCertificates; Kotlin initializes in order).
    private val certRecords = mutableListOf<CertRecord>()

    // M13: app-store sources registry (metadata only: name + URL).
    private val storeSourcesFile = File(appContext.filesDir, "store_sources.json")
    private val _storeSources = MutableStateFlow<List<StoreSource>>(emptyList())
    override val storeSources: StateFlow<List<StoreSource>> = _storeSources.asStateFlow()

    // M14: remote enterprise certificate sources registry (metadata only).
    private val certificateSourcesFile = File(appContext.filesDir, "certificate_sources.json")
    private val _certificateSources = MutableStateFlow<List<StoreSource>>(emptyList())
    override val certificateSources: StateFlow<List<StoreSource>> = _certificateSources.asStateFlow()

    private val _renewalHistory = MutableStateFlow<List<RenewalHistoryItem>>(emptyList())
    override val renewalHistory: StateFlow<List<RenewalHistoryItem>> = _renewalHistory.asStateFlow()

    private val _anisetteUrl = MutableStateFlow(loadAnisetteUrl())
    override val anisetteUrl: StateFlow<String> = _anisetteUrl.asStateFlow()

    private val _logLevel = MutableStateFlow(LogLevel.INFO)
    override val logLevel: StateFlow<LogLevel> = _logLevel.asStateFlow()

    private val _isRestoringSession = MutableStateFlow(false)
    override val isRestoringSession: StateFlow<Boolean> = _isRestoringSession.asStateFlow()

    // ---- open device sessions ----

    /**
     * One tracked device, one entry per attached Apple device. [key] is the
     * map key: the USB deviceId for wired devices (positive), a stable
     * negative value for Wi-Fi ones. `handle`/`session` are null while a
     * device is only waiting for the USB permission; [usbDevice] is null for
     * Wi-Fi entries.
     */
    private class Entry(
        val key: Int,
        val usbDevice: UsbDevice?,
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
        // Device prefs must be ready before any device is tracked (the USB
        // enumeration below can fire immediately); small local file, safe
        // to read synchronously.
        loadDevicePrefs()
        loadInstalledCache()
        loadAccountRegistry()
        loadImportedCertificates()
        // M12d: drop a signing selection whose certificate no longer exists.
        if (_selectedSigningCert.value != null &&
            certRecords.none { it.id == _selectedSigningCert.value }
        ) {
            _selectedSigningCert.value = null
            persistAccountRegistry()
        }
        loadStoreSources()
        loadCertificateSources()

        // Bootstrap (background, never crashes the app): the smoke test
        // proves the native library loads and the FFI pipeline works, then
        // the saved Apple session is restored if present.
        scope.launch {
            loadLibrary()
            try {
                Log.i(TAG, "sidekick-core versione: ${coreVersion()}")
                // M6.1: re-apply the persisted Rust log verbosity (the
                // native logger starts at Info until told otherwise).
                val stored = LogLevel.entries.getOrNull(prefs.getInt(KEY_LOG_LEVEL, 0))
                if (stored != null && stored != LogLevel.INFO) {
                    rustSetLogLevel(stored.toRustLevelValue())
                    _logLevel.value = stored
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.e(TAG, "core nativo non disponibile", t)
            }
            // M6.2: register the Keystore crypto for pairing records BEFORE
            // anything may read/write them (USB attach and Wi-Fi restore
            // below). Records written before registration stay plaintext
            // until their next load upgrades them.
            try {
                setPairingCrypto(PairingCryptoStore())
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.e(TAG, "registrazione cifratura pairing fallita", t)
            }
            // Wi-Fi re-hydration needs the native library only: run it as a
            // child so it never waits for the (network-bound) session restore.
            launch { restoreWirelessDevices() }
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
            val base = toDevice(info, ConnectionType.USB, "usb-${device.deviceId}", "USB OTG")
            val snapshot = base.copy(autoRefreshEnabled = devicePrefs[base.id] ?: false)
            entries[device.deviceId] = Entry(
                key = device.deviceId,
                usbDevice = device,
                snapshot = snapshot,
                handle = handle,
                session = session,
            )
            publish()
            Log.i(TAG, "dispositivo pronto: udid=${info.udid} paired=${info.paired}")
            // M11: refresh the installed-apps cache once paired.
            if (info.paired) {
                scope.launch { updateInstalledCache(base.id) }
            }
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
            name = str(R.string.core_device_fallback),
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
            lastSeenText = str(R.string.core_seen_now),
            lastAddress = "USB OTG",
            autoRefreshEnabled = false,
            ecid = "N/D",
            serialNumber = "N/D",
            architecture = "N/D",
            batteryPercent = -1,
        )
        entries[device.deviceId] = Entry(device.deviceId, device, snapshot, null, null)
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

    private fun toDevice(
        info: DeviceInfo,
        connectionType: ConnectionType,
        idFallback: String,
        lastAddress: String,
        nameFallback: String = str(R.string.core_device_fallback),
        permissionGranted: Boolean = true,
        autoRefreshEnabled: Boolean = false,
    ): Device {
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
            id = info.udid.ifEmpty { idFallback },
            name = info.name.ifEmpty { nameFallback },
            model = model,
            iosVersion = iosVersion,
            udid = info.udid,
            totalStorageGb = totalGb,
            usedStorageGb = usedGb,
            connectionType = connectionType,
            isConnected = true,
            isPaired = info.paired,
            usbPermissionGranted = permissionGranted,
            developerModeEnabled = info.developerMode,
            isOnline = true,
            lastSeenText = str(R.string.core_seen_now),
            lastAddress = lastAddress,
            autoRefreshEnabled = autoRefreshEnabled,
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
            val prev = entry.snapshot
            entry.snapshot = toDevice(
                info = info,
                connectionType = prev.connectionType,
                idFallback = prev.id,
                lastAddress = prev.lastAddress,
                nameFallback = prev.name,
                permissionGranted = prev.usbPermissionGranted,
                autoRefreshEnabled = prev.autoRefreshEnabled,
            )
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

    // ---- Wi-Fi (M5): NSD discovery, manual add, tracking ----

    /** Negative map keys for Wi-Fi entries; USB deviceIds are always positive. */
    private val wirelessKeys = ConcurrentHashMap<String, Int>()
    private val wirelessKeySeq = AtomicInteger(0)

    /** Stable negative map key for a Wi-Fi device: one per IP address. */
    private fun wirelessKey(ip: String): Int =
        wirelessKeys.getOrPut(ip) { -1 - wirelessKeySeq.getAndIncrement() }

    /** Cheap TCP probe before spending time on the full FFI session open. */
    /**
     * M6.3: opens a lockdown TCP session with bounded retries and
     * exponential backoff (400 ms, then ×3). Only Wi-Fi device
     * connections are retried — never Apple endpoints (SPEC).
     * Cancellation propagates immediately.
     */
    private suspend fun openDeviceTcpWithRetry(
        ip: String,
        pairingDir: String,
        attempts: Int = 3,
    ): DeviceHandle {
        var delayMs = TCP_RETRY_BASE_DELAY_MS
        var lastError: Throwable? = null
        repeat(attempts) { attempt ->
            if (attempt > 0) {
                delay(delayMs)
                delayMs *= 3
            }
            try {
                return openDeviceTcp(ip, pairingDir)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                lastError = t
                Log.w(
                    TAG,
                    "apertura TCP $ip fallita (tentativo ${attempt + 1}/$attempts): " +
                        t.javaClass.simpleName
                )
            }
        }
        throw lastError ?: IllegalStateException("apertura TCP $ip fallita")
    }

    private fun tcpReachable(ip: String, port: Int, timeoutMs: Int): Boolean =
        try {
            Socket().use { it.connect(InetSocketAddress(ip, port), timeoutMs); true }
        } catch (t: Throwable) {
            false
        }

    /** Light syntax check; the Rust side validates the semantics (IPv4/IPv6). */
    private fun looksLikeIp(value: String): Boolean {
        if (value.isEmpty() || value.length > 45 || value.any { it.isWhitespace() }) return false
        if (value.contains(':')) return true // IPv6: Rust validates the syntax
        val parts = value.split('.')
        return parts.size == 4 && parts.all { part ->
            part.isNotEmpty() && part.length <= 3 &&
                part.all { c -> c in '0'..'9' } && part.toInt() <= 255
        }
    }

    /**
     * Tracks (or replaces) the Wi-Fi entry for [ip]. The caller already
     * opened and verified [handle]; a stale handle for the same IP, if any,
     * is shut down first.
     */
    private fun trackWireless(
        ip: String,
        handle: DeviceHandle,
        info: DeviceInfo,
        nameHint: String = "",
    ): Device {
        val key = wirelessKey(ip)
        val base = toDevice(
            info = info,
            connectionType = ConnectionType.WIFI,
            idFallback = "wifi-$ip",
            lastAddress = "$ip:$WIRELESS_LOCKDOWN_PORT",
            nameFallback = nameHint.ifEmpty { str(R.string.core_device_wifi_fallback) },
        )
        val snapshot = base.copy(autoRefreshEnabled = devicePrefs[base.id] ?: false)
        entries[key]?.let { old ->
            try {
                old.handle?.shutdown()
            } catch (t: Throwable) {
                Log.w(TAG, "chiusura handle Wi-Fi precedente fallita", t)
            }
        }
        entries[key] = Entry(
            key = key,
            usbDevice = null,
            snapshot = snapshot,
            handle = handle,
            session = null,
        )
        publish()
        // M11: refresh the installed-apps cache once paired.
        if (info.paired) {
            scope.launch { updateInstalledCache(snapshot.id) }
        }
        // Persist paired devices only: an unpaired discovery is session-only.
        if (info.paired && info.udid.isNotEmpty()) {
            wirelessRecords[ip] = WirelessRecord(
                name = info.name.ifEmpty { nameHint },
                ip = ip,
                udid = info.udid,
                paired = true,
            )
            persistWirelessRecords()
        }
        Log.i(TAG, "dispositivo Wi-Fi pronto: udid=${info.udid} paired=${info.paired} ip=$ip")
        return snapshot
    }

    /** NSD discovery window: collects services for [windowMs], then stops. */
    private suspend fun discoverNsd(
        nsd: NsdManager,
        serviceType: String,
        windowMs: Long,
    ): List<NsdServiceInfo> {
        val services = ConcurrentHashMap<String, NsdServiceInfo>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String?) {}
            override fun onDiscoveryStopped(serviceType: String?) {}
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                Log.w(TAG, "NSD: avvio discovery fallito, errorCode=$errorCode")
            }
            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            override fun onServiceFound(service: NsdServiceInfo) {
                services[service.serviceName] = service
            }
            override fun onServiceLost(service: NsdServiceInfo) {
                services.remove(service.serviceName)
            }
        }
        return try {
            nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
            delay(windowMs) // mDNS replies usually arrive within a couple of seconds
            services.values.toList()
        } catch (t: Throwable) {
            Log.w(TAG, "NSD: discoverServices fallito", t)
            emptyList()
        } finally {
            try {
                nsd.stopServiceDiscovery(listener)
            } catch (t: Throwable) {
                Log.w(TAG, "NSD: stopServiceDiscovery fallito", t)
            }
        }
    }

    /** Resolves one NSD service to host+port, or null on failure/timeout. */
    private suspend fun resolveNsd(nsd: NsdManager, service: NsdServiceInfo): NsdServiceInfo? =
        withTimeoutOrNull(NSD_RESOLVE_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val listener = object : NsdManager.ResolveListener {
                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        if (cont.isActive) cont.resume(resolved)
                    }

                    override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                        Log.w(TAG, "NSD: resolve fallito, errorCode=$errorCode")
                        if (cont.isActive) cont.resume(null)
                    }
                }
                try {
                    nsd.resolveService(service, listener)
                } catch (t: Throwable) {
                    Log.w(TAG, "NSD: resolveService eccezione", t)
                    if (cont.isActive) cont.resume(null)
                }
            }
        }

    // ---- device persistence (M5.3) ----

    /** Loads the per-device auto-refresh prefs; corrupt file is preserved. */
    private fun loadDevicePrefs() {
        try {
            if (!devicePrefsFile.isFile) return
            val devices = JSONObject(devicePrefsFile.readText()).optJSONObject("devices") ?: return
            for (key in devices.keys()) {
                devicePrefs[key] = devices.optBoolean(key, false)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "lettura device_prefs fallita (file conservato)", t)
            runCatching {
                devicePrefsFile.renameTo(File(appContext.filesDir, "device_prefs.json.corrupt"))
            }
        }
    }

    /** Persists the per-device prefs atomically (tmp + rename). */
    private fun persistDevicePrefs() {
        try {
            val devices = JSONObject()
            for ((id, enabled) in devicePrefs) devices.put(id, enabled)
            val document = JSONObject()
                .put("version", DEVICE_PREFS_VERSION)
                .put("devices", devices)
            val tmp = File(appContext.filesDir, "device_prefs.json.tmp")
            tmp.writeText(document.toString())
            replaceFile(tmp, devicePrefsFile)
        } catch (t: Throwable) {
            Log.e(TAG, "salvataggio device_prefs fallito", t)
        }
    }

    // ---- M11: cache delle bundle ID installate, per dispositivo ----

    /** Loads the installed-bundles cache; corrupt file is preserved. */
    private fun loadInstalledCache() {
        try {
            if (!installedBundlesFile.isFile) return
            val devices =
                JSONObject(installedBundlesFile.readText()).optJSONObject("devices") ?: return
            for (udid in devices.keys()) {
                val bundles = devices.optJSONArray(udid) ?: continue
                val set = mutableSetOf<String>()
                for (i in 0 until bundles.length()) {
                    bundles.optString(i).takeIf { it.isNotEmpty() }?.let { set.add(it) }
                }
                installedCache[udid] = set
            }
            publishInstalledBundles()
        } catch (t: Throwable) {
            Log.e(TAG, "lettura installed_bundles fallita (file conservato)", t)
            runCatching {
                installedBundlesFile.renameTo(File(appContext.filesDir, "installed_bundles.json.corrupt"))
            }
        }
    }

    /** Persists the installed-bundles cache atomically (tmp + rename). */
    private fun persistInstalledBundles() {
        try {
            val devices = JSONObject()
            for ((udid, bundles) in installedCache) {
                devices.put(udid, JSONArray(bundles.toList()))
            }
            val document = JSONObject()
                .put("version", INSTALLED_BUNDLES_VERSION)
                .put("devices", devices)
            val tmp = File(appContext.filesDir, "installed_bundles.json.tmp")
            tmp.writeText(document.toString())
            replaceFile(tmp, installedBundlesFile)
        } catch (t: Throwable) {
            Log.e(TAG, "salvataggio installed_bundles fallito", t)
        }
    }

    /** Republishes an immutable snapshot of the cache for collectors. */
    private fun publishInstalledBundles() {
        _installedBundles.value = installedCache.mapValues { it.value.toSet() }
    }

    /** Resolves the UDID to key the cache with (falls back to the input id). */
    private fun udidFor(deviceId: String): String {
        val udid = findEntry(deviceId)?.snapshot?.udid.orEmpty()
        return udid.ifEmpty { deviceId.takeIf { it.isNotEmpty() } }.orEmpty()
    }

    /**
     * Real lookup of the user apps installed on [deviceId]: replaces the
     * cache entry for that device and persists the result. Never throws;
     * failures are logged (the cache keeps the previous value).
     */
    private suspend fun updateInstalledCache(deviceId: String): Result<Int> {
        return listInstalledApps(deviceId, userOnly = true).map { apps ->
            val udid = udidFor(deviceId)
            if (udid.isNotEmpty()) {
                installedCache[udid] = apps.map { it.bundleId }
                    .filter { it.isNotEmpty() }
                    .toMutableSet()
                publishInstalledBundles()
                persistInstalledBundles()
            }
            apps.size
        }
    }

    override suspend fun refreshInstalledBundles(deviceId: String): Result<Int> =
        updateInstalledCache(deviceId)

    // ---- M12: multi-account storage namespaces ----

    /** One registered Apple account (registry entry, no secrets). */
    private data class AccountRecord(val email: String, val addedAtMs: Long)

    /** sha256 hex of the email: stable per-account namespace suffix. */
    private fun accountHash(email: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(email.lowercase().toByteArray())
            .joinToString("") { "%02x".format(it) }

    /** Per-account session vault file (Keystore-encrypted, as before). */
    private fun accountSessionFile(email: String): File =
        File(accountSessionsDir, "${accountHash(email)}.session")

    /** Per-account Rust auth/state directory. */
    private fun accountAppleDir(email: String): File =
        File(appleDir, accountHash(email)).apply { mkdirs() }

    /** The active account email, or null (legacy layout or signed out). */
    private fun activeAccountEmail(): String? =
        synchronized(accountRegistryLock) { activeEmail }

    /** Storage dir for signing/restore: active account, or legacy root. */
    private fun accountStorageDirForActive(): File =
        activeAccountEmail()?.let { accountAppleDir(it) } ?: appleDir

    /**
     * Session blob of the active account (per-account file), falling back
     * to the legacy single file while no account is registered yet.
     */
    private fun loadActiveSessionBlob(): ByteArray? {
        val email = activeAccountEmail()
        if (email == null) {
            return try {
                sessionVault.load()
            } catch (t: Throwable) {
                Log.e(TAG, "lettura sessione salvata fallita", t)
                null
            }
        }
        val file = accountSessionFile(email)
        if (!file.exists()) return null
        return try {
            SessionVault(file).load()
        } catch (t: Throwable) {
            Log.e(TAG, "lettura sessione account fallita", t)
            null
        }
    }

    /** Adds (or refreshes) [email] in the registry and makes it active. */
    private fun registerAccount(email: String, activate: Boolean) {
        if (email.isEmpty()) return
        synchronized(accountRegistryLock) {
            val existing = accountRecords.indexOfFirst { it.email == email }
            if (existing < 0) {
                accountRecords.add(AccountRecord(email, System.currentTimeMillis()))
            }
            if (activate) activeEmail = email
            persistAccountRegistry()
        }
        publishAccounts()
    }

    /** Removes [email] from the registry (logout); state cleanup is separate. */
    private fun removeAccount(email: String) {
        synchronized(accountRegistryLock) {
            accountRecords.removeAll { it.email == email }
            if (activeEmail == email) activeEmail = null
            persistAccountRegistry()
        }
        publishAccounts()
    }

    /** Republishes the account summaries for the switcher UI (M12). */
    private fun publishAccounts() {
        val active = activeAccountEmail()
        val signedIn = _account.value
        _accounts.value = synchronized(accountRegistryLock) {
            accountRecords.map { rec ->
                AppleAccountSummary(
                    email = rec.email,
                    isActive = rec.email == active,
                    isSignedIn = rec.email == active &&
                        signedIn?.email.equals(rec.email, ignoreCase = true),
                    addedAtMs = rec.addedAtMs
                )
            }
        }
    }

    override suspend fun selectAccount(email: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val known = synchronized(accountRegistryLock) {
                accountRecords.any { it.email == email }
            }
            if (!known) {
                return@withContext failure(str(R.string.core_err_account_unknown))
            }
            val blob = try {
                SessionVault(accountSessionFile(email)).load()
            } catch (t: Throwable) {
                Log.w(TAG, "lettura sessione account fallita nel cambio account", t)
                null
            } ?: return@withContext failure(str(R.string.core_err_session_unavailable))
            try {
                val info = appleRestoreSession(
                    blob,
                    _anisetteUrl.value,
                    accountAppleDir(email).path
                )
                _account.value = info.toAppleAccount(isSignedIn = true)
                registerAccount(email, activate = true)
                Log.i(TAG, "account attivo cambiato in: $email")
                Result.success(Unit)
            } catch (e: SidekickException) {
                Log.w(TAG, "cambio account fallito: ${e.userMessage()}")
                failure(e.userMessage())
            } catch (e: InternalException) {
                Log.e(TAG, "panic del core durante il cambio account", e)
                failure(str(R.string.core_err_internal_retry))
            } finally {
                publishAccounts()
            }
        }

    // ---- M12c: certificate library ----

    /** One index entry of the imported-certificate library (no secrets). */
    private data class CertRecord(
        val id: String,
        val label: String,
        val notAfterMs: Long,
        val addedAtMs: Long,
        val hasPrivateKey: Boolean,
        val fingerprint: String,
        val isPkcs12: Boolean
    )

    /** Vault key holding the encrypted payload of a certificate record. */
    private fun certVaultKey(rec: CertRecord): String =
        "imported/${rec.id}/" + if (rec.isPkcs12) "pkcs12" else "chain"

    override suspend fun importCertificate(uri: Uri, password: String): Result<ImportedCertificate> =
        withContext(Dispatchers.IO) {
            val bytes = try {
                appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            } catch (t: Throwable) {
                Log.w(TAG, "lettura file certificato fallita", t)
                null
            } ?: return@withContext failure(str(R.string.core_err_read_cert_file))

            val name = runCatching { uri.lastPathSegment.orEmpty() }.getOrDefault("")
            val ext = name.substringAfterLast('.', "").lowercase()
            val parsed = try {
                when (ext) {
                    "p12", "pfx" -> CertImport.parsePkcs12(bytes, password.toCharArray())
                    "pem", "cer", "crt", "der" -> CertImport.parsePemChain(bytes)
                    else -> throw CertImport.CertImportException(CertImport.Reason.NO_CERT)
                }
            } catch (e: CertImport.CertImportException) {
                return@withContext failure(
                    str(
                        when (e.reason) {
                            CertImport.Reason.BAD_FILE -> R.string.core_err_cert_bad_file
                            CertImport.Reason.EXPIRED -> R.string.core_err_cert_expired
                            CertImport.Reason.NO_CERT -> R.string.core_err_cert_no_cert
                        }
                    )
                )
            }

            // Captured from inside the synchronized block for the result.
            var importedRec: CertRecord? = null
            synchronized(certRecords) {
                if (certRecords.any { it.fingerprint == parsed.fingerprintSha256 }) {
                    return@withContext failure(str(R.string.core_err_cert_duplicate))
                }
                // Encrypted payload first: an index entry without its
                // payload would be a broken library entry.
                val stored = vaultStore.vaultWrite(
                    "imported/${parsed.id}/" + if (parsed.isPkcs12) "pkcs12" else "chain",
                    Base64.encodeToString(parsed.payload, Base64.NO_WRAP)
                )
                if (!stored) {
                    return@withContext failure(str(R.string.core_err_internal))
                }
                if (parsed.isPkcs12) {
                    // The signing flow needs the container password later;
                    // it stays Keystore-encrypted in the vault, next to the
                    // payload (documented trade-off in docs/FEEDBACK.md).
                    val pwStored = vaultStore.vaultWrite(
                        "imported/${parsed.id}/password",
                        Base64.encodeToString(password.toByteArray(), Base64.NO_WRAP)
                    )
                    if (!pwStored) {
                        return@withContext failure(str(R.string.core_err_internal))
                    }
                }
                val rec = CertRecord(
                    id = parsed.id,
                    label = parsed.label,
                    notAfterMs = parsed.notAfterMs,
                    addedAtMs = System.currentTimeMillis(),
                    hasPrivateKey = parsed.hasPrivateKey,
                    fingerprint = parsed.fingerprintSha256,
                    isPkcs12 = parsed.isPkcs12
                )
                certRecords.add(rec)
                persistCertIndex()
                importedRec = rec
            }
            publishImportedCertificates()
            Log.i(TAG, "certificato importato: id=${parsed.id} label=${parsed.label}")
            Result.success(importedRec!!.toImportedCertificate())
        }

    override suspend fun deleteImportedCertificate(id: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val rec = synchronized(certRecords) {
                val found = certRecords.firstOrNull { it.id == id }
                if (found != null) {
                    certRecords.removeAll { it.id == id }
                    persistCertIndex()
                }
                found
            } ?: return@withContext failure(str(R.string.core_err_cert_not_found))
            // Empty value = delete, per the vault convention.
            runCatching { vaultStore.vaultWrite(certVaultKey(rec), "") }
            runCatching { vaultStore.vaultWrite("imported/${rec.id}/password", "") }
            // M12d: the selection cannot point at a removed certificate.
            if (_selectedSigningCert.value == id) {
                _selectedSigningCert.value = null
                persistAccountRegistry()
            }
            publishImportedCertificates()
            Log.i(TAG, "certificato rimosso: id=$id")
            Result.success(Unit)
        }

    override suspend fun selectSigningCertificate(id: String?): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (id != null) {
                val rec = synchronized(certRecords) {
                    certRecords.firstOrNull { it.id == id }
                }
                if (rec == null || !rec.isPkcs12 || !rec.hasPrivateKey) {
                    return@withContext failure(str(R.string.core_err_cert_not_signable))
                }
            }
            _selectedSigningCert.value = id
            persistAccountRegistry()
            Result.success(Unit)
        }

    /**
     * M12d: signing material for the next install/sign — the selected
     * .p12 from the library (payload + password, both Keystore-encrypted
     * in the vault), or null for the automatic Apple-issued flow.
     */
    private fun signingIdentityOrNull(): SigningIdentity? {
        val id = _selectedSigningCert.value ?: return null
        val rec = synchronized(certRecords) {
            certRecords.firstOrNull { it.id == id }
        } ?: return null
        if (!rec.isPkcs12 || !rec.hasPrivateKey) return null
        val payload = vaultStore.vaultRead(certVaultKey(rec)) ?: return null
        val password = vaultStore.vaultRead("imported/${rec.id}/password") ?: return null
        return SigningIdentity(
            p12 = Base64.decode(payload, Base64.NO_WRAP),
            password = Base64.decode(password, Base64.NO_WRAP).toString(Charsets.UTF_8)
        )
    }

    // ---- M13: app store (JSON repo sources) ----

    /** Loads the source registry. A corrupt file is ignored (empty list). */
    private fun loadStoreSources() {
        val file = storeSourcesFile
        if (!file.isFile) return
        try {
            val arr = JSONObject(file.readText()).optJSONArray("sources") ?: JSONArray()
            val loaded = ArrayList<StoreSource>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                val url = obj.optString("url")
                if (id.isBlank() || url.isBlank()) continue
                loaded += StoreSource(id = id, name = obj.optString("name"), url = url)
            }
            _storeSources.value = loaded
        } catch (t: Throwable) {
            Log.w(TAG, "store_sources.json corrotto; ignorato")
        }
    }

    /** Persists the source registry atomically (tmp + rename). */
    private fun persistStoreSources() {
        val arr = JSONArray()
        _storeSources.value.forEach { src ->
            arr.put(JSONObject().put("id", src.id).put("name", src.name).put("url", src.url))
        }
        val doc = JSONObject().put("version", 1).put("sources", arr)
        val tmp = File(storeSourcesFile.parentFile, "store_sources.json.tmp")
        try {
            tmp.writeText(doc.toString(2))
            if (!tmp.renameTo(storeSourcesFile)) {
                Log.w(TAG, "persist store sources: rename fallito")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "persist store sources fallito", t)
        }
    }

    override suspend fun addStoreSource(name: String, url: String): Result<StoreSource> =
        withContext(Dispatchers.IO) {
            val trimmedUrl = url.trim()
            if (!trimmedUrl.startsWith("http://", ignoreCase = true) &&
                !trimmedUrl.startsWith("https://", ignoreCase = true)
            ) {
                return@withContext failure(str(R.string.core_err_store_url_invalid))
            }
            if (_storeSources.value.any { it.url.equals(trimmedUrl, ignoreCase = true) }) {
                return@withContext failure(str(R.string.core_err_store_duplicate))
            }
            val source = StoreSource(
                id = "src-" + UUID.randomUUID().toString().replace("-", "").take(10),
                name = name.trim().ifEmpty { trimmedUrl },
                url = trimmedUrl
            )
            _storeSources.value = _storeSources.value + source
            persistStoreSources()
            Result.success(source)
        }

    override suspend fun removeStoreSource(id: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            _storeSources.value = _storeSources.value.filterNot { it.id == id }
            persistStoreSources()
            Result.success(Unit)
        }

    override suspend fun refreshStoreSource(id: String): Result<List<StoreApp>> =
        withContext(Dispatchers.IO) {
            val source = _storeSources.value.firstOrNull { it.id == id }
                ?: return@withContext failure(str(R.string.core_err_store_not_found))
            val body = try {
                httpGetString(source.url)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.w(TAG, "fetch indice store fallito (${t.javaClass.simpleName})")
                return@withContext failure(str(R.string.core_err_store_fetch))
            }
            val parsed = try {
                StoreIndex.parse(body)
            } catch (t: Throwable) {
                Log.w(TAG, "indice store non riconosciuto")
                return@withContext failure(str(R.string.core_err_store_index_bad))
            }
            Result.success(parsed.map { it.toStoreApp(source) })
        }

    override suspend fun downloadStoreApp(app: StoreApp): Result<IpaApp> =
        downloadStoreAppImpl(app, onProgress = null)

    override suspend fun downloadStoreAppWithProgress(
        app: StoreApp,
        onProgress: (Float) -> Unit
    ): Result<IpaApp> = downloadStoreAppImpl(app, onProgress)

    /**
     * Shared body of the two download entry points. `onProgress` (nullable)
     * receives 0f..1f while the IPA streams in; it is invoked on the IO
     * dispatcher thread, so callers must hop to their own scope.
     */
    private suspend fun downloadStoreAppImpl(
        app: StoreApp,
        onProgress: ((Float) -> Unit)?
    ): Result<IpaApp> =
        withContext(Dispatchers.IO) {
            if (!app.downloadUrl.startsWith("http://", ignoreCase = true) &&
                !app.downloadUrl.startsWith("https://", ignoreCase = true)
            ) {
                return@withContext failure(str(R.string.core_err_store_url_invalid))
            }
            val id = "app-" + UUID.randomUUID().toString().replace("-", "").take(8)
            val dir = appDir(id)
            val staged = File(appContext.cacheDir, "store-download.tmp")
            try {
                val computedSha = try {
                    httpDownloadTo(app.downloadUrl, staged) { written, total ->
                        if (total > 0L) {
                            onProgress?.invoke((written.toDouble() / total.toDouble()).toFloat())
                        }
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    Log.w(TAG, "download store fallito (${t.javaClass.simpleName})")
                    staged.delete()
                    return@withContext failure(str(R.string.core_err_store_download))
                }
                if (app.sha256.isNotBlank() &&
                    !computedSha.equals(app.sha256.trim(), ignoreCase = true)
                ) {
                    staged.delete()
                    return@withContext failure(str(R.string.core_err_store_checksum_mismatch))
                }
                if (!dir.exists() && !dir.mkdirs()) {
                    staged.delete()
                    return@withContext failure(str(R.string.core_err_create_ipa_dir))
                }
                val original = File(dir, "original.ipa")
                replaceFile(staged, original)
                val info = ipaParse(original.path)
                val iconFile = File(dir, "icon.png")
                if (info.iconPng.isNotEmpty()) {
                    iconFile.writeBytes(info.iconPng)
                }
                val entry = IpaApp(
                    id = id,
                    displayName = info.displayName,
                    bundleId = info.bundleId,
                    originalBundleId = info.bundleId,
                    version = info.version,
                    buildNumber = info.buildNumber,
                    sizeMb = bytesToMb(info.sizeBytes.toLong()),
                    status = AppStatus.UNSIGNED,
                    isActive = false,
                    daysRemaining = null,
                    hoursRemaining = null,
                    minIosVersion = info.minIosVersion,
                    iconUri = iconFile.takeIf { it.isFile }?.let { Uri.fromFile(it) },
                    iconAccentIndex = _apps.value.size % ACCENT_COUNT
                )
                // M13 provenance: which source the IPA came from (metadata only).
                val origin = JSONObject()
                    .put("sourceId", app.sourceId)
                    .put("sourceName", app.sourceName)
                    .put("storeAppId", app.id)
                    .put("storeAppName", app.name)
                    .put("downloadUrl", app.downloadUrl)
                    .put("sha256", computedSha)
                    .put("downloadedAt", nowText())
                File(dir, "store-origin.json").writeText(origin.toString(2))
                saveLibrary(listOf(entry) + _apps.value)
                Log.i(TAG, "app da store importata: ${entry.bundleId}")
                Result.success(entry)
            } catch (e: SidekickException) {
                dir.deleteRecursively()
                staged.delete()
                Log.w(TAG, "import da store fallito: ${e.userMessage()}")
                failure(
                    if (e is SidekickException.IpaException) {
                        str(R.string.core_err_import_not_ipa)
                    } else {
                        e.userMessage()
                    }
                )
            } catch (e: InternalException) {
                dir.deleteRecursively()
                staged.delete()
                Log.e(TAG, "panic del core durante il download da store", e)
                failure(str(R.string.core_err_internal_retry))
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                dir.deleteRecursively()
                staged.delete()
                Log.e(TAG, "download/import da store fallito", t)
                failure(str(R.string.core_err_store_download))
            }
        }

    // ---- M14: remote enterprise certificate sources ----

    /** Loads the M14 source registry. A corrupt file is ignored (empty list). */
    private fun loadCertificateSources() {
        val file = certificateSourcesFile
        if (!file.isFile) return
        try {
            val arr = JSONObject(file.readText()).optJSONArray("sources") ?: JSONArray()
            val loaded = ArrayList<StoreSource>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                val url = obj.optString("url")
                if (id.isBlank() || url.isBlank()) continue
                loaded += StoreSource(id = id, name = obj.optString("name"), url = url)
            }
            _certificateSources.value = loaded
        } catch (t: Throwable) {
            Log.w(TAG, "certificate_sources.json corrotto; ignorato")
        }
    }

    /** Persists the M14 source registry atomically (tmp + rename). */
    private fun persistCertificateSources() {
        val arr = JSONArray()
        _certificateSources.value.forEach { src ->
            arr.put(JSONObject().put("id", src.id).put("name", src.name).put("url", src.url))
        }
        val doc = JSONObject().put("version", 1).put("sources", arr)
        val tmp = File(certificateSourcesFile.parentFile, "certificate_sources.json.tmp")
        try {
            tmp.writeText(doc.toString(2))
            if (!tmp.renameTo(certificateSourcesFile)) {
                Log.w(TAG, "persist certificate sources: rename fallito")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "persist certificate sources fallito", t)
        }
    }

    override suspend fun addCertificateSource(name: String, url: String): Result<StoreSource> =
        withContext(Dispatchers.IO) {
            val trimmedUrl = url.trim()
            if (!trimmedUrl.startsWith("http://", ignoreCase = true) &&
                !trimmedUrl.startsWith("https://", ignoreCase = true)
            ) {
                return@withContext failure(str(R.string.core_err_store_url_invalid))
            }
            if (_certificateSources.value.any { it.url.equals(trimmedUrl, ignoreCase = true) }) {
                return@withContext failure(str(R.string.core_err_store_duplicate))
            }
            val source = StoreSource(
                id = "certsrc-" + UUID.randomUUID().toString().replace("-", "").take(10),
                name = name.trim().ifEmpty { trimmedUrl },
                url = trimmedUrl
            )
            _certificateSources.value = _certificateSources.value + source
            persistCertificateSources()
            Result.success(source)
        }

    override suspend fun removeCertificateSource(id: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            _certificateSources.value = _certificateSources.value.filterNot { it.id == id }
            persistCertificateSources()
            Result.success(Unit)
        }

    override suspend fun refreshCertificateSource(id: String): Result<List<RemoteCertificate>> =
        withContext(Dispatchers.IO) {
            val source = _certificateSources.value.firstOrNull { it.id == id }
                ?: return@withContext failure(str(R.string.core_err_store_not_found))
            // GitHub repo URLs are listed through the tree API; any other
            // URL is treated as a plain community JSON index (M13 style).
            val repo = githubRepoFromUrl(source.url)
            val body = try {
                if (repo != null) {
                    httpGetString(
                        "https://api.github.com/repos/${repo.first}/${repo.second}/git/trees/HEAD?recursive=1"
                    )
                } else {
                    httpGetString(source.url)
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.w(TAG, "fetch sorgente certificati fallito (${t.javaClass.simpleName})")
                return@withContext failure(str(R.string.core_err_store_fetch))
            }
            val parsed = try {
                if (repo != null) {
                    CertSourceIndex.parseGithubTree(body, repo.first, repo.second)
                } else {
                    CertSourceIndex.parse(body)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "indice certificati non riconosciuto")
                return@withContext failure(str(R.string.core_err_store_index_bad))
            }
            Result.success(
                parsed.map {
                    RemoteCertificate(
                        id = it.id,
                        label = it.label,
                        downloadUrl = it.downloadUrl,
                        passwordUrl = it.passwordUrl,
                        sha256 = it.sha256,
                        notAfterMs = it.notAfterMs
                    )
                }
            )
        }

    override suspend fun importRemoteCertificate(certificate: RemoteCertificate): Result<ImportedCertificate> =
        withContext(Dispatchers.IO) {
            if (!certificate.downloadUrl.startsWith("http://", ignoreCase = true) &&
                !certificate.downloadUrl.startsWith("https://", ignoreCase = true)
            ) {
                return@withContext failure(str(R.string.core_err_store_url_invalid))
            }
            // The staged p12 holds a private key: it lives only for the
            // duration of the import and is deleted in the finally block.
            val staged = File(
                appContext.cacheDir,
                "remote_cert_${Math.abs(certificate.id.hashCode())}.p12"
            )
            try {
                val computedSha = try {
                    httpDownloadTo(certificate.downloadUrl, staged)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    Log.w(TAG, "download p12 remoto fallito (${t.javaClass.simpleName})")
                    return@withContext failure(str(R.string.core_err_store_download))
                }
                if (certificate.sha256.isNotBlank() &&
                    !computedSha.equals(certificate.sha256.trim(), ignoreCase = true)
                ) {
                    return@withContext failure(str(R.string.core_err_store_checksum_mismatch))
                }
                // The password travels transiently from the source URL:
                // never logged, never persisted (empty when undeclared).
                val password = if (certificate.passwordUrl.isNotBlank()) {
                    try {
                        httpGetString(certificate.passwordUrl).trim()
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        Log.w(TAG, "download password remota fallito (${t.javaClass.simpleName})")
                        return@withContext failure(str(R.string.core_err_cert_password_fetch))
                    }
                } else {
                    ""
                }
                val result = importCertificate(Uri.fromFile(staged), password)
                result.onSuccess { Log.i(TAG, "certificato enterprise remoto importato: ${it.label}") }
                result
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.e(TAG, "import certificato remoto fallito", t)
                failure(str(R.string.core_err_store_download))
            } finally {
                runCatching { staged.delete() }
            }
        }

    /**
     * M14: extracts owner/repo from a github.com URL (the source is then
     * listed through the GitHub tree API); null for any other URL, which
     * is treated as a plain JSON index.
     */
    private fun githubRepoFromUrl(url: String): Pair<String, String>? {
        val match = Regex("^https?://(?:www\\.)?github\\.com/([^/]+)/([^/#?]+)")
            .find(url.trim())
            ?: return null
        val owner = match.groupValues[1]
        val repo = match.groupValues[2].removeSuffix(".git")
        return if (owner.isNotBlank() && repo.isNotBlank()) owner to repo else null
    }

    /** M13: GET with timeouts; returns the body as UTF-8. Throws IOException. */
    private fun httpGetString(url: String): String {
        val conn = openHttp(url)
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            return conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * M13: streams the download into [target] while computing the sha256.
     * Throws IOException on HTTP errors or when the size cap is exceeded.
     * Returns the computed sha256 as lowercase hex.
     */
    private fun httpDownloadTo(
        url: String,
        target: File,
        onProgress: ((writtenBytes: Long, totalBytes: Long) -> Unit)? = null
    ): String {
        val conn = openHttp(url)
        val digest = MessageDigest.getInstance("SHA-256")
        var written = 0L
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            // -1 when the server does not declare Content-Length: progress
            // stays 0f until completion in that case (documented in contract).
            val total = conn.contentLengthLong
            conn.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        written += read
                        if (written > MAX_STORE_DOWNLOAD_BYTES) {
                            throw IOException("download oltre il limite")
                        }
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                        onProgress?.invoke(written, total)
                    }
                }
            }
        } finally {
            conn.disconnect()
            if (written == 0L) target.delete()
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun openHttp(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = STORE_CONNECT_TIMEOUT_MS
        conn.readTimeout = STORE_READ_TIMEOUT_MS
        conn.requestMethod = "GET"
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "SideKick/1.0")
        return conn
    }

    /** Stable id across refreshes: derived from the download URL. */
    private fun StoreIndex.ParsedApp.toStoreApp(source: StoreSource) = StoreApp(
        id = "sa-" + sha256Hex(downloadUrl).take(12),
        sourceId = source.id,
        sourceName = source.name,
        name = name,
        version = version,
        bundleId = bundleId,
        iconUrl = iconUrl,
        downloadUrl = downloadUrl,
        sha256 = sha256,
        sizeBytes = sizeBytes
    )

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    // ---- M15: export the signing identity (p12 for AltStore/SideStore) ----

    override suspend fun exportSigningIdentity(): Result<ExportedIdentity> =
        withContext(Dispatchers.IO) {
            val sessionBlob = loadActiveSessionBlob()
                ?: return@withContext failure(str(R.string.core_err_session_unavailable))
            try {
                val exported = rustExportSigningIdentity(
                    sessionBlob,
                    _anisetteUrl.value,
                    accountStorageDirForActive().path,
                    vaultStore
                )
                Result.success(
                    ExportedIdentity(
                        p12 = exported.p12,
                        password = exported.password,
                        serialNumber = exported.serialNumber,
                        notAfter = exported.notAfter,
                        appleId = exported.appleId
                    )
                )
            } catch (e: SidekickException) {
                Log.w(TAG, "export identita fallito: ${e.message}")
                failure(e.userMessage())
            } catch (e: InternalException) {
                Log.e(TAG, "panic del core durante l'export identita", e)
                failure(str(R.string.core_err_internal_retry))
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.e(TAG, "export identita fallito", t)
                failure(str(R.string.core_err_export_identity))
            }
        }

    private fun CertRecord.toImportedCertificate() = ImportedCertificate(
        id = id,
        label = label,
        notAfterMs = notAfterMs,
        hasPrivateKey = hasPrivateKey,
        addedAtMs = addedAtMs
    )

    private fun publishImportedCertificates() {
        _importedCertificates.value = synchronized(certRecords) {
            certRecords.map { it.toImportedCertificate() }
        }
    }

    /** Loads imported_certs.json; a corrupt file is preserved (same policy). */
    private fun loadImportedCertificates() {
        try {
            if (!importedCertsFile.isFile) return
            val arr = JSONObject(importedCertsFile.readText()).optJSONArray("certificates")
                ?: return
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                if (id.isEmpty()) continue
                certRecords.add(
                    CertRecord(
                        id = id,
                        label = obj.optString("label"),
                        notAfterMs = obj.optLong("notAfterMs"),
                        addedAtMs = obj.optLong("addedAtMs"),
                        hasPrivateKey = obj.optBoolean("hasPrivateKey"),
                        fingerprint = obj.optString("fingerprint"),
                        isPkcs12 = obj.optBoolean("isPkcs12")
                    )
                )
            }
            publishImportedCertificates()
        } catch (t: Throwable) {
            Log.e(TAG, "lettura imported_certs fallita (file conservato)", t)
            runCatching {
                importedCertsFile.renameTo(File(appContext.filesDir, "imported_certs.json.corrupt"))
            }
        }
    }

    /** Persists the certificate index atomically; metadata only, no secrets. */
    private fun persistCertIndex() {
        try {
            val arr = JSONArray()
            for (rec in certRecords) {
                arr.put(
                    JSONObject()
                        .put("id", rec.id)
                        .put("label", rec.label)
                        .put("notAfterMs", rec.notAfterMs)
                        .put("addedAtMs", rec.addedAtMs)
                        .put("hasPrivateKey", rec.hasPrivateKey)
                        .put("fingerprint", rec.fingerprint)
                        .put("isPkcs12", rec.isPkcs12)
                )
            }
            val document = JSONObject()
                .put("version", IMPORTED_CERTS_VERSION)
                .put("certificates", arr)
            val tmp = File(appContext.filesDir, "imported_certs.json.tmp")
            tmp.writeText(document.toString())
            replaceFile(tmp, importedCertsFile)
        } catch (t: Throwable) {
            Log.e(TAG, "salvataggio imported_certs fallito", t)
        }
    }

    /** Loads accounts.json; a corrupt file is preserved (same policy). */
    private fun loadAccountRegistry() {
        try {
            if (!accountsRegistryFile.isFile) return
            val root = JSONObject(accountsRegistryFile.readText())
            activeEmail = root.optString("activeEmail").takeIf { it.isNotEmpty() }
            // M12d: signing-identity selection (cert id or absent).
            _selectedSigningCert.value =
                root.optString("signingCertId").takeIf { it.isNotEmpty() }
            val arr = root.optJSONArray("accounts") ?: return
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val email = obj.optString("email")
                if (email.isEmpty()) continue
                accountRecords.add(AccountRecord(email, obj.optLong("addedAtMs")))
            }
        } catch (t: Throwable) {
            Log.e(TAG, "lettura accounts.json fallita (file conservato)", t)
            runCatching {
                accountsRegistryFile.renameTo(File(appContext.filesDir, "accounts.json.corrupt"))
            }
        }
    }

    /** Persists the registry atomically (tmp + rename); no secrets inside. */
    private fun persistAccountRegistry() {
        try {
            val arr = JSONArray()
            for (rec in accountRecords) {
                arr.put(JSONObject().put("email", rec.email).put("addedAtMs", rec.addedAtMs))
            }
            val document = JSONObject()
                .put("version", ACCOUNTS_REGISTRY_VERSION)
                .put("activeEmail", activeEmail ?: JSONObject.NULL)
                .put("signingCertId", _selectedSigningCert.value ?: JSONObject.NULL)
                .put("accounts", arr)
            val tmp = File(appContext.filesDir, "accounts.json.tmp")
            tmp.writeText(document.toString())
            replaceFile(tmp, accountsRegistryFile)
        } catch (t: Throwable) {
            Log.e(TAG, "salvataggio accounts.json fallito", t)
        }
    }

    /**
     * One-shot migration from the pre-multi-account layout: moves the loose
     * legacy state files into the account namespace and adopts the legacy
     * session blob. Files are moved (renamed), never logged.
     */
    private fun migrateLegacyState(email: String) {
        val target = accountAppleDir(email)
        runCatching {
            appleDir.listFiles()?.forEach { f ->
                if (f.isFile) f.renameTo(File(target, f.name))
            }
        }
        val accountFile = accountSessionFile(email)
        if (!accountFile.exists()) {
            runCatching {
                val legacy = sessionVault.load()
                if (legacy != null) {
                    SessionVault(accountFile).save(legacy)
                    sessionVault.clear()
                }
            }
        }
    }

    /** Loads the paired Wi-Fi device registry; corrupt file is preserved. */
    private fun loadWirelessRecords() {
        try {
            if (!wirelessDevicesFile.isFile) return
            val array = JSONObject(wirelessDevicesFile.readText())
                .optJSONArray("devices") ?: JSONArray()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val ip = obj.optString("ip")
                if (ip.isBlank()) continue
                wirelessRecords[ip] = WirelessRecord(
                    name = obj.optString("name"),
                    ip = ip,
                    udid = obj.optString("udid"),
                    paired = obj.optBoolean("paired", false),
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "lettura registro Wi-Fi fallita (file conservato)", t)
            runCatching {
                wirelessDevicesFile.renameTo(
                    File(appContext.filesDir, "wireless_devices.json.corrupt")
                )
            }
        }
    }

    /** Persists the Wi-Fi device registry atomically (tmp + rename). */
    private fun persistWirelessRecords() {
        try {
            val array = JSONArray()
            for (rec in wirelessRecords.values) {
                array.put(JSONObject().apply {
                    put("name", rec.name)
                    put("ip", rec.ip)
                    put("udid", rec.udid)
                    put("paired", rec.paired)
                })
            }
            val document = JSONObject()
                .put("version", WIRELESS_REGISTRY_VERSION)
                .put("devices", array)
            val tmp = File(appContext.filesDir, "wireless_devices.json.tmp")
            tmp.writeText(document.toString())
            replaceFile(tmp, wirelessDevicesFile)
        } catch (t: Throwable) {
            Log.e(TAG, "salvataggio registro Wi-Fi fallito", t)
        }
    }

    /**
     * Re-hydrates the persisted Wi-Fi registry at startup: reachable
     * devices come online with a live TCP session; unreachable ones stay
     * listed as honest offline entries (no handle, `isOnline = false`).
     */
    private suspend fun restoreWirelessDevices() {
        loadWirelessRecords()
        if (wirelessRecords.isEmpty()) return
        Log.i(TAG, "ripristino dispositivi Wi-Fi: ${wirelessRecords.size}")
        for (rec in wirelessRecords.values.toList()) {
            val key = wirelessKey(rec.ip)
            if (entries[key]?.handle != null) continue // already online (scan raced)
            var handle: DeviceHandle? = null
            try {
                if (!tcpReachable(rec.ip, WIRELESS_LOCKDOWN_PORT, TCP_PRECHECK_TIMEOUT_MS)) {
                    trackOfflineWireless(rec)
                    continue
                }
                handle = openDeviceTcpWithRetry(rec.ip, pairingDir.path)
                trackWireless(rec.ip, handle, handle.getDeviceInfo(), nameHint = rec.name)
                handle = null // ownership transferred to the entry
            } catch (t: Throwable) {
                Log.w(TAG, "ripristino Wi-Fi fallito per ${rec.ip}", t)
                try {
                    handle?.shutdown()
                } catch (_: Throwable) {}
                trackOfflineWireless(rec)
            }
        }
    }

    /** Offline placeholder for a registered Wi-Fi device that is unreachable. */
    private fun trackOfflineWireless(rec: WirelessRecord) {
        val key = wirelessKey(rec.ip)
        if (entries[key]?.handle != null) return // came back online meanwhile
        val paired = rec.paired && rec.udid.isNotEmpty() &&
            File(pairingDir, "${rec.udid}.plist").isFile
        val base = Device(
            id = rec.udid.ifEmpty { "wifi-${rec.ip}" },
            name = rec.name.ifEmpty { str(R.string.core_device_wifi_fallback) },
            model = "N/D",
            iosVersion = "N/D",
            udid = rec.udid,
            totalStorageGb = 0f,
            usedStorageGb = 0f,
            connectionType = ConnectionType.WIFI,
            isConnected = false,
            isPaired = paired,
            usbPermissionGranted = true,
            developerModeEnabled = false,
            isOnline = false,
            lastSeenText = str(R.string.core_seen_offline),
            lastAddress = "${rec.ip}:$WIRELESS_LOCKDOWN_PORT",
            autoRefreshEnabled = false,
            ecid = "N/D",
            serialNumber = "N/D",
            architecture = "N/D",
            batteryPercent = -1,
        )
        entries[key] = Entry(
            key = key,
            usbDevice = null,
            snapshot = base.copy(autoRefreshEnabled = devicePrefs[base.id] ?: false),
            handle = null,
            session = null,
        )
        publish()
    }

    // ---- M1 real actions ----

    override suspend fun pair(deviceId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val entry = findEntry(deviceId)
            ?: return@withContext failure(str(R.string.core_err_device_not_connected))
        val handle = entry.handle
            ?: return@withContext failure(str(R.string.core_err_usb_permission))
        try {
            if (!handle.isPaired()) {
                // Blocks up to ~60 s waiting for the Trust tap on the device.
                handle.pair()
            }
            refreshSnapshot(entry)
            Result.success(Unit)
        } catch (e: SidekickException) {
            Log.w(TAG, "pairing fallito", e)
            failure(e.userMessage())
        } catch (e: InternalException) {
            Log.e(TAG, "panic del core durante il pairing", e)
            failure(str(R.string.core_err_internal_retry))
        }
    }

    override suspend fun disconnectDevice(deviceId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val entry = findEntry(deviceId)
                ?: return@withContext failure(str(R.string.core_err_device_not_connected))
            // Closes the session only; the pairing record stays on disk and
            // the next attach restores it.
            entries.remove(entry.key)
            closeEntry(entry)
            publish()
            Result.success(Unit)
        }

    override suspend fun revealDeveloperMode(deviceId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val entry = findEntry(deviceId)
                ?: return@withContext failure(str(R.string.core_err_device_not_connected))
            val handle = entry.handle
                ?: return@withContext failure(str(R.string.core_err_device_not_connected))
            try {
                handle.revealDeveloperModeOption()
                refreshSnapshot(entry)
                Result.success(Unit)
            } catch (e: SidekickException) {
                Log.w(TAG, "reveal developer mode fallito", e)
                failure(e.userMessage())
            } catch (e: InternalException) {
                Log.e(TAG, "panic del core durante revealDeveloperMode", e)
                failure(str(R.string.core_err_internal_retry))
            }
        }

    // ---- M8: gestione app sul dispositivo ----

    override suspend fun listInstalledApps(
        deviceId: String,
        userOnly: Boolean
    ): Result<List<InstalledApp>> = withContext(Dispatchers.IO) {
        val entry = findEntry(deviceId)
            ?: return@withContext failure(str(R.string.core_err_device_not_connected))
        val handle = entry.handle
            ?: return@withContext failure(str(R.string.core_err_device_not_connected))
        try {
            val apps = handle.listInstalledApps(userOnly)
            Result.success(
                apps.map {
                    InstalledApp(
                        bundleId = it.bundleId,
                        displayName = it.displayName,
                        version = it.version,
                        applicationType = it.applicationType
                    )
                }
            )
        } catch (e: SidekickException) {
            Log.w(TAG, "elenco app installate fallito", e)
            failure(e.userMessage())
        } catch (e: InternalException) {
            Log.e(TAG, "panic del core durante listInstalledApps", e)
            failure(str(R.string.core_err_internal_retry))
        }
    }

    override suspend fun uninstallApp(deviceId: String, bundleId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val entry = findEntry(deviceId)
                ?: return@withContext failure(str(R.string.core_err_device_not_connected))
            val handle = entry.handle
                ?: return@withContext failure(str(R.string.core_err_device_not_connected))
            try {
                handle.uninstallApp(bundleId)
                Log.i(TAG, "app disinstallata da richiesta utente: $bundleId")
                // M11: the bundle is no longer installed on this device.
                val udid = entry.snapshot.udid.ifEmpty { deviceId }
                if (udid.isNotEmpty()) {
                    installedCache[udid]?.remove(bundleId)
                    publishInstalledBundles()
                    persistInstalledBundles()
                }
                Result.success(Unit)
            } catch (e: SidekickException) {
                Log.w(TAG, "disinstallazione $bundleId fallita", e)
                failure(e.userMessage())
            } catch (e: InternalException) {
                Log.e(TAG, "panic del core durante uninstallApp", e)
                failure(str(R.string.core_err_internal_retry))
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
            failure(str(R.string.core_err_delete_pairing_records))
        }
    }

    // ---- STUBS: explicit failure, never fake success ----

    /** Contract convention: the failure message is shown to the user as is. */
    private fun <T> failure(message: String): Result<T> =
        Result.failure(IllegalStateException(message))

    /**
     * M10 i18n: resolves a string resource (with optional format args) in
     * the app locale. All user-facing core errors go through resources so
     * the whole app switches language with the system locale.
     */
    private fun str(@StringRes id: Int, vararg args: Any): String =
        appContext.getString(id, *args)

    private fun <T> notImplemented(): Result<T> = failure(str(R.string.core_err_not_implemented))

    // ---- M3 real actions: IPA library ----

    override suspend fun importIpa(uri: Uri): Result<IpaApp> = withContext(Dispatchers.IO) {
        val id = "app-" + UUID.randomUUID().toString().replace("-", "").take(8)
        val dir = appDir(id)
        if (!dir.exists() && !dir.mkdirs()) {
            return@withContext failure(str(R.string.core_err_create_ipa_dir))
        }
        val original = File(dir, "original.ipa")
        val staged = File(dir, "original.ipa.tmp")
        try {
            // Copy the picked document into app-private storage: the content
            // URI permission is transient and must not be needed later.
            val input = appContext.contentResolver.openInputStream(uri)
                ?: run {
                    dir.deleteRecursively()
                    return@withContext failure(str(R.string.core_err_read_ipa))
                }
            input.use { source ->
                staged.outputStream().use { target ->
                    source.copyTo(target, COPY_BUFFER_BYTES)
                }
            }
            if (staged.length() == 0L) {
                dir.deleteRecursively()
                return@withContext failure(str(R.string.core_err_ipa_empty))
            }
            replaceFile(staged, original)
            val info = ipaParse(original.path)
            val iconFile = File(dir, "icon.png")
            if (info.iconPng.isNotEmpty()) {
                iconFile.writeBytes(info.iconPng)
            }
            val app = IpaApp(
                id = id,
                displayName = info.displayName,
                bundleId = info.bundleId,
                originalBundleId = info.bundleId,
                version = info.version,
                buildNumber = info.buildNumber,
                sizeMb = bytesToMb(info.sizeBytes.toLong()),
                status = AppStatus.UNSIGNED,
                isActive = false,
                daysRemaining = null,
                hoursRemaining = null,
                minIosVersion = info.minIosVersion,
                iconUri = iconFile.takeIf { it.isFile }?.let { Uri.fromFile(it) },
                iconAccentIndex = _apps.value.size % ACCENT_COUNT
            )
            saveLibrary(listOf(app) + _apps.value)
            Log.i(TAG, "IPA importata: ${app.bundleId} (${app.sizeMb} MB)")
            Result.success(app)
        } catch (e: SidekickException) {
            dir.deleteRecursively()
            Log.w(TAG, "import IPA fallito: ${e.userMessage()}")
            failure(
                if (e is SidekickException.IpaException) {
                    str(R.string.core_err_import_not_ipa)
                } else {
                    e.userMessage()
                }
            )
        } catch (e: InternalException) {
            dir.deleteRecursively()
            Log.e(TAG, "panic del core durante l'importazione IPA", e)
            failure(str(R.string.core_err_internal_retry))
        } catch (t: Throwable) {
            dir.deleteRecursively()
            Log.e(TAG, "importazione IPA fallita", t)
            failure(str(R.string.core_err_import_ipa))
        }
    }

    override suspend fun editIpa(id: String, edits: IpaEdits): Result<IpaApp> =
        withContext(Dispatchers.IO) {
            val current = _apps.value.find { it.id == id }
                ?: return@withContext failure(str(R.string.core_err_app_not_found))
            val dir = appDir(id)
            val original = File(dir, "original.ipa")
            if (!original.isFile) {
                return@withContext failure(str(R.string.core_err_original_ipa_missing))
            }

            val displayName = edits.displayName.trim()
            if (displayName.isEmpty()) {
                return@withContext failure(str(R.string.core_err_empty_display_name))
            }
            if (!edits.autoGenerateBundleId && !isValidBundleId(edits.bundleId.trim())) {
                return@withContext failure(str(R.string.core_err_invalid_bundle_id))
            }
            val teamId = _account.value?.teamId.orEmpty()
            if (edits.autoGenerateBundleId && teamId.isBlank()) {
                return@withContext failure(str(R.string.core_err_signin_for_bundle_id))
            }

            val iconUri = edits.iconUri
            val iconTmp = File(dir, "custom_icon.png.tmp")
            if (iconUri != null && !prepareIcon(iconUri, iconTmp)) {
                iconTmp.delete()
                return@withContext failure(str(R.string.core_err_invalid_icon))
            }

            val outputTmp = File(dir, "edited.ipa.tmp")
            val output = File(dir, "edited.ipa")
            try {
                val spec = IpaEditSpec(
                    displayName = displayName,
                    bundleId = edits.bundleId.trim(),
                    autoGenerateBundleId = edits.autoGenerateBundleId,
                    teamId = teamId,
                    version = edits.version.trim(),
                    buildNumber = edits.buildNumber.trim(),
                    minIosVersion = edits.minIosVersion.trim(),
                    removeExtensions = edits.removeExtensions,
                    removeDeviceLimit = edits.removeDeviceLimit,
                    enableFileSharing = edits.enableFileSharing,
                    forceDebugMode = edits.forceDebugMode,
                    extraEntitlements = edits.extraEntitlements.trim()
                )
                val info = ipaEdit(
                    original.path,
                    outputTmp.path,
                    if (iconUri != null) iconTmp.path else "",
                    spec
                )
                replaceFile(outputTmp, output)
                val customIcon = File(dir, "custom_icon.png")
                if (iconUri != null) {
                    replaceFile(iconTmp, customIcon)
                } else {
                    customIcon.delete()
                }
                val originalIcon = File(dir, "icon.png")
                val updated = current.copy(
                    displayName = info.displayName,
                    bundleId = info.bundleId,
                    version = info.version,
                    buildNumber = info.buildNumber,
                    sizeMb = bytesToMb(info.sizeBytes.toLong()),
                    minIosVersion = info.minIosVersion,
                    iconUri = when {
                        iconUri != null -> Uri.fromFile(customIcon)
                        originalIcon.isFile -> Uri.fromFile(originalIcon)
                        else -> null
                    },
                    removeExtensions = edits.removeExtensions,
                    removeDeviceLimit = edits.removeDeviceLimit,
                    enableFileSharing = edits.enableFileSharing,
                    forceDebugMode = edits.forceDebugMode,
                    extraEntitlements = edits.extraEntitlements.trim()
                )
                saveLibrary(_apps.value.map { if (it.id == id) updated else it })
                Log.i(TAG, "IPA modificata: ${updated.bundleId} (${updated.sizeMb} MB)")
                Result.success(updated)
            } catch (e: SidekickException) {
                outputTmp.delete()
                iconTmp.delete()
                Log.w(TAG, "modifica IPA fallita: ${e.userMessage()}")
                failure(
                    when (e) {
                        is SidekickException.IpaException ->
                            str(R.string.core_err_apply_edits_check)
                        is SidekickException.IpaIconUnsupported -> e.userMessage()
                        else -> e.userMessage()
                    }
                )
            } catch (e: InternalException) {
                outputTmp.delete()
                iconTmp.delete()
                Log.e(TAG, "panic del core durante la modifica IPA", e)
                failure(str(R.string.core_err_internal_retry))
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                outputTmp.delete()
                iconTmp.delete()
                Log.e(TAG, "modifica IPA fallita", t)
                failure(str(R.string.core_err_apply_ipa_edits))
            }
        }

    // ---- library persistence ----

    private fun appDir(appId: String): File = File(ipaRoot, appId)

    private fun libraryFile(): File = File(ipaRoot, "library.json")

    /**
     * Loads the persisted library. Entries whose `original.ipa` disappeared
     * are dropped (nothing can be recovered from them); a corrupt JSON file
     * is preserved as `library.json.corrupt` instead of being silently lost.
     */
    private fun loadLibrary() {
        val file = libraryFile()
        if (!file.isFile) return
        try {
            val array = JSONObject(file.readText()).optJSONArray("apps") ?: JSONArray()
            val loaded = ArrayList<IpaApp>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                val dir = appDir(id)
                if (id.isBlank() || !File(dir, "original.ipa").isFile) {
                    Log.w(TAG, "voce libreria ignorata: IPA originale mancante")
                    continue
                }
                val icon = when {
                    File(dir, "custom_icon.png").isFile -> File(dir, "custom_icon.png")
                    File(dir, "icon.png").isFile -> File(dir, "icon.png")
                    else -> null
                }
                loaded += IpaApp(
                    id = id,
                    displayName = obj.optString("displayName"),
                    bundleId = obj.optString("bundleId"),
                    originalBundleId = obj.optString("originalBundleId"),
                    version = obj.optString("version"),
                    buildNumber = obj.optString("buildNumber"),
                    sizeMb = obj.optDouble("sizeMb", 0.0).toFloat(),
                    status = runCatching { AppStatus.valueOf(obj.optString("status")) }
                        .getOrDefault(AppStatus.UNSIGNED),
                    isActive = obj.optBoolean("isActive", false),
                    daysRemaining = if (obj.isNull("daysRemaining")) null else obj.optInt("daysRemaining"),
                    hoursRemaining = if (obj.isNull("hoursRemaining")) null else obj.optInt("hoursRemaining"),
                    minIosVersion = obj.optString("minIosVersion"),
                    iconUri = icon?.let { Uri.fromFile(it) },
                    iconAccentIndex = obj.optInt("iconAccentIndex", 0),
                    removeExtensions = obj.optBoolean("removeExtensions", true),
                    removeDeviceLimit = obj.optBoolean("removeDeviceLimit", false),
                    enableFileSharing = obj.optBoolean("enableFileSharing", false),
                    forceDebugMode = obj.optBoolean("forceDebugMode", false),
                    extraEntitlements = obj.optString("extraEntitlements")
                )
            }
            _apps.value = loaded
            Log.i(TAG, "libreria IPA caricata: ${loaded.size} app")
        } catch (t: Throwable) {
            Log.e(TAG, "lettura libreria IPA fallita (file conservato)", t)
            runCatching { file.renameTo(File(ipaRoot, "library.json.corrupt")) }
        }
    }

    /** Publishes the state, then persists it atomically (tmp + rename). */
    @Synchronized
    private fun saveLibrary(apps: List<IpaApp>) {
        _apps.value = apps
        persistLibrary(apps)
    }

    private fun persistLibrary(apps: List<IpaApp>) {
        try {
            val array = JSONArray()
            for (app in apps) {
                array.put(JSONObject().apply {
                    put("id", app.id)
                    put("displayName", app.displayName)
                    put("bundleId", app.bundleId)
                    put("originalBundleId", app.originalBundleId)
                    put("version", app.version)
                    put("buildNumber", app.buildNumber)
                    put("sizeMb", app.sizeMb.toDouble())
                    put("status", app.status.name)
                    put("isActive", app.isActive)
                    put("daysRemaining", app.daysRemaining ?: JSONObject.NULL)
                    put("hoursRemaining", app.hoursRemaining ?: JSONObject.NULL)
                    put("minIosVersion", app.minIosVersion)
                    put("iconAccentIndex", app.iconAccentIndex)
                    put("removeExtensions", app.removeExtensions)
                    put("removeDeviceLimit", app.removeDeviceLimit)
                    put("enableFileSharing", app.enableFileSharing)
                    put("forceDebugMode", app.forceDebugMode)
                    put("extraEntitlements", app.extraEntitlements)
                })
            }
            val document = JSONObject().put("version", LIBRARY_VERSION).put("apps", array)
            val tmp = File(ipaRoot, "library.json.tmp")
            tmp.writeText(document.toString())
            replaceFile(tmp, libraryFile())
        } catch (t: Throwable) {
            Log.e(TAG, "salvataggio libreria IPA fallito", t)
        }
    }

    /**
     * Copies the picked image into a standard PNG (max [MAX_ICON_SIDE] px)
     * for the IPA icon replacement. The picker grants only transient access,
     * so the bytes are materialised here.
     */
    private fun prepareIcon(uri: Uri, out: File): Boolean {
        return try {
            val raw = appContext.contentResolver.openInputStream(uri)
                ?.use { it.readBytes() }
                ?: return false
            if (raw.isEmpty() || raw.size > MAX_ICON_INPUT_BYTES) return false
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false

            var sample = 1
            while (max(bounds.outWidth, bounds.outHeight) / sample > MAX_ICON_SIDE * 2) {
                sample *= 2
            }
            val decoded = BitmapFactory.decodeByteArray(
                raw,
                0,
                raw.size,
                BitmapFactory.Options().apply { inSampleSize = sample }
            ) ?: return false
            val scale = min(
                1f,
                MAX_ICON_SIDE.toFloat() / max(decoded.width, decoded.height).toFloat()
            )
            val scaled = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    decoded,
                    (decoded.width * scale).roundToInt().coerceAtLeast(1),
                    (decoded.height * scale).roundToInt().coerceAtLeast(1),
                    true
                )
            } else {
                decoded
            }
            FileOutputStream(out).use { scaled.compress(Bitmap.CompressFormat.PNG, 100, it) }
            if (scaled !== decoded) scaled.recycle()
            decoded.recycle()
            out.length() > 0
        } catch (t: Throwable) {
            Log.w(TAG, "preparazione icona fallita", t)
            out.delete()
            false
        }
    }

    /** Atomic-ish replace used for the IPA library files. */
    private fun replaceFile(source: File, target: File) {
        if (source.renameTo(target)) return
        target.delete()
        if (!source.renameTo(target)) {
            source.delete()
            throw java.io.IOException("rename into ${target.name} failed")
        }
    }

    private fun bytesToMb(bytes: Long): Float =
        ((bytes / (1024.0 * 1024.0)) * 10.0).roundToInt() / 10f

    private fun isValidBundleId(value: String): Boolean {
        if (value.isEmpty() || value.length > 200) return false
        if (value.startsWith(".") || value.endsWith(".") || value.contains("..")) return false
        return value.all { c ->
            c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '.' || c == '-'
        }
    }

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
        val email = activeAccountEmail()
        val blob = loadActiveSessionBlob() ?: return // no saved session

        _isRestoringSession.value = true
        try {
            // M12: restore from the account namespace; the legacy single
            // layout still works until migrated on success.
            val storageDir = email?.let { accountAppleDir(it) } ?: appleDir
            val info = appleRestoreSession(blob, _anisetteUrl.value, storageDir.path)
            _account.value = info.toAppleAccount(isSignedIn = true)
            if (email == null) {
                // Legacy blob: adopt it into the registry and move the
                // loose legacy state files into the account namespace.
                registerAccount(info.email, activate = true)
                migrateLegacyState(info.email)
            }
            publishAccounts()
            Log.i(TAG, "sessione Apple ripristinata")
        } catch (e: SidekickException) {
            // Honest failure: stay signed out, keep the blob.
            Log.w(TAG, "ripristino sessione Apple fallito (blob conservato): ${e.userMessage()}")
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
            return@withContext failure(str(R.string.core_err_email_password_required))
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
            // M12: login writes into the per-account namespace.
            val accountDir = accountAppleDir(email)
            val info = appleLogin(email, password, _anisetteUrl.value, accountDir.path, bridge)
            val account = info.toAppleAccount(isSignedIn = true)
            try {
                SessionVault(accountSessionFile(info.email)).save(info.sessionBlob)
            } catch (t: Throwable) {
                // Login succeeded but the blob could not be persisted: the
                // next start asks for the password again. Never fail the
                // login for this.
                Log.e(TAG, "salvataggio sessione cifrata fallito", t)
            }
            registerAccount(info.email, activate = true)
            _account.value = account
            publishAccounts()
            Log.i(TAG, "login Apple riuscito")
            Result.success(account)
        } catch (e: SidekickException) {
            // No credentials in the log: the Rust side classifies only.
            Log.w(TAG, "login Apple fallito: ${e.userMessage()}")
            failure(e.userMessage())
        } catch (e: InternalException) {
            Log.e(TAG, "panic del core durante il login", e)
            failure(str(R.string.core_err_internal_retry))
        }
    }

    // ---- M4 real actions: sign + install ----

    /** Maps the Rust progress enum onto the contract's stage enum. */
    private fun RustInstallStep.toStage(): InstallStage = when (this) {
        RustInstallStep.APPLE_LOGIN -> InstallStage.APPLE_LOGIN
        RustInstallStep.CERTIFICATE -> InstallStage.CERTIFICATE
        RustInstallStep.APP_ID -> InstallStage.APP_ID
        RustInstallStep.PROVISIONING -> InstallStage.PROVISIONING
        RustInstallStep.SIGNING -> InstallStage.SIGNING
        RustInstallStep.UPLOAD -> InstallStage.UPLOAD
        RustInstallStep.INSTALLATION -> InstallStage.INSTALLATION
    }

    /** User-facing message shown while a stage is running (locale-aware). */
    private fun stageMessage(stage: InstallStage): String = str(
        when (stage) {
            InstallStage.APPLE_LOGIN -> R.string.stage_apple_login
            InstallStage.CERTIFICATE -> R.string.stage_certificate
            InstallStage.APP_ID -> R.string.stage_app_id
            InstallStage.PROVISIONING -> R.string.stage_provisioning
            InstallStage.SIGNING -> R.string.stage_signing
            InstallStage.UPLOAD -> R.string.stage_upload
            InstallStage.INSTALLATION -> R.string.stage_installation
        }
    )

    /** The IPA to sign/install: the edited archive when present, else the original. */
    private fun effectiveIpa(app: IpaApp): File? {
        val dir = appDir(app.id)
        return File(dir, "edited.ipa").takeIf { it.isFile }
            ?: File(dir, "original.ipa").takeIf { it.isFile }
    }

    /** Post-install bookkeeping: library status + installed cache + quota. */
    private fun markInstalled(appId: String, deviceId: String) {
        _apps.value = _apps.value.map {
            if (it.id == appId) {
                it.copy(status = AppStatus.INSTALLED, daysRemaining = 7, hoursRemaining = 168)
            } else it
        }
        // M11: record the bundle as installed on the target device.
        val udid = udidFor(deviceId)
        val bundleId = _apps.value.firstOrNull { it.id == appId }?.bundleId
        if (udid.isNotEmpty() && !bundleId.isNullOrEmpty()) {
            installedCache.getOrPut(udid) { mutableSetOf() }.add(bundleId)
            publishInstalledBundles()
            persistInstalledBundles()
        }
        // M9: no optimistic counter bump. The quota now comes from
        // Apple's availableQuantity (Rust enrich), refreshed in the
        // background right after the install: only a NEW App ID created
        // on the portal actually consumes the weekly allowance.
        scope.launch { refreshAccountQuota() }
    }

    /**
     * M9: best-effort re-read of the Apple account info (session restore
     * path, no password) so the Account screen shows the real weekly App
     * ID quota after a mutation. Never throws, never retries.
     */
    private suspend fun refreshAccountQuota() {
        val blob = loadActiveSessionBlob() ?: return
        try {
            val email = activeAccountEmail()
            val storageDir = email?.let { accountAppleDir(it) } ?: appleDir
            val info = appleRestoreSession(blob, _anisetteUrl.value, storageDir.path)
            _account.value = info.toAppleAccount(isSignedIn = true)
            Log.i(TAG, "quota app-id aggiornata da Apple")
        } catch (t: Throwable) {
            Log.w(TAG, "refresh quota app-id fallito (best effort)", t)
        }
    }

    /**
     * The single sign+install pipeline, shared by [install] and the M5
     * automatic-refresh loop. Emits pre-check errors and then the Rust
     * progress steps until DONE or ERROR.
     */
    private fun installFlow(appId: String, deviceId: String): Flow<InstallStep> = channelFlow {
        val app = _apps.value.find { it.id == appId }
        val handle = findEntry(deviceId)?.handle
        val account = _account.value

        suspend fun fail(stage: InstallStage, message: String, logLine: String) {
            send(InstallStep(stage, StepState.ERROR, message, logLine))
        }

        if (app == null || handle == null) {
            fail(
                InstallStage.APPLE_LOGIN,
                str(R.string.core_err_device_app_invalid),
                "[ERR] riferimento appId=$appId deviceId=$deviceId non risolto"
            )
            return@channelFlow
        }
        if (account == null || !account.isSignedIn) {
            fail(
                InstallStage.APPLE_LOGIN,
                str(R.string.core_err_signin_required),
                "[ERR] nessuna sessione Apple attiva; impossibile firmare"
            )
            return@channelFlow
        }

        // Weekly App ID quota pre-check: isideload has no portal API to read
        // the quota, so the check is best-effort here; Apple rejects
        // over-quota registrations with an error that maps back to Italian.
        if (account.weeklyAppIdsUsed >= account.weeklyAppIdsMax) {
            fail(
                InstallStage.APP_ID,
                str(R.string.core_err_quota_reached, account.weeklyAppIdsUsed, account.weeklyAppIdsMax),
                "[ERR] quota app id ${account.weeklyAppIdsUsed}/${account.weeklyAppIdsMax}"
            )
            return@channelFlow
        }

        val ipaPath = effectiveIpa(app)
        if (ipaPath == null) {
            fail(
                InstallStage.APPLE_LOGIN,
                str(R.string.core_err_ipa_file_missing),
                "[ERR] IPA mancante per ${app.id}"
            )
            return@channelFlow
        }

        val sessionBlob = loadActiveSessionBlob()
        if (sessionBlob == null) {
            fail(
                InstallStage.APPLE_LOGIN,
                str(R.string.core_err_session_unavailable),
                "[ERR] session blob assente o illeggibile"
            )
            return@channelFlow
        }

        // Progress bridge: invoked synchronously on the FFI thread that runs
        // `installApp` (same Dispatchers.IO worker), so it MUST NEVER throw.
        var lastStage = InstallStage.APPLE_LOGIN
        val events = Channel<InstallStep>(Channel.UNLIMITED)
        val bridge = object : InstallProgressBridge {
            override fun onProgress(step: RustInstallStep, percent: Int) {
                try {
                    val newStage = step.toStage()
                    // M7: close the previous stage before announcing the new
                    // one — otherwise every started stage stays "running"
                    // forever in the stepper UI.
                    if (newStage != lastStage) {
                        events.trySend(
                            InstallStep(
                                stage = lastStage,
                                state = StepState.DONE,
                                message = str(R.string.core_step_completed),
                                progress = 1f,
                                logLine = "[FFI] step ${lastStage.name} completato"
                            )
                        )
                    }
                    lastStage = newStage
                    events.trySend(
                        InstallStep(
                            stage = lastStage,
                            state = StepState.RUNNING,
                            message = stageMessage(lastStage),
                            progress = percent.coerceIn(0, 100) / 100f,
                            logLine = "[FFI] install step=${step.name} percent=$percent"
                        )
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "callback di progresso ignorata", t)
                }
            }
        }

        launch(Dispatchers.IO) {
            try {
                handle.installApp(
                    sessionBlob,
                    _anisetteUrl.value,
                    accountStorageDirForActive().path,
                    ipaPath.path,
                    app.extraEntitlements,
                    bridge,
                    vaultStore,
                    signingIdentityOrNull()
                )
                markInstalled(app.id, deviceId)
                // M7: close the last reported stage before the final
                // INSTALLATION done (upload may finish without ever
                // announcing the installation checkpoint).
                if (lastStage != InstallStage.INSTALLATION) {
                    events.send(
                        InstallStep(
                            stage = lastStage,
                            state = StepState.DONE,
                            message = str(R.string.core_step_completed),
                            progress = 1f,
                            logLine = "[FFI] step ${lastStage.name} completato"
                        )
                    )
                }
                events.send(
                    InstallStep(
                        stage = InstallStage.INSTALLATION,
                        state = StepState.DONE,
                        message = str(R.string.core_install_completed),
                        progress = 1f,
                        logLine = "[FFI] install completato per ${app.bundleId}"
                    )
                )
            } catch (e: SidekickException) {
                Log.w(TAG, "install fallito: ${e.message}")
                events.send(
                    InstallStep(
                        stage = lastStage,
                        state = StepState.ERROR,
                        message = e.userMessage(),
                        logLine = "[ERR] install: ${e.message}"
                    )
                )
            } catch (e: InternalException) {
                Log.e(TAG, "panic del core durante l'installazione", e)
                events.send(
                    InstallStep(
                        stage = lastStage,
                        state = StepState.ERROR,
                        message = str(R.string.core_install_internal),
                        logLine = "[ERR] internal exception"
                    )
                )
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.e(TAG, "installazione inattesa", t)
                events.send(
                    InstallStep(
                        stage = lastStage,
                        state = StepState.ERROR,
                        message = str(R.string.core_install_unexpected),
                        logLine = "[ERR] ${t.javaClass.simpleName}"
                    )
                )
            } finally {
                events.close()
            }
        }
        // Drain the progress events until the blocking FFI call finishes.
        for (step in events) {
            send(step)
        }
    }

    override fun install(appId: String, deviceId: String): Flow<InstallStep> =
        installFlow(appId, deviceId)

    override suspend fun setAppActive(appId: String, active: Boolean): Result<Unit> =
        withContext(Dispatchers.IO) {
            val app = _apps.value.find { it.id == appId }
                ?: return@withContext failure(str(R.string.core_err_app_not_found))
            if (app.isActive == active) return@withContext Result.success(Unit)

            // Free accounts can keep at most 3 apps active. Until an account
            // is signed in the conservative (free) limit applies.
            val freeAccount = _account.value?.accountType != AccountType.DEVELOPER
            if (active && freeAccount && _apps.value.count { it.isActive } >= FREE_ACTIVE_APP_LIMIT) {
                return@withContext failure(str(R.string.core_err_free_app_limit, FREE_ACTIVE_APP_LIMIT))
            }

            val updated = app.copy(isActive = active)
            saveLibrary(_apps.value.map { if (it.id == appId) updated else it })
            Result.success(Unit)
        }

    /**
     * M5 automatic refresh: re-signs and reinstalls the active apps that are
     * within the expiry window on every reachable device with auto-refresh
     * enabled, emitting one STARTED/SUCCESS-or-FAILED event per (device,
     * app) pair and recording every attempt in [renewalHistory].
     *
     * Candidate apps: active ones whose certificate is within
     * [REFRESH_EXPIRY_THRESHOLD_DAYS] days. The core has no live countdown,
     * so installed apps carry the full 7-day window and all qualify — an
     * honest "refresh everything active" behaviour.
     *
     * Candidate devices: tracked entries with a live session, paired and
     * auto-refresh enabled; when the background settings say wifiOnly, only
     * Wi-Fi devices are refreshed. Offline Wi-Fi placeholders (no handle)
     * are skipped; the caller sees nothing for them.
     */
    override fun refreshAll(): Flow<RefreshEvent> = flow {
        val account = _account.value
        if (account == null || !account.isSignedIn) {
            emit(
                RefreshEvent(
                    deviceId = "none",
                    deviceName = str(R.string.core_system),
                    appName = str(R.string.core_auto_renew),
                    status = RefreshStatus.FAILED,
                    message = str(R.string.core_renew_signin_required),
                    timestamp = nowText(),
                )
            )
            return@flow
        }
        val wifiOnly = refreshSettingsStore?.settings?.value?.wifiOnly ?: false
        val targets = entries.values.filter { e ->
            e.handle != null && e.snapshot.isPaired && e.snapshot.autoRefreshEnabled &&
                (!wifiOnly || e.snapshot.connectionType == ConnectionType.WIFI)
        }
        val apps = _apps.value.filter {
            it.isActive &&
                (it.daysRemaining == null || it.daysRemaining <= REFRESH_EXPIRY_THRESHOLD_DAYS)
        }
        if (targets.isEmpty() || apps.isEmpty()) {
            emit(
                RefreshEvent(
                    deviceId = "none",
                    deviceName = str(R.string.core_system),
                    appName = str(R.string.core_auto_renew),
                    status = RefreshStatus.FAILED,
                    message = str(R.string.core_renew_no_targets),
                    timestamp = nowText(),
                )
            )
            return@flow
        }
        for (entry in targets) {
            val device = entry.snapshot
            for (app in apps) {
                emit(
                    RefreshEvent(
                        deviceId = device.id,
                        deviceName = device.name,
                        appName = app.displayName,
                        status = RefreshStatus.STARTED,
                        message = str(R.string.core_renew_started, device.name, device.lastAddress),
                        timestamp = nowText(),
                    )
                )
                var done = false
                var lastError: String? = null
                try {
                    installFlow(app.id, device.id).collect { step ->
                        when {
                            step.state == StepState.DONE -> done = true
                            step.state == StepState.ERROR -> lastError = step.message
                        }
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    Log.w(TAG, "rinnovo di ${app.id} su ${device.name} fallito", t)
                    lastError = str(R.string.core_renew_unexpected)
                }
                val ok = done && lastError == null
                val detail = when {
                    ok -> str(R.string.core_renew_success)
                    else -> lastError ?: str(R.string.core_renew_not_completed)
                }
                appendRenewal(device.name, app.displayName, success = ok, detail)
                emit(
                    RefreshEvent(
                        deviceId = device.id,
                        deviceName = device.name,
                        appName = app.displayName,
                        status = if (ok) RefreshStatus.SUCCESS else RefreshStatus.FAILED,
                        message = detail,
                        timestamp = nowText(),
                    )
                )
            }
        }
    }

    /** Clock text for refresh events and history entries. */
    private fun nowText(): String =
        java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date())

    /** Records one refresh attempt (most recent first, capped). */
    private fun appendRenewal(
        deviceName: String,
        appName: String,
        success: Boolean,
        detail: String,
    ) {
        _renewalHistory.update { hist ->
            (
                listOf(
                    RenewalHistoryItem(
                        id = "ren-${UUID.randomUUID().toString().take(8)}",
                        deviceName = deviceName,
                        appName = appName,
                        timestamp = nowText(),
                        success = success,
                        detail = detail,
                    )
                ) + hist
                ).take(RENEWAL_HISTORY_LIMIT)
        }
    }

    override suspend fun scanWirelessDevices(): List<Device> =
        withContext(Dispatchers.IO) {
            val nsd = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
            if (nsd == null) {
                Log.w(TAG, "NSD: servizio non disponibile su questo dispositivo")
                return@withContext emptyList()
            }
            val services = discoverNsd(nsd, NSD_MOBDEV2_SERVICE_TYPE, NSD_SCAN_WINDOW_MS)
            if (services.isEmpty()) {
                Log.i(TAG, "NSD: nessun servizio $NSD_MOBDEV2_SERVICE_TYPE trovato")
                return@withContext emptyList()
            }
            Log.i(TAG, "NSD: ${services.size} servizi $NSD_MOBDEV2_SERVICE_TYPE trovati, verifica in corso")
            coroutineScope {
                services.map { svc ->
                    async {
                        val resolved = resolveNsd(nsd, svc) ?: return@async null
                        val ip = resolved.host?.hostAddress ?: return@async null
                        if (resolved.port != WIRELESS_LOCKDOWN_PORT) {
                            Log.i(
                                TAG,
                                "NSD: $ip annuncia la porta ${resolved.port} " +
                                    "(la lockdown usa $WIRELESS_LOCKDOWN_PORT)"
                            )
                        }
                        if (!tcpReachable(ip, WIRELESS_LOCKDOWN_PORT, TCP_PRECHECK_TIMEOUT_MS)) {
                            Log.i(TAG, "NSD: $ip non raggiungibile sulla porta lockdown, salto")
                            return@async null
                        }
                        val handle = try {
                            openDeviceTcpWithRetry(ip, pairingDir.path)
                        } catch (t: Throwable) {
                            Log.w(TAG, "NSD: apertura lockdown TCP fallita per $ip", t)
                            return@async null
                        }
                        try {
                            trackWireless(ip, handle, handle.getDeviceInfo())
                        } catch (t: Throwable) {
                            try {
                                handle.shutdown()
                            } catch (_: Throwable) {}
                            Log.w(TAG, "NSD: lettura info fallita per $ip", t)
                            null
                        }
                    }
                }.awaitAll().filterNotNull().distinctBy { it.udid.ifEmpty { it.id } }
            }
        }

    override suspend fun testAnisette(url: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (url.isBlank()) {
                return@withContext failure(str(R.string.core_err_anisette_url_required))
            }
            try {
                appleTestAnisette(normalizeAnisetteUrl(url))
                Result.success(Unit)
            } catch (e: SidekickException) {
                Log.w(TAG, "test anisette fallito: ${e.userMessage()}")
                failure(e.userMessage())
            } catch (e: InternalException) {
                Log.e(TAG, "panic del core durante testAnisette", e)
                failure(str(R.string.core_err_internal_retry))
            }
        }

    override suspend fun setDeviceAutoRefresh(deviceId: String, enabled: Boolean): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (deviceId.isBlank()) {
                return@withContext failure(str(R.string.core_err_device_not_specified))
            }
            // Persist first: the flag must survive even if the device is not
            // currently tracked (it applies when the device shows up again).
            devicePrefs[deviceId] = enabled
            persistDevicePrefs()
            val entry = findEntry(deviceId)
            if (entry != null) {
                entry.snapshot = entry.snapshot.copy(autoRefreshEnabled = enabled)
                publish()
            }
            Log.i(TAG, "auto-refresh dispositivo $deviceId: $enabled")
            Result.success(Unit)
        }

    override suspend fun addManualWirelessDevice(name: String, ipAddress: String): Result<Device> =
        withContext(Dispatchers.IO) {
            val ip = ipAddress.trim()
            if (!looksLikeIp(ip)) {
                return@withContext failure(str(R.string.core_err_invalid_ip))
            }
            if (!tcpReachable(ip, WIRELESS_LOCKDOWN_PORT, TCP_PRECHECK_TIMEOUT_MS)) {
                return@withContext failure(str(R.string.core_err_device_unreachable, ip, WIRELESS_LOCKDOWN_PORT))
            }
            var handle: DeviceHandle? = null
            fun abandon() {
                try {
                    handle?.shutdown()
                } catch (_: Throwable) {}
            }
            try {
                val opened = openDeviceTcpWithRetry(ip, pairingDir.path)
                handle = opened
                val device = trackWireless(ip, opened, opened.getDeviceInfo(), nameHint = name.trim())
                Result.success(device)
            } catch (e: SidekickException) {
                Log.w(TAG, "aggiunta manuale Wi-Fi fallita per $ip: ${e.userMessage()}")
                abandon()
                failure(e.userMessage())
            } catch (e: InternalException) {
                Log.e(TAG, "panic del core durante addManualWirelessDevice", e)
                abandon()
                failure(str(R.string.core_err_internal_retry))
            } catch (t: Throwable) {
                Log.w(TAG, "aggiunta manuale Wi-Fi fallita per $ip", t)
                abandon()
                failure(str(R.string.core_err_wifi_connect))
            }
        }

    override suspend fun signOnlyApp(appId: String): Result<IpaApp> =
        withContext(Dispatchers.IO) {
            val app = _apps.value.find { it.id == appId }
                ?: return@withContext failure(str(R.string.core_err_app_not_found))
            if (_account.value == null) {
                return@withContext failure(str(R.string.core_err_signin_required))
            }
            // The MediaStore export needs API 29+; fail before spending time
            // signing rather than after.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                return@withContext failure(str(R.string.core_err_downloads_api))
            }

            val sessionBlob = loadActiveSessionBlob()
                ?: return@withContext failure(str(R.string.core_err_session_unavailable))

            val ipaPath = effectiveIpa(app)
                ?: return@withContext failure(str(R.string.core_err_ipa_file_missing))

            // Sign-only has no UI progress channel: technical log only.
            val bridge = object : InstallProgressBridge {
                override fun onProgress(step: RustInstallStep, percent: Int) {
                    Log.i(TAG, "sign-only step=${step.name} percent=$percent")
                }
            }

            val signedDirPath = try {
                rustSignOnlyApp(
                    sessionBlob,
                    _anisetteUrl.value,
                    accountStorageDirForActive().path,
                    ipaPath.path,
                    app.extraEntitlements,
                    bridge,
                    vaultStore,
                    signingIdentityOrNull()
                )
            } catch (e: SidekickException) {
                Log.w(TAG, "firma fallita: ${e.message}")
                return@withContext failure(e.userMessage())
            } catch (e: InternalException) {
                Log.e(TAG, "panic del core durante la firma", e)
                return@withContext failure(str(R.string.core_err_sign_internal))
            } catch (t: Throwable) {
                Log.e(TAG, "firma inattesa", t)
                return@withContext failure(str(R.string.core_err_sign_unexpected))
            }

            // The signed .app (and its extraction dir) live next to the IPA
            // inside the sandbox; Kotlin owns them from here (zip + export,
            // then delete).
            val signedDir = File(signedDirPath)
            try {
                val exportDir = File(appContext.cacheDir, "exports").apply { mkdirs() }
                val safeName = app.displayName.ifBlank { app.id }
                    .replace(Regex("[^A-Za-z0-9._-]"), "_")
                val exportFile = File(exportDir, "$safeName.ipa")
                zipSignedApp(signedDir, exportFile)
                exportIpaToDownloads(exportFile)
                exportFile.delete()
            } catch (t: Throwable) {
                Log.e(TAG, "export in Downloads fallito", t)
                return@withContext failure(str(R.string.core_err_export_failed))
            } finally {
                val workDir = signedDir.parentFile
                if (workDir != null &&
                    workDir.absolutePath.startsWith(appDir(app.id).absolutePath)
                ) {
                    workDir.deleteRecursively()
                } else {
                    signedDir.deleteRecursively()
                }
            }

            var signedApp: IpaApp? = null
            _apps.value = _apps.value.map {
                if (it.id == appId) {
                    it.copy(status = AppStatus.SIGNED, daysRemaining = 7, hoursRemaining = 168)
                        .also { updated -> signedApp = updated }
                } else it
            }
            signedApp?.let { Result.success(it) }
                ?: failure(str(R.string.core_err_app_not_found))
        }

    /**
     * Zips the signed `.app` directory into a standard installable layout
     * (`Payload/<AppName>.app/...`) written to [target].
     */
    private fun zipSignedApp(signedDir: File, target: File) {
        if (!signedDir.isDirectory) {
            throw IllegalStateException(str(R.string.core_err_package_missing, signedDir.path))
        }
        val prefix = "Payload/${signedDir.name}/"
        var entries = 0
        ZipOutputStream(BufferedOutputStream(FileOutputStream(target))).use { zip ->
            signedDir.walkTopDown().filter { it.isFile }.forEach { file ->
                val relative = file.relativeTo(signedDir).invariantSeparatorsPath
                zip.putNextEntry(ZipEntry(prefix + relative))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
                entries++
            }
        }
        if (entries == 0) {
            target.delete()
            throw IllegalStateException(str(R.string.core_err_empty_package))
        }
    }

    /** Copies [ipaFile] into the public Downloads folder via MediaStore. */
    private fun exportIpaToDownloads(ipaFile: File) {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, ipaFile.name)
            put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = appContext.contentResolver.insert(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
        ) ?: throw IllegalStateException(str(R.string.core_err_mediastore_denied))
        appContext.contentResolver.openOutputStream(uri)?.use { out ->
            ipaFile.inputStream().use { it.copyTo(out) }
        } ?: run {
            appContext.contentResolver.delete(uri, null, null)
            throw IllegalStateException(str(R.string.core_err_downloads_write))
        }
        Log.i(TAG, "IPA esportato in Downloads: ${ipaFile.name}")
    }

    override suspend fun deleteApp(appId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val app = _apps.value.find { it.id == appId }
            ?: return@withContext failure(str(R.string.core_err_app_not_found))
        val dir = appDir(app.id)
        if (dir.canonicalFile.parentFile != ipaRoot.canonicalFile) {
            return@withContext failure(str(R.string.core_err_invalid_app_path))
        }
        if (!dir.deleteRecursively()) {
            Log.w(TAG, "cartella IPA non rimossa completamente: ${app.id}")
        }
        saveLibrary(_apps.value.filterNot { it.id == appId })
        Result.success(Unit)
    }

    override suspend fun resetAppToOriginal(appId: String): Result<IpaApp> =
        withContext(Dispatchers.IO) {
            val current = _apps.value.find { it.id == appId }
                ?: return@withContext failure(str(R.string.core_err_app_not_found))
            val dir = appDir(appId)
            val original = File(dir, "original.ipa")
            if (!original.isFile) {
                return@withContext failure(str(R.string.core_err_original_ipa_missing))
            }
            try {
                // Read the pristine metadata first: if this fails, the edited
                // build and the user icon stay untouched.
                val info = ipaParse(original.path)
                File(dir, "edited.ipa").delete()
                File(dir, "custom_icon.png").delete()
                val iconFile = File(dir, "icon.png")
                if (info.iconPng.isNotEmpty()) {
                    iconFile.writeBytes(info.iconPng)
                } else {
                    iconFile.delete()
                }
                val restored = current.copy(
                    displayName = info.displayName,
                    bundleId = info.bundleId,
                    version = info.version,
                    buildNumber = info.buildNumber,
                    sizeMb = bytesToMb(info.sizeBytes.toLong()),
                    minIosVersion = info.minIosVersion,
                    iconUri = iconFile.takeIf { it.isFile }?.let { Uri.fromFile(it) },
                    removeExtensions = true,
                    removeDeviceLimit = false,
                    enableFileSharing = false,
                    forceDebugMode = false,
                    extraEntitlements = ""
                )
                saveLibrary(_apps.value.map { if (it.id == appId) restored else it })
                Log.i(TAG, "IPA ripristinata all'originale: ${restored.bundleId}")
                Result.success(restored)
            } catch (e: SidekickException) {
                Log.w(TAG, "ripristino IPA fallito: ${e.userMessage()}")
                failure(str(R.string.core_err_reread_original_ipa))
            } catch (e: InternalException) {
                Log.e(TAG, "panic del core durante il ripristino IPA", e)
                failure(str(R.string.core_err_internal_retry))
            } catch (t: Throwable) {
                Log.e(TAG, "ripristino IPA fallito", t)
                failure(str(R.string.core_err_restore_original_ipa))
            }
        }

    override suspend fun logout(): Result<Unit> = withContext(Dispatchers.IO) {
        // Kotlin owns the session blob + UI state; Rust clears the local
        // anisette state (best-effort: a cleanup failure never blocks the
        // logout, the state files are inert without the session).
        // M12: logout removes only the ACTIVE account's data; other
        // accounts keep their namespaced state untouched.
        val email = activeAccountEmail()
        try {
            if (email != null) {
                SessionVault(accountSessionFile(email)).clear()
                removeAccount(email)
            } else {
                sessionVault.clear()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "cancellazione sessione salvata fallita", t)
        }
        try {
            val dir = email?.let { accountAppleDir(it) } ?: appleDir
            appleLogout(dir.path)
        } catch (t: Throwable) {
            Log.w(TAG, "pulizia stato anisette fallita", t)
        }
        _account.value = null
        publishAccounts()
        Log.i(TAG, "logout Apple completato")
        Result.success(Unit)
    }

    override suspend fun setAnisetteUrl(url: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val trimmed = normalizeAnisetteUrl(url)
            if (trimmed.isEmpty()) {
                return@withContext failure(str(R.string.core_err_anisette_url_empty))
            }
            prefs.edit().putString(KEY_ANISETTE_URL, trimmed).apply()
            _anisetteUrl.value = trimmed
            Result.success(Unit)
        }

    /**
     * M6.1: sets the Rust logcat verbosity (INFO/DEBUG/VERBOSE) and persists
     * it; applied again at the next startup by the bootstrap.
     */
    override suspend fun setLogLevel(level: LogLevel): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                rustSetLogLevel(level.toRustLevelValue())
                prefs.edit().putInt(KEY_LOG_LEVEL, level.ordinal).apply()
                _logLevel.value = level
                Log.i(TAG, "livello di log: $level")
                Result.success(Unit)
            } catch (t: Throwable) {
                Log.w(TAG, "impostazione livello di log fallita", t)
                failure(str(R.string.core_err_set_log_level))
            }
        }

    /** Contract log level -> Rust `log::LevelFilter` value (see UDL docs). */
    private fun LogLevel.toRustLevelValue(): UByte = when (this) {
        LogLevel.INFO -> 3u
        LogLevel.DEBUG -> 4u
        LogLevel.VERBOSE -> 5u
    }

    override suspend fun regenerateCertificate(): Result<Unit> = notImplemented()

    override suspend fun clearCache(): Result<Int> = notImplemented()

    private companion object {
        // M13: app-store HTTP limits.
        const val STORE_CONNECT_TIMEOUT_MS = 15_000
        const val STORE_READ_TIMEOUT_MS = 60_000
        const val MAX_STORE_DOWNLOAD_BYTES = 512L * 1024 * 1024

        const val TAG = "SideKickCore"
        const val KEY_ANISETTE_URL = "anisette_url"
        const val KEY_LOG_LEVEL = "log_level"

        /** Bonjour type iOS advertises for Wi-Fi lockdown (lockdown port 62078). */
        const val NSD_MOBDEV2_SERVICE_TYPE = "_apple-mobdev2._tcp."

        /** Lockdown TCP port (mirrors the Rust LOCKDOWN_PORT constant). */
        const val WIRELESS_LOCKDOWN_PORT = 62078

        /** M6.3: first retry delay for Wi-Fi lockdown TCP opens. */
        const val TCP_RETRY_BASE_DELAY_MS = 400L

        /** How long NSD discovery collects services before verification. */
        const val NSD_SCAN_WINDOW_MS = 5_000L

        /** Per-service NSD resolve timeout. */
        const val NSD_RESOLVE_TIMEOUT_MS = 4_000L

        /** TCP probe timeout before opening the full FFI session. */
        const val TCP_PRECHECK_TIMEOUT_MS = 2_500

        /** Schema version of device_prefs.json. */
        const val DEVICE_PREFS_VERSION = 1

        /** Schema version of installed_bundles.json (M11). */
        const val INSTALLED_BUNDLES_VERSION = 1

        /** Schema version of accounts.json (M12). */
        const val ACCOUNTS_REGISTRY_VERSION = 1

        /** Schema version of imported_certs.json (M12c). */
        const val IMPORTED_CERTS_VERSION = 1

        /** Schema version of wireless_devices.json. */
        const val WIRELESS_REGISTRY_VERSION = 1

        /** Certificate window (days) inside which refreshAll renews an app. */
        const val REFRESH_EXPIRY_THRESHOLD_DAYS = 7

        /** Cap for the in-memory renewal history exposed to the UI. */
        const val RENEWAL_HISTORY_LIMIT = 50

        /** SPEC free-account limit: at most 3 active apps. */
        const val FREE_ACTIVE_APP_LIMIT = 3

        /** The UI has four gradient palettes for icon-less apps. */
        const val ACCENT_COUNT = 4

        /** Persisted library schema version. */
        const val LIBRARY_VERSION = 1

        const val COPY_BUFFER_BYTES = 1024 * 1024

        /** Icons larger than this are downscaled before being embedded. */
        const val MAX_ICON_SIDE = 1024

        /** Refuse absurdly large picker streams instead of buffering them. */
        const val MAX_ICON_INPUT_BYTES = 32 * 1024 * 1024

        /**
         * SPEC default. `https://ani.sidestore.io` can no longer complete
         * anisette provisioning (Apple-side 401, 2026-12-08); iloader's
         * server provisions successfully (verified on host and on device).
         */
        const val DEFAULT_ANISETTE_URL = "https://ani.iloader.app"

        /** Old default, migrated on load; kept only to recognise it. */
        const val LEGACY_DEFAULT_ANISETTE_URL = "https://ani.sidestore.io"
    }

    /**
     * M10 i18n: maps Rust error variants to user-facing messages, resolved
     * from string resources so they follow the system locale (payload-free
     * by design: the raw Rust message never reaches the user).
     */
    private fun SidekickException.userMessage(): String = appContext.getString(
        when (this) {
            is SidekickException.UsbException -> R.string.core_err_usb
            is SidekickException.LockdownException -> R.string.core_err_lockdown
            is SidekickException.NotPaired -> R.string.core_err_not_paired
            is SidekickException.TrustPending -> R.string.core_err_trust_pending
            is SidekickException.TrustDenied -> R.string.core_err_trust_denied
            is SidekickException.PasswordProtected -> R.string.core_err_passcode_locked
            is SidekickException.Timeout -> R.string.core_err_timeout
            is SidekickException.Unsupported -> R.string.core_err_unsupported
            is SidekickException.AuthException -> R.string.core_err_auth
            is SidekickException.NetworkException -> R.string.core_err_network_apple
            is SidekickException.NotSignedIn -> R.string.core_err_not_signed_in
            is SidekickException.AnisetteException -> R.string.core_err_anisette_unreachable
            is SidekickException.IpaException -> R.string.core_err_ipa_invalid
            is SidekickException.IpaIconUnsupported -> R.string.core_err_ipa_icon_unsupported
            is SidekickException.InvalidArgument -> R.string.core_err_invalid_argument
            is SidekickException.Internal -> R.string.core_err_internal
        }
    )
}

/**
 * Normalizes a user-entered anisette base URL: trims whitespace and every
 * trailing slash. The provider appends `/v3/...` to the base, so a trailing
 * slash produced a double slash on device (`https://ani.sidestore.io//v3/...`)
 * and the request failed. Rust normalizes too (defense in depth).
 */
private fun normalizeAnisetteUrl(raw: String): String = raw.trim().trimEnd('/')
