package com.example.core

import android.net.Uri
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import java.util.UUID
import kotlin.random.Random

class FakeSideloadCore : SideloadCore, SimulationControls {

    private val random = Random(System.currentTimeMillis())

    private val initialDevices = listOf(
        Device(
            id = "dev-ipad-usb",
            name = "iPad Air di Marco",
            model = "iPad Air (M2) • iPad14,8",
            iosVersion = "iPadOS 18.2",
            udid = "00008112-001E28A40E8A401E",
            totalStorageGb = 256f,
            usedStorageGb = 148.4f,
            connectionType = ConnectionType.USB,
            isConnected = true,
            isPaired = true,
            usbPermissionGranted = true,
            developerModeEnabled = false,
            isOnline = true,
            lastSeenText = "Connesso ora",
            lastAddress = "USB-C OTG • 480 Mbps",
            autoRefreshEnabled = true,
            ecid = "0x001E28A40E8A401E",
            serialNumber = "DLX94K2P18QM",
            architecture = "arm64e",
            batteryPercent = 87
        ),
        Device(
            id = "dev-iphone-wifi",
            name = "iPhone 15 Pro",
            model = "iPhone 15 Pro • iPhone16,1",
            iosVersion = "iOS 18.1.1",
            udid = "00008130-000A591C2260001E",
            totalStorageGb = 256f,
            usedStorageGb = 191.2f,
            connectionType = ConnectionType.WIFI,
            isConnected = false,
            isPaired = true,
            usbPermissionGranted = true,
            developerModeEnabled = true,
            isOnline = true,
            lastSeenText = "3 min fa",
            lastAddress = "192.168.1.42:62078",
            autoRefreshEnabled = true,
            ecid = "0x000A591C2260001E",
            serialNumber = "F2L83Q9M71ZP",
            architecture = "arm64e",
            batteryPercent = 64
        ),
        Device(
            id = "dev-ipad-mini",
            name = "iPad Mini Studio",
            model = "iPad Mini (6ª gen) • iPad14,1",
            iosVersion = "iPadOS 17.6.1",
            udid = "00008110-0014319E3682801E",
            totalStorageGb = 64f,
            usedStorageGb = 51.8f,
            connectionType = ConnectionType.WIFI,
            isConnected = false,
            isPaired = true,
            usbPermissionGranted = true,
            developerModeEnabled = true,
            isOnline = false,
            lastSeenText = "2 giorni fa",
            lastAddress = "192.168.1.88:62078",
            autoRefreshEnabled = false,
            ecid = "0x0014319E3682801E",
            serialNumber = "H4K21M8P90RT",
            architecture = "arm64e",
            batteryPercent = 41
        )
    )

    private val initialApps = listOf(
        IpaApp(
            id = "app-delta",
            displayName = "Delta Emulator",
            bundleId = "com.rileytestut.Delta.SK881",
            originalBundleId = "com.rileytestut.Delta",
            version = "1.6.1",
            buildNumber = "142",
            sizeMb = 48.4f,
            status = AppStatus.INSTALLED,
            isActive = true,
            daysRemaining = 6,
            hoursRemaining = 148,
            minIosVersion = "14.0",
            iconAccentIndex = 0,
            removeExtensions = true,
            enableFileSharing = true
        ),
        IpaApp(
            id = "app-uyou",
            displayName = "uYouPlus",
            bundleId = "com.google.ios.youtube.SK881",
            originalBundleId = "com.google.ios.youtube",
            version = "19.22.3",
            buildNumber = "19223",
            sizeMb = 142.8f,
            status = AppStatus.EXPIRING,
            isActive = true,
            daysRemaining = 2,
            hoursRemaining = 44,
            minIosVersion = "15.0",
            iconAccentIndex = 1,
            removeExtensions = true,
            removeDeviceLimit = true
        ),
        IpaApp(
            id = "app-utm",
            displayName = "UTM SE",
            bundleId = "com.utmapp.UTM-SE.SK881",
            originalBundleId = "com.utmapp.UTM-SE",
            version = "4.5.3",
            buildNumber = "98",
            sizeMb = 218.5f,
            status = AppStatus.EXPIRING,
            isActive = false,
            daysRemaining = 0,
            hoursRemaining = 14,
            minIosVersion = "15.0",
            iconAccentIndex = 2,
            removeExtensions = false,
            enableFileSharing = true
        ),
        IpaApp(
            id = "app-apollo",
            displayName = "Apollo Patch",
            bundleId = "com.christianselig.Apollo",
            originalBundleId = "com.christianselig.Apollo",
            version = "1.15.11",
            buildNumber = "312",
            sizeMb = 64.2f,
            status = AppStatus.UNSIGNED,
            isActive = false,
            daysRemaining = null,
            hoursRemaining = null,
            minIosVersion = "15.0",
            iconAccentIndex = 3,
            removeExtensions = true
        )
    )

