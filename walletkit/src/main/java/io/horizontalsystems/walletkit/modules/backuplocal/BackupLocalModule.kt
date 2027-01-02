package io.horizontalsystems.walletkit.modules.backuplocal

import com.google.gson.annotations.SerializedName
import io.horizontalsystems.walletkit.core.managers.EncryptDecryptManager
import io.horizontalsystems.walletkit.core.managers.RestoreSettingType
import io.horizontalsystems.walletkit.toHexString
import io.horizontalsystems.walletkit.core.toPrivateKeyBytes
import io.horizontalsystems.walletkit.entities.AccountType
import io.horizontalsystems.walletkit.entities.decodeMpcVault
import io.horizontalsystems.walletkit.entities.encodeBackup
import io.horizontalsystems.hdwalletkit.Base58
import java.math.BigInteger

object BackupLocalModule {
    private const val MPC_VAULT = "mpc_vault"
    private const val MNEMONIC = "mnemonic"
    private const val PRIVATE_KEY = "private_key"
    private const val TRON_PRIVATE_KEY = "tron_private_key"
    private const val SECRET_KEY = "secret_key"
    private const val ADDRESS = "evm_address"
    private const val SOLANA_ADDRESS = "solana_address"
    private const val TRON_ADDRESS = "tron_address"
    private const val TON_ADDRESS = "ton_address"
    private const val STELLAR_ADDRESS = "stellar_address"
    private const val XRP_ADDRESS = "xrp_address"
    private const val NEAR_ADDRESS = "near_address"
    private const val THORCHAIN_ADDRESS = "thorchain_address"
    private const val MAYACHAIN_ADDRESS = "mayachain_address"
    private const val COSMOS_ADDRESS = "cosmos_address"
    private const val BITCOIN_ADDRESS = "bitcoin_address"
    private const val HD_EXTENDED_LEY = "hd_extended_key"
    private const val MONERO_WATCH_ACCOUNT = "monero_watch_account"
    private const val MONERO_MNEMONIC = "monero_mnemonic"
    private const val PASSKEY = "passkey"

    //Backup Json file data structure

    data class WalletBackup(
        val crypto: BackupCrypto,
        val id: String,
        val type: String,
        @SerializedName("enabled_wallets")
        val enabledWallets: List<EnabledWalletBackup>?,
        @SerializedName("manual_backup")
        val manualBackup: Boolean,
        @SerializedName("file_backup")
        val fileBackup: Boolean,
        val timestamp: Long,
        val version: Int
    )

    data class BackupCrypto(
        val cipher: String,
        val cipherparams: CipherParams,
        val ciphertext: String,
        val kdf: String,
        val kdfparams: KdfParams,
        val mac: String
    )

    data class EnabledWalletBackup(
        @SerializedName("token_query_id")
        val tokenQueryId: String,
        @SerializedName("coin_name")
        val coinName: String? = null,
        @SerializedName("coin_code")
        val coinCode: String? = null,
        val decimals: Int? = null,
        val settings: Map<RestoreSettingType, String>?
    )

    data class CipherParams(
        val iv: String
    )

    class KdfParams(
        val dklen: Int,
        val n: Int,
        val p: Int,
        val r: Int,
        val salt: String
    )

    fun getAccountTypeString(accountType: AccountType): String = when (accountType) {
        is AccountType.MpcVault -> MPC_VAULT
        is AccountType.Mnemonic -> MNEMONIC
        is AccountType.EvmPrivateKey -> PRIVATE_KEY
        is AccountType.TronPrivateKey -> TRON_PRIVATE_KEY
        is AccountType.StellarSecretKey -> SECRET_KEY
        is AccountType.EvmAddress -> ADDRESS
        is AccountType.SolanaAddress -> SOLANA_ADDRESS
        is AccountType.TronAddress -> TRON_ADDRESS
        is AccountType.TonAddress -> TON_ADDRESS
        is AccountType.StellarAddress -> STELLAR_ADDRESS
        is AccountType.XrpAddress -> XRP_ADDRESS
        is AccountType.NearAddress -> NEAR_ADDRESS
        is AccountType.ThorchainAddress -> THORCHAIN_ADDRESS
        is AccountType.MayachainAddress -> MAYACHAIN_ADDRESS
        is AccountType.CosmosAddress -> COSMOS_ADDRESS
        is AccountType.BitcoinAddress -> BITCOIN_ADDRESS
        is AccountType.HdExtendedKey -> HD_EXTENDED_LEY
        is AccountType.MoneroWatchAccount -> MONERO_WATCH_ACCOUNT
        is AccountType.MoneroMnemonic -> MONERO_MNEMONIC
        is AccountType.Passkey -> PASSKEY
    }

