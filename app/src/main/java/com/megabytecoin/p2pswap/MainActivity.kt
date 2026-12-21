package com.megabytecoin.p2pswap

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private val apiBase = "https://" + "oleksandr-dmytrovych-denisov--mbc-p2p-swap-fastapi-app.us-east.modal.run"
    private lateinit var tvStatus: TextView
    private lateinit var tvBalance: TextView
    private lateinit var ordersContainer: LinearLayout
    private var currentMbcAddress: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences("mbc_p2p_prefs", Context.MODE_PRIVATE)
        currentMbcAddress = prefs.getString("mbc_address", "") ?: ""

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D1117"))
            setPadding(32, 48, 32, 32)
        }

        val header = TextView(this).apply {
            text = "MBC P2P Swap"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#58A6FF"))
        }
        root.addView(header)

        tvStatus = TextView(this).apply {
            text = if (currentMbcAddress.isEmpty()) "Кошелёк не привязан" else "Адрес: $currentMbcAddress"
            textSize = 13f
            setTextColor(Color.parseColor("#8B949E"))
            setPadding(0, 8, 0, 16)
        }
        root.addView(tvStatus)

        tvBalance = TextView(this).apply {
            text = "Баланс эскроу: 0.00 MBC (Заморожено: 0.00)"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#161B22"))
            setPadding(24, 24, 24, 24)
        }
        root.addView(tvBalance)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 20, 0, 20)
        }

        val btnLogin = Button(this).apply {
            text = "Мой адрес MBC"
            setOnClickListener { showAddressDialog() }
        }
        val btnCreate = Button(this).apply {
            text = "+ Создать ордер"
            setOnClickListener { showCreateOrderDialog() }
        }
        val btnRefresh = Button(this).apply {
            text = "Обновить"
            setOnClickListener { refreshAll() }
        }

        btnRow.addView(btnLogin, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        btnRow.addView(btnCreate, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        btnRow.addView(btnRefresh, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(btnRow)

        val listTitle = TextView(this).apply {
            text = "Активные P2P-ордера (USDT / DOGE / LTC):"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#C9D1D9"))
            setPadding(0, 8, 0, 12)
        }
        root.addView(listTitle)

        val scroll = ScrollView(this)
        ordersContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(ordersContainer)
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)

        if (currentMbcAddress.isEmpty()) {
            showAddressDialog()
        } else {
            refreshAll()
        }
    }

    private fun showAddressDialog() {
        val input = EditText(this).apply {
            hint = "Введите ваш MBC-адрес (M...)"
            setText(currentMbcAddress)
        }
        AlertDialog.Builder(this)
            .setTitle("Вход в MBC P2P Swap")
            .setMessage("Укажите ваш адрес кошелька MegaByteCoin для баланса и сделок:")
            .setView(input)
            .setPositiveButton("Сохранить") { _, _ ->
                val addr = input.text.toString().trim()
                if (addr.startsWith("M") && addr.length > 10) {
                    currentMbcAddress = addr
                    getSharedPreferences("mbc_p2p_prefs", Context.MODE_PRIVATE)
                        .edit().putString("mbc_address", addr).apply()
                    tvStatus.text = "Адрес: $currentMbcAddress"
                    refreshAll()
                } else {
                    Toast.makeText(this, "Неверный формат адреса MBC", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showCreateOrderDialog() {
        if (currentMbcAddress.isEmpty()) {
            showAddressDialog()
            return
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }
        val etMbc = EditText(this).apply { hint = "Сколько MBC продаёте (например 100)" }
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, arrayOf("USDT", "DOGE", "LTC"))
        }
        val etTargetAmt = EditText(this).apply { hint = "Сколько хотите получить (например 10)" }
        val etTargetAddr = EditText(this).apply { hint = "Ваш адрес USDT(BEP20) / DOGE / LTC" }

        layout.addView(etMbc)
        layout.addView(spinner)
        layout.addView(etTargetAmt)
        layout.addView(etTargetAddr)

        AlertDialog.Builder(this)
            .setTitle("Новый P2P-ордер")
            .setView(layout)
            .setPositiveButton("Разместить") { _, _ ->
                val mbc = etMbc.text.toString().toDoubleOrNull() ?: 0.0
                val amt = etTargetAmt.text.toString().toDoubleOrNull() ?: 0.0
                val coin = spinner.selectedItem.toString()
                val addr = etTargetAddr.text.toString().trim()
                if (mbc > 0 && amt > 0 && addr.isNotEmpty()) {
                    postCreateOrder(mbc, coin, amt, addr)
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun refreshAll() {
        thread {
            try {
                if (currentMbcAddress.isNotEmpty()) {
                    val balJson = JSONObject(URL("$apiBase/balance/$currentMbcAddress").readText())
                    val bal = balJson.optDouble("mbc_balance", 0.0)
                    val frz = balJson.optDouble("mbc_frozen", 0.0)
                    runOnUiThread {
                        tvBalance.text = "Баланс эскроу: %.4f MBC (Заморожено: %.4f)".format(bal, frz)
                    }
                }
                val ordersJson = JSONObject(URL("$apiBase/orders").readText())
                val arr = ordersJson.getJSONArray("orders")
                runOnUiThread {
                    ordersContainer.removeAllViews()
                    if (arr.length() == 0) {
                        val empty = TextView(this).apply {
                            text = "Пока нет активных ордеров"
                            setTextColor(Color.GRAY)
                            gravity = Gravity.CENTER
                            setPadding(0, 40, 0, 0)
                        }
                        ordersContainer.addView(empty)
                    }
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val id = o.getInt("id")
                        val mbc = o.getDouble("mbc_amount")
                        val coin = o.getString("target_coin")
                        val targetAmt = o.getDouble("target_amount")

                        val card = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            setBackgroundColor(Color.parseColor("#161B22"))
                            setPadding(24, 20, 24, 20)
                            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                            lp.setMargins(0, 0, 0, 16)
                            layoutParams = lp
                        }
                        val info = TextView(this).apply {
                            text = "Ордер #$id: $mbc MBC  →  $targetAmt $coin"
                            setTextColor(Color.WHITE)
                            textSize = 15f
                        }
                        val btnBuy = Button(this).apply {
                            text = "Купить $mbc MBC за $targetAmt $coin"
                            setOnClickListener { takeOrder(id) }
                        }
                        card.addView(info)
                        card.addView(btnBuy)
                        ordersContainer.addView(card)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Ошибка сети: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun postCreateOrder(mbc: Double, coin: String, targetAmt: Double, targetAddr: String) {
        thread {
            try {
                val payload = JSONObject().apply {
                    put("seller_id", currentMbcAddress)
                    put("mbc_amount", mbc)
                    put("target_coin", coin)
                    put("target_amount", targetAmt)
                    put("target_address", targetAddr)
                }
                val res = sendPost("$apiBase/orders/create", payload.toString())
                runOnUiThread {
                    Toast.makeText(this, "Ответ: $res", Toast.LENGTH_LONG).show()
                    refreshAll()
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Ошибка: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun takeOrder(orderId: Int) {
        if (currentMbcAddress.isEmpty()) {
            showAddressDialog()
            return
        }
        thread {
            try {
                val payload = JSONObject().apply {
                    put("order_id", orderId)
                    put("buyer_id", currentMbcAddress)
                }
                val res = JSONObject(sendPost("$apiBase/orders/take", payload.toString()))
                val coin = res.getString("target_coin")
                val amt = res.getDouble("target_amount")
                val addr = res.getString("target_address")
                runOnUiThread {
                    showConfirmTxDialog(orderId, coin, amt, addr)
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Ошибка: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun showConfirmTxDialog(orderId: Int, coin: String, amt: Double, addr: String) {
        val etTx = EditText(this).apply { hint = "Вставьте TXID (хэш транзакции)" }
        AlertDialog.Builder(this)
            .setTitle("Перевод $amt $coin")
            .setMessage("Отправьте ровно $amt $coin на адрес:\n\n$addr\n\nПосле отправки вставьте TXID транзакции:")
            .setView(etTx)
            .setPositiveButton("Подтвердить перевод") { _, _ ->
                val txid = etTx.text.toString().trim()
                if (txid.isNotEmpty()) {
                    confirmTx(orderId, txid)
                }
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun confirmTx(orderId: Int, txid: String) {
        thread {
            try {
                val payload = JSONObject().apply {
                    put("order_id", orderId)
                    put("txid", txid)
                }
                val res = sendPost("$apiBase/orders/confirm", payload.toString())
                runOnUiThread {
                    Toast.makeText(this, "Успешно: $res", Toast.LENGTH_LONG).show()
                    refreshAll()
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Не подтверждено: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun sendPost(urlStr: String, jsonBody: String): String {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.setRequestProperty("Content-Type", "application/json")
        conn.doOutput = true
        conn.outputStream.use { it.write(jsonBody.toByteArray()) }
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        return stream.bufferedReader().use { it.readText() }
    }
}
