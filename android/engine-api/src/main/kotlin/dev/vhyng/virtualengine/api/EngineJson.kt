package dev.vhyng.virtualengine.api

import kotlinx.serialization.json.Json

object EngineJson {
    val json: Json = Json {
        ignoreUnknownKeys = false
        isLenient = false
        explicitNulls = false
    }

    fun decodeIdentity(raw: String): EngineIdentity = json.decodeFromString(raw)

    fun decodeSpaces(raw: String): List<VirtualSpace> = json.decodeFromString(raw)

    fun decodeInstalled(raw: String): List<InstalledApp> = json.decodeFromString(raw)

    fun decodeInstall(raw: String): InstallResult = json.decodeFromString(raw)

    fun decodeUninstall(raw: String): UninstallResult = json.decodeFromString(raw)

    fun decodeLaunch(raw: String): LaunchDescriptor = json.decodeFromString(raw)
}
