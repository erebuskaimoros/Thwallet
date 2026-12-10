package io.horizontalsystems.walletkit.modules.multiswap.providers

import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.TokenQuery
import io.horizontalsystems.marketkit.models.TokenType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

class USwapCatalogKeyAndPreviewErrorTest {

    @Test
    fun `an EVM contract address keys the catalog in lowercase while other tokens stay verbatim`() {
        val checksummed = TokenQuery(BlockchainType.Ethereum, TokenType.Eip20("0xdAC17F958D2ee523a2206206994597C13D831ec7"))
        val lowercase = TokenQuery(BlockchainType.Ethereum, TokenType.Eip20("0xdac17f958d2ee523a2206206994597c13d831ec7"))
        assertEquals(lowercase.id, USwapProvider.catalogKey(checksummed))
        assertEquals(lowercase.id, USwapProvider.catalogKey(lowercase))
        assertEquals(lowercase, USwapProvider.normalizeTokenQuery(checksummed))

        val tron = TokenQuery(BlockchainType.Tron, TokenType.Eip20("TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t"))
        assertEquals(tron.id, USwapProvider.catalogKey(tron))

        val solana = TokenQuery(BlockchainType.Solana, TokenType.Spl("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"))
        assertEquals(solana.id, USwapProvider.catalogKey(solana))

        val native = TokenQuery(BlockchainType.Ethereum, TokenType.Native)
        assertEquals(native.id, USwapProvider.catalogKey(native))
    }

    @Test
    fun `parsePreviewHttpError surfaces 400 address refusal message and optional addressRules`() {
        val body = """
            {
              "field": "destinationAddress",
              "message": "THORChain only delivers to transparent Zcash addresses",
              "addressRules": {
                "destination": { "transparent": true, "tex": true }
              }
            }
        """.trimIndent()
        val parsed = USwapProvider.parsePreviewHttpError(httpException(400, body))

        assertTrue(parsed is UnstoppableAPI.PreviewAddressException)
        val previewError = parsed as UnstoppableAPI.PreviewAddressException
        assertEquals("destinationAddress", previewError.field)
        assertEquals("THORChain only delivers to transparent Zcash addresses", previewError.message)
        assertEquals(false, previewError.addressRules?.destination?.allowsUnified)
    }

    @Test
    fun `parsePreviewHttpError surfaces 400 address refusal even without addressRules`() {
        val body = """{"field":"destinationAddress","message":"Venue does not support memo addresses"}"""
        val parsed = USwapProvider.parsePreviewHttpError(httpException(400, body))

        assertTrue(parsed is UnstoppableAPI.PreviewAddressException)
        val previewError = parsed as UnstoppableAPI.PreviewAddressException
        assertEquals("Venue does not support memo addresses", previewError.message)
        assertNull(previewError.addressRules)
    }

    @Test
    fun `parsePreviewHttpError preserves 403 addressBlacklisted server message`() {
        val body = """{"errorCode":"addressBlacklisted","message":"Destination address is sanctioned"}"""
        val parsed = USwapProvider.parsePreviewHttpError(httpException(403, body))

        assertTrue(parsed is SwapError.AddressBlacklisted)
        assertEquals("Destination address is sanctioned", parsed?.message)
    }

    @Test
    fun `parsePreviewHttpError ignores non-address errors`() {
        assertNull(USwapProvider.parsePreviewHttpError(httpException(500, """{"message":"internal error"}""")))
        assertNull(USwapProvider.parsePreviewHttpError(httpException(400, """{"message":"missing field key"}""")))
        assertNull(USwapProvider.parsePreviewHttpError(httpException(403, """{"errorCode":"forbidden"}""")))
    }

    private fun httpException(code: Int, body: String): HttpException {
        val response = Response.error<Any>(code, body.toResponseBody("application/json".toMediaType()))
        return HttpException(response)
    }
}
