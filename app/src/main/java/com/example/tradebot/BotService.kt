package com.example.tradebot

import android.app.*
import android.content.Intent
import android.os.*
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.*
import kotlin.concurrent.thread

class Coin(val name: String, val address: String, val decimals: Int, val size: Double, val start: Float) {
    val unit get() = Math.pow(10.0, decimals.toDouble())
    val maxLoss get() = size / 5
}
// In every chain, coin 1 is the wrapped gas coin (used to price network fees).
class Chain(val name: String, val id: Int, val coins: List<Coin>)

val CHAINS = listOf(
    Chain("Base", 8453, listOf(
        Coin("USDC", "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913", 6, 50.0, 1000f),
        Coin("ETH", "0x4200000000000000000000000000000000000006", 18, 0.03, 1f),
        Coin("cbBTC", "0xcbB7C0000aB88B473b1f5aFd9ef808440eed33Bf", 8, 0.001, 0.02f),
        Coin("cbETH", "0x2Ae3F1Ec7F1F5012CFEab0185bfc7aa3cf0DEc22", 18, 0.03, 1f),
        Coin("LINK", "0x88Fb150BDc53A65fe94Dea0c9BA0a6dAf8C6e196", 18, 5.0, 100f),
    )),
    Chain("Ethereum", 1, listOf(
        Coin("USDC", "0xA0b86991c6218b36c1d19D4a2e9Eb0cE3606eB48", 6, 500.0, 5000f),
        Coin("ETH", "0xC02aaA39b223FE8D0A0e5C4F27eAD9083C756Cc2", 18, 0.3, 3f),
        Coin("WBTC", "0x2260FAC5E5542a773Aa44fBCfeDf7C193bc2C599", 8, 0.01, 0.1f),
    )),
    Chain("BNB Chain", 56, listOf(
        Coin("USDC", "0x8AC76a51cc950d9822D68b83fE1Ad97B32Cd580d", 18, 50.0, 1000f),
        Coin("BNB", "0xbb4CdB9CBd36B01bD1cBaEBF2De08d9173bc095c", 18, 0.1, 3f),
        Coin("BTC (BTCB)", "0x7130d2A12B9BCbFAe4f2634d864A1Ee1Ce3Ead9c", 18, 0.001, 0.02f),
        Coin("LTC (pegged)", "0x4338665CBB7B2485A8855A139b75D5e34AB0DB94", 18, 1.0, 20f),
    )),
)

// money = first coin (what you hold and count profit in), coin = second coin.
class Pair2(val chain: Chain, val coin: Coin, val money: Coin) {
    val moneyKey get() = "${chain.id}_${money.name}"
}
fun pairOf(prefs: android.content.SharedPreferences): Pair2 {
    val chain = CHAINS[prefs.getInt("chain", 0)]
    return Pair2(chain, chain.coins[prefs.getInt("asset", 1)], chain.coins[prefs.getInt("money", 0)])
}

const val BOTS = 3
// Bot 1 keeps the old name, so its settings and balance survive the update.
fun botFile(slot: Int) = if (slot == 0) "bot" else "bot$slot"

