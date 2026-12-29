package io.horizontalsystems.walletkit.modules.thorchainbond

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.math.BigInteger

class ThorchainBondTest {

    // Real mainnet-format Bech32 THORChain addresses from live THORNode / Midgard fixtures
    private val nodeAddr = "thor100m5hh9qayap0edmvl9h8er4z6uesnfazjmefg"
    private val operatorAddr = "thor1456ja57j5wasf23mhgjpskq8mwhxzxejplh0z5"
    private val providerAddr = "thor1sd2a3jfm05pds2tyuxpgy6kv8gqqq8leh5y90m"
    private val thirdPartyAddr = "thor1tgxm5jw6hrlvslrd6lqpk4jwuu4g29dxytrean"

    // --- 1. Native THORChain Bond Memo Builders ---

    @Test
    fun prepareBondBuildsMsgDepositWithUserAmountAndMemo() {
        val amount = BigInteger.valueOf(500_000_000_000L) // 5000 RUNE
        val tx = ThorchainBondMemoBuilder.prepareBond(nodeAddr, amount)

        assertEquals(BondActionType.Bond, tx.action)
        assertEquals("THOR.RUNE", tx.asset)
        assertEquals(amount, tx.amountBase)
        assertEquals("BOND:$nodeAddr", tx.memo)
        assertEquals(ThorchainBondConstants.DEFAULT_NETWORK_FEE_BASE, tx.networkFeeBase)
        assertEquals(amount + tx.networkFeeBase, tx.totalDebitBase)
    }

    @Test
    fun prepareUnbondBuildsZeroAmountMsgDeposit() {
        val unbondAmount = BigInteger.valueOf(250_000_000_000L) // 2500 RUNE
        val tx = ThorchainBondMemoBuilder.prepareUnbond(nodeAddr, unbondAmount)

        assertEquals(BondActionType.Unbond, tx.action)
        assertEquals(BigInteger.ZERO, tx.amountBase)
        assertEquals("UNBOND:$nodeAddr:250000000000", tx.memo)
        assertEquals(tx.networkFeeBase, tx.totalDebitBase)
    }

    @Test
    fun prepareAddProviderUsesPointZeroOneRuneAndOptionalFee() {
        val withoutFee = ThorchainBondMemoBuilder.prepareAddProvider(nodeAddr, providerAddr)
        assertEquals(BigInteger.valueOf(1_000_000L), withoutFee.amountBase)
        assertEquals("BOND:$nodeAddr:$providerAddr", withoutFee.memo)

        val withFee = ThorchainBondMemoBuilder.prepareAddProvider(nodeAddr, providerAddr, operatorFeeBps = 2000)
        assertEquals(BigInteger.valueOf(1_000_000L), withFee.amountBase)
        assertEquals("BOND:$nodeAddr:$providerAddr:2000", withFee.memo)
    }

    @Test
    fun prepareChangeOperatorFeeUsesDoubleColonMemoAndPointZeroOneRune() {
        val tx = ThorchainBondMemoBuilder.prepareChangeOperatorFee(nodeAddr, 1500)
        assertEquals(BigInteger.valueOf(1_000_000L), tx.amountBase)
        assertEquals("BOND:$nodeAddr::1500", tx.memo)
    }

    @Test
    fun prepareRemoveProviderLeaveAndMaintenanceUseZeroAmount() {
        val remove = ThorchainBondMemoBuilder.prepareRemoveProvider(nodeAddr, providerAddr)
        assertEquals(BigInteger.ZERO, remove.amountBase)
        assertEquals("UNBOND:$nodeAddr:0:$providerAddr", remove.memo)

        val leave = ThorchainBondMemoBuilder.prepareLeave(nodeAddr)
        assertEquals(BigInteger.ZERO, leave.amountBase)
        assertEquals("LEAVE:$nodeAddr", leave.memo)
        assertNotNull(leave.warningMessage)

        val maint = ThorchainBondMemoBuilder.prepareToggleMaintenance(nodeAddr, currentlyInMaintenance = false)
        assertEquals(BigInteger.ZERO, maint.amountBase)
        assertEquals("MAINT:$nodeAddr", maint.memo)
    }

    // --- 2. RUNEBond Memos & Zero-Affiliate Policy ---

