package io.horizontalsystems.walletkit.entities

import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.TokenType
import io.horizontalsystems.walletkit.core.stats.statAccountType
import io.horizontalsystems.walletkit.core.storage.AccountRecord
import io.horizontalsystems.walletkit.core.storage.AccountsDao
import io.horizontalsystems.walletkit.core.storage.AccountsStorage
import io.horizontalsystems.walletkit.modules.backuplocal.BackupLocalModule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/**
 * Every signing gate in the app keys off [AccountType.isWatchAccountType], so what it answers
 * for each account type is the one thing worth pinning down: a type wrongly reported as
 * watch-only loses features, and one wrongly reported as signing offers actions it cannot do.
 */
class AccountTypeWatchAccountTest {

    @Test
    fun addressOnlyTypesAreWatchAccounts() {
        val addressOnly = listOf(
            AccountType.EvmAddress("0x0"),
            AccountType.SolanaAddress("solana"),
            AccountType.TronAddress("tron"),
            AccountType.TonAddress("ton"),
            AccountType.StellarAddress("stellar"),
            AccountType.XrpAddress("xrp"),
            AccountType.ThorchainAddress("thor1"),
            AccountType.MayachainAddress("maya1"),
            AccountType.CosmosAddress("cosmos1"),
            AccountType.BitcoinAddress("bc1", BlockchainType.Bitcoin, TokenType.Native),
            AccountType.MoneroWatchAccount("monero", "viewKey", 0),
        )

        addressOnly.forEach {
            assertTrue(it.javaClass.simpleName, it.isWatchAccountType)
        }
    }

    @Test
    fun typesHoldingKeyMaterialAreNotWatchAccounts() {
        val signing = listOf(
            AccountType.Mnemonic(List(12) { "word" }, ""),
            AccountType.MoneroMnemonic(List(25) { "word" }, ""),
            AccountType.EvmPrivateKey(BigInteger.ONE),
            AccountType.TronPrivateKey(BigInteger.ONE),
            AccountType.StellarSecretKey("secret"),
        )

        signing.forEach {
            assertFalse(it.javaClass.simpleName, it.isWatchAccountType)
        }
    }

    /** A passkey signs through the credential, so it keeps every signing entry point. */
    @Test
    fun passkeyIsNotAWatchAccount() {
        assertFalse(AccountType.Passkey("credential").isWatchAccountType)
    }

    /** The one type that is watch-only or not depending on its value rather than its class. */
    @Test
    fun extendedKeyIsAWatchAccountOnlyWhenPublic() {
        assertFalse("xprv", AccountType.HdExtendedKey(XPRV).isWatchAccountType)
        assertTrue("xpub", AccountType.HdExtendedKey(XPUB).isWatchAccountType)
    }

    @Test
    fun cosmosAddressWatchAccountPersistsAndRoundTripsAsCosmosAddress() {
        val address = "cosmos19rl4cm2hmr8afy4kldpxz3fka4jguq0auqdal4"
        val accountType = AccountType.CosmosAddress(address)

        assertTrue(accountType.isWatchAccountType)
        assertEquals(address, accountType.watchAccountAddress)
        assertEquals("cosmos_address", accountType.statAccountType)

        // Backup serialization round-trip
        assertEquals("cosmos_address", BackupLocalModule.getAccountTypeString(accountType))
        val encoded = BackupLocalModule.getDataForEncryption(accountType)
        assertEquals(accountType, BackupLocalModule.getAccountTypeFromData("cosmos_address", encoded))

        // Room AccountsStorage persistence round-trip
        val records = mutableListOf<AccountRecord>()
        val fakeDao = object : AccountsDao {
            override fun insert(accountRow: AccountRecord) {
                records.removeAll { it.id == accountRow.id }
                records.add(accountRow)
            }
            override fun update(accountRow: AccountRecord) = insert(accountRow)
            override fun delete(id: String) { records.removeAll { it.id == id } }
            override fun updateLevels(accountIds: List<String>, level: Int) = Unit
            override fun updateMaxLevel(level: Int) = Unit
            override fun getAll(accountsMinLevel: Int): List<AccountRecord> = records.filter { it.level >= accountsMinLevel }
            override fun getDeletedIds(): List<String> = emptyList()
            override fun getTotalCount(): Int = records.size
            override fun deleteAll() = records.clear()
            override fun clearDeleted() = Unit
            override fun getActiveAccount(level: Int): ActiveAccount? = null
            override fun insertActiveAccount(activeAccount: ActiveAccount) = Unit
            override fun deleteActiveAccount(level: Int) = Unit
        }
        val storage = AccountsStorage { fakeDao }
        val account = Account(
            id = "cosmos-watch-1",
            name = "Cosmos Watch",
            type = accountType,
            origin = AccountOrigin.Restored,
            level = 0,
            isBackedUp = true,
        )
        storage.save(account)

        assertEquals(1, records.size)
        assertEquals("cosmos_address", records.single().type)
        val restored = storage.allAccounts(0)
        assertEquals(1, restored.size)
        assertEquals(accountType, restored.single().type)
    }

    companion object {
        // BIP-32 test vector 1, master key (depth 0; HDExtendedKey rejects any depth but 0 and 3)
        private const val XPRV =
            "xprv9s21ZrQH143K3QTDL4LXw2F7HEK3wJUD2nW2nRk4stbPy6cq3jPPqjiChkVvvNKmPGJxWUtg6LnF5kejMRNNU3TGtRBeJgk33yuGBxrMPHi"
        private const val XPUB =
            "xpub661MyMwAqRbcFtXgS5sYJABqqG9YLmC4Q1Rdap9gSE8NqtwybGhePY2gZ29ESFjqJoCu1Rupje8YtGqsefD265TMg7usUDFdp6W1EGMcet8"
    }
}