    private val initialHistory = listOf(
        RenewalHistoryItem(
            id = "ren-1",
            deviceName = "iPhone 15 Pro",
            appName = "Delta Emulator",
            timestamp = "Oggi, 09:14",
            success = true,
            detail = "Firma rinnovata (7 giorni) via Wi-Fi"
        ),
        RenewalHistoryItem(
            id = "ren-2",
            deviceName = "iPad Air di Marco",
            appName = "uYouPlus",
            timestamp = "Ieri, 22:30",
            success = true,
            detail = "Profilo provisioning aggiornato"
        ),
        RenewalHistoryItem(
            id = "ren-3",
            deviceName = "iPad Mini Studio",
            appName = "UTM SE",
            timestamp = "3 giorni fa",
            success = false,
            detail = "Dispositivo non raggiungibile sulla rete locale"
        )
    )

    private val _devices = MutableStateFlow(initialDevices)
    override val devices: Flow<List<Device>> = _devices.asStateFlow()

    private val _apps = MutableStateFlow(initialApps)
    override val apps: StateFlow<List<IpaApp>> = _apps.asStateFlow()

    private val _account = MutableStateFlow<AppleAccount?>(
        AppleAccount(
            email = "marco.rossi@icloud.com",
            displayName = "Marco Rossi",
            accountType = AccountType.FREE,
            teamId = "SK881M4Q92",
            certificateExpiryDays = 6,
            certificateExpiryDate = "13 Dic 2026",
            isSignedIn = true,
            weeklyAppIdsUsed = 3,
            weeklyAppIdsMax = 10
        )
    )
    override val account: StateFlow<AppleAccount?> = _account.asStateFlow()

    private val _renewalHistory = MutableStateFlow(initialHistory)
    override val renewalHistory: StateFlow<List<RenewalHistoryItem>> = _renewalHistory.asStateFlow()

    private val _simulateRandomErrors = MutableStateFlow(true)
    override val simulateRandomErrors: StateFlow<Boolean> = _simulateRandomErrors.asStateFlow()

    private val _anisetteUrl = MutableStateFlow("https://ani.sidestore.io")
    override val anisetteUrl: StateFlow<String> = _anisetteUrl.asStateFlow()

    private val _logLevel = MutableStateFlow(LogLevel.INFO)
    override val logLevel: StateFlow<LogLevel> = _logLevel.asStateFlow()

    private var lastCacheSizeMb = 312

    override fun setSimulateRandomErrors(enabled: Boolean) {
        _simulateRandomErrors.value = enabled
    }

    private fun shouldFail(probability: Float): Boolean {
        return _simulateRandomErrors.value && random.nextFloat() < probability
    }

    override suspend fun pair(deviceId: String): Result<Unit> {
        delay(2100)
        if (shouldFail(0.15f)) {
            return Result.failure(
                IllegalStateException("Timeout durante l'attesa di 'Autorizza' sull'iPad. Sblocca il dispositivo e riprova.")
            )
        }
        _devices.update { list ->
            list.map {
                if (it.id == deviceId) {
                    it.copy(
                        isPaired = true,
                        usbPermissionGranted = true,
                        isConnected = true,
                        lastSeenText = "Connesso ora"
                    )
                } else it
            }
        }
        return Result.success(Unit)
    }

