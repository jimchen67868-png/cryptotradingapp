package com.example.tradebot

import android.app.Activity
import android.os.*
import android.text.InputType
import android.widget.*
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var token: EditText
    private lateinit var buy: EditText
    private lateinit var sell: EditText
    private lateinit var stop: EditText
    private lateinit var status: TextView
    private var filled = false

    private val poll = object : Runnable {
        override fun run() { call("/status", null); handler.postDelayed(this, 5000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 40, 40, 40) }
        fun field(label: String, type: Int) = EditText(this).apply { hint = label; inputType = type; box.addView(this) }
        fun button(label: String, onTap: () -> Unit) =
            box.addView(Button(this).apply { text = label; setOnClickListener { onTap() } })
        val number = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL

        token = field("Bot password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        token.setText(getPreferences(MODE_PRIVATE).getString("token", ""))
        buy = field("Buy at or below", number)
        sell = field("Sell at or above", number)
        stop = field("Stop-loss", number)
        button("Save prices") {
            val b = buy.text.toString().toDoubleOrNull()
            val s = sell.text.toString().toDoubleOrNull()
            val l = stop.text.toString().toDoubleOrNull()
            if (b == null || s == null || l == null) toast("Fill in all three prices")
            else call("/config", JSONObject().put("buyBelow", b).put("sellAbove", s).put("stopLoss", l))
        }
        button("Pause buying") { call("/config", JSONObject().put("paused", true)) }
        button("Resume buying") { call("/config", JSONObject().put("paused", false)) }
        status = TextView(this).apply { textSize = 16f; box.addView(this) }
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(box) })
    }

    override fun onResume() { super.onResume(); handler.post(poll) }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(poll)
        getPreferences(MODE_PRIVATE).edit().putString("token", token.text.toString()).apply()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun call(path: String, body: JSONObject?) {
        val pass = token.text.toString()
        thread {
            try {
                val c = URL("http://127.0.0.1:8787$path").openConnection() as HttpURLConnection
                c.connectTimeout = 3000
                c.readTimeout = 3000
                c.setRequestProperty("x-token", pass)
                if (body != null) {
                    c.requestMethod = "POST"
                    c.doOutput = true
                    c.outputStream.use { it.write(body.toString().toByteArray()) }
                }
                val code = c.responseCode
                if (code != 200) throw Exception(if (code == 401) "Wrong password" else "Bot rejected it ($code)")
                val j = JSONObject(c.inputStream.bufferedReader().readText())
                runOnUiThread { show(j); if (body != null) toast("Saved") }
            } catch (e: Exception) {
                runOnUiThread { status.text = "Not connected: ${e.message}" }
            }
        }
    }

    private fun show(j: JSONObject) {
        if (!filled) {
            buy.setText(j.getString("buyBelow"))
            sell.setText(j.getString("sellAbove"))
            stop.setText(j.getString("stopLoss"))
            filled = true
        }
        val log = j.getJSONArray("log")
        status.text = buildString {
            appendLine("PAPER TRADING")
            appendLine(if (j.getBoolean("paused")) "Buying paused" else "Buying on")
            appendLine("Cash: %.2f USDC".format(j.getDouble("usdc")))
            appendLine("Holding: %.6f ETH".format(j.getDouble("eth")))
            appendLine()
            for (i in log.length() - 1 downTo 0) appendLine(log.getString(i))
        }
    }
}
