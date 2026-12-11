package io.horizontalsystems.walletkit.modules.multiswap.sendtransaction

import cash.z.ecc.android.sdk.ext.convertZatoshiToZec
import cash.z.ecc.android.sdk.model.Zatoshi
import io.horizontalsystems.walletkit.core.adapters.zcash.ZcashAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.math.BigDecimal

class SendTransactionServiceZcashTest {

    @Test
    fun wholeBalanceIsLoweredByTheFee() {
        val message = "Error creating transaction proposal: Insufficient balance (have 6147606, need 6167606 including fee)"
        assertEquals(6127606L, SendTransactionServiceZcash.maxSendableZatoshi(message, amount = 6147606))
    }

    @Test
    fun otherErrorsGiveNothing() {
        assertNull(SendTransactionServiceZcash.maxSendableZatoshi("Must scan blocks first", amount = 100))
        assertNull(SendTransactionServiceZcash.maxSendableZatoshi(null, amount = 100))
    }

    @Test
    fun balanceBelowTheFeeGivesNothing() {
        val message = "Insufficient balance (have 5000, need 15000 including fee)"
        assertNull(SendTransactionServiceZcash.maxSendableZatoshi(message, amount = 5000))
    }

    @Test
    fun exactZatoshiPreservesFull8DecimalPrecisionWithoutDoubleDrift() {
        assertEquals(Zatoshi(499_912_345L), ZcashAdapter.exactZatoshi(BigDecimal("4.99912345")))
        assertEquals(Zatoshi(499_912_345L), ZcashAdapter.exactZatoshi(BigDecimal("4.999123450")))
        assertEquals(Zatoshi(499_900_000L), ZcashAdapter.exactZatoshi(BigDecimal("4.99900000")))
        assertEquals(Zatoshi(500_000_000L), ZcashAdapter.exactZatoshi(BigDecimal("5.000000000")))
        assertEquals(Zatoshi(200_001L), ZcashAdapter.exactZatoshi(BigDecimal("0.00200001")))
        assertEquals(Zatoshi(1L), ZcashAdapter.exactZatoshi(BigDecimal("0.00000001")))
        assertEquals(Zatoshi(1L), ZcashAdapter.exactZatoshi(BigDecimal("1E-8")))
        assertEquals(Zatoshi(10_000_000_000L), ZcashAdapter.exactZatoshi(BigDecimal("1E+2")))
        assertEquals(Zatoshi(500_000_000L), ZcashAdapter.exactZatoshi(BigDecimal("5")))
        assertEquals(Zatoshi(0L), ZcashAdapter.exactZatoshi(BigDecimal.ZERO))
        assertEquals(Zatoshi(0L), ZcashAdapter.exactZatoshi(BigDecimal("0.000000000")))
        assertEquals(Zatoshi(1_234_567_890_123L), ZcashAdapter.exactZatoshi(BigDecimal("12345.67890123")))
        assertEquals(Zatoshi(2_100_000_000_000_000L), ZcashAdapter.exactZatoshi(BigDecimal("21000000")))

        // Round-tripping Zatoshi -> ZEC with ZEC_DECIMALS (8) retains all 8 decimals.
        assertEquals(BigDecimal("4.99912345"), Zatoshi(499_912_345L).convertZatoshiToZec(ZcashAdapter.ZEC_DECIMALS))
        assertEquals(BigDecimal("0.00001234"), Zatoshi(1_234L).convertZatoshiToZec(ZcashAdapter.ZEC_DECIMALS))
    }

    @Test
    fun exactZatoshiRejectsNegativeSubZatoshiAndOverflow() {
        assertThrows(IllegalArgumentException::class.java) {
            ZcashAdapter.exactZatoshi(BigDecimal("-0.00000001"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ZcashAdapter.exactZatoshi(BigDecimal("4.999123456"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ZcashAdapter.exactZatoshi(BigDecimal("5.000000001"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ZcashAdapter.exactZatoshi(BigDecimal("0.000000001"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ZcashAdapter.exactZatoshi(BigDecimal("21000000.00000001"))
        }
    }

    @Test
    fun createPaymentUriEncodesExactMemolessTrailingZeroScientificAndMayaShieldedMemoOutputs() {
        val vault = "t1Rv4exT7bqhZqi2j7xz8bUHDMxwosrjADU"
        val shieldedMemoAddr = "u1shieldedmemoaddress"

        // Exact 8-decimal memoless transfer (no memo).
        assertEquals(
            "zcash:?address=$vault&amount=4.99912345",
            ZcashAdapter.createPaymentUri(
                listOf(ZcashAdapter.TransferOutput(BigDecimal("4.99912345"), vault, ""))
            ),
        )

        // Harmless trailing zeros normalize to <= 8 decimal places per ZIP-321.
        assertEquals(
            "zcash:?address=$vault&amount=4.99912345",
            ZcashAdapter.createPaymentUri(
                listOf(ZcashAdapter.TransferOutput(BigDecimal("4.999123450"), vault, ""))
            ),
        )
        assertEquals(
            "zcash:?address=$vault&amount=5",
            ZcashAdapter.createPaymentUri(
                listOf(ZcashAdapter.TransferOutput(BigDecimal("5.000000000"), vault, ""))
            ),
        )

        // Scientific-notation BigDecimals serialize in plain decimal form (never exponent notation).
        assertEquals(
            "zcash:?address=$vault&amount=100",
            ZcashAdapter.createPaymentUri(
                listOf(ZcashAdapter.TransferOutput(BigDecimal("1E+2"), vault, ""))
            ),
        )
        assertEquals(
            "zcash:?address=$vault&amount=0.00000001",
            ZcashAdapter.createPaymentUri(
                listOf(ZcashAdapter.TransferOutput(BigDecimal("1E-8"), vault, ""))
            ),
        )

        // MayaChain 2-output ShieldedMemo: amount to transparent vault + 0-value output with base64url memo.
        val memo = "=:BTC.BTC:bc1qexample"
        val expectedMemoB64Url = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(memo.toByteArray(Charsets.UTF_8))
        assertEquals(
            "zcash:?address=$vault&amount=1.25&address.1=$shieldedMemoAddr&amount.1=0&memo.1=$expectedMemoB64Url",
            ZcashAdapter.createPaymentUri(
                listOf(
                    ZcashAdapter.TransferOutput(BigDecimal("1.250000000"), vault, ""),
                    ZcashAdapter.TransferOutput(BigDecimal("0.000000000"), shieldedMemoAddr, memo),
                )
            ),
        )

        // Genuine sub-zatoshi dust is still rejected.
        for (subZatoshi in listOf("4.999123456", "5.000000001", "0.000000001")) {
            assertThrows(IllegalArgumentException::class.java) {
                ZcashAdapter.createPaymentUri(
                    listOf(ZcashAdapter.TransferOutput(BigDecimal(subZatoshi), vault, ""))
                )
            }
        }
    }
}
