package com.example.tradebot

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import org.web3j.crypto.Credentials
import org.web3j.crypto.ECKeyPair
import org.web3j.crypto.RawTransaction
import org.web3j.crypto.TransactionEncoder
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.security.SecureRandom
import java.time.LocalDate
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.concurrent.thread

// Auto-signing test. Ethereum SEPOLIA ONLY: the chain id is fixed and signed into every transaction.
object Auto {
    private const val CHAIN = 11155111L
    private const val RPC = "https://ethereum-sepolia-rpc.publicnode.com"
    private const val WETH = "0xfFf9976782d46CC05630D1f6eBAb18b2324d6B14"
    private val AMOUNT = BigInteger("100000000000") // 0.0000001 ETH
    private const val DAILY_LIMIT = 10

    private fun prefs(c: Context) = c.getSharedPreferences("auto", Context.MODE_PRIVATE)
    private fun note(c: Context, msg: String) = prefs(c).edit().putString("last", msg).apply()
    fun status(c: Context) = "Auto-sign (Sepolia): " + (if (prefs(c).getBoolean("on", false)) "ON" else "off") +
        prefs(c).getString("last", "")!!.let { if (it.isEmpty()) "" else "\n$it" }

    // AES key that never leaves Android's Keystore.
    private fun lockKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("tradebot-auto", null) as SecretKey?)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("tradebot-auto",
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    // The test wallet is made on this phone. Only its encrypted key is stored.
    @Synchronized
    private fun wallet(c: Context): Credentials {
        val p = prefs(c)
        val saved = p.getString("key", null)
        val secret: ByteArray
        if (saved == null) {
            secret = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, lockKey()) }
            p.edit().putString("key", Base64.encodeToString(cipher.doFinal(secret), Base64.NO_WRAP))
                .putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP)).apply()
        } else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, lockKey(),
                GCMParameterSpec(128, Base64.decode(p.getString("iv", ""), Base64.NO_WRAP)))
            secret = cipher.doFinal(Base64.decode(saved, Base64.NO_WRAP))
        }
        return Credentials.create(ECKeyPair.create(BigInteger(1, secret)))
    }

    private fun rpc(method: String, vararg params: Any): String {
        val con = URL(RPC).openConnection() as HttpURLConnection
        con.connectTimeout = 10_000
        con.readTimeout = 10_000
        con.requestMethod = "POST"
        con.doOutput = true
        con.setRequestProperty("Content-Type", "application/json")
        val body = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method)
            .put("params", JSONArray(params.toList()))
        con.outputStream.use { it.write(body.toString().toByteArray()) }
        val reply = JSONObject(con.inputStream.bufferedReader().readText())
        if (reply.has("error")) throw Exception(reply.getJSONObject("error").optString("message"))
        return reply.getString("result")
    }

    private fun hex(s: String) = BigInteger(s.removePrefix("0x"), 16)

    // buy = wrap ETH into WETH, sell = unwrap it. Call from a background thread.
    @Synchronized
    fun send(c: Context, buy: Boolean) {
        try {
            val p = prefs(c)
            val today = LocalDate.now().toString()
            val used = if (p.getString("day", "") == today) p.getInt("count", 0) else 0
            if (used >= DAILY_LIMIT) throw Exception("Daily limit of $DAILY_LIMIT reached")
            val me = wallet(c)
            val nonce = hex(rpc("eth_getTransactionCount", me.address, "pending"))
            val gasPrice = hex(rpc("eth_gasPrice")) * BigInteger.valueOf(12) / BigInteger.TEN
            val data = if (buy) "0xd0e30db0" else "0x2e1a7d4d" + AMOUNT.toString(16).padStart(64, '0')
            // Ask the network how much gas this needs, and add half as a margin.
            // A transaction that would fail is rejected here, before it is sent.
            val call = JSONObject().put("from", me.address).put("to", WETH).put("data", data)
                .put("value", "0x" + (if (buy) AMOUNT else BigInteger.ZERO).toString(16))
            val gasLimit = hex(rpc("eth_estimateGas", call)) * BigInteger.valueOf(3) / BigInteger.valueOf(2)
            val tx = RawTransaction.createTransaction(nonce, gasPrice, gasLimit,
                WETH, if (buy) AMOUNT else BigInteger.ZERO, data)
            val signed = TransactionEncoder.signMessage(tx, CHAIN, me)
            val hash = rpc("eth_sendRawTransaction", "0x" + signed.joinToString("") { "%02x".format(it) })
            p.edit().putString("day", today).putInt("count", used + 1).apply()
            val what = if (buy) "Wrap" else "Unwrap"
            note(c, "$what sent, waiting: $hash")
            // Report what really happened, not just that it was sent.
            for (attempt in 1..18) {
                Thread.sleep(5_000)
                val receipt = rpc("eth_getTransactionReceipt", hash)
                if (receipt == "null") continue
                val ok = JSONObject(receipt).getString("status") == "0x1"
                note(c, "$what ${if (ok) "SUCCESS" else "FAILED"}: $hash")
                return
            }
        } catch (e: Exception) {
            note(c, "Auto-sign error: ${e.message}")
        }
    }

    // Called by the bot after a pretend trade.
    fun onTrade(c: Context, buy: Boolean) {
        if (prefs(c).getBoolean("on", false)) send(c, buy)
    }

    fun menu(a: Activity) {
        val on = prefs(a).getBoolean("on", false)
        val items = arrayOf("Copy test wallet address", if (on) "Turn auto-sign OFF" else "Turn auto-sign ON",
            "Wrap now (test)", "Unwrap now (test)", "Copy last result")
        fun copy(text: String) {
            a.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("TradeBot", text))
            Toast.makeText(a, "Copied", Toast.LENGTH_SHORT).show()
        }
        AlertDialog.Builder(a).setTitle("Auto-sign, Sepolia test only").setItems(items) { _, i ->
            when (i) {
                0 -> try { copy(wallet(a).address) } catch (e: Exception) { note(a, "Wallet error: ${e.message}") }
                1 -> prefs(a).edit().putBoolean("on", !on).apply()
                2 -> thread { send(a.applicationContext, true) }
                3 -> thread { send(a.applicationContext, false) }
                4 -> copy(prefs(a).getString("last", "")!!)
            }
        }.show()
    }
}