    override suspend fun importIpa(uri: Uri): Result<IpaApp> {
        delay(1200)
        if (shouldFail(0.10f)) {
            return Result.failure(
                IllegalArgumentException("Archivio IPA corrotto o Info.plist mancante.")
            )
        }
        val rawName = uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.substringBeforeLast('.')
            ?.replace("_", " ")
            ?.replace("-", " ")
            ?.takeIf { it.isNotBlank() }
            ?: "Nuova App"
        val cleanSlug = rawName.lowercase().replace(Regex("[^a-z0-9]"), "").ifBlank { "app" }
        val newApp = IpaApp(
            id = "app-${UUID.randomUUID().toString().take(8)}",
            displayName = rawName.replaceFirstChar { it.uppercase() },
            bundleId = "com.sideload.$cleanSlug",
            originalBundleId = "com.sideload.$cleanSlug",
            version = "1.0.0",
            buildNumber = "1",
            sizeMb = (35..160).random(random) + random.nextFloat().let { (it * 10).toInt() / 10f },
            status = AppStatus.UNSIGNED,
            isActive = false,
            daysRemaining = null,
            hoursRemaining = null,
            minIosVersion = "15.0",
            iconAccentIndex = (_apps.value.size) % 4
        )
        _apps.update { listOf(newApp) + it }
        return Result.success(newApp)
    }

    override suspend fun editIpa(id: String, edits: IpaEdits): Result<IpaApp> {
        delay(750)
        if (edits.displayName.isBlank() || edits.bundleId.isBlank()) {
            return Result.failure(IllegalArgumentException("Nome e Bundle ID non possono essere vuoti."))
        }
        var updated: IpaApp? = null
        _apps.update { list ->
            list.map { app ->
                if (app.id == id) {
                    val generatedBundle = if (edits.autoGenerateBundleId) {
                        val suffix = (_account.value?.teamId ?: "SK881").take(5)
                        "${app.originalBundleId}.$suffix"
                    } else {
                        edits.bundleId.trim()
                    }
                    app.copy(
                        displayName = edits.displayName.trim(),
                        bundleId = generatedBundle,
                        version = edits.version.trim().ifBlank { app.version },
                        buildNumber = edits.buildNumber.trim().ifBlank { app.buildNumber },
                        iconUri = edits.iconUri,
                        minIosVersion = edits.minIosVersion.trim().ifBlank { "15.0" },
                        removeExtensions = edits.removeExtensions,
                        removeDeviceLimit = edits.removeDeviceLimit,
                        enableFileSharing = edits.enableFileSharing,
                        forceDebugMode = edits.forceDebugMode,
                        extraEntitlements = edits.extraEntitlements,
                        status = if (app.status == AppStatus.INSTALLED) AppStatus.SIGNED else app.status
                    ).also { updated = it }
                } else app
            }
        }
        return updated?.let { Result.success(it) }
            ?: Result.failure(NoSuchElementException("App non trovata nella libreria."))
    }

    override suspend fun login(
        email: String,
        password: String,
        onTwoFactor: suspend () -> String
    ): Result<AppleAccount> {
        delay(1000)
        if (!email.contains("@") || password.length < 4) {
            return Result.failure(
                IllegalArgumentException("Credenziali Apple ID non valide. Controlla email e password.")
            )
        }
        if (shouldFail(0.12f)) {
            return Result.failure(
                IllegalStateException("Errore di rete con Apple Auth Server (Anisette -36607). Riprova.")
            )
        }
        val twoFactorCode = onTwoFactor()
        delay(900)
        if (twoFactorCode.length != 6 || !twoFactorCode.all { it.isDigit() }) {
            return Result.failure(
                IllegalArgumentException("Codice di verifica 2FA non valido. Inserisci 6 cifre.")
            )
        }
        val loggedAccount = AppleAccount(
            email = email.trim(),
            displayName = email.substringBefore("@").replace(".", " ")
                .split(" ").joinToString(" ") { part ->
                    part.replaceFirstChar { it.uppercase() }
                },
            accountType = AccountType.FREE,
            teamId = "SK881M4Q92",
            certificateExpiryDays = 7,
            certificateExpiryDate = "14 Dic 2026",
            isSignedIn = true,
            weeklyAppIdsUsed = _account.value?.weeklyAppIdsUsed ?: 3,
            weeklyAppIdsMax = 10
        )
        _account.value = loggedAccount
        return Result.success(loggedAccount)
    }

