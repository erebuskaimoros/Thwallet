package io.horizontalsystems.walletkit.modules.mpc

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.horizontalsystems.walletkit.R
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.TokenQuery
import io.horizontalsystems.marketkit.models.TokenType
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.entities.Account
import io.horizontalsystems.walletkit.entities.AccountOrigin
import io.horizontalsystems.walletkit.entities.AccountType
import io.horizontalsystems.walletkit.entities.accountType
import io.horizontalsystems.walletkit.entities.mpcCoordinator
import io.horizontalsystems.walletkit.entities.record
import io.horizontalsystems.walletkit.entities.vault
import io.horizontalsystems.walletkit.entities.withInstalledShare
import io.horizontalsystems.walletkit.modules.manageaccounts.ManageAccountsModule
import io.horizontalsystems.walletkit.modules.nav3.HSNavigation
import io.horizontalsystems.walletkit.modules.nav3.HSPage
import io.horizontalsystems.walletkit.mpc.MpcInvitation
import io.horizontalsystems.walletkit.mpc.MpcVaultInfo
import io.horizontalsystems.walletkit.ui.compose.components.body_leah
import io.horizontalsystems.walletkit.ui.compose.components.body_lucian
import io.horizontalsystems.walletkit.ui.compose.components.subhead2_grey
import io.horizontalsystems.walletkit.uiv3.components.HSScaffold
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

@Serializable
enum class VaultAction(@param:androidx.annotation.StringRes val titleRes: Int) {
    Create(R.string.MpcVault_Create), Join(R.string.MpcVault_Join), Import(R.string.MpcVault_Import),
    Restore(R.string.MpcVault_Restore), Vult(R.string.MpcVault_Migrate), Mnemonic(R.string.MpcVault_Split),
    Settings(R.string.MpcVault_Settings), Rotate(R.string.MpcVault_Rotate), Recover(R.string.MpcVault_Recover),
    Cosign(R.string.MpcVault_Cosign), Resume(R.string.MpcVault_Resume)
}

@Serializable
data class MpcVaultPage(
    val action: VaultAction,
    val accountId: String? = null,
    val input: ManageAccountsModule.Input? = null
) : HSPage(screenshotEnabled = false) {
    // The QR contains a session key. Do not serialize it into saved navigation state.
    @Transient
    internal var scanned: String? = null

    @Composable
    override fun GetContent(navigation: HSNavigation) {
        val locked by App.pinComponent.isLockedFlow.collectAsState()
        if (locked) return
        var step by remember { mutableStateOf(action) }
        var installed by remember { mutableStateOf<Account?>(null) }
        val account = (installed?.id ?: accountId)?.let { App.accountManager.account(it) }
        val vault = account?.type as? AccountType.MpcVault
        fun finish() {
            if (input == null) navigation.removeLastOrNull()
            else navigation.removeLastUntil(input.popOffOnSuccess, input.popOffInclusive)
        }
        fun install(info: MpcVaultInfo, name: String, created: Boolean) {
            installed = saveAccount(info, name, created)
            step = VaultAction.Settings
        }
        fun back() {
            if (step == action || installed != null && step == VaultAction.Settings) finish()
            else step = if (installed != null) VaultAction.Settings else action
        }
        HSScaffold(title = stringResource(step.titleRes), onBack = { back() }) {
            key(step) {
                Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    subhead2_grey(stringResource(R.string.MpcVault_Experimental))
                    when (step) {
                        VaultAction.Create -> {
                            VaultButton(stringResource(R.string.MpcVault_Join), secondary = true) { step = VaultAction.Join }
                            SetupVault(null, ::install)
                        }
                        VaultAction.Join, VaultAction.Cosign -> JoinVault(scanned, vault, step == VaultAction.Cosign, ::install, ::finish)
                        VaultAction.Settings -> {
                            if (account != null && vault != null) {
                                Settings(account, vault) { step = it }
                                VaultButton(stringResource(R.string.MpcVault_Done), secondary = true) { finish() }
                            }
                        }
                        VaultAction.Import -> {
                            for (item in listOf(VaultAction.Restore, VaultAction.Join, VaultAction.Vult,
                                    VaultAction.Mnemonic, VaultAction.Recover, VaultAction.Resume)) {
                                VaultButton(stringResource(item.titleRes), secondary = item != VaultAction.Restore) { step = item }
                            }
                        }
                        VaultAction.Rotate -> if (vault != null) SetupVault(vault, ::install)
                        VaultAction.Resume -> ResumeRotation(::install)
                        VaultAction.Restore, VaultAction.Vult, VaultAction.Mnemonic, VaultAction.Recover ->
                            ShareWizard(step, ::install)
                    }
                }
            }
        }
    }
}