    @Throws(IllegalStateException::class)
    fun getAccountTypeFromData(accountType: String, data: ByteArray): AccountType {
        return when (accountType) {
            MNEMONIC -> {
                val parts = String(data, Charsets.UTF_8).split("@", limit = 2)
                //check for nonstandard mnemonic from iOs app
                if (parts[0].split("&").size > 1)
                    throw IllegalStateException("Non standard mnemonic")
                val words = parts[0].split(" ")
                val passphrase = if (parts.size > 1) parts[1] else ""
                AccountType.Mnemonic(words, passphrase)
            }

            MPC_VAULT -> decodeMpcVault(data.decodeToString(throwOnInvalidSequence = true))
            PRIVATE_KEY -> AccountType.EvmPrivateKey(data.toUnsignedBigInteger())
            TRON_PRIVATE_KEY -> AccountType.TronPrivateKey(data.toUnsignedBigInteger())
            SECRET_KEY -> AccountType.StellarSecretKey(String(data, Charsets.UTF_8))
            ADDRESS -> AccountType.EvmAddress(String(data, Charsets.UTF_8))
            SOLANA_ADDRESS -> AccountType.SolanaAddress(String(data, Charsets.UTF_8))
            TRON_ADDRESS -> AccountType.TronAddress(String(data, Charsets.UTF_8))
            TON_ADDRESS -> AccountType.TonAddress(String(data, Charsets.UTF_8))
            STELLAR_ADDRESS -> AccountType.StellarAddress(String(data, Charsets.UTF_8))
            XRP_ADDRESS -> AccountType.XrpAddress(String(data, Charsets.UTF_8))
            NEAR_ADDRESS -> AccountType.NearAddress(String(data, Charsets.UTF_8))
            THORCHAIN_ADDRESS -> AccountType.ThorchainAddress(String(data, Charsets.UTF_8))
            MAYACHAIN_ADDRESS -> AccountType.MayachainAddress(String(data, Charsets.UTF_8))
            COSMOS_ADDRESS -> AccountType.CosmosAddress(canonicalizeCosmosAddress(String(data, Charsets.UTF_8)))
            BITCOIN_ADDRESS -> AccountType.BitcoinAddress.fromSerialized(String(data, Charsets.UTF_8))
            HD_EXTENDED_LEY -> AccountType.HdExtendedKey(Base58.encode(data))
            MONERO_WATCH_ACCOUNT -> AccountType.MoneroWatchAccount.fromSerialized(String(data, Charsets.UTF_8))
            MONERO_MNEMONIC -> {
                val parts = String(data, Charsets.UTF_8).split("@", limit = 2)
                val words = parts[0].split(" ")
                val passphrase = if (parts.size > 1) parts[1] else ""
                AccountType.MoneroMnemonic(words, passphrase)
            }
            PASSKEY -> AccountType.Passkey(String(data, Charsets.UTF_8))
            else -> throw IllegalStateException("Unknown account type")
        }
    }

    fun getDataForEncryption(accountType: AccountType): ByteArray = when (accountType) {
        is AccountType.MpcVault -> accountType.encodeBackup().encodeToByteArray()
        is AccountType.Mnemonic -> {
            val passphrasePart = if (accountType.passphrase.isNotBlank()) {
                "@" + accountType.passphrase
            } else {
                ""
            }
            val combined = accountType.words.joinToString(" ") + passphrasePart
            combined.toByteArray(Charsets.UTF_8)
        }

        is AccountType.EvmPrivateKey -> accountType.key.toPrivateKeyBytes()
        is AccountType.TronPrivateKey -> accountType.key.toPrivateKeyBytes()
        is AccountType.StellarSecretKey -> accountType.key.toByteArray(Charsets.UTF_8)
        is AccountType.EvmAddress -> accountType.address.toByteArray(Charsets.UTF_8)
        is AccountType.SolanaAddress -> accountType.address.toByteArray(Charsets.UTF_8)
        is AccountType.TronAddress -> accountType.address.toByteArray(Charsets.UTF_8)
        is AccountType.TonAddress -> accountType.address.toByteArray(Charsets.UTF_8)
        is AccountType.StellarAddress -> accountType.address.toByteArray(Charsets.UTF_8)
        is AccountType.XrpAddress -> accountType.address.toByteArray(Charsets.UTF_8)
        is AccountType.NearAddress -> accountType.address.toByteArray(Charsets.UTF_8)
        is AccountType.ThorchainAddress -> accountType.address.toByteArray(Charsets.UTF_8)
        is AccountType.MayachainAddress -> accountType.address.toByteArray(Charsets.UTF_8)
        is AccountType.CosmosAddress -> accountType.address.toByteArray(Charsets.UTF_8)
        is AccountType.BitcoinAddress -> accountType.serialized.toByteArray(Charsets.UTF_8)
        is AccountType.HdExtendedKey -> Base58.decode(accountType.keySerialized)
        is AccountType.MoneroWatchAccount -> accountType.serialized.toByteArray(Charsets.UTF_8)
        is AccountType.MoneroMnemonic -> {
            val passphrasePart = if (accountType.passphrase.isNotBlank()) {
                "@" + accountType.passphrase
            } else {
                ""
            }
            (accountType.words.joinToString(" ") + passphrasePart).toByteArray(Charsets.UTF_8)
        }
        is AccountType.Passkey -> accountType.credentialId.toByteArray(Charsets.UTF_8)
    }

