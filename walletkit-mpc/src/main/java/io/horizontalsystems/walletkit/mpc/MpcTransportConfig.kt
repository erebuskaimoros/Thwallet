package io.horizontalsystems.walletkit.mpc

import java.net.URI

object MpcFeatureFlags {
    const val FAST_VAULTS_ENABLED = false
    const val fastVaultsEnabled = FAST_VAULTS_ENABLED
}

class FastVaultDisabledException : IllegalStateException("Fast vaults are disabled")

class MpcFastVaultClient {
    suspend fun start() {
        if (!MpcFeatureFlags.FAST_VAULTS_ENABLED) throw FastVaultDisabledException()
        throw UnsupportedOperationException("No fast vault service configured")
    }
}

sealed interface MpcTransportConfig {
    data object LocalLan : MpcTransportConfig

    data class Relay(val baseUrl: String) : MpcTransportConfig {
        init {
            requireHttpsOrigin(baseUrl)
        }
    }

    companion object {
        val default: MpcTransportConfig = LocalLan
    }
}

fun requireHttpsOrigin(baseUrl: String) {
    val uri = runCatching { URI(baseUrl) }.getOrNull()
    require(uri != null && uri.scheme == "https" && !uri.host.isNullOrEmpty() &&
        uri.userInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
        (uri.port == -1 || uri.port in 1..65535) && !uri.rawAuthority.endsWith(':') &&
        uri.rawPath in listOf("", "/") && uri.host.split('.').all { label ->
            label.length in 1..63 && label.all { it.isLetterOrDigit() || it == '-' }
        } && '%' !in baseUrl && baseUrl.length <= 1024
    ) { "Enter an HTTPS origin without credentials, query or fragment" }
}
