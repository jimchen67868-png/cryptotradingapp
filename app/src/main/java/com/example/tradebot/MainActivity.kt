package com.example.tradebot

import android.app.Activity
import android.content.Intent
import android.os.*
import android.text.InputType
import android.widget.*

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val app by lazy { getSharedPreferences("app", MODE_PRIVATE) }
    private val prefs by lazy { getSharedPreferences(botFile(app.getInt("slot", 0)), MODE_PRIVATE) }
    private val isOn get() = BotService.running && prefs.getBoolean("on", false)
    private lateinit var status: TextView
    private lateinit var watched: LinearLayout

    // One row per watched coin: its prices and a delete button.
    private fun showWatched() {
        watched.removeAllViews()
        val list = pairsOf(prefs).filter { prefs.getBoolean(it.k("watch"), false) || held(prefs, it) > 0 }
        watched.addView(TextView(this).apply {
            text = if (list.isEmpty()) "No watched coins" else "Watched coins"
            textSize = 16f
        })
        for (x in list) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 16, 0, 16) }
            val buttons = LinearLayout(this)
            val stop = prefs.getString(x.k("stop"), "")!!.ifBlank { "none" }
            row.addView(TextView(this).apply {
                text = "${x.chain.name}: ${x.coin.name}/${x.money.name}\nBuy ${prefs.getString(x.k("buy"), "")}  " +
                    "Sell ${prefs.getString(x.k("sell"), "")}  Stop $stop"
            textSize = 16f
            })
            buttons.addView(Button(this).apply { text = "Chart"; setOnClickListener {
                chart(x, prefs.getString(x.k("buy"), "")!!, prefs.getString(x.k("sell"), "")!!,
                    prefs.getString(x.k("stop"), "")!!)
            } })
            buttons.addView(Button(this).apply { text = "Delete"; setOnClickListener { delete(x) } })
            row.addView(buttons)
            watched.addView(row)
        }
    }

    private fun geckoId(coin: String) = when (coin) {
        "USDC" -> null
        "ETH" -> "ethereum"
        "cbETH" -> "coinbase-wrapped-staked-eth"
        "LINK" -> "chainlink"
        "BNB" -> "binancecoin"
        "LTC (pegged)" -> "litecoin"
        else -> "bitcoin"
    }

    // USD price of each CoinGecko id, refreshed once a minute while the screen is open.
    private var usd: Map<String, Double> = emptyMap()
    private var usdAt = 0L

    private fun loadUsd() {
        if (SystemClock.elapsedRealtime() - usdAt < 60_000 && usdAt != 0L) return
        usdAt = SystemClock.elapsedRealtime()
        kotlin.concurrent.thread {
            runCatching {
                val ids = CHAINS.flatMap { it.coins }.mapNotNull { geckoId(it.name) }.distinct()
                val c = java.net.URL("https://api.coingecko.com/api/v3/simple/price?vs_currencies=usd&ids=" +
                    ids.joinToString(",")).openConnection() as java.net.HttpURLConnection
                c.connectTimeout = 10_000
                c.readTimeout = 10_000
                val j = org.json.JSONObject(c.inputStream.bufferedReader().readText())
                ids.associateWith { j.getJSONObject(it).getDouble("usd") }
            }.onSuccess { runOnUiThread { usd = it } }
        }
    }

    // Cash and holdings of this bot, each with its USD value.
    private fun balances(): String {
        fun price(coin: String) = geckoId(coin).let { if (it == null) 1.0 else usd[it] }
        var total = 0.0
        var complete = true
        fun line(chain: String, amount: Double, coin: String): String {
            val p = price(coin)
            if (p == null) complete = false else total += amount * p
            val value = if (p == null) "..." else "$%.2f".format(amount * p)
            return "$chain %.6f %s = %s".format(amount, coin, value)
        }
        val pairs = pairsOf(prefs)
        val used = pairs.filter { prefs.getBoolean(it.k("watch"), false) || held(prefs, it) > 0 }
        val cash = (used + pairs.filter { prefs.contains(it.moneyKey) }).distinctBy { it.moneyKey }.map {
            line(it.chain.name, prefs.getFloat(it.moneyKey, it.money.start).toDouble(), it.money.name)
        }
        val holdings = used.filter { held(prefs, it) > 0 }.map { line(it.chain.name, held(prefs, it), it.coin.name) }
        val head = if (complete) "TOTAL: $%.2f".format(total) else "TOTAL: loading prices..."
        return (listOf(head, "Cash:") + cash + "Holding:" + holdings.ifEmpty { listOf("nothing") }
            + "USD prices by CoinGecko").joinToString("\n")
    }

    // Last 24 hours of USD prices from CoinGecko. Wrapped coins use the original coin's price.
    private fun history(coin: String): List<Float>? {
        val id = geckoId(coin) ?: return null // USDC is counted as 1 dollar
        val c = java.net.URL("https://api.coingecko.com/api/v3/coins/$id/market_chart?vs_currency=usd&days=1")
            .openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 10_000
        if (c.responseCode == 429) throw Exception("Too many chart requests. Wait a minute.")
        if (c.responseCode != 200) throw Exception("Chart error ${c.responseCode}")
        val a = org.json.JSONObject(c.inputStream.bufferedReader().readText()).getJSONArray("prices")
        return List(a.length()) { a.getJSONArray(it).getDouble(1).toFloat() }
    }

    private fun chart(x: Pair2, buy: String, sell: String, stop: String) {
        val levels = listOf("Buy" to buy, "Sell" to sell, "Stop" to stop).mapNotNull { (name, v) ->
            v.toFloatOrNull()?.let { name to it }
        }
        Toast.makeText(this, "Loading chart...", Toast.LENGTH_SHORT).show()
        kotlin.concurrent.thread {
            val result = runCatching {
                val coin = history(x.coin.name)
                val money = history(x.money.name)
                val size = minOf(coin?.size ?: Int.MAX_VALUE, money?.size ?: Int.MAX_VALUE)
                List(size) { i ->
                    (coin?.let { it[it.size - size + i] } ?: 1f) / (money?.let { it[it.size - size + i] } ?: 1f)
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val dialog = android.app.AlertDialog.Builder(this)
                    .setTitle("${x.coin.name}/${x.money.name}, last 24 hours")
                    .setPositiveButton("Close", null)
                val prices = result.getOrNull()
                if (prices == null || prices.size < 2) {
                    dialog.setMessage(result.exceptionOrNull()?.message ?: "No chart data")
                } else {
                    dialog.setMessage("Last ${prices.last()}  Low ${prices.minOrNull()}  " +
                        "High ${prices.maxOrNull()}\nData provided by CoinGecko")
                        .setView(Chart(this, prices, levels))
                }
                dialog.show()
            }
        }
    }

    private fun delete(x: Pair2) {
        val holding = held(prefs, x) > 0
        if (holding && isOn) {
            Toast.makeText(this, "You hold ${x.coin.name}. Stop the bot first", Toast.LENGTH_LONG).show()
            return
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Delete ${x.coin.name}?")
            .setMessage(if (holding) "The pretend holding is cancelled and its cost returns to cash." else "The bot stops watching it.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                val e = prefs.edit()
                if (holding) e.putFloat(x.moneyKey,
                    prefs.getFloat(x.moneyKey, x.money.start) + prefs.getFloat(x.k("cost"), 0f))
                for (n in listOf("watch", "eth", "cost", "buy", "sell", "stop", "maxgas")) e.remove(x.k(n))
                e.apply()
                showWatched()
            }.show()
    }

    private val refresh = object : Runnable {
        override fun run() {
            loadUsd()
            status.text = buildString {
                appendLine("PAPER TRADING")
                appendLine(if (isOn) "Bot ${app.getInt("slot", 0) + 1} running" else "Bot ${app.getInt("slot", 0) + 1} stopped")
                appendLine(if (prefs.getBoolean("paused", false)) "Buying paused" else "Buying on")
                val wallet = app.getString("address", "")!!
                appendLine(if (wallet.isEmpty()) "No wallet connected" else "Wallet: $wallet")
                app.getString("error", "")!!.let { if (it.isNotEmpty()) appendLine(it) }
                appendLine(balances())
                appendLine()
                append(prefs.getString("log", ""))
            }
            handler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        migrate(prefs)
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 40, 40, 40) }
        fun field(label: String, name: String, type: Int) = EditText(this).apply {
            hint = label; inputType = type; setText(prefs.getString(name, "")); box.addView(this)
        }
        fun button(label: String, onTap: () -> Unit) =
            box.addView(Button(this).apply { text = label; setOnClickListener { onTap() } })
        val number = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL

        box.addView(Button(this).apply {
            isAllCaps = false
            text = "Bot ${app.getInt("slot", 0) + 1} ▼  (tap to switch)"
            setOnClickListener {
                val names = Array(BOTS) {
                    val on = BotService.running && getSharedPreferences(botFile(it), MODE_PRIVATE).getBoolean("on", false)
                    "Bot ${it + 1}" + if (on) " (running)" else ""
                }
                android.app.AlertDialog.Builder(this@MainActivity).setItems(names) { _, i ->
                    app.edit().putInt("slot", i).apply()
                    recreate()
                }.show()
            }
        })

        // Buttons with a choice list: each one always shows what is selected.
        var chain = prefs.getInt("chain", 0)
        var money = prefs.getInt("money", 0)
        var asset = prefs.getInt("asset", 1)
        var load: () -> Unit = {}
        fun picker() = Button(this).apply { isAllCaps = false; box.addView(this) }
        val chainPick = picker()
        val moneyPick = picker()
        val assetPick = picker()
        fun labels() {
            chainPick.text = "Blockchain: ${CHAINS[chain].name} ▼"
            moneyPick.text = "First coin: ${CHAINS[chain].coins[money].name} ▼"
            assetPick.text = "Second coin: ${CHAINS[chain].coins[asset].name} ▼"
        }
        fun choose(title: String, names: List<String>, onPick: (Int) -> Unit) {
            android.app.AlertDialog.Builder(this).setTitle(title)
                .setItems(names.toTypedArray()) { _, i -> onPick(i); labels() }.show()
        }
        chainPick.setOnClickListener {
            choose("Blockchain", CHAINS.map { it.name }) { if (it != chain) { chain = it; money = 0; asset = 1; load() } }
        }
        moneyPick.setOnClickListener { choose("First coin", CHAINS[chain].coins.map { it.name }) {
            if (it != money) { money = it; if (asset == it) asset = if (it == 0) 1 else 0; load() }
        } }
        assetPick.setOnClickListener { choose("Second coin", CHAINS[chain].coins.map { it.name }) { asset = it; load() } }
        labels()
        val buy = field("Buy at or below", "buy", number)
        val sell = field("Sell at or above", "sell", number)
        val stop = field("Stop-loss (optional)", "stop", number)

        val maxGas = field("Max gas per trade, in first coin (blank = no limit)", "maxgas", number)

        load = {
            val x = Pair2(CHAINS[chain], CHAINS[chain].coins[asset], CHAINS[chain].coins[money])
            buy.setText(prefs.getString(x.k("buy"), ""))
            sell.setText(prefs.getString(x.k("sell"), ""))
            stop.setText(prefs.getString(x.k("stop"), ""))
            maxGas.setText(prefs.getString(x.k("maxgas"), ""))
        }
        load()

        fun save(): Boolean {
            val limit = maxGas.text.toString()
            if (limit.isNotBlank() && (limit.toDoubleOrNull() ?: 0.0) <= 0) {
                Toast.makeText(this, "Gas limit must be a positive number", Toast.LENGTH_SHORT).show()
                return false
            }
            if (money == asset) {
                Toast.makeText(this, "Pick two different coins", Toast.LENGTH_LONG).show()
                return false
            }
            val b = buy.text.toString().toDoubleOrNull()
            val s = sell.text.toString().toDoubleOrNull()
            val stopText = stop.text.toString()
            val l = if (stopText.isBlank()) 0.0 else stopText.toDoubleOrNull()
            val ok = b != null && s != null && l != null && (stopText.isBlank() || l > 0) && l < b && b < s
            if (ok) {
                prefs.edit().putInt("chain", chain).putInt("money", money).putInt("asset", asset).apply()
                val x = pairOf(prefs)
                prefs.edit().putString(x.k("buy"), "$b").putString(x.k("sell"), "$s")
                    .putString(x.k("stop"), stopText).putString(x.k("maxgas"), limit).putBoolean(x.k("watch"), true).apply()
            }
            if (ok) showWatched()
            Toast.makeText(this, if (ok) "Saved" else "Need buy < sell, and any stop-loss below buy",
                Toast.LENGTH_SHORT).show()
            return ok
        }
        button("Connect wallet") {
            if (BuildConfig.WC_PROJECT_ID.isEmpty()) {
                Toast.makeText(this, "Add WC_PROJECT_ID in GitHub and rebuild", Toast.LENGTH_LONG).show()
            } else Wallet.connect(
                onLink = { link ->
                    runOnUiThread {
                        try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(link))) }
                        catch (e: android.content.ActivityNotFoundException) {
                            Toast.makeText(this, "Install a WalletConnect wallet app", Toast.LENGTH_LONG).show()
                        }
                    }
                },
                onFail = { msg -> runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() } }
            )
        }
        button("Testnet: swap 0.0001 ETH to WETH") {
            val topic = app.getString("topic", "")!!
            val address = app.getString("address", "")!!
            if (BuildConfig.WC_PROJECT_ID.isEmpty() || topic.isEmpty() || address.isEmpty()) {
                Toast.makeText(this, "Connect your wallet first", Toast.LENGTH_LONG).show()
            } else Wallet.testWrap(topic, address,
                onSent = {
                    runOnUiThread {
                        // Bring the wallet forward so you can approve.
                        val link = app.getString("redirect", "")!!
                        try {
                            if (link.isNotEmpty()) startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(link)))
                        } catch (e: android.content.ActivityNotFoundException) {}
                        Toast.makeText(this, "Approve in your wallet app", Toast.LENGTH_LONG).show()
                    }
                },
                onFail = { msg -> runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() } }
            )
        }
        button("Show chart") {
            if (money == asset) Toast.makeText(this, "Pick two different coins", Toast.LENGTH_SHORT).show()
            else chart(Pair2(CHAINS[chain], CHAINS[chain].coins[asset], CHAINS[chain].coins[money]),
                buy.text.toString(), sell.text.toString(), stop.text.toString())
        }
        button("Save and watch this coin") { save() }
        button("Start bot") {
            if (save()) {
                prefs.edit().putBoolean("on", true).apply()
                startForegroundService(Intent(this, BotService::class.java))
            }
        }
        button("Stop bot") {
            prefs.edit().putBoolean("on", false).apply()
            // Keep the service while any other bot is on.
            if ((0 until BOTS).none { getSharedPreferences(botFile(it), MODE_PRIVATE).getBoolean("on", false) }) {
                BotService.running = false
                stopService(Intent(this, BotService::class.java))
            }
        }
        button("Pause buying") { prefs.edit().putBoolean("paused", true).apply() }
        button("Resume buying") { prefs.edit().putBoolean("paused", false).apply() }
        val lower = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 20, 40, 40) }
        watched = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; lower.addView(this) }
        showWatched()
        status = TextView(this).apply { textSize = 16f; lower.addView(this) }
        // Two halves that scroll separately: settings on top, coins and log below.
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            for (part in listOf(box, lower)) {
                addView(ScrollView(this@MainActivity).apply { addView(part) },
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            }
        })
    }

    override fun onResume() { super.onResume(); handler.post(refresh) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(refresh) }
}