    @Test
    fun runebondWhitelistRequestStrictlyOmitsAffiliateParameter() {
        val intended = BigInteger.valueOf(100_000_000_000L) // 1000 RUNE
        val tx = ThorchainBondMemoBuilder.prepareRunebondWhitelistRequest(
            nodeAddress = nodeAddr,
            providerAddress = providerAddr,
            intendedBondBase = intended,
        )

        assertEquals(ThorchainBondConstants.RUNEBOND_LISTING_ADDRESS, tx.recipient)
        assertEquals(BigInteger.valueOf(10_000_000L), tx.amountBase) // 0.1 RUNE
        assertEquals("TB:WHT:$nodeAddr:$providerAddr:100000000000", tx.memo)
        assertEquals(5, tx.memo.split(":").size)
        assertNull(ThorchainBondConstants.RUNEBOND_AFFILIATE_ADDRESS)
    }

    @Test
    fun runebondListDelistAndVaultTopUpMemosMatchProtocolSpec() {
        val minBond = BigInteger.valueOf(100_000_000_000L)
        val targetBond = BigInteger.valueOf(100_000_000_000_000L)
        val listTx = ThorchainBondMemoBuilder.prepareRunebondListNode(
            nodeAddress = nodeAddr,
            minBondBase = minBond,
            targetTotalBondBase = targetBond,
            feeBps = 1000,
        )
        assertEquals(ThorchainBondConstants.RUNEBOND_LISTING_ADDRESS, listTx.recipient)
        assertEquals(BigInteger.valueOf(10_000_000L), listTx.amountBase)
        assertEquals("TB:V2:LIST:$nodeAddr:100000000000:100000000000000:1000", listTx.memo)

        val delistTx = ThorchainBondMemoBuilder.prepareRunebondDelistNode(nodeAddr)
        assertEquals(ThorchainBondConstants.RUNEBOND_LISTING_ADDRESS, delistTx.recipient)
        assertEquals(BigInteger.valueOf(10_000_000L), delistTx.amountBase)
        assertEquals("TB:DELIST:$nodeAddr", delistTx.memo)

        val topUpAmount = BigInteger.valueOf(500_000_000L) // 5 RUNE
        val topUpTx = ThorchainBondMemoBuilder.prepareRunebondVaultTopUp(operatorAddr, topUpAmount)
        assertEquals(ThorchainBondConstants.RUNEBOND_LISTING_ADDRESS, topUpTx.recipient)
        assertEquals(topUpAmount, topUpTx.amountBase)
        assertEquals("TB:FFV:$operatorAddr", topUpTx.memo)
    }

    // --- 3. Input Validation ---

    @Test
    fun validationRejectsBadAddressesAmountsFeesAndUnpinnedDestinations() {
        assertFalse(ThorchainBondMemoBuilder.isValidThorchainAddress("cosmos1w508d6qejxtdg4y5r3zarvary0c5xw7k6l9a32"))
        assertFalse(ThorchainBondMemoBuilder.isValidThorchainAddress("maya1g98cy3n9mmjrpn0sxmn63lztelera37n8yyjwl"))
        assertFalse(ThorchainBondMemoBuilder.isValidThorchainAddress("thor1invalidchecksum12345"))
        assertTrue(ThorchainBondMemoBuilder.isValidThorchainAddress(nodeAddr))

        assertEquals(BigInteger.valueOf(123_456_789L), ThorchainBondMemoBuilder.parseRuneInputToBaseUnits("1.23456789"))
        assertThrowsIllegalArg { ThorchainBondMemoBuilder.parseRuneInputToBaseUnits("1.123456789") }
        assertThrowsIllegalArg { ThorchainBondMemoBuilder.parseRuneInputToBaseUnits("-5") }
        assertThrowsIllegalArg { ThorchainBondMemoBuilder.parseRuneInputToBaseUnits("") }

        assertEquals(2000, ThorchainBondMemoBuilder.parseFeePercentToBps("20"))
        assertEquals(1250, ThorchainBondMemoBuilder.parseFeePercentToBps("12.5"))
        assertThrowsIllegalArg { ThorchainBondMemoBuilder.parseFeePercentToBps("100.01") }
        assertThrowsIllegalArg { ThorchainBondMemoBuilder.parseFeePercentToBps("-1") }
        assertThrowsIllegalArg { ThorchainBondMemoBuilder.parseFeePercentToBps("1.234") }

        assertThrowsIllegalArg {
            ThorchainBondMemoBuilder.prepareRunebondListNode(
                nodeAddress = nodeAddr,
                minBondBase = BigInteger.valueOf(100_000_000L),
                targetTotalBondBase = BigInteger.valueOf(100_000_000L),
                feeBps = 1000,
            )
        }
        assertThrowsIllegalArg {
            ThorchainBondMemoBuilder.prepareRunebondVaultTopUp(operatorAddr, BigInteger.valueOf(9_999_999L))
        }
        assertThrowsIllegalArg {
            PreparedBondTransaction.RunebondSend(
                action = BondActionType.RequestWhitelist,
                recipient = thirdPartyAddr,
                amountBase = ThorchainBondConstants.RUNEBOND_MIN_AMOUNT_BASE,
                memo = "TB:WHT:$nodeAddr:$providerAddr:100000000",
                networkFeeBase = ThorchainBondConstants.DEFAULT_NETWORK_FEE_BASE,
                targetNodeAddress = nodeAddr,
            )
        }
    }

