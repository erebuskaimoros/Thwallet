package io.horizontalsystems.walletkit.modules.multiswap.providers

import io.horizontalsystems.marketkit.models.Blockchain
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.Coin
import io.horizontalsystems.marketkit.models.Token
import io.horizontalsystems.marketkit.models.TokenType
import io.horizontalsystems.walletkit.modules.multiswap.providers.UnstoppableAPI.Response.Delivery
import io.horizontalsystems.walletkit.modules.multiswap.providers.UnstoppableAPI.Response.Execution
import io.horizontalsystems.walletkit.modules.multiswap.sendtransaction.SendTransactionData
import io.horizontalsystems.xrpkit.XrpKit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.math.BigDecimal

/**
 * Verifies XRP THORChain vault deposit data shape and live XRPL vault address compatibility with
 * `xrp-android`'s public [XrpKit.validateAddress].
 */
class XrpVaultDepositMemoTest {

    private val xrpNative = Token(
        coin = Coin("ripple", "XRP", "XRP"),
        blockchain = Blockchain(BlockchainType.Xrp, "XRP Ledger", null),
        type = TokenType.Native,
        decimals = 6,
    )

    @Test
    fun `SendTransactionData Xrp preserves memo on thorchain_deposit while defaulting memo to null`() {
        val vault = "rUJURXHxYA5L1QmPSMyQYvy8DoCZHC8oqp"
        val memo = "=:b:bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq:240909/0/2"

        XrpKit.validateAddress(vault)

        val execution = Execution(
            method = ThorChainDepositRoute.METHOD,
            chain = "XRP",
            transactions = null,
            approval = null,
            depositAddress = null,
            amount = "200",
            asset = "XRP.XRP",
            attachment = null,
            unsignedTx = null,
            protocol = "THORCHAIN",
            inboundAddress = vault,
            memo = memo,
            delivery = Delivery("cosmos_memo", null, null, null, null),
        )
        val deposit = ThorChainDepositRoute.xrpVaultDeposit(execution, xrpNative)
        val vaultTxData = SendTransactionData.Xrp(
            address = deposit.inboundAddress,
            amount = BigDecimal("200"),
            destinationTag = null,
            memo = deposit.memo,
        )
        assertEquals(vault, vaultTxData.address)
        assertNull(vaultTxData.destinationTag)
        assertEquals(memo, vaultTxData.memo)

        // Default constructor leaves memo null for non-swap / transfer callers
        val plainTxData = SendTransactionData.Xrp(
            address = vault,
            amount = BigDecimal("10"),
            destinationTag = 42L,
        )
        assertEquals(42L, plainTxData.destinationTag)
        assertNull(plainTxData.memo)
    }
}
