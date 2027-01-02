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
const val SEPOLIA = 11155111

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
    // Testnet: real swaps with test money. ETH is the first coin, USDC the second.
    Chain("Sepolia testnet", SEPOLIA, listOf(
        Coin("USDC", "0x1c7D4B196Cb0C7B01d743Fbc6116a902379C7238", 6, 0.1, 0f),
        Coin("ETH", "0xfFf9976782d46CC05630D1f6eBAb18b2324d6B14", 18, 0.0001, 0f),
    )),
)

// money = first coin (what you hold and count profit in), coin = second coin.
// level = which of a coin's price orders this is.
// Highest order number used so far for a coin.
fun topKey(chain: Chain, money: Coin, coin: Coin) = "top_${chain.id}_${money.name}_${coin.name}"
class Pair2(val chain: Chain, val coin: Coin, val money: Coin, val level: Int = 0) {
    val moneyKey get() = "${chain.id}_${money.name}"
}
fun pairOf(prefs: android.content.SharedPreferences): Pair2 {
    val chain = CHAINS[prefs.getInt("chain", 0)]
    return Pair2(chain, chain.coins[prefs.getInt("asset", 1)], chain.coins[prefs.getInt("money", 0)])
}

const val BOTS = 3
// Bot 1 keeps the old name, so its settings and balance survive the update.
fun botFile(slot: Int) = if (slot == 0) "bot" else "bot$slot"

// Settings and holdings are stored per blockchain, first coin and second coin.
fun Pair2.k(name: String) = "${name}_${chain.id}_${money.name}_${coin.name}" + if (level == 0) "" else "_$level"
fun held(p: android.content.SharedPreferences, pair: Pair2) = p.getString(pair.k("eth"), "0")!!.toDouble()

// Every possible pair on every blockchain. Watched and held ones are picked from these.
// Each bot is either on pretend money or on testnet.
fun isTest(p: android.content.SharedPreferences) =
    p.getBoolean("testnet", CHAINS[p.getInt("chain", 0)].id == SEPOLIA)

// Only the pairs of the bot's current mode. allPairs has both.
fun pairsOf(p: android.content.SharedPreferences) = allPairs(p).filter { (it.chain.id == SEPOLIA) == isTest(p) }

fun allPairs(p: android.content.SharedPreferences): List<Pair2> = CHAINS.flatMap { chain ->
    chain.coins.flatMap { money -> chain.coins.filter { it != money }.flatMap { c -> (0..p.getInt(topKey(chain, money, c), 0)).map { Pair2(chain, c, money, it) } } }
}

// Moves settings and any open trade saved by the one-coin version.
fun migrate(p: android.content.SharedPreferences) {
    migrateCoin(p)
    // The gas limit is now set for each watched coin.
    val limit = p.getString("maxgas", null) ?: return
    val e = p.edit()
    for (x in pairsOf(p)) if (p.getBoolean(x.k("watch"), false)) e.putString(x.k("maxgas"), limit)
    e.remove("maxgas").apply()
}

private fun migrateCoin(p: android.content.SharedPreferences) {
    if (!p.contains("buy")) return
    val pair = pairOf(p)
    val e = p.edit()
    for (n in listOf("buy", "sell", "stop", "eth")) e.putString(pair.k(n), p.getString(n, if (n == "eth") "0" else ""))
    e.putFloat(pair.k("cost"), p.getFloat("cost", 0f)).putBoolean(pair.k("watch"), true)
    for (n in listOf("buy", "sell", "stop", "eth", "cost")) e.remove(n)
    e.apply()
}