class BotService : Service() {
    companion object { @Volatile var running = false }
    private var worker: Thread? = null
    private var lock: PowerManager.WakeLock? = null
    // The bot being checked right now. Only the worker thread changes it.
    private lateinit var prefs: android.content.SharedPreferences

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val channel = NotificationChannel("bot", "Bot status", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        startForeground(1, Notification.Builder(this, "bot")
            .setContentTitle("TradeBot is running (paper)")
            .setSmallIcon(android.R.drawable.stat_notify_sync).build())
        if (worker?.isAlive != true) {
            running = true
            lock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tradebot:bot").apply { acquire() }
            worker = thread {
                while (running) {
                    for (slot in 0 until BOTS) {
                        if (!running) break
                        prefs = getSharedPreferences(botFile(slot), MODE_PRIVATE)
                        if (!prefs.getBoolean("on", false)) continue
                        try { tick() } catch (e: Exception) { note("Error: ${e.message}") }
                    }
                    try { Thread.sleep(30_000) } catch (e: InterruptedException) { break }
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        worker?.interrupt()
        lock?.let { if (it.isHeld) it.release() }
    }

    private fun note(msg: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val old = prefs.getString("log", "")!!.lines().take(29)
        prefs.edit().putString("log", (listOf("$time $msg") + old).joinToString("\n")).apply()
    }

    private fun quote(chain: Chain, sell: String, buy: String, amount: Double): Pair<Double, Double> {
        val c = URL(BuildConfig.PROXY_URL + "/swap/allowance-holder/price?chainId=${chain.id}" +
            "&sellToken=$sell&buyToken=$buy&sellAmount=${java.math.BigDecimal(amount).toBigInteger()}").openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 10_000
        if (c.responseCode != 200) throw Exception("0x error ${c.responseCode}")
        val j = JSONObject(c.inputStream.bufferedReader().readText())
        if (!j.optBoolean("liquidityAvailable")) throw Exception("No liquidity")
        // Estimated network fee, in ETH. Refuse to trade without it.
        val fee = j.getString("totalNetworkFee").toDouble() / 1e18
        return j.getString("buyAmount").toDouble() to fee
    }

    // Network fee (paid in the chain's gas coin) converted to the first coin.
    private fun gasCost(pair: Pair2, fee: Double, price: Double): Double {
        val native = pair.chain.coins[1]
        return when {
            pair.money == native -> fee
            pair.coin == native -> fee * price
            else -> fee * quote(pair.chain, native.address, pair.money.address, 1e16).first / pair.money.unit / 0.01
        }
    }

    private fun tick() {
        val pair = pairOf(prefs)
        val buyBelow = prefs.getString("buy", "")!!.toDouble()
        val sellAbove = prefs.getString("sell", "")!!.toDouble()
        val stopLoss = prefs.getString("stop", "")!!.toDoubleOrNull() ?: 0.0 // blank = none
        var cash = prefs.getFloat(pair.moneyKey, pair.money.start).toDouble()
        var eth = prefs.getString("eth", "0")!!.toDouble()
        var cost = prefs.getFloat("cost", 0f).toDouble()
        val today = LocalDate.now(ZoneOffset.UTC).toString()
        var dayPnl = if (prefs.getString("day_${pair.moneyKey}", "") == today) prefs.getFloat("pnl_${pair.moneyKey}", 0f).toDouble() else 0.0

        // Blank means no limit.
        val maxGas = prefs.getString("maxgas", "")!!.toDoubleOrNull() ?: Double.MAX_VALUE

        if (eth == 0.0) {
            val (amount, fee) = quote(pair.chain, pair.money.address, pair.coin.address, pair.money.size * pair.money.unit)
            val got = amount / pair.coin.unit
            val price = pair.money.size / got
            val gas = gasCost(pair, fee, price)
            note("${pair.coin.name} buy price %.4f ${pair.money.name}".format(price))
            if (!prefs.getBoolean("paused", false) && price <= buyBelow && price > stopLoss &&
                dayPnl > -pair.money.maxLoss && cash >= pair.money.size + gas) {
                if (gas > maxGas) note("Buy skipped: gas %.6f over limit".format(gas))
                else {
                cash -= pair.money.size + gas; eth = got; cost = pair.money.size + gas
                note("PAPER BUY %.8f ${pair.coin.name}, gas %.6f ${pair.money.name}".format(got, gas))
                }
            }
        } else {
            val (amount, fee) = quote(pair.chain, pair.coin.address, pair.money.address, eth * pair.coin.unit)
            val value = amount / pair.money.unit
            val price = value / eth
            val gas = gasCost(pair, fee, price)
            note("${pair.coin.name} sell price %.4f ${pair.money.name}".format(price))
            // The limit never blocks a stop-loss.
            if (price > stopLoss && price >= sellAbove && gas > maxGas) {
                note("Sell skipped: gas %.6f over limit".format(gas))
            } else if (price >= sellAbove || price <= stopLoss) {
                cash += value - gas; dayPnl += value - gas - cost
                note("PAPER SELL, gas %.6f, profit/loss %.6f ${pair.money.name}".format(gas, value - gas - cost))
                eth = 0.0; cost = 0.0
            }
        }
        prefs.edit().putFloat(pair.moneyKey, cash.toFloat()).putString("eth", eth.toString())
            .putFloat("cost", cost.toFloat()).putString("day_${pair.moneyKey}", today).putFloat("pnl_${pair.moneyKey}", dayPnl.toFloat()).apply()
    }
}
