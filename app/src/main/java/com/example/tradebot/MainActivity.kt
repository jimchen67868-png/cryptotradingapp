package com.example.tradebot

import android.app.Activity
import android.content.Intent
import android.os.*
import android.text.InputType
import android.widget.*

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("bot", MODE_PRIVATE) }
    private lateinit var status: TextView

    private val refresh = object : Runnable {
        override fun run() {
            status.text = buildString {
                appendLine("PAPER TRADING")
                appendLine(if (BotService.running) "Bot running" else "Bot stopped")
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

        fun picker(label: String) = Spinner(this).apply {
            box.addView(TextView(this@MainActivity).apply { text = label })
            box.addView(this)
        }
        fun fill(p: Spinner, names: List<String>, selected: Int) {
            p.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
            p.setSelection(selected)
        }
        val chainPick = picker("Blockchain")
        val moneyPick = picker("First coin")
        val assetPick = picker("Second coin")
        fill(chainPick, CHAINS.map { it.name }, prefs.getInt("chain", 0))
        chainPick.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, pos: Int, id: Long) {
                val saved = pos == prefs.getInt("chain", 0)
                val names = CHAINS[pos].coins.map { it.name }
                fill(moneyPick, names, if (saved) prefs.getInt("money", 0) else 0)
                fill(assetPick, names, if (saved) prefs.getInt("asset", 1) else 1)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        val key = field("Your 0x API key (dashboard.0x.org)", "key", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val buy = field("Buy at or below", "buy", number)
        val sell = field("Sell at or above", "sell", number)
        val stop = field("Stop-loss", "stop", number)

        val maxGas = field("Max gas per trade, in first coin (blank = no limit)", "maxgas", number)

        fun save(): Boolean {
            val limit = maxGas.text.toString()
            if (limit.isNotBlank() && (limit.toDoubleOrNull() ?: 0.0) <= 0) {
                Toast.makeText(this, "Gas limit must be a positive number", Toast.LENGTH_SHORT).show()
                return false
            }
            val chain = chainPick.selectedItemPosition
            val money = moneyPick.selectedItemPosition
            val asset = assetPick.selectedItemPosition
            if (money == asset) {
                Toast.makeText(this, "Pick two different coins", Toast.LENGTH_LONG).show()
                return false
            }
            if ((chain != prefs.getInt("chain", 0) || money != prefs.getInt("money", 0) || asset != prefs.getInt("asset", 1)) &&
                (BotService.running || prefs.getString("eth", "0")!!.toDouble() > 0)) {
                Toast.makeText(this, "Stop the bot and sell before changing coins", Toast.LENGTH_LONG).show()
                return false
            }
            val b = buy.text.toString().toDoubleOrNull()
            val s = sell.text.toString().toDoubleOrNull()
            val l = stop.text.toString().toDoubleOrNull()
            val ok = key.text.isNotBlank() && b != null && s != null && l != null && l > 0 && l < b && b < s
            if (ok) prefs.edit().putInt("chain", chain).putInt("money", money).putInt("asset", asset).putString("key", key.text.toString().trim()).putString("buy", "$b")
                .putString("sell", "$s").putString("stop", "$l").putString("maxgas", limit).apply()
            Toast.makeText(this, if (ok) "Saved" else "Need a key and stop-loss < buy < sell",
                Toast.LENGTH_SHORT).show()
            return ok
        }
        button("Save") { save() }
        button("Start bot") { if (save()) startForegroundService(Intent(this, BotService::class.java)) }
        button("Stop bot") { BotService.running = false; stopService(Intent(this, BotService::class.java)) }
        button("Pause buying") { prefs.edit().putBoolean("paused", true).apply() }
        button("Resume buying") { prefs.edit().putBoolean("paused", false).apply() }
        status = TextView(this).apply { textSize = 16f; box.addView(this) }
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(box) })
    }

    override fun onResume() { super.onResume(); handler.post(refresh) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(refresh) }
}
