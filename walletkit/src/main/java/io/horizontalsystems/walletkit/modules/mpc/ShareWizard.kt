package io.horizontalsystems.walletkit.modules.mpc

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.horizontalsystems.walletkit.R
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.entities.mpcCoordinator
import io.horizontalsystems.walletkit.mpc.MpcVaultInfo
import io.horizontalsystems.walletkit.ui.compose.components.body_leah
import io.horizontalsystems.walletkit.ui.compose.components.body_lucian
import io.horizontalsystems.walletkit.ui.compose.components.subhead2_grey
import kotlinx.coroutines.delay
import uniffi.thwallet_mpc_uniffi.ImportSettings
import uniffi.thwallet_mpc_uniffi.VaultFile

@Composable
internal fun ShareWizard(action: VaultAction, install: (MpcVaultInfo, String, Boolean) -> Unit) {
    val task = rememberTask()
    val migration = mpcCoordinator.migration
    val restoring = action == VaultAction.Restore
    val recovering = action == VaultAction.Recover
    val mnemonic = action == VaultAction.Mnemonic
    var files by remember { mutableStateOf(emptyList<Uri>()) }
    var passwords by remember { mutableStateOf(emptyList<String>()) }
    var preview by remember { mutableStateOf<String?>(null) }
    var words by remember { mutableStateOf("") }
    var passphrase by remember { mutableStateOf("") }
    var id by remember { mutableStateOf("") }
    var peers by remember { mutableStateOf("") }
    var quorum by remember { mutableStateOf(2 to 2) }
    var outputPasswords by remember { mutableStateOf(List(4) { "" }) }
    var encrypted by remember { mutableStateOf(emptyList<ByteArray>()) }
    var saved by remember { mutableStateOf(emptySet<Int>()) }
    var recoveryChain by remember { mutableStateOf("") }
    var recovered by remember { mutableStateOf<List<ByteArray>?>(null) }
    fun clearSecrets() {
        words = ""
        passphrase = ""
        passwords = List(files.size) { "" }
        outputPasswords = List(4) { "" }
        recovered?.forEach { it.fill(0) }
        recovered = null
        preview = null
    }
    DisposableEffect(Unit) {
        onDispose {
            clearSecrets()
            encrypted.forEach { it.fill(0) }
        }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { selected ->
        if (selected.isNotEmpty()) {
            files = selected.distinct().take(if (restoring) 1 else 8)
            passwords = List(files.size) { "" }
            preview = null
        }
    }
    LaunchedEffect(Unit) { task.run { id = mpcCoordinator.store.deviceId() } }
    val canEnterSecrets = restoring || allowSecretEntry {
        task.cancel()
        clearSecrets()
    }
    if (!canEnterSecrets) {
        body_lucian(stringResource(R.string.MpcVault_OfflineRequired))
        return
    }
    if (task.busy) {
        task.Progress()
        return
    }
    if (!restoring) {
        body_lucian(stringResource(R.string.MpcVault_OfflineWarning))
    }
    val secrets = recovered
    if (secrets != null) {
        DisposableEffect(secrets) {
            onDispose { secrets.forEach { it.fill(0) } }
        }
        LaunchedEffect(secrets) {
            repeat(60) {
                delay(1000)
                if (runCatching { requireOffline() }.isFailure) {
                    recovered = null
                    return@LaunchedEffect
                }
            }
            recovered = null
        }
        body_lucian(stringResource(R.string.MpcVault_RecoveryTimeout))
        val labels = if (recoveryChain.isEmpty()) listOf(stringResource(R.string.MpcVault_EcdsaScalar), stringResource(R.string.MpcVault_EddsaScalar), stringResource(R.string.MpcVault_ChainCode))
            else listOf(stringResource(R.string.MpcVault_ImportedScalar, recoveryChain))
        labels.forEachIndexed { i, label ->
            subhead2_grey(label)
            body_leah(secrets[i].toHexString())
        }
        VaultButton(stringResource(R.string.MpcVault_HideRecovery)) { recovered = null }
        return
    }
    if (encrypted.isNotEmpty()) {
        body_leah(stringResource(R.string.MpcVault_SaveShares))
        subhead2_grey(stringResource(R.string.MpcVault_SaveSharesHint))
        encrypted.forEachIndexed { index, data ->
            subhead2_grey(roster(id, peers)[index])
            ExportButton(if (index in saved) stringResource(R.string.MpcVault_SavedShare, index + 1) else stringResource(R.string.MpcVault_ExportShare, index + 1),
                "share-${index + 1}.thvault", { data.copyOf() }) { saved = saved + index }
        }
        VaultField(stringResource(R.string.MpcVault_FirstPassword), passphrase, true) { passphrase = it }
        VaultButton(stringResource(R.string.MpcVault_OpenLocal), saved.size == encrypted.size && passphrase.isNotEmpty()) {
            task.run {
                val password = passphrase.encodeToByteArray()
                passphrase = ""
                install(migration.importVault(encrypted.first(), password), "Thwallet Vault", false)
            }
        }
        task.Progress()
        return
    }
    if (mnemonic) {
        VaultField(stringResource(R.string.MpcVault_Mnemonic), words, secret = true, multiline = true) { words = it }
        VaultField(stringResource(R.string.MpcVault_Passphrase), passphrase, true) { passphrase = it }
    } else {
        if (restoring) subhead2_grey(stringResource(R.string.MpcVault_RestoreHint))
        if (restoring) DeviceId(id)
        val suffix = if (action == VaultAction.Vult) ".vult" else ".thvault"
        VaultButton(stringResource(R.string.MpcVault_ChooseFiles, suffix, files.size), secondary = true) {
            launcher.launch(arrayOf("*/*"))
        }
        files.forEachIndexed { i, uri ->
            subhead2_grey(uri.lastPathSegment.orEmpty().substringAfterLast('/'))
            VaultField(stringResource(R.string.MpcVault_FilePassword, i + 1), passwords[i], true) { value ->
                passwords = passwords.toMutableList().apply { set(i, value) }
                preview = null
            }
        }
    }
    when {
        restoring -> VaultButton(stringResource(R.string.MpcVault_RestoreShare), files.size == 1 && passwords.first().isNotEmpty()) {
            task.run {
                try {
                    withVaultDocuments(files, ::readDocument) { input ->
                        val password = passwords.single().encodeToByteArray()
                        passwords = listOf("")
                        install(migration.importVault(input.single(), password), "Thwallet Vault", false)
                    }
                } finally {
                    passwords = listOf("")
                }
            }
        }
        recovering -> {
            subhead2_grey(stringResource(R.string.MpcVault_RecoveryHint))
            subhead2_grey(stringResource(R.string.MpcVault_ChainHint))
            VaultField(stringResource(R.string.MpcVault_RecoveryChain), recoveryChain) { recoveryChain = it.trim().uppercase() }
            VaultButton(stringResource(R.string.MpcVault_Reveal), files.size >= 2 && passwords.none { it.isEmpty() }) {
                task.run {
                    try {
                        requireOffline()
                        withVaultDocuments(files, ::readDocument) { input ->
                            requireOffline()
                            val parts = input.mapIndexed { i, file -> VaultFile(file, passwords[i].encodeToByteArray()) }
                            passwords = List(files.size) { "" }
                            migration.recover(parts, recoveryChain.ifEmpty { null }) { roots ->
                                requireOffline()
                                recovered = roots.map { it.copyOf() }
                            }
                        }
                    } finally {
                        passwords = List(files.size) { "" }
                    }
                }
            }
        }
        else -> {
            if (!mnemonic) {
                subhead2_grey(stringResource(R.string.MpcVault_PreviewHint))
                VaultButton(stringResource(R.string.MpcVault_PreviewEth), files.size >= 2 && passwords[0] == passwords[1], true) {
                    task.run {
                        requireOffline()
                        withVaultDocuments(files.take(2), ::readDocument) { input ->
                            requireOffline()
                            preview = migration.vaultAddress("ETH", input, passwords[0].encodeToByteArray())
                        }
                    }
                }
                preview?.let { body_leah(it) }
            }
            QuorumPicker(quorum) { quorum = it }
            DeviceList(id, peers) { peers = it }
            val devices = roster(id, peers)
            repeat(quorum.second) { index ->
                VaultField(stringResource(R.string.MpcVault_DevicePassword, index + 1), outputPasswords[index], true) { value ->
                    outputPasswords = outputPasswords.toMutableList().apply { set(index, value) }
                }
            }
            val ready = devices.all { it.matches(Regex("[a-f0-9]{64}")) } && devices.size == quorum.second && devices.distinct().size == devices.size &&
                outputPasswords.take(quorum.second).all { it.isNotEmpty() } &&
                (if (mnemonic) words.isNotBlank() else files.size >= 2)
            VaultButton(stringResource(R.string.MpcVault_SplitButton), ready) {
                task.run {
                    try {
                        requireOffline()
                        withVaultDocuments(files, ::readDocument) { input ->
                            requireOffline()
                            val settings = ImportSettings("Thwallet Vault", devices, quorum.first.toUShort(),
                                outputPasswords.take(quorum.second).map { it.encodeToByteArray() })
                            outputPasswords = List(4) { "" }
                            encrypted = if (mnemonic) {
                                val phrase = words.trim().encodeToByteArray()
                                val extra = passphrase.encodeToByteArray()
                                words = ""
                                passphrase = ""
                                migration.importMnemonic(settings, phrase, extra)
                            } else {
                                val parts = input.mapIndexed { i, file -> VaultFile(file, passwords[i].encodeToByteArray()) }
                                passwords = List(files.size) { "" }
                                migration.importVult(settings, parts)
                            }
                        }
                    } finally {
                        clearSecrets()
                    }
                }
            }
        }
    }
    task.Progress()
}

/** An unvalidated Wi-Fi or local-only network still counts as connected. */
@Suppress("DEPRECATION")
private fun ConnectivityManager.isOffline(): Boolean =
    runCatching { activeNetwork == null && allNetworks.isEmpty() }.getOrDefault(false)

private fun requireOffline() {
    val manager = requireNotNull(App.instance.getSystemService(ConnectivityManager::class.java))
    check(manager.isOffline())
}

@Composable
private fun allowSecretEntry(clear: () -> Unit): Boolean {
    val gate = remember { OfflineEntryGate(clear) }
    DisposableEffect(gate) {
        val manager = App.instance.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = gate.update(offline = false)
            override fun onLost(network: Network) = gate.update(offline = manager?.isOffline() == true)
        }
        val registered = manager != null && runCatching {
            manager.registerNetworkCallback(
                NetworkRequest.Builder().clearCapabilities().build(), callback, Handler(Looper.getMainLooper())
            )
        }.isSuccess
        gate.update(offline = registered && manager.isOffline())
        onDispose {
            if (registered) runCatching { manager.unregisterNetworkCallback(callback) }
        }
    }
    return gate.allowed
}

private fun readDocument(uri: Uri): ByteArray {
    require(uri.scheme == "content")
    return readVaultBytes(requireNotNull(App.instance.contentResolver.openInputStream(uri)))
}