    // --- 4. Protocol Safety & Lock Rules ---

    @Test
    fun policyEnforcesPauseBondReadyActiveAndSignMembershipLocks() {
        assertEquals(BondPauseState.Paused, ThorchainBondPolicy.evaluatePauseState(mapOf("PAUSEBOND" to 1L)))
        assertEquals(BondPauseState.Active, ThorchainBondPolicy.evaluatePauseState(mapOf("PAUSEBOND" to 0L)))
        assertEquals(BondPauseState.Unknown, ThorchainBondPolicy.evaluatePauseState(null))

        val standbyNode = sampleNode(status = ThorchainNodeStatus.Standby, signMembership = emptyList())
        val readyNode = sampleNode(status = ThorchainNodeStatus.Ready, signMembership = emptyList())
        val activeNode = sampleNode(status = ThorchainNodeStatus.Active, signMembership = listOf("thorpub1..."))
        val standbySigningNode = sampleNode(status = ThorchainNodeStatus.Standby, signMembership = listOf("thorpub1..."))

        // Bond checks
        assertTrue(ThorchainBondPolicy.canBond(standbyNode, BondPauseState.Active, providerAddr).isAllowed)
        assertFalse(ThorchainBondPolicy.canBond(standbyNode, BondPauseState.Paused, providerAddr).isAllowed)
        assertFalse(ThorchainBondPolicy.canBond(standbyNode, BondPauseState.Unknown, providerAddr).isAllowed)
        assertFalse(ThorchainBondPolicy.canBond(readyNode, BondPauseState.Active, providerAddr).isAllowed)
        assertFalse(ThorchainBondPolicy.canBond(standbyNode, BondPauseState.Active, thirdPartyAddr).isAllowed)

        // Unbond checks
        assertTrue(ThorchainBondPolicy.canUnbond(standbyNode, providerAddr).isAllowed)
        assertFalse(ThorchainBondPolicy.canUnbond(activeNode, providerAddr).isAllowed)
        assertFalse(ThorchainBondPolicy.canUnbond(standbySigningNode, providerAddr).isAllowed)
        assertFalse(ThorchainBondPolicy.canUnbond(standbyNode, thirdPartyAddr).isAllowed)

        // Remove provider checks
        val opEntry = standbyNode.providerEntry(operatorAddr)!!
        val bondedProvider = standbyNode.providerEntry(providerAddr)!!
        val zeroBondProvider = BondProviderEntry(thirdPartyAddr, BigInteger.ZERO)
        assertFalse(ThorchainBondPolicy.canRemoveProvider(standbyNode, opEntry).isAllowed)
        assertTrue(ThorchainBondPolicy.canRemoveProvider(standbyNode, bondedProvider).isAllowed)
        assertFalse(ThorchainBondPolicy.canRemoveProvider(activeNode, bondedProvider).isAllowed)
        assertTrue(ThorchainBondPolicy.canRemoveProvider(activeNode, zeroBondProvider).isAllowed)

        // Leave checks
        assertFalse(ThorchainBondPolicy.canLeave(readyNode).isAllowed)
        assertTrue(ThorchainBondPolicy.canLeave(activeNode).isAllowed)
        assertFalse(ThorchainBondPolicy.canLeave(activeNode.copy(requestedToLeave = true)).isAllowed)

        // Max bondable reserves 1 RUNE + fee
        val available = BigInteger.valueOf(10_000_000_000L) // 100 RUNE
        assertEquals(
            BigInteger.valueOf(9_898_000_000L), // 98.98 RUNE
            ThorchainBondPolicy.maxBondableBase(available, BigInteger.valueOf(2_000_000L)),
        )
        assertEquals(BigInteger.ZERO, ThorchainBondPolicy.maxBondableBase(BigInteger.valueOf(50_000_000L)))

        // Net APY reflects operator fee (20% fee on 10% network APY -> 8.0%)
        val netApy = ThorchainBondPolicy.estimateNetApyPercent(
            node = activeNode.copy(operatorFeeBps = 2000),
            currentBlockHeight = 29_300_000L,
            networkBondingApyFraction = 0.10,
        )
        assertNotNull(netApy)
        assertEquals(8.0, netApy!!, 0.001)
    }

