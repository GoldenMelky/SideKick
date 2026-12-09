package com.example.core

import android.net.Uri
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Contratto tra UI e core. La UI parla SOLO con questa interfaccia.
 *
 * v1 = i 10 membri originali. v2 = stato osservabile + le azioni che la UI
 * richiedeva già (prima passavano da metodi extra del Fake).
 * Convenzioni: ogni azione che può fallire restituisce Result; i messaggi di
 * errore in Result.failure sono mostrati così come sono all'utente (italiano).
 */
interface SideloadCore {
    // ---- Stato osservabile ----
    val devices: Flow<List<Device>>
    val apps: StateFlow<List<IpaApp>>
    val account: StateFlow<AppleAccount?>
    val renewalHistory: StateFlow<List<RenewalHistoryItem>>
    val anisetteUrl: StateFlow<String>
    val logLevel: StateFlow<LogLevel>

    // ---- v1 ----
    suspend fun pair(deviceId: String): Result<Unit>
    suspend fun importIpa(uri: Uri): Result<IpaApp>
    suspend fun editIpa(id: String, edits: IpaEdits): Result<IpaApp>
    suspend fun login(
        email: String,
        password: String,
        onTwoFactor: suspend () -> String
    ): Result<AppleAccount>

    fun install(appId: String, deviceId: String): Flow<InstallStep>
    suspend fun setAppActive(appId: String, active: Boolean): Result<Unit>
    fun refreshAll(): Flow<RefreshEvent>
    suspend fun scanWirelessDevices(): List<Device>
    suspend fun testAnisette(url: String): Result<Unit>

    // ---- v2: dispositivi ----
    /** Chiude la sessione con il dispositivo (lockdown/usbmux) senza cancellare il pairing. */
    suspend fun disconnectDevice(deviceId: String): Result<Unit>

    /** Fa comparire "Modalità sviluppatore" nelle Impostazioni iOS. Lo stato reale arriva da Device.developerModeEnabled. */
    suspend fun revealDeveloperMode(deviceId: String): Result<Unit>
    suspend fun setDeviceAutoRefresh(deviceId: String, enabled: Boolean): Result<Unit>
    suspend fun addManualWirelessDevice(name: String, ipAddress: String): Result<Device>

    // ---- M8: gestione app sul dispositivo ----
    /**
     * Elenco delle app installate sul dispositivo connesso (letta dal
     * dispositivo via installation_proxy, mai inventata). `userOnly = true`
     * filtra le app di sistema. I campi displayName/version possono essere
     * vuoti se il dispositivo non li riporta.
     */
    suspend fun listInstalledApps(deviceId: String, userOnly: Boolean): Result<List<InstalledApp>>

    /** Disinstalla un'app dal dispositivo. I dati dell'app non vengono rimossi. */
    suspend fun uninstallApp(deviceId: String, bundleId: String): Result<Unit>

    // ---- M11: stato "installata" reale, per dispositivo ----
    /**
     * Mappa per-dispositivo (UDID → bundle ID installati) costruita solo da
     * letture reali via installation_proxy: aggiornata a ogni connessione di
     * un dispositivo associato, dopo ogni installazione riuscita e dopo ogni
     * disinstallazione riuscita. Persistita in un JSON app-private.
     */
    val installedBundles: StateFlow<Map<String, Set<String>>>

    /**
     * Rilegge l'elenco delle app utente installate sul dispositivo
     * ([deviceId] = id o UDID) e aggiorna la cache [installedBundles].
     * Restituisce il numero di bundle ID trovati.
     */
    suspend fun refreshInstalledBundles(deviceId: String): Result<Int>

    // ---- M12: multi-account Apple ----
    /**
     * Account Apple registrati sul dispositivo (M12). Al massimo uno è
     * attivo/connesso; gli altri conservano sessione e stato separati.
     */
    val accounts: StateFlow<List<AppleAccountSummary>>