private fun saveAccount(info: MpcVaultInfo, name: String, created: Boolean): Account {
    val type = info.record.accountType()
    val existing = App.accountManager.accounts.firstOrNull { (it.type as? AccountType.MpcVault)?.vaultId == type.vaultId }
    if (existing != null) {
        val updated = existing.withInstalledShare(info.record)
        if (existing.type != updated.type || existing.hasAnyBackup) App.accountManager.update(updated)
        mpcCoordinator.store.reconcile(info.record) { require(it == info.record) }
        App.walletManager.refreshVaultAdapters(updated)
        return updated
    }
    val origin = if (created) AccountOrigin.Created else AccountOrigin.Restored
    val account = App.accountFactory.account(name.ifBlank { "Thwallet Vault" }, type, origin, false, false)
    App.accountManager.save(account)
    mpcCoordinator.store.reconcile(info.record) { require(it == info.record) }
    App.walletActivator.activateWallets(account, listOf(
        TokenQuery(BlockchainType.Bitcoin, TokenType.Derived(TokenType.Derivation.Bip84)),
        TokenQuery(BlockchainType.Ethereum, TokenType.Native),
        TokenQuery(BlockchainType.Thorchain, TokenType.Native)
    ))
    return account
}

@Composable
private fun ResumeRotation(install: (MpcVaultInfo, String, Boolean) -> Unit) {
    val task = rememberTask()
    var id by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    if (!task.busy) {
        body_leah(stringResource(R.string.MpcVault_ResumeHint))
        VaultField(stringResource(R.string.MpcVault_VaultId), id) { id = it.trim() }
        VaultField(stringResource(R.string.MpcVault_LocalPassword), password, secret = true) { password = it }
        VaultButton(stringResource(R.string.MpcVault_ResumeButton), id.matches(Regex("[a-f0-9]{64}")) && password.isNotEmpty()) {
            task.run {
                val bytes = password.encodeToByteArray()
                password = ""
                val info = mpcCoordinator.store.resumeRotation(id, bytes)
                install(info, "Thwallet Vault", false)
            }
        }
    }
    task.Progress()
}

@Composable
private fun Settings(account: Account, vault: AccountType.MpcVault, open: (VaultAction) -> Unit) {
    subhead2_grey(vault.vaultId)
    val info = remember(vault) { runCatching { vault.vault() }.getOrNull() }
    if (info == null) {
        body_lucian(stringResource(R.string.MpcVault_MissingShare))
        VaultButton(stringResource(R.string.MpcVault_ImportFile)) { open(VaultAction.Restore) }
        return
    }
    body_leah(info.record.accountType().description)
    body_leah(stringResource(R.string.MpcVault_DeviceNumber, info.localIndex + 1))
    var saved by remember(info) { mutableStateOf(account.isFileBackedUp && vault.record() == info.record) }
    subhead2_grey(stringResource(R.string.MpcVault_BackupHint))
    ExportButton(stringResource(R.string.MpcVault_ExportFile), "vault-${info.localIndex + 1}.thvault",
        { mpcCoordinator.migration.export(vault.vaultId) }) {
        App.accountManager.account(account.id)?.let { App.accountManager.update(it.copy(isFileBackedUp = true)) }
        saved = true
    }
    if (saved) body_leah(stringResource(R.string.MpcVault_Exported))
    VaultButton(stringResource(R.string.MpcVault_Cosign)) { open(VaultAction.Cosign) }
    VaultButton(stringResource(R.string.MpcVault_Rotate), secondary = true) { open(VaultAction.Rotate) }
    VaultButton(stringResource(R.string.MpcVault_JoinRotation), secondary = true) { open(VaultAction.Join) }
    VaultButton(stringResource(R.string.MpcVault_Recover), secondary = true) { open(VaultAction.Recover) }
    body_leah(stringResource(R.string.MpcVault_Transport))
    TransportSettings()
    StellarSettings()
    DeviceId(info.parties[info.localIndex])
}