    // --- 5. On-Chain Midgard RUNEBond Parser & Security ---

    @Test
    fun runebondParserEnforcesOperatorOwnershipAndReconcilesLifecycle() {
        val liveNode = sampleNode(
            status = ThorchainNodeStatus.Active,
            providers = listOf(
                BondProviderEntry(operatorAddr, BigInteger.valueOf(50_000_000_000_000L)),
                BondProviderEntry(providerAddr, BigInteger.ZERO), // whitelisted, not yet bonded
            ),
        )
        val nodesMap = mapOf(nodeAddr to liveNode)

        val midgardPage = """
            {
              "actions": [
                {
                  "date": "1798564507552035065",
                  "height": "29311599",
                  "in": [{ "address": "$thirdPartyAddr", "coins": [{ "amount": "10000000", "asset": "THOR.RUNE" }], "txID": "SPOOF_LIST" }],
                  "metadata": { "send": { "code": "0", "memo": "TB:V2:LIST:$nodeAddr:100000000:900000000000000:500" } },
                  "out": [{ "address": "${ThorchainBondConstants.RUNEBOND_LISTING_ADDRESS}", "coins": [{ "amount": "10000000", "asset": "THOR.RUNE" }] }],
                  "status": "success",
                  "type": "send"
                },
                {
                  "date": "1798564000000000000",
                  "height": "29311500",
                  "in": [{ "address": "$operatorAddr", "coins": [{ "amount": "10000000", "asset": "THOR.RUNE" }], "txID": "REAL_LIST" }],
                  "metadata": { "send": { "code": "0", "memo": "TB:V2:LIST:$nodeAddr:100000000000:100000000000000:1000" } },
                  "out": [{ "address": "${ThorchainBondConstants.RUNEBOND_LISTING_ADDRESS}", "coins": [{ "amount": "10000000", "asset": "THOR.RUNE" }] }],
                  "status": "success",
                  "type": "send"
                },
                {
                  "date": "1798564600000000000",
                  "height": "29311610",
                  "in": [{ "address": "$thirdPartyAddr", "coins": [{ "amount": "10000000", "asset": "THOR.RUNE" }], "txID": "SPOOF_DELIST" }],
                  "metadata": { "send": { "code": "0", "memo": "TB:DELIST:$nodeAddr" } },
                  "out": [{ "address": "${ThorchainBondConstants.RUNEBOND_LISTING_ADDRESS}", "coins": [{ "amount": "10000000", "asset": "THOR.RUNE" }] }],
                  "status": "success",
                  "type": "send"
                },
                {
                  "date": "1798564700000000000",
                  "height": "29311620",
                  "in": [{ "address": "$providerAddr", "coins": [{ "amount": "10000000", "asset": "THOR.RUNE" }], "txID": "WHT_APPROVED" }],
                  "metadata": { "send": { "code": "0", "memo": "TB:WHT:$nodeAddr:$providerAddr:500000000000" } },
                  "out": [{ "address": "${ThorchainBondConstants.RUNEBOND_LISTING_ADDRESS}", "coins": [{ "amount": "10000000", "asset": "THOR.RUNE" }] }],
                  "status": "success",
                  "type": "send"
                },
                {
                  "date": "1798564800000000000",
                  "height": "29311630",
                  "in": [{ "address": "$thirdPartyAddr", "coins": [{ "amount": "10000000", "asset": "THOR.RUNE" }], "txID": "WHT_PENDING" }],
                  "metadata": { "send": { "code": "0", "memo": "TB:WHT:$nodeAddr::300000000000" } },
                  "out": [{ "address": "${ThorchainBondConstants.RUNEBOND_LISTING_ADDRESS}", "coins": [{ "amount": "10000000", "asset": "THOR.RUNE" }] }],
                  "status": "success",
                  "type": "send"
                },
                {
                  "date": "1798564900000000000",
                  "height": "29311640",
                  "in": [{ "address": "$operatorAddr", "coins": [{ "amount": "500000000", "asset": "THOR.RUNE" }], "txID": "FFV_TOPUP" }],
                  "metadata": { "send": { "code": "0", "memo": "TB:FFV:$operatorAddr" } },
                  "out": [{ "address": "${ThorchainBondConstants.RUNEBOND_LISTING_ADDRESS}", "coins": [{ "amount": "500000000", "asset": "THOR.RUNE" }] }],
                  "status": "success",
                  "type": "send"
                }
              ],
              "meta": { "nextPageToken": "tok_2" }
            }
        """.trimIndent()

        val (actions, nextToken) = RunebondOnChainParser.parseMidgardActionsPage(midgardPage)
        assertEquals("tok_2", nextToken)
        assertEquals(6, actions.size)

        val snapshot = RunebondOnChainParser.reconcile(actions, nodesMap)

        // Spoofed list & spoofed delist by thirdPartyAddr were ignored; real operator listing survives!
        val listing = snapshot.listingsByNode[nodeAddr]
        assertNotNull(listing)
        assertEquals("REAL_LIST", listing!!.txHash)
        assertEquals(BigInteger.valueOf(100_000_000_000L), listing.minBondBase)
        assertEquals(1000, listing.feeBps)

        // Whitelist requests reconciled accurately (Approved vs Pending, including empty-provider fallback)
        val approvedReq = snapshot.whitelistRequests.first { it.providerAddress == providerAddr }
        assertEquals(WhitelistRequestStatus.Approved, approvedReq.status)
        val pendingReq = snapshot.whitelistRequests.first { it.providerAddress == thirdPartyAddr }
        assertEquals(WhitelistRequestStatus.Pending, pendingReq.status)
        assertEquals(BigInteger.valueOf(300_000_000_000L), pendingReq.intendedBondBase)

        // Vault top-up parsed
        assertEquals(1, snapshot.vaultTopUps.size)
        assertEquals(BigInteger.valueOf(500_000_000L), snapshot.vaultTopUps[0].amountBase)

        // Legitimate operator delist at higher height removes listing
        val withDelist = actions + RunebondMidgardAction(
            txHash = "REAL_DELIST",
            senderAddress = operatorAddr,
            recipientAddress = ThorchainBondConstants.RUNEBOND_LISTING_ADDRESS,
            amountBase = ThorchainBondConstants.RUNEBOND_MIN_AMOUNT_BASE,
            memo = "TB:DELIST:$nodeAddr",
            timestampSeconds = 1798565000L,
            height = 29311700L,
            isSuccess = true,
        )
        val afterDelist = RunebondOnChainParser.reconcile(withDelist, nodesMap)
        assertNull(afterDelist.listingsByNode[nodeAddr])
    }