    /**
     * Rende [email] l'account attivo: ripristina la sessione salvata nel
     * namespace dell'account (nessuna reinserimento della password).
     */
    suspend fun selectAccount(email: String): Result<Unit>

    // ---- M12c: libreria certificati ----
    /** Certificati di firma importati dall'utente (M12c). */
    val importedCertificates: StateFlow<List<ImportedCertificate>>

    /**
     * Importa un certificato: .p12/.pfx (certificato + chiave privata,
     * protetti da [password]) oppure catena PEM/DER (.pem/.cer/.crt,
     * solo certificati). Validato (scadenza, duplicati); il materiale
     * resta cifrato nel vault Keystore.
     */
    suspend fun importCertificate(uri: Uri, password: String): Result<ImportedCertificate>

    /** Rimuove un certificato importato (voce dell'indice + materiale cifrato). */
    suspend fun deleteImportedCertificate(id: String): Result<Unit>

    // ---- M12d: signing-identity picker ----
    /**
     * Id del certificato selezionato per la firma (M12d); null significa
     * flusso automatico (certificato emesso da Apple). Selezionabili solo
     * i .p12 con chiave privata.
     */
    val selectedSigningCertificate: StateFlow<String?>

    /**
     * Seleziona (o deseleziona, con null) il certificato di firma usato
     * alla prossima installazione/firma. Validato: solo .p12 con chiave.
     */
    suspend fun selectSigningCertificate(id: String?): Result<Unit>

    // ---- M13: app store (sorgenti repo JSON) ----
    /** Sorgenti di indice JSON registrate dall'utente (metadati soli). */
    val storeSources: StateFlow<List<StoreSource>>

    /** Aggiunge una sorgente; `name` vuoto = usa l'URL. URL duplicato rifiutato. */
    suspend fun addStoreSource(name: String, url: String): Result<StoreSource>

    /** Rimuove una sorgente (la libreria IPA non viene toccata). */
    suspend fun removeStoreSource(id: String): Result<Unit>

    /** Scarica e analizza l'indice; le voci senza URL di download sono saltate. */
    suspend fun refreshStoreSource(id: String): Result<List<StoreApp>>

    /**
     * Scarica l'app, verifica lo sha256 (se l'indice lo dichiara) e la
     * importa nella libreria IPA con la provenienza in `store-origin.json`.
     */
    suspend fun downloadStoreApp(app: StoreApp): Result<IpaApp>

    /**
     * Variante di [downloadStoreApp] con callback di avanzamento:
     * `onProgress` riceve il progresso 0f..1f (chiamato dal thread di IO,
     * il chiamante deve aggiornare il proprio stato in modo thread-safe).
     * Taglia totale sconosciuta = il valore può restare 0f fino al termine.
     */
    suspend fun downloadStoreAppWithProgress(
        app: StoreApp,
        onProgress: (Float) -> Unit
    ): Result<IpaApp>

    // ---- M14: sorgenti di certificati enterprise remoti ----
    /** Sorgenti di certificati remoti registrate dall'utente (metadati soli). */
    val certificateSources: StateFlow<List<StoreSource>>

    /**
     * Aggiunge una sorgente (repo GitHub o indice JSON); `name` vuoto = usa
     * l'URL. URL duplicato rifiutato. Nessuna sorgente predefinita.
     */
    suspend fun addCertificateSource(name: String, url: String): Result<StoreSource>

    /** Rimuove una sorgente (la libreria dei certificati importati non viene toccata). */
    suspend fun removeCertificateSource(id: String): Result<Unit>

    /**
     * Elenca i certificati pubblicati dalla sorgente: repo GitHub (tree
     * API) o indice JSON lenient. Le password non fanno mai parte dell'elenco.
     */
    suspend fun refreshCertificateSource(id: String): Result<List<RemoteCertificate>>