    // Salt must be unique per backup file so derived keys can't be precomputed
    // or correlated across backups; restore reads it back from the file's kdfparams
    fun kdfParams() = KdfParams(
        dklen = 32,
        n = 16384,
        p = 4,
        r = 8,
        salt = EncryptDecryptManager.generateRandomBytes(16).toHexString()
    )

    private fun ByteArray.toUnsignedBigInteger(): BigInteger =
        if (isEmpty()) BigInteger.ZERO else BigInteger(1, this)

    private const val BECH32_CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    private val BECH32_GENERATOR = intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)

    /**
     * Validates and canonicalizes a Cosmos Hub watch-only address on backup restore:
     * BIP-173 Bech32 with HRP `"cosmos"`, 20-byte payload, valid checksum, single-case only,
     * and no surrounding/embedded whitespace. Returns canonical lowercase `"cosmos1..."`.
     */
    @Throws(IllegalStateException::class)
    internal fun canonicalizeCosmosAddress(raw: String): String {
        if (raw.length !in 8..90 || raw != raw.trim()) {
            throw IllegalStateException("Invalid cosmos address")
        }
        val lowered = raw.lowercase()
        val uppered = raw.uppercase()
        if (raw != lowered && raw != uppered) {
            throw IllegalStateException("Invalid cosmos address: mixed case")
        }

        val sep = lowered.lastIndexOf('1')
        if (sep < 1 || sep > lowered.length - 7) {
            throw IllegalStateException("Invalid cosmos address")
        }

        val hrp = lowered.substring(0, sep)
        if (hrp != "cosmos") {
            throw IllegalStateException("Invalid cosmos address prefix: $hrp")
        }

        val dataPart = lowered.substring(sep + 1)
        val data5 = ByteArray(dataPart.length)
        for (i in dataPart.indices) {
            val value = BECH32_CHARSET.indexOf(dataPart[i])
            if (value < 0) {
                throw IllegalStateException("Invalid cosmos address character")
            }
            data5[i] = value.toByte()
        }

        if (!verifyBech32Checksum(hrp, data5)) {
            throw IllegalStateException("Invalid cosmos address checksum")
        }

        val payload = convertBech32Bits5To8(data5.copyOfRange(0, data5.size - 6))
            ?: throw IllegalStateException("Invalid cosmos address payload padding")
        if (payload.size != 20) {
            throw IllegalStateException("Invalid cosmos address payload size: ${payload.size}")
        }

        return lowered
    }

    private fun verifyBech32Checksum(hrp: String, data5: ByteArray): Boolean {
        val values = ByteArray(hrp.length * 2 + 1 + data5.size)
        for (i in hrp.indices) {
            val code = hrp[i].code
            values[i] = (code ushr 5).toByte()
            values[i + hrp.length + 1] = (code and 31).toByte()
        }
        System.arraycopy(data5, 0, values, hrp.length * 2 + 1, data5.size)

        var chk = 1
        for (value in values) {
            val b = chk ushr 25
            chk = ((chk and 0x1ffffff) shl 5) xor (value.toInt() and 0xff)
            for (i in 0..4) {
                if (((b ushr i) and 1) == 1) {
                    chk = chk xor BECH32_GENERATOR[i]
                }
            }
        }
        return chk == 1
    }

    private fun convertBech32Bits5To8(data5: ByteArray): ByteArray? {
        var acc = 0
        var bits = 0
        val result = ArrayList<Byte>(20)
        for (byte in data5) {
            val value = byte.toInt() and 0xff
            if ((value ushr 5) != 0) return null
            acc = (acc shl 5) or value
            bits += 5
            while (bits >= 8) {
                bits -= 8
                result.add(((acc ushr bits) and 0xff).toByte())
            }
        }
        if (bits >= 5 || ((acc shl (8 - bits)) and 0xff) != 0) return null
        return result.toByteArray()
    }
}