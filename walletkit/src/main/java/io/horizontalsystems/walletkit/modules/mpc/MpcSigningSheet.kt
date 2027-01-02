package io.horizontalsystems.walletkit.modules.mpc

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.horizontalsystems.walletkit.R
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.core.LocalNetworkPermissionEffect
import io.horizontalsystems.walletkit.entities.AccountType
import io.horizontalsystems.walletkit.entities.accountType
import io.horizontalsystems.walletkit.entities.mpcCoordinator
import io.horizontalsystems.walletkit.entities.vault
import io.horizontalsystems.walletkit.mpc.DisplaySummary
import io.horizontalsystems.walletkit.mpc.MpcApproval
import io.horizontalsystems.walletkit.mpc.MpcSigningRequest
import io.horizontalsystems.walletkit.mpc.MpcTransportConfig
import io.horizontalsystems.walletkit.ui.compose.ComposeAppTheme
import io.horizontalsystems.walletkit.ui.compose.components.body_leah
import io.horizontalsystems.walletkit.ui.compose.components.subhead2_grey

@Composable
internal fun ActiveSigningSheet(locked: Boolean) {
    val request by mpcCoordinator.signingBus.active.collectAsState()
    val active = request ?: return
    val account = App.accountManager.activeAccount?.type as? AccountType.MpcVault
    if (locked || account == null || account.vaultId != active.vaultId) {
        LaunchedEffect(active) { active.cancel() }
        return
    }
    key(active) {
        LocalNetworkPermissionEffect(mpcCoordinator.transport == MpcTransportConfig.LocalLan) {}
        SigningSheet(account, active, null) { active.cancel() }
    }
}