    /**
     * Scarica il p12 (e la password, se la sorgente la dichiara via URL),
     * verifica lo sha256 (se dichiarato) e lo importa nella libreria M12c.
     * Il file temporaneo con la chiave privata viene sempre eliminato.
     */
    suspend fun importRemoteCertificate(certificate: RemoteCertificate): Result<ImportedCertificate>

    /**
     * M15: esporta l'identità di firma Apple dell'account attivo come
     * PKCS#12 (p12 + password = machine id), per l'import in AltStore /
     * SideStore / LiveContainer. Azione dell'utente: può creare/revocare
     * certificati sul portal come una firma, mai automatica.
     */
    suspend fun exportSigningIdentity(): Result<ExportedIdentity>

    // ---- v2: libreria IPA ----
    suspend fun signOnlyApp(appId: String): Result<IpaApp>
    suspend fun deleteApp(appId: String): Result<Unit>
    suspend fun resetAppToOriginal(appId: String): Result<IpaApp>

    // ---- v2: account e impostazioni ----
    suspend fun logout(): Result<Unit>
    suspend fun setAnisetteUrl(url: String): Result<Unit>
    suspend fun setLogLevel(level: LogLevel): Result<Unit>
    suspend fun regenerateCertificate(): Result<Unit>
    suspend fun resetPairingFiles(): Result<Unit>

    /** Restituisce i MB liberati. */
    suspend fun clearCache(): Result<Int>
}

/**
 * Optional capability exposed by the real core: reports the background
 * Apple-session restore so the UI can show a spinner. Kept OUTSIDE
 * [SideloadCore] so the UI contract and the Fake stay unchanged.
 */
interface SessionRestoreStatus {
    val isRestoringSession: StateFlow<Boolean>
}

enum class ConnectionType {
    USB,
    WIFI
}

enum class AppStatus {
    UNSIGNED,
    SIGNED,
    INSTALLED,
    EXPIRING
}

enum class AccountType {
    FREE,
    DEVELOPER
}

enum class InstallStage {
    APPLE_LOGIN,
    CERTIFICATE,
    APP_ID,
    PROVISIONING,
    SIGNING,
    UPLOAD,
    INSTALLATION
}

enum class StepState {
    PENDING,
    RUNNING,
    DONE,
    ERROR
}

enum class RefreshStatus {
    STARTED,
    PROGRESS,
    SUCCESS,
    FAILED
}

enum class LogLevel {
    INFO,
    DEBUG,
    VERBOSE
}

/**
 * M8: un'app installata su un dispositivo connesso, letta dal dispositivo
 * (installation_proxy). `displayName`/`version`/`applicationType` possono
 * essere vuoti se il dispositivo non riporta quei valori: la UI mostra il
 * bundle id come ripiego.
 */
data class InstalledApp(
    val bundleId: String,
    val displayName: String,
    val version: String,
    /** "User"/"System"/"Hosted"... oppure vuoto se sconosciuto. */
    val applicationType: String
)

data class Device(
    val id: String,
    val name: String,
    val model: String,
    val iosVersion: String,
    val udid: String,
    val totalStorageGb: Float,
    val usedStorageGb: Float,
    val connectionType: ConnectionType,
    val isConnected: Boolean,
    val isPaired: Boolean,
    val usbPermissionGranted: Boolean,
    val developerModeEnabled: Boolean,
    val isOnline: Boolean,
    val lastSeenText: String,
    val lastAddress: String,
    val autoRefreshEnabled: Boolean,
    val ecid: String = "0x001A4F8C9201001E",
    val serialNumber: String = "G6TZN4Q2P8K1",
    val architecture: String = "arm64e",
    val batteryPercent: Int = 84
)