    override fun install(appId: String, deviceId: String): Flow<InstallStep> = flow {
        val app = _apps.value.find { it.id == appId }
        val device = _devices.value.find { it.id == deviceId }
        if (app == null || device == null) {
            emit(
                InstallStep(
                    stage = InstallStage.APPLE_LOGIN,
                    state = StepState.ERROR,
                    message = "App o dispositivo non validi",
                    logLine = "[ERR] Riferimento appId=$appId deviceId=$deviceId non trovato."
                )
            )
            return@flow
        }

        val currentAccount = _account.value
        if (currentAccount == null || !currentAccount.isSignedIn) {
            emit(
                InstallStep(
                    stage = InstallStage.APPLE_LOGIN,
                    state = StepState.ERROR,
                    message = "Accesso Apple ID richiesto",
                    logLine = "[ERR] Nessuna sessione Apple attiva. Accedi nella scheda Account."
                )
            )
            return@flow
        }

        val steps = listOf(
            Triple(
                InstallStage.APPLE_LOGIN,
                "Verifica sessione ${currentAccount.email}...",
                "[AUTH] Token GSA valido • Anisette OK (${_anisetteUrl.value})"
            ),
            Triple(
                InstallStage.CERTIFICATE,
                "Controllo certificato sviluppo (${currentAccount.teamId})...",
                "[CERT] Apple Development: ${currentAccount.email} trovato nel keychain"
            ),
            Triple(
                InstallStage.APP_ID,
                "Registrazione App ID ${app.bundleId}...",
                "[APPID] Registrazione bundle ${app.bundleId} • rimanenti ${currentAccount.weeklyAppIdsMax - currentAccount.weeklyAppIdsUsed}/10"
            ),
            Triple(
                InstallStage.PROVISIONING,
                "Generazione profilo mobileprovision...",
                "[PROV] Embedded.mobileprovision generato per UDID ${device.udid.take(12)}..."
            ),
            Triple(
                InstallStage.SIGNING,
                "Firma binari Mach-O e framework...",
                "[SIGN] zsign: firma SHA-256 completata (${app.sizeMb} MB)"
            ),
            Triple(
                InstallStage.UPLOAD,
                "Trasferimento su ${device.name} (${device.connectionType.name})...",
                "[AFC] Upload pacchetto su ${device.lastAddress} completato (100%)"
            ),
            Triple(
                InstallStage.INSTALLATION,
                "Installazione tramite installd su ${device.iosVersion}...",
                "[INST] ApplicationVerificationSucceeded • installazione completata!"
            )
        )

        val failStageIndex = if (shouldFail(0.18f)) random.nextInt(1, steps.size) else -1

        for ((index, stepInfo) in steps.withIndex()) {
            val (stage, runningMsg, logMsg) = stepInfo
            emit(
                InstallStep(
                    stage = stage,
                    state = StepState.RUNNING,
                    message = runningMsg,
                    logLine = "[RUN] $runningMsg",
                    progress = index.toFloat() / steps.size.toFloat()
                )
            )
            delay(if (stage == InstallStage.UPLOAD || stage == InstallStage.SIGNING) 950L else 600L)

            if (index == failStageIndex) {
                val errorReason = when (stage) {
                    InstallStage.CERTIFICATE -> "Certificato revocato o scaduto. Rigenera in Account."
                    InstallStage.APP_ID -> "Limite settimanale App ID Apple raggiunto o server occupato."
                    InstallStage.UPLOAD -> "Connessione con ${device.name} interrotta durante il trasferimento."
                    InstallStage.INSTALLATION -> "Verifica firma fallita sul dispositivo (codice 0xe8008015)."
                    else -> "Errore imprevisto durante ${stage.name.lowercase()}."
                }
                emit(
                    InstallStep(
                        stage = stage,
                        state = StepState.ERROR,
                        message = errorReason,
                        logLine = "[ERR] $errorReason",
                        progress = index.toFloat() / steps.size.toFloat()
                    )
                )
                return@flow
            }

            emit(
                InstallStep(
                    stage = stage,
                    state = StepState.DONE,
                    message = "Completato",
                    logLine = logMsg,
                    progress = (index + 1).toFloat() / steps.size.toFloat()
                )
            )
        }

        _apps.update { list ->
            list.map { item ->
                if (item.id == appId) {
                    item.copy(
                        status = AppStatus.INSTALLED,
                        daysRemaining = 7,
                        hoursRemaining = 168
                    )
                } else item
            }
        }
        _account.update { acc ->
            acc?.let {
                val used = (it.weeklyAppIdsUsed + 1).coerceAtMost(it.weeklyAppIdsMax)
                it.copy(weeklyAppIdsUsed = used)
            }
        }
    }

