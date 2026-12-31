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

    fun delegate(c: Context) = object : SignClient.DappDelegate {
        override fun onSessionApproved(approvedSession: Sign.Model.ApprovedSession) {
            // Accounts look like eip155:8453:0xabc...
            save(c, "address", approvedSession.accounts.firstOrNull()?.substringAfterLast(":") ?: "")
            save(c, "error", "")
            save(c, "topic", approvedSession.topic)
            save(c, "redirect", approvedSession.metaData?.redirect ?: "")
        }
        override fun onSessionRejected(rejectedSession: Sign.Model.RejectedSession) { save(c, "error", "Wallet rejected") }
        override fun onSessionUpdate(updatedSession: Sign.Model.UpdatedSession) {}
        override fun onSessionExtend(session: Sign.Model.Session) {}
        override fun onSessionEvent(sessionEvent: Sign.Model.SessionEvent) {}
        override fun onSessionDelete(deletedSession: Sign.Model.DeletedSession) { save(c, "address", "") }
        override fun onSessionRequestResponse(response: Sign.Model.SessionRequestResponse) {
            when (val r = response.result) {
                is Sign.Model.JsonRpcResponse.JsonRpcResult -> save(c, "error", "Testnet tx sent: ${r.result}")
                is Sign.Model.JsonRpcResponse.JsonRpcError -> save(c, "error", "Testnet tx failed: ${r.message}")
            }
        }
        override fun onProposalExpired(proposal: Sign.Model.ExpiredProposal) {}
        override fun onRequestExpired(request: Sign.Model.ExpiredRequest) {}
        override fun onConnectionStateChange(state: Sign.Model.ConnectionState) {}
        override fun onError(error: Sign.Model.Error) { save(c, "error", error.throwable.message ?: "Error") }
    }

    // Ethereum Sepolia only: wraps 0.0001 test ETH into WETH. The wallet asks you to approve it.
    fun testWrap(topic: String, address: String, onSent: () -> Unit, onFail: (String) -> Unit) {
        val tx = """[{"from":"$address","to":"0xfFf9976782d46CC05630D1f6eBAb18b2324d6B14",""" +
            """"value":"0x5af3107a4000","data":"0xd0e30db0"}]"""
        SignClient.request(
            Sign.Params.Request(sessionTopic = topic, method = "eth_sendTransaction", params = tx, chainId = "eip155:11155111"),
            onSuccess = { _: Sign.Model.SentRequest -> onSent() },
            onError = { onFail(it.throwable.message ?: "Request failed") }
        )
    }

    // Asks for a session and hands back the wc: link that a wallet app opens.
    fun connect(onLink: (String) -> Unit, onFail: (String) -> Unit) {
        val pairing = CoreClient.Pairing.create { onFail(it.throwable.message ?: "Pairing failed") } ?: return
        val namespace = Sign.Model.Namespaces.Proposal(
            chains = listOf("eip155:8453", "eip155:1", "eip155:56", "eip155:11155111"),
            methods = listOf("eth_sendTransaction", "personal_sign"),
            events = listOf("chainChanged", "accountsChanged")
        )
        SignClient.connect(
            Sign.Params.ConnectParams(optionalNamespaces = mapOf("eip155" to namespace), pairing = pairing),
            onSuccess = { _: String -> onLink(pairing.uri) },
            onError = { onFail(it.throwable.message ?: "Connect failed") }
        )
    }
}
