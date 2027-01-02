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
    private lateinit var walletButton: Button
    private var editLevel: Pair2? = null // the order being edited, if any
    private var shown = ""
    // Puts a watched coin and its saved numbers back into the form.
    private lateinit var editCoin: (Pair2) -> Unit

    private fun showWallet() {
        val a = prefs.getString("address", "")!!
        val bot = app.getInt("slot", 0) + 1
        walletButton.text = when {
            a.isNotEmpty() -> "Bot $bot wallet: connected ${a.take(6)}…${a.takeLast(4)}"
            prefs.getString("wstatus", "") == "Waiting" -> "Bot $bot wallet: waiting for approval (tap to retry)"
            else -> "Bot $bot wallet: not connected (tap to connect)"
        }
    }

    private fun walletTapped() {
        if (BuildConfig.WC_PROJECT_ID.isEmpty()) {
            Toast.makeText(this, "Add WC_PROJECT_ID in GitHub and rebuild", Toast.LENGTH_LONG).show()
            return
        }
        val topic = prefs.getString("topic", "")!!
        // One wallet per bot: disconnect before connecting another.
        if (prefs.getString("address", "")!!.isNotEmpty()) {
            android.app.AlertDialog.Builder(this).setTitle("Disconnect this wallet?")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Disconnect") { _, _ ->
                    Wallet.disconnect(topic)
                    Wallet.forget(prefs)
                    showWallet()
                }.show()
            return
        }
        app.edit().putInt("wcSlot", app.getInt("slot", 0)).apply()
        prefs.edit().putString("wstatus", "Waiting").apply()
        Wallet.connect(
            onLink = { link ->
                runOnUiThread {
                    try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(link))) }
                    catch (e: android.content.ActivityNotFoundException) {
                        Toast.makeText(this, "Install a WalletConnect wallet app", Toast.LENGTH_LONG).show()
                    }
                }
            },
            onFail = { msg ->
                prefs.edit().putString("wstatus", msg).apply()
                runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
            }
        )
    }

    // One row per watched coin: its prices and a delete button.
    private fun showWatched() {
        val list = pairsOf(prefs).filter { prefs.getBoolean(it.k("watch"), false) || held(prefs, it) > 0 }
        val rows = list.map { x ->
            val stop = prefs.getString(x.k("stop"), "")!!.ifBlank { "none" }
            val amount = held(prefs, x)
            val last = prefs.getFloat(x.k("last"), 0f)
            val position = when {
                amount == 0.0 -> "No position, waiting to buy"
                last == 0f -> "OPEN %.8f, price pending".format(amount)
                else -> "OPEN %.8f, P/L %.6f %s".format(amount,
                    amount * last - prefs.getFloat(x.k("cost"), 0f), x.money.name)
            } + if (prefs.getBoolean(x.k("close"), false)) " (closing...)" else ""
            "${x.chain.name}: ${x.coin.name}/${x.money.name} #${x.level + 1}\n" +
                "Buy ${plain(prefs.getString(x.k("buy"), "")!!)}  Sell ${plain(prefs.getString(x.k("sell"), "")!!)}  Stop ${plain(stop)}\n" +
                "Amount ${prefs.getString(x.k("size"), "")!!.ifBlank { x.money.size.toString() }} ${x.money.name}\n$position"
        }
        // Redraw only when something changed, so taps aren't interrupted.
        val now = "list" + rows.joinToString()
        if (now == shown) return
        shown = now
        watched.removeAllViews()
        watched.addView(TextView(this).apply {
            text = if (list.isEmpty()) "No price orders" else "Price orders and positions"
            textSize = 16f
        })
        list.forEachIndexed { n, x ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 16, 0, 16) }
            val buttons = LinearLayout(this)
            row.addView(TextView(this).apply { text = rows[n]; textSize = 16f })
            fun add(label: String, onTap: () -> Unit) =
                buttons.addView(Button(this).apply { text = label; setOnClickListener { onTap() } })
            add("Chart") {
                chart(x, prefs.getString(x.k("buy"), "")!!, prefs.getString(x.k("sell"), "")!!,
                    prefs.getString(x.k("stop"), "")!!)
            }
            add("Edit") { editCoin(x) }
            if (held(prefs, x) > 0) add("Close") { close(x) }
            add("Delete") { delete(x) }
            row.addView(android.widget.HorizontalScrollView(this).apply { addView(buttons) })
            watched.addView(row)
        }
    }

    // Sells one open position at the current price. The running bot does the sale.
    private fun close(x: Pair2) {
        if (!isOn) {
            Toast.makeText(this, "Tap Start bot first, then Close", Toast.LENGTH_LONG).show()
            return
        }
        android.app.AlertDialog.Builder(this).setTitle("Close this trade?")
            .setMessage("Sells at the current price on the next check and removes this order.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Close trade") { _, _ ->
                prefs.edit().putBoolean(x.k("close"), true).apply()
                showWatched()
            }.show()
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

    // The one pretend wallet: its USD cash plus everything all bots are holding.
    private fun balances(): String {
        val cash = app.getFloat("wallet", 1000f).toDouble()
        var total = cash
        var complete = true
        val holdings = mutableListOf<String>()
        for (slot in 0 until BOTS) {
            val p = getSharedPreferences(botFile(slot), MODE_PRIVATE)
            for (x in allPairs(p)) {
                val amount = held(p, x)
                if (amount == 0.0 || x.chain.id == SEPOLIA) continue
                val price = geckoId(x.coin.name).let { if (it == null) 1.0 else usd[it] }
                if (price == null) complete = false else total += amount * price
                val value = if (price == null) "..." else "$%.2f".format(amount * price)
                holdings.add("Bot ${slot + 1} ${x.chain.name} %.6f %s = %s".format(amount, x.coin.name, value))
            }
        }
        val head = if (complete) "TOTAL: $%.2f".format(total) else "TOTAL: loading prices..."
        val put = app.getFloat("deposited", 1000f).toDouble()
        val profit = if (complete) "Profit/loss: %.2f USD".format(total - put) else "Profit/loss: ..."
        return (listOf(head, "Deposited: $%.2f".format(put), profit, "Cash: $%.2f".format(cash), "Holding:") + holdings.ifEmpty { listOf("nothing") }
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
                    dialog.setMessage("Last ${plain("${prices.last()}")}  Low ${plain("${prices.minOrNull()}")}  " +
                        "High ${plain("${prices.maxOrNull()}")}\nData provided by CoinGecko")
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
                if (holding) app.edit().putFloat("wallet",
                    app.getFloat("wallet", 1000f) + prefs.getFloat(x.k("usd"), 0f)).apply()
                for (n in listOf("watch", "eth", "cost", "buy", "sell", "stop", "maxgas", "size", "usd", "close", "last")) e.remove(x.k(n))
                e.apply()
                showWatched()
            }.show()
    }

    private val refresh = object : Runnable {
        override fun run() {
            loadUsd()
            showWallet()
            showWatched()
            status.text = buildString {
                appendLine(if (isTest(prefs)) "TESTNET TRADING (Sepolia)" else "PAPER TRADING")
                appendLine(if (isOn) "Bot ${app.getInt("slot", 0) + 1} running" else "Bot ${app.getInt("slot", 0) + 1} stopped")
                appendLine(if (prefs.getBoolean("paused", false)) "Buying paused" else "Buying on")
                prefs.getString("wstatus", "")!!.let { if (it.isNotEmpty()) appendLine(it) }
                app.getString("error", "")!!.let { if (it.isNotEmpty()) appendLine(it) }
                appendLine(Auto.status(this@MainActivity))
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
        startWallet(this)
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

        box.addView(Button(this).apply {
            isAllCaps = false
            text = if (isTest(prefs)) "Mode: TESTNET (tap for pretend money)" else "Mode: PRETEND MONEY (tap for testnet)"
            setOnClickListener {
                if (isOn) {
                    Toast.makeText(this@MainActivity, "Stop this bot before switching mode", Toast.LENGTH_LONG).show()
                } else {
                    val test = !isTest(prefs)
                    // Testnet: Sepolia, ETH first and USDC second. Pretend: Base, USDC then ETH.
                    prefs.edit().putBoolean("testnet", test)
                        .putInt("chain", if (test) CHAINS.indexOfFirst { it.id == SEPOLIA } else 0)
                        .putInt("money", if (test) 1 else 0).putInt("asset", if (test) 0 else 1).apply()
                    recreate()
                }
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
            val choices = CHAINS.filter { (it.id == SEPOLIA) == isTest(prefs) }
            choose("Blockchain", choices.map { it.name }) {
                val picked = CHAINS.indexOf(choices[it])
                if (picked != chain) { chain = picked; money = 0; asset = 1 }
            }
        }
        moneyPick.setOnClickListener { choose("First coin", CHAINS[chain].coins.map { it.name }) {
            if (it != money) { money = it; if (asset == it) asset = if (it == 0) 1 else 0 }
        } }
        assetPick.setOnClickListener { choose("Second coin", CHAINS[chain].coins.map { it.name }) { asset = it } }
        labels()
        val buy = field("Buy at or below", "buy", number)
        val sell = field("Sell at or above", "sell", number)
        val stop = field("Stop-loss (optional)", "stop", number)

        val maxGas = field("Max gas per trade, in first coin (blank = no limit)", "maxgas", number)
        val tradeSize = field("Amount per trade, in first coin (blank = default)", "size", number)

        load = {
            val x = Pair2(CHAINS[chain], CHAINS[chain].coins[asset], CHAINS[chain].coins[money])
            buy.setText(plain(prefs.getString(x.k("buy"), "")!!))
            sell.setText(plain(prefs.getString(x.k("sell"), "")!!))
            stop.setText(plain(prefs.getString(x.k("stop"), "")!!))
            maxGas.setText(prefs.getString(x.k("maxgas"), ""))
            tradeSize.setText(prefs.getString(x.k("size"), ""))
        }
        load()
        editCoin = { x ->
            editLevel = x
            chain = CHAINS.indexOf(x.chain)
            money = x.chain.coins.indexOf(x.money)
            asset = x.chain.coins.indexOf(x.coin)
            labels()
            load()
            Toast.makeText(this, "Change the numbers, then tap Save and watch this coin", Toast.LENGTH_LONG).show()
        }

        fun save(): Boolean {
            val limit = maxGas.text.toString()
            val sizeText = tradeSize.text.toString()
            val size = sizeText.toDoubleOrNull()
            // Testnet swaps are capped at 0.001 ETH.
            val most = if (isTest(prefs)) 0.001 else 1_000_000.0
            if (sizeText.isNotBlank() && (size == null || !(size > 0 && size <= most))) {
                Toast.makeText(this, "Amount must be above 0, up to $most", Toast.LENGTH_LONG).show()
                return false
            }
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
                val p = pairOf(prefs)
                val top = prefs.getInt(topKey(p.chain, p.money, p.coin), 0)
                // One past the top is always free, so there is no limit.
                val all = (0..top + 1).map { Pair2(p.chain, p.coin, p.money, it) }
                fun used(o: Pair2) = prefs.getBoolean(o.k("watch"), false) || held(prefs, o) > 0
                // Update the edited or identical order; otherwise add another.
                val x = all.firstOrNull { editLevel?.k("buy") == it.k("buy") }
                    ?: all.firstOrNull {
                        used(it) && prefs.getString(it.k("buy"), "") == "$b" && prefs.getString(it.k("sell"), "") == "$s"
                    } ?: all.first { !used(it) }
                prefs.edit().putInt(topKey(p.chain, p.money, p.coin), maxOf(top, x.level)).apply()
                editLevel = null
                prefs.edit().putString(x.k("buy"), "$b").putString(x.k("sell"), "$s")
                    .putString(x.k("stop"), stopText).putString(x.k("maxgas"), limit).putString(x.k("size"), sizeText).putBoolean(x.k("watch"), true).apply()
            }
            if (ok) showWatched()
            Toast.makeText(this, if (ok) "Saved" else "Need buy < sell, and any stop-loss below buy",
                Toast.LENGTH_SHORT).show()
            return ok
        }
        walletButton = Button(this).apply {
            isAllCaps = false
            box.addView(this)
            setOnClickListener { walletTapped() }
        }
        showWallet()
        button("Testnet: swap 0.0000001 ETH to WETH") {
            val topic = prefs.getString("topic", "")!!
            val address = prefs.getString("address", "")!!
            if (BuildConfig.WC_PROJECT_ID.isEmpty() || topic.isEmpty() || address.isEmpty()) {
                Toast.makeText(this, "Connect your wallet first", Toast.LENGTH_LONG).show()
            } else if (!prefs.getString("accounts", "")!!.contains("eip155:11155111:")) {
                prefs.edit().putString("wstatus", "Your wallet did not approve Sepolia (chain 11155111). " +
                    "Turn on testnets in the wallet, disconnect here, then connect again. Approved: " +
                    prefs.getString("accounts", "")).apply()
            } else Wallet.testWrap(topic, address,
                onSent = {
                    runOnUiThread {
                        // Bring the wallet forward so you can approve.
                        val link = prefs.getString("redirect", "")!!
                        try {
                            if (link.isNotEmpty()) startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(link)))
                        } catch (e: android.content.ActivityNotFoundException) {}
                        Toast.makeText(this, "Approve in your wallet app", Toast.LENGTH_LONG).show()
                    }
                },
                onFail = { msg ->
                    prefs.edit().putString("wstatus", msg).apply()
                    runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
                }
            )
        }
        button("Deposit (pretend money)") {
            val amount = EditText(this).apply { hint = "Amount in USD"; inputType = number }
            android.app.AlertDialog.Builder(this).setTitle("Deposit pretend USD").setView(amount)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Deposit") { _, _ ->
                    val v = amount.text.toString().toFloatOrNull()
                    if (v == null || !v.isFinite() || v <= 0f || v > 1_000_000f) {
                        Toast.makeText(this, "Enter 1,000,000 or less, above 0", Toast.LENGTH_SHORT).show()
                    } else {
                        app.edit().putFloat("wallet", app.getFloat("wallet", 1000f) + v)
                            .putFloat("deposited", app.getFloat("deposited", 1000f) + v).apply()
                    }
                }.show()
        }
        button("Copy wallet error") {
            val text = listOf(prefs.getString("wstatus", "")!!, app.getString("error", "")!!)
                .filter { it.isNotEmpty() }.joinToString("\n")
            if (text.isEmpty()) Toast.makeText(this, "No error to copy", Toast.LENGTH_SHORT).show()
            else {
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText("TradeBot error", text))
                Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
            }
        }
        button("Auto-sign test (Sepolia)") { Auto.menu(this) }
        button("Show chart") {
            if (money == asset) Toast.makeText(this, "Pick two different coins", Toast.LENGTH_SHORT).show()
            else chart(Pair2(CHAINS[chain], CHAINS[chain].coins[asset], CHAINS[chain].coins[money]),
                buy.text.toString(), sell.text.toString(), stop.text.toString())
        }
        button("Save and watch this coin") { save() }
        button("Start bot") {
            if (pairsOf(prefs).none { prefs.getBoolean(it.k("watch"), false) || held(prefs, it) > 0 }) {
                Toast.makeText(this, "Save a price order first", Toast.LENGTH_SHORT).show()
            } else {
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