    override suspend fun setAppActive(appId: String, active: Boolean): Result<Unit> {
        delay(280)
        val currentActiveCount = _apps.value.count { it.isActive }
        val target = _apps.value.find { it.id == appId }
            ?: return Result.failure(NoSuchElementException("App non trovata"))

        if (active && !target.isActive && currentActiveCount >= 3) {
            return Result.failure(
                IllegalStateException("Limite account gratuito raggiunto: massimo 3 app attive contemporaneamente.")
            )
        }
        _apps.update { list ->
            list.map { if (it.id == appId) it.copy(isActive = active) else it }
        }
        return Result.success(Unit)
    }

    override fun refreshAll(): Flow<RefreshEvent> = flow {
        val activeApps = _apps.value.filter { it.isActive }
        val onlineDevices = _devices.value.filter { it.isPaired && it.isOnline && it.autoRefreshEnabled }
        if (onlineDevices.isEmpty() || activeApps.isEmpty()) {
            emit(
                RefreshEvent(
                    deviceId = "none",
                    deviceName = "Sistema",
                    appName = "Rinnovo automatico",
                    status = RefreshStatus.FAILED,
                    message = "Nessun dispositivo online con app attive da rinnovare",
                    timestamp = "Adesso"
                )
            )
            return@flow
        }

        for (device in onlineDevices) {
            for (app in activeApps) {
                emit(
                    RefreshEvent(
                        deviceId = device.id,
                        deviceName = device.name,
                        appName = app.displayName,
                        status = RefreshStatus.STARTED,
                        message = "Connessione a ${device.lastAddress}...",
                        timestamp = "Adesso"
                    )
                )
                delay(700)
                val failed = shouldFail(0.15f)
                if (failed) {
                    val errMsg = "Errore socket Wi-Fi verso ${device.name}"
                    _renewalHistory.update { hist ->
                        listOf(
                            RenewalHistoryItem(
                                id = "ren-${UUID.randomUUID().toString().take(6)}",
                                deviceName = device.name,
                                appName = app.displayName,
                                timestamp = "Adesso",
                                success = false,
                                detail = errMsg
                            )
                        ) + hist
                    }
                    emit(
                        RefreshEvent(
                            deviceId = device.id,
                            deviceName = device.name,
                            appName = app.displayName,
                            status = RefreshStatus.FAILED,
                            message = errMsg,
                            timestamp = "Adesso"
                        )
                    )
                } else {
                    _apps.update { list ->
                        list.map {
                            if (it.id == app.id) {
                                it.copy(
                                    status = AppStatus.INSTALLED,
                                    daysRemaining = 7,
                                    hoursRemaining = 168
                                )
                            } else it
                        }
                    }
                    _renewalHistory.update { hist ->
                        listOf(
                            RenewalHistoryItem(
                                id = "ren-${UUID.randomUUID().toString().take(6)}",
                                deviceName = device.name,
                                appName = app.displayName,
                                timestamp = "Adesso",
                                success = true,
                                detail = "Rinnovata con successo (7 giorni)"
                            )
                        ) + hist
                    }
                    emit(
                        RefreshEvent(
                            deviceId = device.id,
                            deviceName = device.name,
                            appName = app.displayName,
                            status = RefreshStatus.SUCCESS,
                            message = "Firma rinnovata per 7 giorni",
                            timestamp = "Adesso"
                        )
                    )
                }
            }
        }
    }

    override suspend fun scanWirelessDevices(): List<Device> {
        delay(1700)
        _devices.update { list ->
            list.map { dev ->
                if (dev.connectionType == ConnectionType.WIFI) {
                    val becameOnline = if (!dev.isOnline) random.nextBoolean() else true
                    dev.copy(
                        isOnline = becameOnline,
                        lastSeenText = if (becameOnline) "Online ora" else dev.lastSeenText
                    )
                } else dev
            }
        }
        return _devices.value.filter { it.isPaired }
    }

