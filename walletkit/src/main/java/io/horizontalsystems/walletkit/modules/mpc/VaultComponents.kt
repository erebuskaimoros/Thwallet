package io.horizontalsystems.walletkit.modules.mpc

import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Text
import androidx.compose.material.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.horizontalsystems.walletkit.R
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import io.github.alexzhirkevich.qrose.rememberQrCodePainter
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.core.LocalNetworkAccess
import io.horizontalsystems.walletkit.core.LocalNetworkPermissionEffect
import io.horizontalsystems.walletkit.core.utils.ModuleField
import io.horizontalsystems.walletkit.entities.mpcCoordinator
import io.horizontalsystems.walletkit.mpc.MpcLanDiscovery
import io.horizontalsystems.walletkit.mpc.MpcReceiptDeliveryException
import io.horizontalsystems.walletkit.mpc.MpcTransportConfig
import io.horizontalsystems.walletkit.modules.qrscanner.QRScannerActivity
import io.horizontalsystems.walletkit.ui.compose.ComposeAppTheme
import io.horizontalsystems.walletkit.ui.compose.components.body_leah
import io.horizontalsystems.walletkit.ui.compose.components.body_lucian
import io.horizontalsystems.walletkit.ui.compose.components.subhead2_grey
import io.horizontalsystems.walletkit.uiv3.components.controls.ButtonVariant
import io.horizontalsystems.walletkit.uiv3.components.controls.HSButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class VaultTask(private val scope: CoroutineScope) {
    var busy by mutableStateOf(false)
        private set
    var errorRes by mutableStateOf<Int?>(null)
    var qr by mutableStateOf<String?>(null)
    private var job: Job? = null

    var signing by mutableStateOf(false)
        private set

    fun run(approve: Boolean = false, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        signing = approve
        errorRes = null
        // Commit synchronously with the tap. A delayed launch could race with a dismissal.
        val start = if (approve) CoroutineStart.UNDISPATCHED else CoroutineStart.DEFAULT
        job = scope.launch(start = start) {
            try {
                check(!App.pinComponent.isLocked)
                block()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: MpcReceiptDeliveryException) {
                errorRes = R.string.MpcVault_ReceiptDeliveryError
            } catch (_: Exception) {
                errorRes = if (approve) R.string.MpcVault_SigningError
                    else R.string.MpcVault_Error
            } finally {
                signing = false
                busy = false
                qr = null
            }
        }
    }

    fun cancel() {
        if (!signing) job?.cancel()
    }
}

@Composable
internal fun rememberTask(): VaultTask {
    val scope = rememberCoroutineScope()
    return remember(scope) { VaultTask(scope) }
}

@Composable
internal fun VaultTask.Progress(
    signingInProgress: Boolean = signing,
    pendingQr: String? = null,
    rotating: Boolean = false,
    waitingForApprovals: Boolean = false,
    onCancel: () -> Unit = { cancel() }
) {
    errorRes?.let { body_lucian(stringResource(it)) }
    if (busy || signingInProgress) {
        if (signingInProgress) body_leah(stringResource(R.string.MpcVault_Committed))
        (pendingQr ?: qr)?.let {
            VaultQr(it)
            subhead2_grey(stringResource(R.string.MpcVault_QrWarning))
        }
        if (rotating) {
            body_leah(stringResource(R.string.MpcVault_RotationProgress))
        } else if (!signingInProgress) {
            body_leah(stringResource(if (waitingForApprovals) R.string.MpcVault_WaitingForApprovals else R.string.MpcVault_Working))
            VaultButton(stringResource(R.string.MpcVault_Cancel), secondary = true, click = onCancel)
        }
    }
}

@Composable
internal fun VaultButton(title: String, enabled: Boolean = true, secondary: Boolean = false, click: () -> Unit) {
    HSButton(Modifier.fillMaxWidth(), title = title, enabled = enabled,
        variant = if (secondary) ButtonVariant.Secondary else ButtonVariant.Primary, onClick = click)
}

@Composable
internal fun VaultField(label: String, value: String, secret: Boolean = false, multiline: Boolean = false,
                        update: (String) -> Unit) {
    val colors = ComposeAppTheme.colors
    OutlinedTextField(
        modifier = Modifier.fillMaxWidth(),
        value = value,
        label = { Text(label) },
        onValueChange = update,
        singleLine = !multiline,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text),
        colors = TextFieldDefaults.outlinedTextFieldColors(
            textColor = colors.leah, cursorColor = colors.jacob, focusedBorderColor = colors.jacob,
            focusedLabelColor = colors.jacob, unfocusedBorderColor = colors.grey, unfocusedLabelColor = colors.grey
        )
    )
}

@Composable
internal fun VaultQr(text: String) {
    Image(rememberQrCodePainter(text), stringResource(R.string.MpcVault_ScanOther),
        Modifier.fillMaxWidth().aspectRatio(1f).background(Color.White).padding(20.dp))
}

@Composable
internal fun ScanButton(title: String, onCode: (String) -> Unit) {
    val context = LocalContext.current
    val scanner = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && !App.pinComponent.isLocked) {
            result.data?.getStringExtra(ModuleField.SCAN_ADDRESS)?.let(onCode)
        }
    }
    VaultButton(title, secondary = true) { scanner.launch(QRScannerActivity.getScanQrIntent(context, true)) }
}

