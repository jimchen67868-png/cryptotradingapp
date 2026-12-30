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

    private fun quote(sell: String, buy: String, amount: Long): Double {
        val c = URL("https://api.0x.org/swap/allowance-holder/price?chainId=8453" +
            "&sellToken=$sell&buyToken=$buy&sellAmount=$amount").openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 10_000
        c.setRequestProperty("0x-api-key", prefs.getString("key", ""))
        c.setRequestProperty("0x-version", "v2")
        if (c.responseCode != 200) throw Exception("0x error ${c.responseCode}")
        val j = JSONObject(c.inputStream.bufferedReader().readText())
        if (!j.optBoolean("liquidityAvailable")) throw Exception("No liquidity")
        return j.getString("buyAmount").toDouble()
    }

    private fun tick() {
        val buyBelow = prefs.getString("buy", "")!!.toDouble()
        val sellAbove = prefs.getString("sell", "")!!.toDouble()
        val stopLoss = prefs.getString("stop", "")!!.toDouble()
        var usdc = prefs.getFloat("usdc", 1000f).toDouble()
        var eth = prefs.getString("eth", "0")!!.toDouble()
        var cost = prefs.getFloat("cost", 0f).toDouble()
        val today = LocalDate.now(ZoneOffset.UTC).toString()
        var dayPnl = if (prefs.getString("day", "") == today) prefs.getFloat("pnl", 0f).toDouble() else 0.0

        if (eth == 0.0) {
            val got = quote(USDC, WETH, 50_000_000L) / 1e18
            val price = 50 / got
            note("Buy price %.2f".format(price))
            if (!prefs.getBoolean("paused", false) && price <= buyBelow && price > stopLoss &&
                dayPnl > -10 && usdc >= 50) {
                usdc -= 50; eth = got; cost = 50.0
                note("PAPER BUY %.6f ETH".format(got))
            }
        } else {
            val value = quote(WETH, USDC, (eth * 1e18).toLong()) / 1e6
            val price = value / eth
            note("Sell price %.2f".format(price))
            if (price >= sellAbove || price <= stopLoss) {
                usdc += value; dayPnl += value - cost
                note("PAPER SELL, profit/loss %.2f USDC".format(value - cost))
                eth = 0.0; cost = 0.0
            }
        }
        prefs.edit().putFloat("usdc", usdc.toFloat()).putString("eth", eth.toString())
            .putFloat("cost", cost.toFloat()).putString("day", today).putFloat("pnl", dayPnl.toFloat()).apply()
    }
}
