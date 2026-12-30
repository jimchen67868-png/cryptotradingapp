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

private const val USDC = "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913"
private const val WETH = "0x4200000000000000000000000000000000000006"

class Coin(
    val name: String, val address: String, val unit: Double,
    val key: String, val size: Double, val start: Float, val maxLoss: Double,
)
val COINS = listOf(
    Coin("USDC", USDC, 1e6, "usdc", 50.0, 1000f, 10.0),
    Coin("ETH", WETH, 1e18, "weth", 0.03, 1f, 0.005),
    Coin("cbBTC", "0xcbB7C0000aB88B473b1f5aFd9ef808440eed33Bf", 1e8, "btc", 0.001, 0.02f, 0.0002),
    Coin("cbETH", "0x2Ae3F1Ec7F1F5012CFEab0185bfc7aa3cf0DEc22", 1e18, "cbeth", 0.03, 1f, 0.005),
    Coin("LINK", "0x88Fb150BDc53A65fe94Dea0c9BA0a6dAf8C6e196", 1e18, "link", 5.0, 100f, 1.0),
)

// money = first coin (what you hold and count profit in), asset = second coin.
class Pair2(val coin: Coin, val money: Coin)
fun pairOf(prefs: android.content.SharedPreferences) =
    Pair2(COINS[prefs.getInt("asset", 1)], COINS[prefs.getInt("money", 0)])

class BotService : Service() {
    companion object { @Volatile var running = false }
    private var worker: Thread? = null
    private var lock: PowerManager.WakeLock? = null
    private val prefs by lazy { getSharedPreferences("bot", MODE_PRIVATE) }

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
                    try { tick() } catch (e: InterruptedException) { break }
                    catch (e: Exception) { note("Error: ${e.message}") }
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

    private fun quote(sell: String, buy: String, amount: Long): Pair<Double, Double> {
        val c = URL("https://api.0x.org/swap/allowance-holder/price?chainId=8453" +
            "&sellToken=$sell&buyToken=$buy&sellAmount=$amount").openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 10_000
        c.setRequestProperty("0x-api-key", prefs.getString("key", ""))
        c.setRequestProperty("0x-version", "v2")
        if (c.responseCode != 200) throw Exception("0x error ${c.responseCode}")
        val j = JSONObject(c.inputStream.bufferedReader().readText())
        if (!j.optBoolean("liquidityAvailable")) throw Exception("No liquidity")
        // Estimated network fee, in ETH. Refuse to trade without it.
        val fee = j.getString("totalNetworkFee").toDouble() / 1e18
        return j.getString("buyAmount").toDouble() to fee
    }

    // Network fee (paid in ETH) converted to the pair's money.
    // Network fee (paid in ETH) converted to the first coin.
    private fun gasCost(pair: Pair2, fee: Double, price: Double) = when {
        pair.money.address == WETH -> fee
        pair.coin.address == WETH -> fee * price
        else -> fee * quote(WETH, pair.money.address, 10_000_000_000_000_000L).first / pair.money.unit / 0.01
    }

    private fun tick() {
        val pair = pairOf(prefs)
        val buyBelow = prefs.getString("buy", "")!!.toDouble()
        val sellAbove = prefs.getString("sell", "")!!.toDouble()
        val stopLoss = prefs.getString("stop", "")!!.toDouble()
        var cash = prefs.getFloat(pair.money.key, pair.money.start).toDouble()
        var eth = prefs.getString("eth", "0")!!.toDouble()
        var cost = prefs.getFloat("cost", 0f).toDouble()
        val today = LocalDate.now(ZoneOffset.UTC).toString()
        var dayPnl = if (prefs.getString("day_${pair.money.key}", "") == today) prefs.getFloat("pnl_${pair.money.key}", 0f).toDouble() else 0.0

        if (eth == 0.0) {
            val (amount, fee) = quote(pair.money.address, pair.coin.address, (pair.money.size * pair.money.unit).toLong())
            val got = amount / pair.coin.unit
            val price = pair.money.size / got
            val gas = gasCost(pair, fee, price)
            note("${pair.coin.name} buy price %.4f ${pair.money.name}".format(price))
            if (!prefs.getBoolean("paused", false) && price <= buyBelow && price > stopLoss &&
                dayPnl > -pair.money.maxLoss && cash >= pair.money.size + gas) {
                cash -= pair.money.size + gas; eth = got; cost = pair.money.size + gas
                note("PAPER BUY %.8f ${pair.coin.name}, gas %.6f ${pair.money.name}".format(got, gas))
            }
        } else {
            val (amount, fee) = quote(pair.coin.address, pair.money.address, (eth * pair.coin.unit).toLong())
            val value = amount / pair.money.unit
            val price = value / eth
            val gas = gasCost(pair, fee, price)
            note("${pair.coin.name} sell price %.4f ${pair.money.name}".format(price))
            if (price >= sellAbove || price <= stopLoss) {
                cash += value - gas; dayPnl += value - gas - cost
                note("PAPER SELL, gas %.6f, profit/loss %.6f ${pair.money.name}".format(gas, value - gas - cost))
                eth = 0.0; cost = 0.0
            }
        }
        prefs.edit().putFloat(pair.money.key, cash.toFloat()).putString("eth", eth.toString())
            .putFloat("cost", cost.toFloat()).putString("day_${pair.money.key}", today).putFloat("pnl_${pair.money.key}", dayPnl.toFloat()).apply()
    }
}