data class IpaApp(
    val id: String,
    val displayName: String,
    val bundleId: String,
    val originalBundleId: String,
    val version: String,
    val buildNumber: String,
    val sizeMb: Float,
    val status: AppStatus,
    val isActive: Boolean,
    val daysRemaining: Int?,
    val hoursRemaining: Int? = null,
    val minIosVersion: String = "15.0",
    val iconUri: Uri? = null,
    val iconAccentIndex: Int = 0,
    val removeExtensions: Boolean = true,
    val removeDeviceLimit: Boolean = false,
    val enableFileSharing: Boolean = false,
    val forceDebugMode: Boolean = false,
    val extraEntitlements: String = ""
)

/** A user-imported signing certificate (M12c); never contains key material. */
data class ImportedCertificate(
    val id: String,
    val label: String,
    val notAfterMs: Long,
    val hasPrivateKey: Boolean,
    val addedAtMs: Long
)

/** Summary of a registered Apple account (M12); never contains secrets. */
data class AppleAccountSummary(
    val email: String,
    val isActive: Boolean,
    val isSignedIn: Boolean,
    val addedAtMs: Long
)

data class IpaEdits(
    val displayName: String,
    val bundleId: String,
    val autoGenerateBundleId: Boolean,
    val version: String,
    val buildNumber: String,
    val iconUri: Uri?,
    val minIosVersion: String,
    val removeExtensions: Boolean,
    val removeDeviceLimit: Boolean,
    val enableFileSharing: Boolean,
    val forceDebugMode: Boolean,
    val extraEntitlements: String
)

data class AppleAccount(
    val email: String,
    val displayName: String,
    val accountType: AccountType,
    val teamId: String,
    val certificateExpiryDays: Int,
    val certificateExpiryDate: String,
    val isSignedIn: Boolean,
    val weeklyAppIdsUsed: Int,
    val weeklyAppIdsMax: Int
)

data class InstallStep(
    val stage: InstallStage,
    val state: StepState,
    val message: String,
    val logLine: String? = null,
    val progress: Float = 0f
)

data class RefreshEvent(
    val deviceId: String,
    val deviceName: String,
    val appName: String,
    val status: RefreshStatus,
    val message: String,
    val timestamp: String
)

data class RenewalHistoryItem(
    val id: String,
    val deviceName: String,
    val appName: String,
    val timestamp: String,
    val success: Boolean,
    val detail: String
)

/**
 * M13: una sorgente di indice JSON registrata dall'utente. Contiene solo
 * metadati (nome + URL): mai segreti o credenziali.
 */
data class StoreSource(
    val id: String,
    val name: String,
    val url: String
)

/**
 * M13: un'app dichiarata nell'indice di una sorgente. `sha256` può essere
 * vuoto (nessuna verifica dichiarata dall'indice), `sizeBytes` 0 se
 * sconosciuta. `id` è deterministico (stabile tra i refresh della sorgente).
 */
data class StoreApp(
    val id: String,
    val sourceId: String,
    val sourceName: String,
    val name: String,
    val version: String,
    val bundleId: String,
    val iconUrl: String,
    val downloadUrl: String,
    val sha256: String,
    val sizeBytes: Long
)

/**
 * M14: un certificato enterprise pubblicato da una sorgente remota. La
 * password del p12 non fa mai parte del modello: viene scaricata
 * (transientemente) all'import dall'URL dichiarato dalla sorgente.
 * `sha256` può essere vuoto e `notAfterMs` 0 quando la sorgente non li
 * dichiara. `id` è deterministico (stabile tra i refresh della sorgente).
 */
data class RemoteCertificate(
    val id: String,
    val label: String,
    val downloadUrl: String,
    val passwordUrl: String,
    val sha256: String,
    val notAfterMs: Long
)

/**
 * M15: identità di firma esportata per tool esterni (AltStore / SideStore
 * / LiveContainer). [password] è il machine id: la convenzione del vendor
 * per l'import nei tool citati.
 */
data class ExportedIdentity(
    val p12: ByteArray,
    val password: String,
    val serialNumber: String,
    val notAfter: String,
    val appleId: String
)
