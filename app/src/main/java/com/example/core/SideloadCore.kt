package com.example.core

import android.net.Uri
import kotlinx.coroutines.flow.Flow

interface SideloadCore {
    val devices: Flow<List<Device>>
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