@Composable
internal fun TransportSettings(discover: Boolean = false): Boolean {
    var savedRelay by remember { mutableStateOf(mpcCoordinator.transport) }
    var relay by remember { mutableStateOf((mpcCoordinator.transport as? MpcTransportConfig.Relay)?.baseUrl) }
    val local = relay == null
    var grantVersion by remember { mutableIntStateOf(0) }
    LocalNetworkPermissionEffect(needed = local, onGranted = { grantVersion++ })
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        HSButton(Modifier.weight(1f), title = stringResource(R.string.MpcVault_LocalLan),
            variant = if (local) ButtonVariant.Primary else ButtonVariant.Secondary) {
            savedRelay = MpcTransportConfig.LocalLan
            relay = null
            mpcCoordinator.transport = MpcTransportConfig.LocalLan
        }
        HSButton(Modifier.weight(1f), title = stringResource(R.string.MpcVault_CustomRelay),
            variant = if (!local) ButtonVariant.Primary else ButtonVariant.Secondary) { relay = relay.orEmpty() }
    }
    if (local && discover) NearbyVaults(grantVersion)
    relay?.let { url ->
        VaultField(stringResource(R.string.MpcVault_RelayUrl), url) { relay = it }
        val config = runCatching { MpcTransportConfig.Relay(url) }.getOrNull()
        val saved = config != null && config == savedRelay
        VaultButton(if (saved) stringResource(R.string.MpcVault_RelaySaved) else stringResource(R.string.MpcVault_SaveRelay), config != null && !saved) {
            mpcCoordinator.transport = checkNotNull(config)
            savedRelay = config
        }
        if (!saved) subhead2_grey(stringResource(R.string.MpcVault_RelayHint))
    }
    return local || relay == (savedRelay as? MpcTransportConfig.Relay)?.baseUrl
}

@Composable
private fun NearbyVaults(grantVersion: Int) {
    val context = LocalContext.current
    if (Build.VERSION.SDK_INT >= LocalNetworkAccess.MIN_SDK &&
        ContextCompat.checkSelfPermission(context, LocalNetworkAccess.PERMISSION) != PackageManager.PERMISSION_GRANTED
    ) {
        subhead2_grey(stringResource(R.string.MpcVault_Permission))
        return
    }
    val discovery = remember(context, grantVersion) { runCatching { MpcLanDiscovery(context) }.getOrNull() }
    if (discovery == null) {
        subhead2_grey(stringResource(R.string.MpcVault_DiscoveryUnavailable))
        return
    }
    DisposableEffect(discovery) {
        discovery.discover()
        onDispose { discovery.close() }
    }
    val services by discovery.services.collectAsState()
    val nearby = services
    when {
        nearby == null -> subhead2_grey(stringResource(R.string.MpcVault_DiscoveryFailed))
        nearby.isEmpty() -> subhead2_grey(stringResource(R.string.MpcVault_Searching))
        else -> {
            body_leah(stringResource(R.string.MpcVault_Nearby))
            nearby.sorted().forEach { subhead2_grey(it) }
            subhead2_grey(stringResource(R.string.MpcVault_UnverifiedNames))
        }
    }
}

@Composable
internal fun StellarSettings() {
    var saved by remember { mutableStateOf(mpcCoordinator.stellarHorizon.orEmpty()) }
    var url by remember { mutableStateOf(saved) }
    body_leah(stringResource(R.string.MpcVault_Stellar))
    subhead2_grey(stringResource(R.string.MpcVault_StellarHint))
    VaultField(stringResource(R.string.MpcVault_HorizonUrl), url) { url = it }
    val valid = url.isEmpty() || runCatching { io.horizontalsystems.walletkit.mpc.requireHttpsOrigin(url) }.isSuccess
    VaultButton(if (url.isEmpty()) stringResource(R.string.MpcVault_ClearHorizon) else stringResource(R.string.MpcVault_SaveHorizon), valid && saved != url, true) {
        mpcCoordinator.stellarHorizon = url.ifEmpty { null }
        saved = url
    }
}

@Composable
internal fun DeviceId(id: String) {
    var visible by remember { mutableStateOf(false) }
    subhead2_grey(stringResource(R.string.MpcVault_PublicId))
    SelectionContainer { body_leah(id) }
    VaultButton(if (visible) stringResource(R.string.MpcVault_HideId) else stringResource(R.string.MpcVault_ShowId), id.isNotEmpty(), true) { visible = !visible }
    if (visible) VaultQr(id)
}

@Composable
internal fun QuorumPicker(selected: Pair<Int, Int>, change: (Pair<Int, Int>) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (quorum in listOf(2 to 2, 2 to 3, 3 to 4)) {
            HSButton(Modifier.weight(1f), title = stringResource(R.string.MpcVault_Quorum, quorum.first, quorum.second),
                variant = if (selected == quorum) ButtonVariant.Primary else ButtonVariant.Secondary) { change(quorum) }
        }
    }
}

@Composable
internal fun DeviceList(id: String, peers: String, update: (String) -> Unit) {
    DeviceId(id)
    subhead2_grey(stringResource(R.string.MpcVault_VerifyIds))
    VaultField(stringResource(R.string.MpcVault_OtherIds), peers, multiline = true, update = update)
    ScanButton(stringResource(R.string.MpcVault_ScanId)) { if (it.matches(Regex("[0-9a-f]{64}"))) update((peers + "\n" + it).trim()) }
}

internal fun roster(id: String, peers: String) = listOf(id) + peers.lines().map { it.trim() }.filter { it.isNotEmpty() }

@Composable
internal fun ExportButton(title: String, filename: String, data: suspend () -> ByteArray, saved: () -> Unit = {}) {
    val task = rememberTask()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) task.run {
            // Take an owned snapshot so disposal cannot wipe an export mid-write.
            val bytes = data()
            try {
                withContext(Dispatchers.IO) {
                    requireNotNull(App.instance.contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
                }
                saved()
            } finally {
                bytes.fill(0)
            }
        }
    }
    VaultButton(title, !task.busy) { launcher.launch(filename) }
    task.Progress()
}
