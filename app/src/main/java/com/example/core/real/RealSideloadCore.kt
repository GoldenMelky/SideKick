package com.example.core.real

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.util.Log
import com.example.core.AccountType
import com.example.core.AppleAccount
import com.example.core.AppStatus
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
import com.example.core.real.uniffi.IpaEditSpec
import com.example.core.real.uniffi.SidekickException
import com.example.core.real.uniffi.TwoFactorBridge
import com.example.core.real.uniffi.appleLogin
import com.example.core.real.uniffi.appleLogout
import com.example.core.real.uniffi.appleRestoreSession
import com.example.core.real.uniffi.appleTestAnisette
import com.example.core.real.uniffi.coreVersion
import com.example.core.real.uniffi.ipaEdit
import com.example.core.real.uniffi.ipaParse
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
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

    /**
     * IPA library: one directory per app (`original.ipa`, optional
     * `edited.ipa`, `icon.png`, optional `custom_icon.png`) plus
     * `library.json` with the contract metadata.
     */
    private val ipaRoot: File =
        File(appContext.filesDir, "ipas").apply { mkdirs() }

    /** The Apple session blob, encrypted at rest (Keystore AES-GCM). */
    private val sessionVault = SessionVault(appContext)

    /** Anisette URL persistence (the Rust core receives it per call). */
    private val prefs = appContext.getSharedPreferences("sidekick", Context.MODE_PRIVATE)

    // ---- observable state ----

    private val _devices = MutableStateFlow<List<Device>>(emptyList())
    override val devices: Flow<List<Device>> = _devices.asStateFlow()

    private val _apps = MutableStateFlow<List<IpaApp>>(emptyList())
    override val apps: StateFlow<List<IpaApp>> = _apps.asStateFlow()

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
            loadLibrary()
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

    // ---- M3 real actions: IPA library ----

    override suspend fun importIpa(uri: Uri): Result<IpaApp> = withContext(Dispatchers.IO) {
        val id = "app-" + UUID.randomUUID().toString().replace("-", "").take(8)
        val dir = appDir(id)
        if (!dir.exists() && !dir.mkdirs()) {
            return@withContext failure("Impossibile creare lo spazio per l'IPA.")
        }
        val original = File(dir, "original.ipa")
        val staged = File(dir, "original.ipa.tmp")
        try {
            // Copy the picked document into app-private storage: the content
            // URI permission is transient and must not be needed later.
            val input = appContext.contentResolver.openInputStream(uri)
                ?: run {
                    dir.deleteRecursively()
                    return@withContext failure("Impossibile leggere il file IPA selezionato.")
                }
            input.use { source ->
                staged.outputStream().use { target ->
                    source.copyTo(target, COPY_BUFFER_BYTES)
                }
            }
            if (staged.length() == 0L) {
                dir.deleteRecursively()
                return@withContext failure("Il file IPA selezionato è vuoto.")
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
            Log.w(TAG, "import IPA fallito: ${e.italianMessage()}")
            failure(
                if (e is SidekickException.IpaException) {
                    "Il file selezionato non è un IPA valido."
                } else {
                    e.italianMessage()
                }
            )
        } catch (e: InternalException) {
            dir.deleteRecursively()
            Log.e(TAG, "panic del core durante l'importazione IPA", e)
            failure("Errore interno del core. Riprova.")
        } catch (t: Throwable) {
            dir.deleteRecursively()
            Log.e(TAG, "importazione IPA fallita", t)
            failure("Impossibile importare il file IPA.")
        }
    }

    override suspend fun editIpa(id: String, edits: IpaEdits): Result<IpaApp> =
        withContext(Dispatchers.IO) {
            val current = _apps.value.find { it.id == id }
                ?: return@withContext failure("App non trovata nella libreria.")
            val dir = appDir(id)
            val original = File(dir, "original.ipa")
            if (!original.isFile) {
                return@withContext failure(
                    "File IPA originale mancante: rimuovi l'app e reimportala."
                )
            }

            val displayName = edits.displayName.trim()
            if (displayName.isEmpty()) {
                return@withContext failure("Il nome visualizzato non può essere vuoto.")
            }
            if (!edits.autoGenerateBundleId && !isValidBundleId(edits.bundleId.trim())) {
                return@withContext failure(
                    "Bundle ID non valido: usa lettere, numeri, punti e trattini (es. com.esempio.app)."
                )
            }
            val teamId = _account.value?.teamId.orEmpty()
            if (edits.autoGenerateBundleId && teamId.isBlank()) {
                return@withContext failure(
                    "Accedi con l'Apple ID per generare automaticamente il Bundle ID."
                )
            }

            val iconUri = edits.iconUri
            val iconTmp = File(dir, "custom_icon.png.tmp")
            if (iconUri != null && !prepareIcon(iconUri, iconTmp)) {
                iconTmp.delete()
                return@withContext failure(
                    "Immagine icona non valida: scegli un'immagine PNG o JPEG."
                )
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
                Log.w(TAG, "modifica IPA fallita: ${e.italianMessage()}")
                failure(
                    when (e) {
                        is SidekickException.IpaException ->
                            "Impossibile applicare le modifiche: controlla Bundle ID ed entitlement."
                        is SidekickException.IpaIconUnsupported -> e.italianMessage()
                        else -> e.italianMessage()
                    }
                )
            } catch (e: InternalException) {
                outputTmp.delete()
                iconTmp.delete()
                Log.e(TAG, "panic del core durante la modifica IPA", e)
                failure("Errore interno del core. Riprova.")
            } catch (t: Throwable) {
                outputTmp.delete()
                iconTmp.delete()
                Log.e(TAG, "modifica IPA fallita", t)
                failure("Impossibile applicare le modifiche all'IPA.")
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
        withContext(Dispatchers.IO) {
            val app = _apps.value.find { it.id == appId }
                ?: return@withContext failure("App non trovata nella libreria.")
            if (app.isActive == active) return@withContext Result.success(Unit)

            // Free accounts can keep at most 3 apps active. Until an account
            // is signed in the conservative (free) limit applies.
            val freeAccount = _account.value?.accountType != AccountType.DEVELOPER
            if (active && freeAccount && _apps.value.count { it.isActive } >= FREE_ACTIVE_APP_LIMIT) {
                return@withContext failure(
                    "Con un account gratuito puoi tenere attive al massimo " +
                        "$FREE_ACTIVE_APP_LIMIT app. Disattivane una per continuare."
                )
            }

            val updated = app.copy(isActive = active)
            saveLibrary(_apps.value.map { if (it.id == appId) updated else it })
            Result.success(Unit)
        }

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

    override suspend fun deleteApp(appId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val app = _apps.value.find { it.id == appId }
            ?: return@withContext failure("App non trovata nella libreria.")
        val dir = appDir(app.id)
        if (dir.canonicalFile.parentFile != ipaRoot.canonicalFile) {
            return@withContext failure("Percorso dell'app non valido.")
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
                ?: return@withContext failure("App non trovata nella libreria.")
            val dir = appDir(appId)
            val original = File(dir, "original.ipa")
            if (!original.isFile) {
                return@withContext failure(
                    "File IPA originale mancante: rimuovi l'app e reimportala."
                )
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
                Log.w(TAG, "ripristino IPA fallito: ${e.italianMessage()}")
                failure("Impossibile rileggere l'IPA originale.")
            } catch (e: InternalException) {
                Log.e(TAG, "panic del core durante il ripristino IPA", e)
                failure("Errore interno del core. Riprova.")
            } catch (t: Throwable) {
                Log.e(TAG, "ripristino IPA fallito", t)
                failure("Impossibile ripristinare l'IPA originale.")
            }
        }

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
    is SidekickException.IpaException ->
        "Il file IPA non è valido o è danneggiato."
    is SidekickException.IpaIconUnsupported ->
        "L'icona di questa app è compilata in Assets.car: la sostituzione dell'icona non è supportata. Puoi salvare le altre modifiche senza cambiare icona."
    is SidekickException.Internal ->
        "Errore interno del core: consulta i log per i dettagli."
}