package com.example.tradebot

import android.app.Application
import android.content.Context
import com.reown.android.Core
import com.reown.android.CoreClient
import com.reown.android.relay.ConnectionType
import com.reown.sign.client.Sign
import com.reown.sign.client.SignClient

// WalletConnect: connects a wallet app and remembers its public address. It never sees a private key.
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.WC_PROJECT_ID.isEmpty()) return
        CoreClient.initialize(
            projectId = BuildConfig.WC_PROJECT_ID,
            connectionType = ConnectionType.AUTOMATIC,
            application = this,
            metaData = Core.Model.AppMetaData(
                name = "TradeBot", description = "Paper trading bot",
                url = "https://github.com", icons = emptyList(), redirect = "tradebot-wc://request"
            ),
            onError = { Wallet.save(this, "error", it.throwable.message ?: "WalletConnect error") }
        )
        SignClient.initialize(Sign.Params.Init(core = CoreClient)) {
            Wallet.save(this, "error", it.throwable.message ?: "WalletConnect error")
        }
        SignClient.setDappDelegate(Wallet.delegate(this))
    }
}

object Wallet {
    fun save(c: Context, name: String, value: String) =
        c.getSharedPreferences("app", Context.MODE_PRIVATE).edit().putString(name, value).apply()

    private fun bot(c: Context, slot: Int) = c.getSharedPreferences(botFile(slot), Context.MODE_PRIVATE)
    // The bot that asked to connect.
    private fun asking(c: Context) = bot(c, c.getSharedPreferences("app", Context.MODE_PRIVATE).getInt("wcSlot", 0))
    private fun slotOf(c: Context, topic: String) = (0 until BOTS).firstOrNull { bot(c, it).getString("topic", "") == topic }

    fun delegate(c: Context) = object : SignClient.DappDelegate {
        override fun onSessionApproved(approvedSession: Sign.Model.ApprovedSession) {
            // Accounts look like eip155:8453:0xabc...
            val address = approvedSession.accounts.firstOrNull()?.substringAfterLast(":") ?: ""
            val slot = c.getSharedPreferences("app", Context.MODE_PRIVATE).getInt("wcSlot", 0)
            val other = (0 until BOTS).firstOrNull {
                it != slot && bot(c, it).getString("address", "").equals(address, ignoreCase = true)
            }
            if (other != null) {
                disconnect(approvedSession.topic)
                asking(c).edit().putString("wstatus", "That wallet is already used by Bot ${other + 1}").apply()
                return
            }
            asking(c).edit().putString("address", address).putString("topic", approvedSession.topic)
                .putString("accounts", approvedSession.accounts.joinToString(" "))
                .putString("redirect", approvedSession.metaData?.redirect ?: "").putString("wstatus", "").apply()
        }
        override fun onSessionRejected(rejectedSession: Sign.Model.RejectedSession) {
            asking(c).edit().putString("wstatus", "Rejected in wallet").apply()
        }
        override fun onSessionUpdate(updatedSession: Sign.Model.UpdatedSession) {}
        override fun onSessionExtend(session: Sign.Model.Session) {}
        override fun onSessionEvent(sessionEvent: Sign.Model.SessionEvent) {}
        override fun onSessionDelete(deletedSession: Sign.Model.DeletedSession) {
            if (deletedSession !is Sign.Model.DeletedSession.Success) return
            val slot = slotOf(c, deletedSession.topic) ?: return
            forget(bot(c, slot))
        }
        override fun onSessionRequestResponse(response: Sign.Model.SessionRequestResponse) {
            val slot = slotOf(c, response.topic) ?: return
            val text = when (val r = response.result) {
                is Sign.Model.JsonRpcResponse.JsonRpcResult -> "Testnet tx sent: ${r.result}"
                is Sign.Model.JsonRpcResponse.JsonRpcError -> "Testnet tx failed: ${r.message}"
            }
            bot(c, slot).edit().putString("wstatus", text).apply()
        }
        override fun onProposalExpired(proposal: Sign.Model.ExpiredProposal) {}
        override fun onRequestExpired(request: Sign.Model.ExpiredRequest) {}
        override fun onConnectionStateChange(state: Sign.Model.ConnectionState) {}
        override fun onError(error: Sign.Model.Error) { save(c, "error", error.throwable.message ?: "Error") }
    }

    fun forget(p: android.content.SharedPreferences) =
        p.edit().remove("accounts").remove("address").remove("topic").remove("redirect").remove("wstatus").apply()

    fun disconnect(topic: String) =
        SignClient.disconnect(Sign.Params.Disconnect(topic), onSuccess = {}, onError = {})

    // Asks your wallet to send 0.001 Sepolia ETH to the bot wallet. You approve it there.
    fun fund(topic: String, from: String, to: String, onSent: () -> Unit, onFail: (String) -> Unit) {
        val tx = """[{"chainId":"0xaa36a7","from":"$from","to":"$to","value":"0x38d7ea4c68000"}]"""
        SignClient.request(
            Sign.Params.Request(sessionTopic = topic, method = "eth_sendTransaction", params = tx, chainId = "eip155:11155111"),
            onSuccess = { _: Sign.Model.SentRequest -> onSent() },
            onError = { onFail(it.throwable.message ?: "Request failed") }
        )
    }

    // Testnet only: wraps 0.0000001 test ETH into WETH. The wallet asks you to approve it.
    fun testWrap(topic: String, address: String, onSent: () -> Unit, onFail: (String) -> Unit) {
        val tx = """[{"chainId":"0xaa36a7","from":"$address","to":"0xfFf9976782d46CC05630D1f6eBAb18b2324d6B14",""" +
            """"value":"0x174876e800","data":"0xd0e30db0"}]"""
        SignClient.request(
            Sign.Params.Request(sessionTopic = topic, method = "eth_sendTransaction", params = tx, chainId = "eip155:11155111"),
            onSuccess = { _: Sign.Model.SentRequest -> onSent() },
            onError = { onFail(it.throwable.message ?: "Request failed") }
        )
    }

    // Asks for a session and hands back the wc: link that a wallet app opens.
    fun connect(onLink: (String) -> Unit, onFail: (String) -> Unit) {
        val pairing = CoreClient.Pairing.create { onFail(it.throwable.message ?: "Pairing failed") } ?: return
        val namespace = Sign.Model.Namespace.Proposal(
            chains = listOf("eip155:8453", "eip155:1", "eip155:56", "eip155:11155111"),
            methods = listOf("eth_sendTransaction", "personal_sign"),
            events = listOf("chainChanged", "accountsChanged")
        )
        SignClient.connect(
            Sign.Params.ConnectParams(sessionNamespaces = mapOf("eip155" to namespace), pairing = pairing),
            onSuccess = { _: String -> onLink(pairing.uri) },
            onError = { onFail(it.throwable.message ?: "Connect failed") }
        )
    }
}