// One pretend wallet of $1,000, in USD, shared by every bot, coin and blockchain.
fun startWallet(c: android.content.Context) {
    val app = c.getSharedPreferences("app", android.content.Context.MODE_PRIVATE)
    if (app.contains("wallet")) return
    // Trades from the old separate balances are cleared once.
    for (slot in 0 until BOTS) {
        val p = c.getSharedPreferences(botFile(slot), android.content.Context.MODE_PRIVATE)
        migrate(p)
        val e = p.edit()
        for (key in p.all.keys) if (key.startsWith("eth_") || key.startsWith("cost_")) e.remove(key)
        e.apply()
    }
    app.edit().putFloat("wallet", 1000f).apply()
}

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
            startWallet(this)
            worker = thread {
                while (running) {
                    rates.clear() // fresh prices every round
                    for (slot in 0 until BOTS) {
                        prefs = getSharedPreferences(botFile(slot), MODE_PRIVATE)
                        if (!prefs.getBoolean("on", false)) continue
                        migrate(prefs)
                        for (pair in pairsOf(prefs)) {
                            if (!running) break
                            if (!prefs.getBoolean(pair.k("watch"), false) && held(prefs, pair) == 0.0) continue
                            tag = "${pair.chain.name} "
                            try { if (pair.chain.id == SEPOLIA) tickTest(pair) else tick(pair) }
                            catch (e: InterruptedException) { running = false }
                            catch (e: Exception) { note("${pair.coin.name} error: ${e.message}") }
                        }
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

    private var tag = ""

    private fun note(msg: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val old = prefs.getString("log", "")!!.lines().take(49)
        prefs.edit().putString("log", (listOf("$time $tag$msg") + old).joinToString("\n")).apply()
    }

    // Price per unit and network fee, fetched once per round for each coin and direction.
    private val rates = HashMap<String, Pair<Double, Double>>()

    private fun quote(chain: Chain, sell: String, buy: String, amount: Double): Pair<Double, Double> {
        val key = "${chain.id} $sell $buy ${kotlin.math.log10(amount).toInt()}"
        rates[key]?.let { return it.first * amount to it.second }
        Thread.sleep(500) // stay under the rate limit
        val c = URL(BuildConfig.PROXY_URL + "/swap/allowance-holder/price?chainId=${chain.id}" +
            "&sellToken=$sell&buyToken=$buy&sellAmount=${java.math.BigDecimal(amount).toBigInteger()}")
            .openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 10_000
        if (c.responseCode != 200) throw Exception("0x error ${c.responseCode}")
        val j = JSONObject(c.inputStream.bufferedReader().readText())
        if (!j.optBoolean("liquidityAvailable")) throw Exception("No liquidity")
        // Estimated network fee in the gas coin. Refuse to trade without it.
        val fee = j.getString("totalNetworkFee").toDouble() / 1e18
        val out = j.getString("buyAmount").toDouble()
        rates[key] = out / amount to fee
        return out to fee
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

    // USD value of one of the first coin (USDC counts as 1 dollar).
    private fun usdRate(pair: Pair2): Double {
        if (pair.money.name == "USDC") return 1.0
        val usdc = pair.chain.coins[0]
        return quote(pair.chain, pair.money.address, usdc.address, pair.money.size * pair.money.unit).first /
            usdc.unit / pair.money.size
    }

    private fun wei(eth: Double) = java.math.BigDecimal.valueOf(eth).movePointRight(18).toBigInteger()

    // Same price triggers, but prices and swaps both come from Sepolia.
    private fun tickTest(pair: Pair2) {
        val size = prefs.getString(pair.k("size"), "")!!.toDoubleOrNull() ?: pair.money.size
        if (pair.money.name != "ETH") { note("On testnet pick ETH first, USDC second"); return }
        if (!Auto.isOn(this)) { note("Turn auto-sign ON for testnet trading"); return }
        val buyBelow = prefs.getString(pair.k("buy"), "")!!.toDouble()
        val sellAbove = prefs.getString(pair.k("sell"), "")!!.toDouble()
        val stopLoss = prefs.getString(pair.k("stop"), "")!!.toDoubleOrNull() ?: 0.0
        val amount = held(prefs, pair)
        if (amount == 0.0) {
            val price = size / (Auto.quoteBuy(this, wei(size)).toDouble() / pair.coin.unit)
            note("USDC buy price %.8f ETH".format(price))
            if (!prefs.getBoolean("paused", false) && price <= buyBelow && price > stopLoss) {
                val got = Auto.buy(this, wei(size)).toDouble() / pair.coin.unit
                prefs.edit().putString(pair.k("eth"), got.toString())
                    .putFloat(pair.k("cost"), size.toFloat()).apply()
                note("TESTNET BUY %.6f USDC".format(got))
            }
        } else {
            val units = java.math.BigDecimal(amount * pair.coin.unit).toBigInteger()
            val price = Auto.quoteSell(this, units).toDouble() / pair.money.unit / amount
            val close = prefs.getBoolean(pair.k("close"), false)
            prefs.edit().putFloat(pair.k("last"), price.toFloat()).apply()
            note("USDC sell price %.8f ETH".format(price))
            if (close || price >= sellAbove || price <= stopLoss) {
                Auto.sell(this, units)
                prefs.edit().putString(pair.k("eth"), "0").putFloat(pair.k("cost"), 0f).apply()
                if (close) prefs.edit().remove(pair.k("close")).putBoolean(pair.k("watch"), false).apply()
                note("TESTNET SELL done")
            }
        }
    }

    private fun tick(pair: Pair2) {
        val size = prefs.getString(pair.k("size"), "")!!.toDoubleOrNull() ?: pair.money.size
        val buyBelow = prefs.getString(pair.k("buy"), "")!!.toDouble()
        val sellAbove = prefs.getString(pair.k("sell"), "")!!.toDouble()
        val stopLoss = prefs.getString(pair.k("stop"), "")!!.toDoubleOrNull() ?: 0.0 // blank = none
        val maxGas = prefs.getString(pair.k("maxgas"), "")!!.toDoubleOrNull() ?: Double.MAX_VALUE
        val app = getSharedPreferences("app", MODE_PRIVATE)
        val cash = app.getFloat("wallet", 1000f).toDouble() // in USD
        var walletChange = 0.0
        var usdCost = prefs.getFloat(pair.k("usd"), 0f).toDouble()
        var amountHeld = held(prefs, pair)
        var cost = prefs.getFloat(pair.k("cost"), 0f).toDouble()
        val today = LocalDate.now(ZoneOffset.UTC).toString()
        var dayPnl = if (prefs.getString("day_${pair.moneyKey}", "") == today)
            prefs.getFloat("pnl_${pair.moneyKey}", 0f).toDouble() else 0.0
        val money = pair.money.name

        if (amountHeld == 0.0) {
            val (amount, fee) = quote(pair.chain, pair.money.address, pair.coin.address, size * pair.money.unit)
            val got = amount / pair.coin.unit
            val price = size / got
            val gas = gasCost(pair, fee, price)
            note("${pair.coin.name} buy price %.4f $money".format(price))
            if (!prefs.getBoolean("paused", false) && price <= buyBelow && price > stopLoss &&
                dayPnl > -maxOf(pair.money.maxLoss, size / 5) && cash >= (size + gas) * usdRate(pair)) {
                if (gas > maxGas) note("${pair.coin.name} buy skipped: gas %.6f over limit".format(gas))
                else {
                    usdCost = (size + gas) * usdRate(pair); walletChange = -usdCost; amountHeld = got; cost = size + gas
                    note("PAPER BUY %.8f ${pair.coin.name}, gas %.6f $money".format(got, gas))
                }
            }
        } else {
            val (amount, fee) = quote(pair.chain, pair.coin.address, pair.money.address, amountHeld * pair.coin.unit)
            val value = amount / pair.money.unit
            val price = value / amountHeld
            val gas = gasCost(pair, fee, price)
            note("${pair.coin.name} sell price %.4f $money".format(price))
            val close = prefs.getBoolean(pair.k("close"), false)
            prefs.edit().putFloat(pair.k("last"), price.toFloat()).apply()
            // The gas limit never blocks a stop-loss or Close trade.
            if (!close && price > stopLoss && price >= sellAbove && gas > maxGas) {
                note("${pair.coin.name} sell skipped: gas %.6f over limit".format(gas))
            } else if (close || price >= sellAbove || price <= stopLoss) {
                // A closed order is removed, so it doesn't buy straight back.
                if (close) prefs.edit().remove(pair.k("close")).putBoolean(pair.k("watch"), false).apply()
                walletChange = (value - gas) * usdRate(pair); usdCost = 0.0; dayPnl += value - gas - cost
                note("PAPER SELL ${pair.coin.name}, profit/loss %.6f $money".format(value - gas - cost))
                amountHeld = 0.0; cost = 0.0
            }
        }
        if (walletChange != 0.0) app.edit().putFloat("wallet", (app.getFloat("wallet", 1000f) + walletChange).toFloat()).apply()
        prefs.edit().putFloat(pair.k("usd"), usdCost.toFloat()).putString(pair.k("eth"), amountHeld.toString())
            .putFloat(pair.k("cost"), cost.toFloat()).putString("day_${pair.moneyKey}", today)
            .putFloat("pnl_${pair.moneyKey}", dayPnl.toFloat()).apply()
    }
}