    override suspend fun testAnisette(url: String): Result<Unit> {
        delay(1000)
        _anisetteUrl.value = url
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return Result.failure(IllegalArgumentException("L'URL deve iniziare con http:// o https://"))
        }
        if (shouldFail(0.18f)) {
            return Result.failure(IllegalStateException("Server Anisette non raggiungibile (HTTP 503)."))
        }
        return Result.success(Unit)
    }

    // ---- Contratto v2 ----
    override suspend fun disconnectDevice(deviceId: String): Result<Unit> {
        _devices.update { list ->
            list.map {
                if (it.id == deviceId) it.copy(isConnected = false, lastSeenText = "Disconnesso")
                else it
            }
        }
        return Result.success(Unit)
    }

    override suspend fun revealDeveloperMode(deviceId: String): Result<Unit> {
        _devices.update { list ->
            list.map { if (it.id == deviceId) it.copy(developerModeEnabled = true) else it }
        }
        return Result.success(Unit)
    }

    // ---- M8: gestione app sul dispositivo ----
    // Fake behaviour: a fixed sample list so the UI can be developed; the
    // uninstall is a no-op success. Removed together with the Fake in M16.

    override suspend fun listInstalledApps(
        deviceId: String,
        userOnly: Boolean
    ): Result<List<InstalledApp>> = Result.success(
        listOf(
            InstalledApp(
                bundleId = "com.example.fakeapp1",
                displayName = "App Demo 1",
                version = "1.0",
                applicationType = "User"
            ),
            InstalledApp(
                bundleId = "com.example.fakeapp2",
                displayName = "App Demo 2",
                version = "2.1.0",
                applicationType = "User"
            )
        )
    )

    override suspend fun uninstallApp(deviceId: String, bundleId: String): Result<Unit> =
        Result.success(Unit)

    // M11: empty cache in the Fake (no real device to look up). Removed in M16.
    override val installedBundles: StateFlow<Map<String, Set<String>>> =
        MutableStateFlow(emptyMap())

    override suspend fun refreshInstalledBundles(deviceId: String): Result<Int> =
        Result.success(0)

    // M12: empty account library in the Fake; select is a no-op. Removed in M16.
    override val accounts: StateFlow<List<AppleAccountSummary>> = MutableStateFlow(emptyList())

    override suspend fun selectAccount(email: String): Result<Unit> = Result.success(Unit)

    // M12c: empty certificate library in the Fake. Removed in M16.
    override val importedCertificates: StateFlow<List<ImportedCertificate>> =
        MutableStateFlow(emptyList())

    override suspend fun importCertificate(uri: Uri, password: String): Result<ImportedCertificate> =
        Result.failure(IllegalStateException("Non implementato nel Fake"))

    override suspend fun deleteImportedCertificate(id: String): Result<Unit> =
        Result.failure(IllegalStateException("Non implementato nel Fake"))

    // M12d: automatic signing identity in the Fake. Removed in M16.
    override val selectedSigningCertificate: StateFlow<String?> = MutableStateFlow(null)

    override suspend fun selectSigningCertificate(id: String?): Result<Unit> =
        Result.success(Unit)

    // M13: app store nel Fake (nessuna rete). Rimosso in M16.
    override val storeSources: StateFlow<List<StoreSource>> = MutableStateFlow(emptyList())

    override suspend fun addStoreSource(name: String, url: String): Result<StoreSource> =
        Result.failure(IllegalStateException("Non implementato nel Fake"))

    override suspend fun removeStoreSource(id: String): Result<Unit> =
        Result.failure(IllegalStateException("Non implementato nel Fake"))

    override suspend fun refreshStoreSource(id: String): Result<List<StoreApp>> =
        Result.success(emptyList())

    override suspend fun downloadStoreApp(app: StoreApp): Result<IpaApp> =
        Result.failure(IllegalStateException("Non implementato nel Fake"))

    // M15: export nel Fake (nessuna rete). Rimosso in M16.
    override suspend fun exportSigningIdentity(): Result<ExportedIdentity> =
        Result.failure(IllegalStateException("Non implementato nel Fake"))

    override suspend fun setDeviceAutoRefresh(deviceId: String, enabled: Boolean): Result<Unit> {
        _devices.update { list ->
            list.map { if (it.id == deviceId) it.copy(autoRefreshEnabled = enabled) else it }
        }
        return Result.success(Unit)
    }

    override suspend fun addManualWirelessDevice(name: String, ipAddress: String): Result<Device> {
        delay(900)
        if (ipAddress.isBlank() || !ipAddress.contains(".")) {
            return Result.failure(IllegalArgumentException("Indirizzo IP non valido (es. 192.168.1.50)."))
        }
        val newDevice = Device(
            id = "dev-wifi-${UUID.randomUUID().toString().take(6)}",
            name = name.ifBlank { "Dispositivo iOS Wi-Fi" },
            model = "Dispositivo iOS • Wi-Fi",
            iosVersion = "iOS 18.0",
            udid = "00008120-${UUID.randomUUID().toString().take(16).uppercase()}",
            totalStorageGb = 128f,
            usedStorageGb = 64.0f,
            connectionType = ConnectionType.WIFI,
            isConnected = false,
            isPaired = true,
            usbPermissionGranted = true,
            developerModeEnabled = true,
            isOnline = true,
            lastSeenText = "Aggiunto ora",
            lastAddress = if (ipAddress.contains(":")) ipAddress else "$ipAddress:62078",
            autoRefreshEnabled = true
        )
        _devices.update { it + newDevice }
        return Result.success(newDevice)
    }

    override suspend fun deleteApp(appId: String): Result<Unit> {
        _apps.update { list -> list.filterNot { it.id == appId } }
        return Result.success(Unit)
    }

    override suspend fun signOnlyApp(appId: String): Result<IpaApp> {
        delay(1300)
        if (shouldFail(0.12f)) {
            return Result.failure(IllegalStateException("Errore durante la firma locale dell'IPA."))
        }
        var signedApp: IpaApp? = null
        _apps.update { list ->
            list.map {
                if (it.id == appId) {
                    it.copy(
                        status = AppStatus.SIGNED,
                        daysRemaining = 7,
                        hoursRemaining = 168
                    ).also { updated -> signedApp = updated }
                } else it
            }
        }
        return signedApp?.let { Result.success(it) }
            ?: Result.failure(NoSuchElementException("App non trovata"))
    }

    override suspend fun resetAppToOriginal(appId: String): Result<IpaApp> {
        var restored: IpaApp? = null
        _apps.update { list ->
            list.map { app ->
                if (app.id == appId) {
                    app.copy(
                        bundleId = app.originalBundleId,
                        iconUri = null,
                        minIosVersion = "15.0",
                        removeExtensions = true,
                        removeDeviceLimit = false,
                        enableFileSharing = false,
                        forceDebugMode = false,
                        extraEntitlements = ""
                    ).also { restored = it }
                } else app
            }
        }
        return restored?.let { Result.success(it) }
            ?: Result.failure(NoSuchElementException("App non trovata"))
    }

    override suspend fun logout(): Result<Unit> {
        _account.value = null
        return Result.success(Unit)
    }

    override suspend fun setAnisetteUrl(url: String): Result<Unit> {
        _anisetteUrl.value = url
        return Result.success(Unit)
    }

    override suspend fun setLogLevel(level: LogLevel): Result<Unit> {
        _logLevel.value = level
        return Result.success(Unit)
    }

    override suspend fun regenerateCertificate(): Result<Unit> {
        delay(1100)
        if (shouldFail(0.10f)) {
            return Result.failure(IllegalStateException("Impossibile revocare il certificato precedente."))
        }
        _account.update { acc ->
            acc?.copy(certificateExpiryDays = 7, certificateExpiryDate = "14 Dic 2026")
        }
        return Result.success(Unit)
    }

    override suspend fun resetPairingFiles(): Result<Unit> {
        delay(800)
        _devices.update { list ->
            list.map { it.copy(isPaired = false, autoRefreshEnabled = false) }
        }
        return Result.success(Unit)
    }

    override suspend fun clearCache(): Result<Int> {
        delay(500)
        val freed = lastCacheSizeMb
        lastCacheSizeMb = 0
        return Result.success(freed)
    }

    // ---- Solo simulazione (SimulationControls) ----
    override fun simulateUsbConnect(paired: Boolean, devMode: Boolean) {
        _devices.update { list ->
            val exists = list.any { it.id == "dev-ipad-usb" }
            if (exists) {
                list.map {
                    if (it.id == "dev-ipad-usb") {
                        it.copy(
                            isConnected = true,
                            isPaired = paired,
                            usbPermissionGranted = true,
                            developerModeEnabled = devMode,
                            lastSeenText = "Connesso ora"
                        )
                    } else it
                }
            } else initialDevices
        }
    }
}
