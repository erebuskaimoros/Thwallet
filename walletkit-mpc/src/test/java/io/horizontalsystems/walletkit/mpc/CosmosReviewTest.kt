package io.horizontalsystems.walletkit.mpc

import org.junit.Assert.*
import org.junit.Test

class CosmosReviewTest {
    // Captured engine.verify results for thwallet-mpc/testdata/rujira-sign-docs.json.
    private val fixtures = requireNotNull(javaClass.getResource("/rujira-reviews.json")).readText().json()
    private val bowFunds = listOf("1200 btc-btc", "42000 eth-usdc-0xa0b86991c6218b36c1d19d4a2e9eb0ce3606eb48", "1000000 rune")

    private fun summary(name: String) = verifiedSummary(fixtures.get(name).toString(), emptyList())

    // The same funded swap appears by itself and as the second instruction after a deposit.
    private fun swapReview(
        batched: Boolean, action: String = "swap", payload: String = """{"swap":{}}""",
        full: String? = null, gas: String? = "6000000"
    ): CosmosReview {
        val source = summary(if (batched) "depositExecute" else "swap")
        val prefix = if (batched) "msg[1]." else ""
        val details = source.details.toMap(linkedMapOf())
        details[prefix + "executeAction"] = action
        details[prefix + "executeMsg"] = payload
        if (full != null) details[prefix + "executeMsgFull"] = full
        if (gas == null) details.remove("gasLimit") else details["gasLimit"] = gas
        return checkNotNull(source.copy(details = details.toList()).cosmosReview)
    }

    private fun rejectBlankActions(batched: Boolean) {
        for ((action, payload) in listOf("" to "{}", "" to """{"":{}}""", "   " to """{"   ":{}}""")) {
            assertThrows(IllegalArgumentException::class.java) { swapReview(batched, action, payload) }
        }
    }

    @Test fun singleExecutionRejectsBlankActions() = rejectBlankActions(false)
    @Test fun batchedExecutionRejectsBlankActions() = rejectBlankActions(true)

    private fun checkTruncatedPayloads(batched: Boolean) {
        val full = """{"swap":{"amount":900719925474099312345,"memo":"${"a".repeat(520)}"}}"""
        for (suffix in listOf("... (${full.length} bytes)", "...")) {
            val preview = full.take(512) + suffix
            for (incomplete in listOf(null, "", "  ", preview, "{}")) {
                assertThrows(IllegalArgumentException::class.java) {
                    swapReview(batched, payload = preview, full = incomplete)
                }
            }
            val message = swapReview(batched, payload = preview, full = full).messages.last()
            assertEquals(preview, message.executeMsg)
            assertEquals(full, message.executeMsgFull)
        }
    }

    @Test fun singleExecutionRequiresCompleteJson() = checkTruncatedPayloads(false)
    @Test fun batchedExecutionRequiresCompleteJson() = checkTruncatedPayloads(true)

    @Test fun literalEllipsesInsideValidJsonDoNotRequireASeparateFullPayload() {
        val json = """{"swap":{"memo":"... (900 bytes)","note":"..."}}"""
        for (batched in listOf(false, true)) {
            val message = swapReview(batched, payload = json).messages.last()
            assertEquals(json, message.executeMsg)
            assertNull(message.executeMsgFull)
        }
    }

    private fun rejectMissingGas(batched: Boolean) {
        for (gas in listOf(null, "", " \t")) {
            assertThrows(IllegalArgumentException::class.java) { swapReview(batched, gas = gas) }
        }
    }

    @Test fun singleExecutionRequiresGasLimit() = rejectMissingGas(false)
    @Test fun batchRequiresGasLimit() = rejectMissingGas(true)

    @Test fun claimShowsNoAttachedFundsAndKeepsZeroFeeDistinctFromOmittedFee() {
        val claim = summary("claim")
        val review = requireNotNull(claim.cosmosReview)
        val message = review.messages.single()
        assertEquals("claim", message.action)
        assertEquals(claim.to, message.target)
        assertEquals("""{"claim":{}}""", message.executeMsg)
        assertTrue(message.funds.isEmpty())
        assertEquals("6000000", review.gasLimit)
        assertEquals("25000 rune", review.fee)
        assertEquals("7", review.sequence)
        assertEquals("123456", review.account)
        assertEquals("14123456", review.timeout)
        assertEquals(claim.details.toMap()["from"], review.from)
        val fallback = claim.details.filterNot { it.first in setOf("contract", "fee", "funds") }
        val zeroFee = claim.copy(fee = "0 rune", details = fallback).cosmosReview!!
        assertEquals("0 rune", zeroFee.fee)
        assertEquals(claim.to, zeroFee.messages.single().target)
        assertTrue(zeroFee.messages.single().funds.isEmpty())
        assertEquals("", claim.copy(fee = "", details = fallback).cosmosReview!!.fee)
    }

