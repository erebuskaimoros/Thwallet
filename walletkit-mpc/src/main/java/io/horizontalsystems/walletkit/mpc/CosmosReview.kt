package io.horizontalsystems.walletkit.mpc

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.Strictness

/** Built from the locally verified summary before an approval is issued. */
data class CosmosReview(
    val messages: List<Message>,
    val from: String,
    val gasLimit: String,
    val fee: String,
    val sequence: String,
    val account: String,
    val timeout: String,
    val otherDetails: List<Pair<String, String>>
) {
    data class Message(
        val type: String,
        val action: String,
        val target: String,
        val amount: String = "",
        val memo: String = "",
        val executeMsg: String? = null,
        val executeMsgFull: String? = null,
        val funds: List<String> = emptyList(),
        val details: List<Pair<String, String>> = emptyList()
    )

    companion object {
        private const val EXECUTE = "/cosmwasm.wasm.v1.MsgExecuteContract"
        private const val SEPARATOR = " | "
        private val strictJson = GsonBuilder().setStrictness(Strictness.STRICT).create()

        internal fun from(summary: DisplaySummary): CosmosReview? = with(summary) {
            if (action != "contract_execute" && action != "multi_message") return null
            val fields = details.toMap(linkedMapOf())
            require(fields.size == details.size)
            val gasLimit = fields.remove("gasLimit").orEmpty()
            require(gasLimit.isNotBlank())
            val count = fields.remove("messageCount")?.toInt()
            val messages = if (action == "contract_execute") {
                require(count == null || count == 1)
                val message = execution(fields, to)
                if (amount.isNotEmpty() && amount != "0") {
                    require(message.funds.firstOrNull() == "$amount $asset")
                }
                // Native single-execute summaries also list each coin after the first as an output.
                val outputs = additionalOutputs.filterNot { (address, value) ->
                    address == message.target && value in message.funds
                }
                listOf(message.copy(details = outputs))
            } else {
                // Native details and additional outputs normally repeat the same indexed rows.
                // Reject conflicting rows and require the full ordered range before approval.
                for ((key, value) in additionalOutputs) {
                    require(fields.getOrPut(key) { value } == value)
                }
                require(count != null && count in 2..16)
                List(count) { index -> indexedMessage(fields, index) }
            }
            require(fields.keys.none { it.startsWith("msg[") })
            val encodedFee = fields.remove("fee").orEmpty()
            require(fee.isEmpty() || encodedFee.isEmpty() || fee == encodedFee)
            CosmosReview(
                messages, fields.remove("from").orEmpty(), gasLimit,
                fee.ifEmpty { encodedFee }, fields.remove("sequence").orEmpty(),
                fields.remove("account").orEmpty(), fields.remove("timeout").orEmpty(), fields.toList()
            )
        }

        private fun indexedMessage(fields: MutableMap<String, String>, index: Int): Message {
            val label = "msg[$index]"
            val row = requireNotNull(fields.remove(label))
            val prefix = "$label."
            val nested = fields.keys.filter { it.startsWith(prefix) }.associateTo(linkedMapOf()) {
                it.removePrefix(prefix) to requireNotNull(fields.remove(it))
            }
            val type = row.substringBefore(SEPARATOR)
            val message = if (type == EXECUTE) {
                // Batched executions have no separate top-level coin or target to fall back on.
                require(!nested["funds"].isNullOrEmpty())
                execution(nested)
            } else {
                payment(type, row)
            }
            return message.copy(details = nested.toList())
        }

        private fun execution(fields: MutableMap<String, String>, to: String = ""): Message {
            val contract = fields.remove("contract").orEmpty().ifEmpty { to }
            require(contract.isNotBlank() && (to.isEmpty() || to == contract))
            val action = fields.remove("executeAction").orEmpty()
            val preview = fields.remove("executeMsg").orEmpty()
            val full = fields.remove("executeMsgFull")
            require(action.isNotBlank() && preview.isNotBlank())
            // Validate the complete object, preserving the original text and any literal ellipses.
            val payload = try {
                strictJson.fromJson(full ?: preview, JsonObject::class.java)
            } catch (error: JsonParseException) {
                throw IllegalArgumentException("Incomplete contract execution JSON", error)
            }
            require(payload != null && payload.size() > 0)
            val funds = fields.remove("funds").orEmpty()
            return Message(
                type = EXECUTE,
                action = action,
                target = contract,
                executeMsg = preview,
                executeMsgFull = full,
                funds = if (funds.isEmpty() || funds == "none") emptyList() else funds.split(", ")
            )
        }

        // Send and deposit amounts are present only in the verifier's indexed row. Split only
        // its fixed prefix so delimiters inside a deposit memo never become another field.
        private fun payment(type: String, row: String): Message {
            val send = when (type) {
                "/types.MsgSend", "/cosmos.bank.v1beta1.MsgSend" -> true
                "/types.MsgDeposit" -> false
                else -> error("Unsupported message type")
            }
            val amountIndex = if (send) 3 else 2
            val parts = row.split(SEPARATOR, limit = amountIndex + 2)
            require(parts.size > amountIndex && parts[amountIndex].isNotBlank())
            val target = if (send) parts[2].substringAfter("to=", "") else ""
            require(!send || target.isNotBlank())
            val memo = parts.getOrNull(amountIndex + 1)
            require(memo == null || memo.startsWith("memo="))
            return Message(
                type = type,
                action = parts[1],
                target = target,
                amount = parts[amountIndex],
                memo = memo.orEmpty().removePrefix("memo=")
            )
        }
    }
}