@Composable
private fun SetupVault(old: AccountType.MpcVault?, install: (MpcVaultInfo, String, Boolean) -> Unit) {
    val task = rememberTask()
    var id by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("Thwallet Vault") }
    var peers by remember { mutableStateOf("") }
    var quorum by remember { mutableStateOf(2 to 2) }
    var password by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    var joined by remember { mutableStateOf(0) }
    var dealers by remember { mutableStateOf(listOfNotNull(old?.vault()?.localIndex)) }
    LaunchedEffect(Unit) { task.run { id = mpcCoordinator.store.deviceId() } }
    if (!task.busy) {
        if (old != null) {
            body_lucian(stringResource(R.string.MpcVault_RotateWarning))
            SignerPicker(old, dealers) { dealers = it }
            body_leah(stringResource(R.string.MpcVault_NewRoster))
        } else VaultField(stringResource(R.string.MpcVault_Name), name) { name = it }
        QuorumPicker(quorum) { quorum = it }
        DeviceList(id, peers) { peers = it }
        val transportReady = TransportSettings()
        VaultField(if (old == null) stringResource(R.string.MpcVault_NewPassword) else stringResource(R.string.MpcVault_CurrentPassword), password, true) { password = it }
        if (old == null) VaultField(stringResource(R.string.MpcVault_RepeatPassword), confirmation, true) { confirmation = it }
        val devices = roster(id, peers)
        val valid = transportReady && devices.all { it.matches(Regex("[a-f0-9]{64}")) } && id.isNotEmpty() && name.isNotBlank() && devices.distinct().size == quorum.second &&
            devices.size == quorum.second && password.isNotEmpty() &&
            (if (old == null) password == confirmation else dealers.size == old.vault().record.threshold)
        VaultButton(stringResource(R.string.MpcVault_ShowInvite), valid) {
            task.run {
                val bytes = password.encodeToByteArray()
                password = ""
                confirmation = ""
                val migration = mpcCoordinator.migration
                val result = if (old == null) {
                    migration.create(name, devices, quorum.first, bytes, { task.qr = it }, { joined = it })
                } else migration.rotate(old.record(), name, dealers, devices, quorum.first, bytes) { task.qr = it }
                install(requireNotNull(result), name, old == null)
            }
        }
    }
    if (task.qr != null && old == null) body_leah(stringResource(R.string.MpcVault_Joined, joined, quorum.second))
    task.Progress(rotating = old != null && task.qr != null)
}

@Composable
private fun JoinVault(scanned: String?, vault: AccountType.MpcVault?, cosignOnly: Boolean,
                      install: (MpcVaultInfo, String, Boolean) -> Unit, close: () -> Unit) {
    val task = rememberTask()
    var qr by remember { mutableStateOf(scanned.orEmpty()) }
    var invite by remember { mutableStateOf<MpcInvitation?>(null) }
    var device by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var retired by remember { mutableStateOf(false) }
    var signing by remember { mutableStateOf<AccountType.MpcVault?>(null) }
    suspend fun inspect() {
        val pending = mpcCoordinator.invitation(qr.trim())
        require(!cosignOnly || pending.operation == "sign")
        if (pending.operation == "sign") {
            signing = (vault ?: App.accountManager.accounts.mapNotNull { it.type as? AccountType.MpcVault }
                .singleOrNull { it.vaultId == pending.vaultId })?.also {
                require(it.vaultId == pending.vaultId)
                it.vault()
            } ?: error("Vault not found")
        } else invite = pending
    }
    LaunchedEffect(Unit) {
        task.run {
            device = mpcCoordinator.store.deviceId()
            if (qr.isNotBlank()) inspect()
        }
    }
    val pending = invite
    val selected = signing
    when {
        selected != null -> SigningSheet(selected, null, qr.trim(), close)
        retired -> {
            body_leah(stringResource(R.string.MpcVault_Retired))
            VaultButton(stringResource(R.string.MpcVault_Done), click = close)
        }
        pending != null && !task.busy -> {
            val operation = stringResource(
                if (pending.operation == "keygen") R.string.MpcVault_Create else R.string.MpcVault_Rotate
            )
            body_leah(stringResource(R.string.MpcVault_InvitationInfo, pending.name, operation,
                pending.threshold, pending.recipients.size))
            subhead2_grey(pending.endpoint)
            pending.fingerprint?.let { subhead2_grey(stringResource(R.string.MpcVault_Fingerprint, it)) }
            body_leah(stringResource(R.string.MpcVault_VerifyRoster))
            pending.peers.forEachIndexed { index, peer ->
                val role = stringResource(if (peer in pending.recipients) R.string.MpcVault_Recipient else R.string.MpcVault_Retiring)
                subhead2_grey("${index + 1} · $role\n$peer")
            }
            VaultField(stringResource(R.string.MpcVault_LocalPassword), password, true) { password = it }
            VaultButton(stringResource(R.string.MpcVault_JoinRoster), password.isNotEmpty()) {
                task.run {
                    val bytes = password.encodeToByteArray()
                    password = ""
                    val result = mpcCoordinator.migration.join(pending, bytes)
                    if (result == null) retired = true else install(result, pending.name, pending.operation == "keygen")
                }
            }
            VaultButton(stringResource(R.string.MpcVault_Reject), secondary = true, click = close)
        }
        !task.busy -> {
            DeviceId(device)
            val transportReady = TransportSettings(discover = true)
            VaultField(stringResource(R.string.MpcVault_Paste), qr, secret = true) { qr = it }
            if (transportReady) ScanButton(stringResource(R.string.MpcVault_ScanInvite)) { qr = it; task.run { inspect() } }
            VaultButton(stringResource(R.string.MpcVault_ReviewInvite), transportReady && qr.isNotBlank()) { task.run { inspect() } }
        }
    }
    task.Progress(rotating = pending?.operation == "reshare")
}