    // --- 6. THORNode JSON Parser ---

    @Test
    fun thornodeParserReadsLiveNodeSchemaFields() {
        val json = """
            [
              {
                "node_address": "$nodeAddr",
                "status": "Active",
                "active_block_height": 25667181,
                "status_since": 25667181,
                "node_operator_address": "$operatorAddr",
                "total_bond": "100155943675045",
                "bond_providers": {
                  "node_operator_fee": "2000",
                  "providers": [
                    { "bond_address": "$operatorAddr", "bond": "80155943675045" },
                    { "bond_address": "$providerAddr", "bond": "20000000000000" }
                  ]
                },
                "signer_membership": ["thorpub1abc"],
                "requested_to_leave": false,
                "forced_to_leave": false,
                "slash_points": 42,
                "current_award": "1974587526435",
                "maintenance": true
              }
            ]
        """.trimIndent()
        val parsed = ThornodeBondParser.parseNodes(json)
        assertEquals(1, parsed.size)
        val n = parsed[0]
        assertEquals(ThorchainNodeStatus.Active, n.status)
        assertEquals(2000, n.operatorFeeBps)
        assertEquals(2, n.providers.size)
        assertEquals(BigInteger.valueOf(20_000_000_000_000L), n.providerEntry(providerAddr)?.bondBase)
        assertTrue(n.isSigningVault)
        assertTrue(n.maintenance)
    }

