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

    private val refresh = object : Runnable {
        override fun run() {
            status.text = buildString {
                appendLine("PAPER TRADING")
                appendLine(if (isOn) "Bot ${app.getInt("slot", 0) + 1} running" else "Bot ${app.getInt("slot", 0) + 1} stopped")
                appendLine(if (prefs.getBoolean("paused", false)) "Buying paused" else "Buying on")
                val p = pairOf(prefs)
                appendLine("Cash: %.4f %s".format(prefs.getFloat(p.moneyKey, p.money.start), p.money.name))
                appendLine("Holding: %.8f %s".format(prefs.getString("eth", "0")!!.toDouble(), pairOf(prefs).coin.name))
                appendLine()
                append(prefs.getString("log", ""))
            }
            handler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
            choose("Blockchain", CHAINS.map { it.name }) { if (it != chain) { chain = it; money = 0; asset = 1 } }
        }
        moneyPick.setOnClickListener { choose("First coin", CHAINS[chain].coins.map { it.name }) { money = it } }
        assetPick.setOnClickListener { choose("Second coin", CHAINS[chain].coins.map { it.name }) { asset = it } }
        labels()
        val buy = field("Buy at or below", "buy", number)
        val sell = field("Sell at or above", "sell", number)
        val stop = field("Stop-loss (optional)", "stop", number)

        val maxGas = field("Max gas per trade, in first coin (blank = no limit)", "maxgas", number)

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
            if ((chain != prefs.getInt("chain", 0) || money != prefs.getInt("money", 0) || asset != prefs.getInt("asset", 1)) &&
                (isOn || prefs.getString("eth", "0")!!.toDouble() > 0)) {
                Toast.makeText(this, "Stop the bot and sell before changing coins", Toast.LENGTH_LONG).show()
                return false
            }
            val b = buy.text.toString().toDoubleOrNull()
            val s = sell.text.toString().toDoubleOrNull()
            val stopText = stop.text.toString()
            val l = if (stopText.isBlank()) 0.0 else stopText.toDoubleOrNull()
            val ok = b != null && s != null && l != null && (stopText.isBlank() || l > 0) && l < b && b < s
            if (ok) prefs.edit().putInt("chain", chain).putInt("money", money).putInt("asset", asset).putString("buy", "$b")
                .putString("sell", "$s").putString("stop", stopText).putString("maxgas", limit).apply()
            Toast.makeText(this, if (ok) "Saved" else "Need buy < sell, and any stop-loss below buy",
                Toast.LENGTH_SHORT).show()
            return ok
        }
        button("Save") { save() }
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
        status = TextView(this).apply { textSize = 16f; box.addView(this) }
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(box) })
    }

    override fun onResume() { super.onResume(); handler.post(refresh) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(refresh) }
}
