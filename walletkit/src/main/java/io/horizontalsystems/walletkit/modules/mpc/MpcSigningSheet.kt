package io.horizontalsystems.walletkit.modules.mpc

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Divider
import androidx.compose.material.Text
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import io.horizontalsystems.walletkit.R
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.core.LocalNetworkPermissionEffect
import io.horizontalsystems.walletkit.entities.AccountType
import io.horizontalsystems.walletkit.entities.accountType
import io.horizontalsystems.walletkit.entities.mpcCoordinator
import io.horizontalsystems.walletkit.entities.vault
import io.horizontalsystems.walletkit.mpc.CosmosReview
import io.horizontalsystems.walletkit.mpc.DisplaySummary
import io.horizontalsystems.walletkit.mpc.MpcApproval
import io.horizontalsystems.walletkit.mpc.MpcSigningRequest
import io.horizontalsystems.walletkit.mpc.MpcTransportConfig
import io.horizontalsystems.walletkit.ui.compose.ComposeAppTheme
import io.horizontalsystems.walletkit.ui.compose.components.body_leah
import io.horizontalsystems.walletkit.ui.compose.components.headline2_leah
import io.horizontalsystems.walletkit.ui.compose.components.subhead2_grey
import io.horizontalsystems.walletkit.ui.compose.components.subheadSB_leah
import io.horizontalsystems.walletkit.uiv3.components.cell.CellGroup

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
                    if (review.returnsRelayReceipt) {
                        body_leah(stringResource(R.string.MpcVault_RelayReceipt))
                    }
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
    val cosmos = cosmosReview
    if (cosmos == null) {
        ReviewField(stringResource(R.string.MpcVault_Network), chainId)
        ReviewField(stringResource(R.string.MpcVault_Action), action)
        ReviewField(stringResource(R.string.MpcVault_Recipient), to.ifEmpty { stringResource(R.string.MpcVault_NoRecipient) })
        ReviewField(stringResource(R.string.MpcVault_Amount), "$amount $asset")
        ReviewField(stringResource(R.string.MpcVault_Fee), fee.ifEmpty { stringResource(R.string.MpcVault_NotEncoded) })
        ReviewField(stringResource(R.string.MpcVault_Memo), memo.ifEmpty { stringResource(R.string.MpcVault_None) })
        (details + additionalOutputs).forEach { (label, value) -> ReviewField(label, value) }
    } else {
        CosmosReviewCard(chainId, memo, cosmos)
    }
    if (changeVerified) ReviewField(stringResource(R.string.MpcVault_Change), "$changeAmount · $changeAddress")
}

@Composable
private fun ReviewField(label: String, value: String) {
    Column {
        subhead2_grey(label)
        body_leah(value)
    }
}

@Composable
private fun CosmosReviewCard(chainId: String, memo: String, review: CosmosReview) {
    val multiple = review.messages.size > 1
    val none = stringResource(R.string.MpcVault_None)
    val absent = stringResource(R.string.MpcVault_NotEncoded)
    CellGroup {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            headline2_leah(stringResource(if (multiple) R.string.MpcVault_MultiMessage else R.string.MpcVault_ContractExecution))
            ReviewField(stringResource(R.string.MpcVault_Network), chainId)
            ReviewField(stringResource(R.string.MpcVault_From), review.from.ifEmpty { absent })
            review.messages.forEachIndexed { index, message ->
                if (multiple) {
                    Divider(color = ComposeAppTheme.colors.blade)
                    subheadSB_leah(stringResource(R.string.MpcVault_MessageIndex, index + 1, review.messages.size, index))
                    ReviewField(stringResource(R.string.MpcVault_MessageType), message.type)
                }
                ReviewField(stringResource(R.string.MpcVault_Action), message.action.ifEmpty { none })
                val preview = message.executeMsg
                if (preview != null) {
                    ReviewField(stringResource(R.string.MpcVault_Contract), message.target)
                    ReviewField(stringResource(R.string.MpcVault_Funds), message.funds.joinToString("\n").ifEmpty { none })
                    ExecutePayload(preview, message.executeMsgFull)
                } else {
                    ReviewField(stringResource(R.string.MpcVault_Recipient),
                        message.target.ifEmpty { stringResource(R.string.MpcVault_NoRecipient) })
                    ReviewField(stringResource(R.string.MpcVault_Amount), message.amount)
                    if (message.memo.isNotEmpty()) ReviewField(stringResource(R.string.MpcVault_Memo), message.memo)
                }
                message.details.forEach { (label, value) -> ReviewField(label, value) }
            }
            Divider(color = ComposeAppTheme.colors.blade)
            ReviewField(stringResource(R.string.MpcVault_TransactionMemo), memo.ifEmpty { none })
            ReviewField(stringResource(R.string.MpcVault_GasLimit), review.gasLimit.ifEmpty { absent })
            ReviewField(stringResource(R.string.MpcVault_Fee), review.fee.ifEmpty { absent })
            ReviewField(stringResource(R.string.MpcVault_Sequence), review.sequence.ifEmpty { absent })
            ReviewField(stringResource(R.string.MpcVault_AccountNumber), review.account.ifEmpty { absent })
            ReviewField(stringResource(R.string.MpcVault_Timeout), review.timeout.ifEmpty { absent })
            review.otherDetails.forEach { (label, value) -> ReviewField(label, value) }
        }
    }
}

@Composable
private fun ExecutePayload(preview: String, full: String?) {
    var expanded by remember(preview, full) { mutableStateOf(false) }
    Column {
        subhead2_grey(stringResource(R.string.MpcVault_Payload))
        // Preserve the verifier's exact numeric tokens, including integers a Double would round.
        Text(
            text = if (expanded && full != null) full else preview,
            style = ComposeAppTheme.typography.subheadR.copy(fontFamily = FontFamily.Monospace, textDirection = TextDirection.Ltr),
            color = ComposeAppTheme.colors.leah
        )
    }
    if (full != null) {
        VaultButton(stringResource(if (expanded) R.string.MpcVault_ShowPreview else R.string.MpcVault_ShowFull),
            secondary = true) { expanded = !expanded }
    }
}
