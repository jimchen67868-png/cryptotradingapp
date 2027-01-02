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
    private val AMOUNT = BigInteger("100000000000000") // 0.0001 ETH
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

    private fun store(c: Context, secret: ByteArray) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, lockKey()) }
        prefs(c).edit().putString("key", Base64.encodeToString(cipher.doFinal(secret), Base64.NO_WRAP))
            .putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP)).apply()
    }

    // The test wallet is made on this phone. Only its encrypted key is stored.
    @Synchronized
    private fun secret(c: Context): ByteArray {
        val p = prefs(c)
        val saved = p.getString("key", null)
            ?: return ByteArray(32).also { SecureRandom().nextBytes(it); store(c, it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, lockKey(),
            GCMParameterSpec(128, Base64.decode(p.getString("iv", ""), Base64.NO_WRAP)))
        return cipher.doFinal(Base64.decode(saved, Base64.NO_WRAP))
    }

    private fun wallet(c: Context) = Credentials.create(ECKeyPair.create(BigInteger(1, secret(c))))

    // Backup code = "TB1:" + salt + iv + the key encrypted with your password.
    private fun passwordCipher(mode: Int, password: String, salt: ByteArray, iv: ByteArray): Cipher {
        val spec = javax.crypto.spec.PBEKeySpec(password.toCharArray(), salt, 600_000, 256)
        val bytes = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, javax.crypto.spec.SecretKeySpec(bytes, "AES"), GCMParameterSpec(128, iv))
        }
    }

    private fun backup(c: Context, password: String): String {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val locked = passwordCipher(Cipher.ENCRYPT_MODE, password, salt, iv).doFinal(secret(c))
        return "TB1:" + Base64.encodeToString(salt + iv + locked, Base64.NO_WRAP)
    }

    private fun restore(c: Context, code: String, password: String) {
        require(code.startsWith("TB1:")) { "Not a backup code" }
        val all = Base64.decode(code.removePrefix("TB1:"), Base64.NO_WRAP)
        val key = passwordCipher(Cipher.DECRYPT_MODE, password, all.copyOfRange(0, 16), all.copyOfRange(16, 28))
            .doFinal(all.copyOfRange(28, all.size))
        store(c, key)
    }

    // Sends the bot wallet's Sepolia ETH to your connected wallet, keeping back the gas.
    @Synchronized
    private fun withdraw(c: Context, to: String) {
        try {
            val me = wallet(c)
            val balance = hex(rpc("eth_getBalance", me.address, "latest"))
            val gasPrice = hex(rpc("eth_gasPrice")) * BigInteger.valueOf(12) / BigInteger.TEN
            val call = JSONObject().put("from", me.address).put("to", to).put("value", "0x1")
            val gas = hex(rpc("eth_estimateGas", call)) * BigInteger.valueOf(3) / BigInteger.valueOf(2)
            val value = balance - gas * gasPrice
            if (value.signum() <= 0) throw Exception("Nothing to withdraw")
            val nonce = hex(rpc("eth_getTransactionCount", me.address, "pending"))
            val signed = TransactionEncoder.signMessage(
                RawTransaction.createTransaction(nonce, gasPrice, gas, to, value, ""), CHAIN, me)
            val hash = rpc("eth_sendRawTransaction", "0x" + signed.joinToString("") { "%02x".format(it) })
            note(c, "Withdraw sent, check on Sepolia: $hash")
        } catch (e: Exception) {
            note(c, "Withdraw error: ${e.message}")
        }
    }

    // A dialog with password (and optionally backup code) boxes.
    private fun ask(a: Activity, title: String, message: String, withCode: Boolean, done: (String, String) -> Unit) {
        val box = android.widget.LinearLayout(a).apply { orientation = android.widget.LinearLayout.VERTICAL }
        val code = android.widget.EditText(a).apply { hint = "Paste backup code" }
        if (withCode) box.addView(code)
        val pass = android.widget.EditText(a).apply {
            hint = "Password (10+ characters)"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(pass)
        AlertDialog.Builder(a).setTitle(title).setMessage(message).setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("OK") { _, _ ->
                val password = pass.text.toString()
                if (password.length < 10) Toast.makeText(a, "Use at least 10 characters", Toast.LENGTH_LONG).show()
                else done(code.text.toString().trim(), password)
            }.show()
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

    // Uniswap v3 on Ethereum Sepolia.
    private const val ROUTER = "0x3bFA4769FB09eefC5a80d6E87c3B9C650f7Ae48E"
    private const val USDC = "0x1c7D4B196Cb0C7B01d743Fbc6116a902379C7238"

    private fun word(n: BigInteger) = n.toString(16).padStart(64, '0')
    private fun word(address: String) = address.removePrefix("0x").lowercase().padStart(64, '0')

    private fun balance(token: String, owner: String) =
        hex(rpc("eth_call", JSONObject().put("to", token).put("data", "0x70a08231" + word(owner)), "latest"))

    // Signs, sends and waits. Throws unless the network confirms success.
    private fun transact(c: Context, what: String, to: String, data: String, value: BigInteger): String {
        val me = wallet(c)
        val call = JSONObject().put("from", me.address).put("to", to).put("data", data)
            .put("value", "0x" + value.toString(16))
        // A transaction that would fail is rejected here, before it is sent.
        val gas = hex(rpc("eth_estimateGas", call)) * BigInteger.valueOf(3) / BigInteger.valueOf(2)
        val nonce = hex(rpc("eth_getTransactionCount", me.address, "pending"))
        val gasPrice = hex(rpc("eth_gasPrice")) * BigInteger.valueOf(12) / BigInteger.TEN
        val signed = TransactionEncoder.signMessage(
            RawTransaction.createTransaction(nonce, gasPrice, gas, to, value, data), CHAIN, me)
        val hash = rpc("eth_sendRawTransaction", "0x" + signed.joinToString("") { "%02x".format(it) })
        note(c, "$what sent, waiting: $hash")
        for (attempt in 1..24) {
            Thread.sleep(5_000)
            val receipt = rpc("eth_getTransactionReceipt", hash)
            if (receipt == "null") continue
            if (JSONObject(receipt).getString("status") != "0x1") throw Exception("$what FAILED: $hash")
            return hash
        }
        throw Exception("$what not confirmed yet: $hash")
    }

    // The pool fee tier that pays most, and what it would pay.
    private fun best(c: Context, tokenIn: String, tokenOut: String, amount: BigInteger, value: BigInteger): Pair<Long, BigInteger> {
        val me = wallet(c).address
        return listOf(500L, 3000L, 10000L).mapNotNull { fee ->
            runCatching {
                val call = JSONObject().put("from", me).put("to", ROUTER)
                    .put("data", swapData(tokenIn, tokenOut, fee, me, amount, BigInteger.ZERO))
                    .put("value", "0x" + value.toString(16))
                fee to hex(rpc("eth_call", call, "latest"))
            }.getOrNull()
        }.maxByOrNull { it.second } ?: throw Exception("No test pool could do this swap")
    }

    private fun swapData(tokenIn: String, tokenOut: String, fee: Long, me: String, amount: BigInteger, min: BigInteger) =
        "0x04e45aaf" + word(tokenIn) + word(tokenOut) + word(BigInteger.valueOf(fee)) + word(me) +
            word(amount) + word(min) + word(BigInteger.ZERO)

    // Refuses more than 5% below the quote.
    private fun swap(c: Context, what: String, tokenIn: String, tokenOut: String, amount: BigInteger, value: BigInteger): String {
        val (fee, out) = best(c, tokenIn, tokenOut, amount, value)
        val min = out * BigInteger.valueOf(95) / BigInteger.valueOf(100)
        return transact(c, what, ROUTER, swapData(tokenIn, tokenOut, fee, wallet(c).address, amount, min), value)
    }

    fun isOn(c: Context) = prefs(c).getBoolean("on", false)

    // What the Sepolia pool pays now: USDC units for 0.0001 ETH, or ETH units for some USDC.
    fun quoteBuy(c: Context, wei: BigInteger) = best(c, WETH, USDC, wei, wei).second
    fun quoteSell(c: Context, usdc: BigInteger): BigInteger {
        // Quoting needs the router to be allowed to take the USDC.
        val me = wallet(c).address
        val allowed = hex(rpc("eth_call", JSONObject().put("to", USDC)
            .put("data", "0xdd62ed3e" + word(me) + word(ROUTER)), "latest"))
        if (allowed < usdc) transact(c, "Approve", USDC, "0x095ea7b3" + word(ROUTER) + word(usdc), BigInteger.ZERO)
        return best(c, USDC, WETH, usdc, BigInteger.ZERO).second
    }

    private fun countTrade(c: Context) {
        val p = prefs(c)
        val today = LocalDate.now().toString()
        val used = if (p.getString("day", "") == today) p.getInt("count", 0) else 0
        if (used >= DAILY_LIMIT) throw Exception("Daily limit of $DAILY_LIMIT reached")
        p.edit().putString("day", today).putInt("count", used + 1).apply()
    }

    // Swaps 0.0001 ETH for USDC and returns the USDC units received.
    @Synchronized
    fun buy(c: Context, wei: BigInteger = AMOUNT): BigInteger {
        countTrade(c)
        val me = wallet(c).address
        val before = balance(USDC, me)
        val hash = swap(c, "Buy USDC", WETH, USDC, wei, wei)
        note(c, "Bought USDC, SUCCESS: $hash")
        Thread.sleep(5_000)
        return balance(USDC, me) - before
    }

    @Synchronized
    fun sell(c: Context, amount: BigInteger) {
        countTrade(c)
        val me = wallet(c).address
        val usdc = amount.min(balance(USDC, me))
        if (usdc.signum() == 0) throw Exception("No test USDC to sell")
        transact(c, "Approve", USDC, "0x095ea7b3" + word(ROUTER) + word(usdc), BigInteger.ZERO)
        Thread.sleep(5_000)
        swap(c, "Sell USDC", USDC, WETH, usdc, BigInteger.ZERO)
        Thread.sleep(5_000)
        val hash = transact(c, "Unwrap", WETH, "0x2e1a7d4d" + word(balance(WETH, me)), BigInteger.ZERO)
        note(c, "Sold USDC for ETH, SUCCESS: $hash")
    }

    // The two "now" buttons in the menu.
    fun send(c: Context, isBuy: Boolean) {
        try {
            if (isBuy) buy(c) else sell(c, balance(USDC, wallet(c).address))
        } catch (e: Exception) {
            note(c, "Auto-sign error: ${e.message}")
        }
    }

    fun menu(a: Activity) {
        val on = prefs(a).getBoolean("on", false)
        val items = arrayOf("Copy test wallet address", if (on) "Turn auto-sign OFF" else "Turn auto-sign ON",
            "Buy USDC now (0.0001 ETH)", "Sell USDC now", "Copy last result",
            "Fund bot with 0.001 ETH", "Withdraw to my wallet", "Back up bot wallet", "Restore bot wallet")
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
                5, 6 -> {
                    val app = a.getSharedPreferences("app", Context.MODE_PRIVATE)
                    val mine = a.getSharedPreferences(botFile(app.getInt("slot", 0)), Context.MODE_PRIVATE)
                    val owner = mine.getString("address", "")!!
                    val topic = mine.getString("topic", "")!!
                    val fail = { msg: String -> note(a, msg); Unit }
                    if (owner.isEmpty() || topic.isEmpty()) {
                        Toast.makeText(a, "Connect your wallet first", Toast.LENGTH_LONG).show()
                    } else if (i == 5) {
                        if (!mine.getString("accounts", "")!!.contains("eip155:11155111:")) {
                            note(a, "Your wallet did not approve Sepolia. Turn on testnets, then reconnect.")
                        } else AlertDialog.Builder(a).setTitle("Fund on SEPOLIA only")
                            .setMessage("Your wallet must show Sepolia before you approve. " +
                                "If it shows Ethereum Mainnet or any other network, REJECT it.")
                            .setNegativeButton("Cancel", null)
                            .setPositiveButton("Send request") { _, _ ->
                                try {
                                    Wallet.fund(topic, owner, wallet(a).address,
                                        { a.runOnUiThread { Toast.makeText(a, "Check it says Sepolia", Toast.LENGTH_LONG).show() } },
                                        fail)
                                } catch (e: Exception) { note(a, "Fund error: ${e.message}") }
                            }.show()
                    } else {
                        AlertDialog.Builder(a).setTitle("Withdraw all Sepolia ETH?").setMessage("To $owner")
                            .setNegativeButton("Cancel", null)
                            .setPositiveButton("Withdraw") { _, _ ->
                                prefs(a).edit().putBoolean("on", false).apply()
                                thread { withdraw(a.applicationContext, owner) }
                            }.show()
                    }
                }
                7 -> ask(a, "Back up bot wallet",
                    "Save the code and password somewhere safe. Anyone with both controls the bot wallet.", false) { _, pw ->
                    try { copy(backup(a, pw)) } catch (e: Exception) { note(a, "Backup error: ${e.message}") }
                }
                8 -> ask(a, "Restore bot wallet",
                    "This replaces the current bot wallet. Back it up or withdraw first.", true) { code, pw ->
                    try {
                        restore(a, code, pw)
                        note(a, "Restored " + wallet(a).address)
                    } catch (e: Exception) { note(a, "Restore failed: wrong password or code") }
                }
            }
        }.show()
    }
}