    @Test fun finSwapShowsTheOriginalInstructionAndSingleCoin() {
        val swap = summary("swap")
        val message = swap.cosmosReview!!.messages.single()
        assertEquals(swap.to, message.target)
        assertEquals("swap", message.action)
        assertEquals("""{"swap":{"min_return":"32500"}}""", message.executeMsg)
        assertEquals(listOf("1500000 rune"), message.funds)
    }

    @Test fun bowDepositShowsAllCoinsOnceEvenWhenAdditionalOutputsRepeatTheLastTwo() {
        val bow = summary("bow")
        val message = bow.cosmosReview!!.messages.single()
        assertEquals("deposit", message.action)
        assertEquals(bowFunds, message.funds)
        assertEquals(bowFunds.drop(1), bow.additionalOutputs.map { it.second })
        assertTrue(message.details.isEmpty())
    }

    @Test fun depositThenExecuteShowsTheMemoSignerAmountAndEntireSecondInstruction() {
        val summary = summary("depositExecute")
        val messages = summary.cosmosReview!!.messages
        assertEquals(2, messages.size)
        val deposit = messages.first()
        assertEquals("/types.MsgDeposit", deposit.type)
        assertEquals("deposit", deposit.action)
        assertEquals("3500000 THOR.RUNE", deposit.amount)
        assertEquals("\"=:BTC.BTC\"", deposit.memo)
        assertEquals("", deposit.target)
        assertEquals(summary.cosmosReview.from, deposit.details.toMap()["signer"])
        assertEquals(summary("swap").cosmosReview!!.messages.single(), messages.last())
    }

    @Test fun bothExecutionsRemainInWireOrderWithIndependentTargetsAndFunds() {
        val batch = summary("twoExecutes")
        val expected = listOf("claim", "bow").map { summary(it).cosmosReview!!.messages.single() }
        assertEquals("Rujira LP", batch.memo)
        assertEquals(expected, batch.cosmosReview!!.messages)
        assertEquals(expected, batch.copy(details = batch.details.reversed()).cosmosReview!!.messages)
        assertEquals(expected, batch.copy(details = batch.details - batch.additionalOutputs.toSet()).cosmosReview!!.messages)
        val full = """{"deposit":{"amount":18446744073709551617}}"""
        val extended = batch.copy(details = batch.details + ("msg[1].executeMsgFull" to full))
        assertEquals(full, extended.cosmosReview!!.messages.last().executeMsgFull)
        assertNull(extended.cosmosReview.messages.first().executeMsgFull)
    }

    @Test fun missingConflictingOrUncountedMessagesCannotReachApproval() {
        val batch = summary("twoExecutes")
        for (key in listOf("msg[1]", "msg[1].executeMsg", "msg[1].funds", "msg[0].contract", "messageCount")) {
            assertThrows(IllegalArgumentException::class.java) {
                batch.copy(details = batch.details.filterNot { it.first == key }, additionalOutputs = emptyList())
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            batch.copy(additionalOutputs = listOf("msg[1]" to "another instruction"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            batch.copy(details = batch.details + ("msg[2]" to "unreported message"))
        }
        val swap = summary("swap")
        assertThrows(IllegalArgumentException::class.java) {
            swap.copy(details = swap.details.filterNot { it.first == "funds" })
        }
    }

    @Test fun fullBatchKeepsNumericOrderAndTreatsMemoSeparatorsAsText() {
        val rows = List(16) { i ->
            "msg[$i]" to "/types.MsgSend | transfer | to=target$i | $i rune | memo=\"a | b\""
        }
        val batch = summary("twoExecutes").copy(
            details = rows.reversed() + listOf("messageCount" to "16", "gasLimit" to "6000000"),
            additionalOutputs = rows
        )
        val messages = batch.cosmosReview!!.messages
        assertEquals(rows.indices.map { "target$it" }, messages.map { it.target })
        assertEquals("15 rune", messages.last().amount)
        assertEquals("\"a | b\"", messages.last().memo)
    }

    @Test fun standardActionsPreserveDetailsOutputsAndChange() {
        for (action in listOf("transfer", "deposit", "swap")) {
            val standard = DisplaySummary("BTC", "recipient", "2", "BTC", "memo", "1", action,
                true, "3", "change", listOf("output" to "0"), listOf("other" to "5 BTC"))
            assertNull(standard.cosmosReview)
            assertEquals("0", standard.details.single().second)
            assertEquals("5 BTC", standard.additionalOutputs.single().second)
            assertEquals("change", standard.changeAddress)
        }
    }
}