@Composable
internal fun SignerPicker(account: AccountType.MpcVault, selected: List<Int>, update: (List<Int>) -> Unit) {
    val info = remember(account) { runCatching { account.vault() }.getOrNull() } ?: return
    val threshold = info.record.threshold
    subhead2_grey(stringResource(R.string.MpcVault_PickSigners, threshold - 1))
    info.parties.forEachIndexed { index, id ->
        if (index != info.localIndex) {
            val chosen = index in selected
            VaultButton(stringResource(R.string.MpcVault_DeviceShortId, index + 1, id.take(8), id.takeLast(8)),
                chosen || selected.size < threshold, secondary = !chosen) {
                update(if (chosen) selected - index else selected + index)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SigningSheet(account: AccountType.MpcVault, request: MpcSigningRequest?, qr: String?, close: () -> Unit) {
    val info = remember(account, request) { runCatching { account.vault() }.getOrNull() }
    if (info == null) {
        LaunchedEffect(account, request) { close() }
        return
    }
    val current = info.record.accountType()
    val task = rememberTask()
    val progress = request?.signing?.collectAsState()?.value
    val cosigning = request == null && mpcCoordinator.cosigner.signing.collectAsState().value
    val signing = task.signing || progress != null || cosigning
    var password by remember { mutableStateOf("") }
    var approval by remember { mutableStateOf<MpcApproval?>(null) }
    var signed by remember { mutableStateOf(false) }
    var signers by remember(info) { mutableStateOf(listOf(info.localIndex)) }
    val resumedCosign = remember { cosigning }
    // The last approval can arrive between composition and a tap or swipe. Only the
    // request can atomically decide whether a dismissal still beats native signing.
    fun cancelPending(): Boolean {
        if (request != null) {
            if (!request.cancel()) return false
        } else if (task.signing || mpcCoordinator.cosigner.signing.value) {
            return false
        }
        task.cancel()
        return true
    }
    fun dismiss() {
        // Cancelling an initiator request removes it from the bus and closes its sheet.
        if (cancelPending() && request == null) close()
    }
    DisposableEffect(Unit) {
        onDispose {
            cancelPending()
            approval?.close()
        }
    }
    ModalBottomSheet(
        onDismissRequest = ::dismiss,
        containerColor = ComposeAppTheme.colors.tyler,
        sheetGesturesEnabled = !signing,
        properties = ModalBottomSheetProperties(
            securePolicy = SecureFlagPolicy.SecureOn,
            shouldDismissOnBackPress = !signing,
            shouldDismissOnClickOutside = !signing
        ),
        sheetState = rememberModalBottomSheetState(
            skipPartiallyExpanded = true,
            confirmValueChange = { it != SheetValue.Hidden || cancelPending() }
        )
    ) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val review = approval
            body_leah(if (request == null) stringResource(R.string.MpcVault_Cosign) else stringResource(R.string.MpcVault_Sign))
            subhead2_grey("${current.description} · ${current.vaultId.take(12)}")
            when {
                signing -> Unit
                resumedCosign -> {
                    body_leah(stringResource(R.string.MpcVault_CheckHost))
                    VaultButton(stringResource(R.string.MpcVault_Done), click = close)
                }
                signed -> {
                    body_leah(stringResource(R.string.MpcVault_Signed))
                    VaultButton(stringResource(R.string.MpcVault_Done), click = close)
                }
                review == null && !task.busy -> {
                    if (request != null) {
                        body_leah(request.chainId)
                        SignerPicker(current, signers) { signers = it }
                    }
                    VaultField(stringResource(R.string.MpcVault_SharePassword), password, secret = true) { password = it }
                    VaultButton(stringResource(R.string.MpcVault_Verify), password.isNotEmpty() &&
                        (request == null || signers.size == current.threshold)) {
                        task.run {
                            val bytes = password.encodeToByteArray()
                            password = ""
                            approval = if (request == null) {
                                mpcCoordinator.cosigner.review(requireNotNull(qr), info.record, bytes)
                            } else mpcCoordinator.review(request, info.record, signers, bytes)
                        }
                    }
                }
                review != null && !task.busy -> {
                    VerifiedSummary(review.summary)
                    val cosigner = request == null
                    body_leah(stringResource(if (cosigner) R.string.MpcVault_ApproveWarning else R.string.MpcVault_InviteWarning))
                    VaultButton(stringResource(if (cosigner) R.string.MpcVault_Approve else R.string.MpcVault_ApproveAndInvite)) {
                        task.run(approve = cosigner) {
                            try {
                                review.approve { invitation -> task.qr = invitation }
                                signed = true
                            } finally {
                                review.close()
                                approval = null
                            }
                        }
                    }
                }
            }
            task.Progress(
                signingInProgress = signing,
                pendingQr = progress?.qr,
                waitingForApprovals = request != null && task.qr != null,
                onCancel = ::dismiss
            )
            if (!task.busy && !signed && !signing && !resumedCosign) {
                VaultButton(stringResource(R.string.MpcVault_Reject), secondary = true, click = ::dismiss)
            }
        }
    }
}

@Composable
private fun VerifiedSummary(summary: DisplaySummary) = with(summary) {
    body_leah(stringResource(R.string.MpcVault_Verified))
    subhead2_grey(stringResource(R.string.MpcVault_Units))
    val rows = listOf(stringResource(R.string.MpcVault_Network) to chainId, stringResource(R.string.MpcVault_Action) to action, stringResource(R.string.MpcVault_Recipient) to to.ifEmpty { stringResource(R.string.MpcVault_NoRecipient) },
        stringResource(R.string.MpcVault_Amount) to "$amount $asset", stringResource(R.string.MpcVault_Fee) to fee.ifEmpty { stringResource(R.string.MpcVault_NotEncoded) }, stringResource(R.string.MpcVault_Memo) to memo.ifEmpty { stringResource(R.string.MpcVault_None) }) +
        details + if (changeVerified) listOf(stringResource(R.string.MpcVault_Change) to "$changeAmount · $changeAddress") else emptyList()
    rows.forEach { (label, value) ->
        subhead2_grey(label)
        body_leah(value)
    }
}