    // --- 7. Executor Routing & Watch-Only Guard ---

    @Test
    fun executorRoutesDepositsAndRunebondSendsAndBlocksWatchOnly() = runBlocking {
        var lastDeposit: Triple<String, BigDecimal, String>? = null
        var lastSend: Triple<BigDecimal, String, String>? = null

        val executor = ThorchainBondExecutor(
            isWatchAccount = false,
            depositAction = { asset, amount, memo ->
                lastDeposit = Triple(asset, amount, memo)
                "DEPOSIT_HASH"
            },
            sendAction = { amount, address, memo ->
                lastSend = Triple(amount, address, memo)
                "SEND_HASH"
            },
        )

        val unbondTx = ThorchainBondMemoBuilder.prepareUnbond(nodeAddr, BigInteger.valueOf(100_000_000L))
        assertEquals("DEPOSIT_HASH", executor.execute(unbondTx))
        val recordedDeposit = requireNotNull(lastDeposit)
        assertEquals("THOR.RUNE", recordedDeposit.first)
        assertEquals(0, BigDecimal.ZERO.compareTo(recordedDeposit.second))
        assertEquals("UNBOND:$nodeAddr:100000000", recordedDeposit.third)

        val whtTx = ThorchainBondMemoBuilder.prepareRunebondWhitelistRequest(
            nodeAddress = nodeAddr,
            providerAddress = providerAddr,
            intendedBondBase = BigInteger.valueOf(500_000_000_000L),
        )
        assertEquals("SEND_HASH", executor.execute(whtTx))
        val recordedSend = requireNotNull(lastSend)
        assertEquals(0, BigDecimal("0.1").compareTo(recordedSend.first))
        assertEquals(ThorchainBondConstants.RUNEBOND_LISTING_ADDRESS, recordedSend.second)
        assertEquals("TB:WHT:$nodeAddr:$providerAddr:500000000000", recordedSend.third)

        val watchExecutor = ThorchainBondExecutor(
            isWatchAccount = true,
            depositAction = { _, _, _ -> error("must not execute") },
            sendAction = { _, _, _ -> error("must not execute") },
        )
        var threw = false
        try {
            watchExecutor.execute(unbondTx)
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue("Watch-only wallet must refuse execution", threw)
    }

    private fun sampleNode(
        status: ThorchainNodeStatus,
        signMembership: List<String> = emptyList(),
        providers: List<BondProviderEntry> = listOf(
            BondProviderEntry(operatorAddr, BigInteger.valueOf(80_000_000_000_000L)),
            BondProviderEntry(providerAddr, BigInteger.valueOf(20_000_000_000_000L)),
        ),
    ) = ThorchainNodeInfo(
        nodeAddress = nodeAddr,
        status = status,
        totalBondBase = providers.fold(BigInteger.ZERO) { acc, e -> acc + e.bondBase },
        currentAwardBase = BigInteger.valueOf(1_000_000_000_000L),
        slashPoints = 0L,
        statusSinceHeight = 29_200_000L,
        activeBlockHeight = 29_200_000L,
        operatorAddress = operatorAddr,
        requestedToLeave = false,
        forcedToLeave = false,
        maintenance = false,
        signMembership = signMembership,
        operatorFeeBps = 2000,
        providers = providers,
    )

    private fun assertThrowsIllegalArg(block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected IllegalArgumentException", threw)
    }
}
