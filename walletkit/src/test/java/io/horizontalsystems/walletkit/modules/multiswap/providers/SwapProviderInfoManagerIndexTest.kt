package io.horizontalsystems.walletkit.modules.multiswap.providers

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Test

class SwapProviderInfoManagerIndexTest {

    @Test
    fun `a synced row without an id is dropped instead of failing the whole list`() {
        val json = """[{"provider":"NEAR","name":"Near"},{"name":"Nameless"},{"provider":"","name":"Blank"}]"""
        val parsed = Gson().fromJson(json, Array<UnstoppableAPI.Response.Provider>::class.java).toList()

        val indexed = SwapProviderInfoManager.index(parsed)

        assertEquals(setOf("NEAR"), indexed.keys)
    }
}
