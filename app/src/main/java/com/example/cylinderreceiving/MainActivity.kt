kotlin
package com.example.cylinderreceiving

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.ContentValues
import android.graphics.Color
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.*
import java.util.regex.Pattern
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private var bluetoothSocket: BluetoothSocket? = null
    private var isReadingScale = false

    private lateinit var tvScaleStatus: TextView
    private lateinit var tvCurrentWeight: TextView
    private lateinit var spinnerVendor: Spinner
    private lateinit var etWeight: EditText
    private lateinit var etBarcode: EditText
    private lateinit var btnCancelEdit: Button
    private lateinit var tvCount: TextView
    private lateinit var lvRecords: ListView

    private val vendors = arrayOf("NSTW", "ENTG", "SPEC", "TNST", "WAHLEE")
    private val recordList = mutableListOf<String>()
    private val scannedCylinders = mutableSetOf<String>()
    private lateinit var recordAdapter: RecordAdapter
    private val toneGen = ToneGenerator(AudioManager.STREAM_ALARM, 100)

    // 紀錄目前正在編輯的清單索引（-1 代表一般新增模式）
    private var editingIndex: Int = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        requestBluetoothPermissions()
        initViews()
    }

    private fun initViews() {
        tvScaleStatus = findViewById(R.id.tvScaleStatus)
        tvCurrentWeight = findViewById(R.id.tvCurrentWeight)
        spinnerVendor = findViewById(R.id.spinnerVendor)
        etWeight = findViewById(R.id.etWeight)
        etBarcode = findViewById(R.id.etBarcode)
        btnCancelEdit = findViewById(R.id.btnCancelEdit)
        tvCount = findViewById(R.id.tvCount)
        lvRecords = findViewById(R.id.lvRecords)

        spinnerVendor.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, vendors)

        recordAdapter = RecordAdapter()
        lvRecords.adapter = recordAdapter

        // 條碼輸入框監聽 Enter 鍵（支援掃描槍或手動輸入後按 Enter）
        etBarcode.requestFocus()
        etBarcode.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_ENTER) {
                val barcode = etBarcode.text.toString().trim().uppercase()
                if (barcode.isNotEmpty()) {
                    processScannedCylinder(barcode)
                }
                return@setOnKeyListener true
            }
            false
        }

        // 取消編輯按鈕
        btnCancelEdit.setOnClickListener {
            exitEditMode()
        }

        // 長按清單項目刪除整筆資料
        lvRecords.setOnItemLongClickListener { _, _, position, _ ->
            if (editingIndex != -1) {
                Toast.makeText(this, "請先完成或取消目前的編輯", Toast.LENGTH_SHORT).show()
                return@setOnItemLongClickListener true
            }
            val target = recordList[position]
            AlertDialog.Builder(this)
                .setTitle("刪除確認")
                .setMessage("確定要刪除這筆資料嗎？\n$target")
                .setPositiveButton("刪除") { _, _ ->
                    val cylinderNo = target.split(",")[2]
                    scannedCylinders.remove(cylinderNo)
                    recordList.removeAt(position)
                    recordAdapter.notifyDataSetChanged()
                    tvCount.text = "已刷入筆數：${recordList.size} 支"
                }
                .setNegativeButton("取消", null)
                .show()
            true
        }

        findViewById<Button>(R.id.btnConnectScale).setOnClickListener {
            showPairedDevicesDialog()
        }

        findViewById<Button>(R.id.btnExport).setOnClickListener {
            exportToTxt()
        }
    }

    private fun processScannedCylinder(cylinderNo: String) {
        // 讀取重量輸入框數值並格式化為小數點後三位
        val rawWeight = etWeight.text.toString().trim().toDoubleOrNull()
        if (rawWeight == null) {
            toneGen.startTone(ToneGenerator.TONE_SUP_ERROR, 400)
            Toast.makeText(this, "請輸入有效的重量數字！", Toast.LENGTH_SHORT).show()
            etWeight.requestFocus()
            return
        }
        val formattedWeight = String.format(Locale.US, "%.3f", rawWeight)
        val vendor = spinnerVendor.selectedItem.toString()
        val warehouse = "L6"
        val newLine = "$vendor,$warehouse,$cylinderNo,$formattedWeight"

        if (editingIndex != -1) {
            // 【編輯模式】更新原資料
            val oldLine = recordList[editingIndex]
            val oldCylinderNo = oldLine.split(",")[2]

            // 若修改了瓶號，需檢查新瓶號是否與其他已刷入鋼瓶重複
            if (cylinderNo != oldCylinderNo && scannedCylinders.contains(cylinderNo)) {
                toneGen.startTone(ToneGenerator.TONE_SUP_ERROR, 500)
                Toast.makeText(this, "警告：鋼瓶 $cylinderNo 已存在於清單中！", Toast.LENGTH_LONG).show()
                return
            }

            scannedCylinders.remove(oldCylinderNo)
            scannedCylinders.add(cylinderNo)
            recordList[editingIndex] = newLine
            recordAdapter.notifyDataSetChanged()

            Toast.makeText(this, "已更新資料：$newLine", Toast.LENGTH_SHORT).show()
            toneGen.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
            exitEditMode()
        } else {
            // 【一般新增模式】檢查重複刷入
            if (scannedCylinders.contains(cylinderNo)) {
                toneGen.startTone(ToneGenerator.TONE_SUP_ERROR, 500)
                Toast.makeText(this, "警告：鋼瓶 $cylinderNo 重複刷入！", Toast.LENGTH_LONG).show()
                etBarcode.text.clear()
                return
            }

            scannedCylinders.add(cylinderNo)
            recordList.add(0, newLine)
            recordAdapter.notifyDataSetChanged()
            tvCount.text = "已刷入筆數：${recordList.size} 支"

            etBarcode.text.clear()
            toneGen.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
        }
    }

    // 進入編輯模式：將該筆資料自動帶入上方欄位
    private fun enterEditMode(position: Int) {
        editingIndex = position
        val parts = recordList[position].split(",")
        if (parts.size == 4) {
            val vendorIndex = vendors.indexOf(parts[0])
            if (vendorIndex >= 0) spinnerVendor.setSelection(vendorIndex)

            etBarcode.setText(parts[2])
            etWeight.setText(parts[3])
            etBarcode.setSelection(etBarcode.text.length)

            // 視覺提示目前處於編輯狀態
            etBarcode.setBackgroundColor(Color.parseColor("#FFF8E1"))
            etWeight.setBackgroundColor(Color.parseColor("#FFF8E1"))
            btnCancelEdit.visibility = View.VISIBLE
            recordAdapter.notifyDataSetChanged()
            etWeight.requestFocus()
            Toast.makeText(this, "已帶入資料，修改完成後在瓶號欄按 Enter 即可更新", Toast.LENGTH_SHORT).show()
        }
    }

    // 離開編輯模式並恢復預設狀態
    private fun exitEditMode() {
        editingIndex = -1
        etBarcode.text.clear()
        etBarcode.setBackgroundColor(Color.TRANSPARENT)
        etWeight.setBackgroundColor(Color.parseColor("#F0F7FF"))
        etWeight.setText(tvCurrentWeight.text.toString()) // 恢復與即時磅秤同步
        btnCancelEdit.visibility = View.GONE
        recordAdapter.notifyDataSetChanged()
        etBarcode.requestFocus()
    }

    // 自訂清單轉接器（包含右側「編輯」按鈕）
    inner class RecordAdapter : BaseAdapter() {
        override fun getCount(): Int = recordList.size
        override fun getItem(position: Int): Any = recordList[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView ?: LayoutInflater.from(this@MainActivity)
                .inflate(R.layout.item_record, parent, false)

            val tvRecordText = view.findViewById<TextView>(R.id.tvRecordText)
            val btnEditItem = view.findViewById<Button>(R.id.btnEditItem)

            tvRecordText.text = recordList[position]

            // 正在編輯的項目以淡黃色底色標示
            if (position == editingIndex) {
                view.setBackgroundColor(Color.parseColor("#FFF8E1"))
            } else {
                view.setBackgroundColor(Color.WHITE)
            }

            btnEditItem.setOnClickListener {
                enterEditMode(position)
            }

            return view
        }
    }

    @SuppressLint("MissingPermission")
    private fun showPairedDevicesDialog() {
        val bluetoothAdapter = BluetoothAdapter.getDefaultAdapter() ?: return
        val pairedDevices: Set<BluetoothDevice> = bluetoothAdapter.bondedDevices
        if (pairedDevices.isEmpty()) {
            Toast.makeText(this, "請先在平板的藍牙設定中配對磅秤", Toast.LENGTH_LONG).show()
            return
        }

        val deviceList = pairedDevices.toList()
        val deviceNames = deviceList.map { "${it.name}\n${it.address}" }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("選擇藍牙 SPP 磅秤")
            .setItems(deviceNames) { _, which ->
                connectToScale(deviceList[which])
            }
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun connectToScale(device: BluetoothDevice) {
        tvScaleStatus.text = "狀態：連線中..."
        thread {
            try {
                isReadingScale = false
請謹慎使用程式碼。
bluetoothSocket?.close()
bluetoothSocket = device.createRfcommSocketToServiceRecord(SPP_UUID)
bluetoothSocket?.connect()
runOnUiThread {
tvScaleStatus.text = "狀態：已連線 (${device.name})"
}
startReadingWeight(bluetoothSocket!!.inputStream)
} catch (e: Exception) {
runOnUiThread {
tvScaleStatus.text = "狀態：連線失敗"
Toast.makeText(this, "磅秤連線失敗：${e.message}", Toast.LENGTH_SHORT).show()
}
}
}
}
private fun startReadingWeight(inputStream: InputStream) {
isReadingScale = true
val buffer = ByteArray(1024)
val sb = StringBuilder()
val numberPattern = Pattern.compile("[-+]?\d*\.\d+|\d+")
while (isReadingScale) {
try {
val bytes = inputStream.read(buffer)
if (bytes > 0) {
val chunk = String(buffer, 0, bytes)
sb.append(chunk)
var newlineIdx = sb.indexOf("\n")
while (newlineIdx != -1) {
val rawLine = sb.substring(0, newlineIdx).trim()
sb.delete(0, newlineIdx + 1)
val matcher = numberPattern.matcher(rawLine)
if (matcher.find()) {
val numVal = matcher.group().toDoubleOrNull()
if (numVal != null) {
val formatted = String.format(Locale.US, "%.3f", numVal)
runOnUiThread {
tvCurrentWeight.text = formatted
// 只有在「非編輯模式」且「使用者未手動修改重量框」時同步更新輸入框
if (editingIndex == -1 && !etWeight.hasFocus()) {
etWeight.setText(formatted)
}
}
}
}
newlineIdx = sb.indexOf("\n")
}
}
} catch (e: Exception) {
isReadingScale = false
runOnUiThread {
tvScaleStatus.text = "狀態：磅秤已斷線（可手動輸入重量）"
}
break
}
}
}
private fun exportToTxt() {
if (editingIndex != -1) {
Toast.makeText(this, "請先完成或取消目前的資料編輯再匯出", Toast.LENGTH_SHORT).show()
return
}
if (recordList.isEmpty()) {
Toast.makeText(this, "目前沒有資料可匯出", Toast.LENGTH_SHORT).show()
return
}
val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
val fileName = "${timestamp}_空瓶入庫.txt"
val content = recordList.reversed().joinToString("\r\n") + "\r\n"
try {
if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
val values = ContentValues().apply {
put(MediaStore.Downloads.DISPLAY_NAME, fileName)
put(MediaStore.Downloads.MIME_TYPE, "text/plain")
put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
}
val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
uri?.let {
contentResolver.openOutputStream(it)?.use { out ->
out.write(content.toByteArray(Charsets.UTF_8))
}
}
}
Toast.makeText(this, "匯出成功！已存至下載資料夾：\n$fileName", Toast.LENGTH_LONG).show()
} catch (e: Exception) {
Toast.makeText(this, "匯出失敗：${e.message}", Toast.LENGTH_LONG).show()
}
}
private fun requestBluetoothPermissions() {
if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
ActivityCompat.requestPermissions(
this,
arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN),
101
)
}
}
override fun onDestroy() {
super.onDestroy()
isReadingScale = false
bluetoothSocket?.close()
toneGen.release()
}
}

<FollowUp>
貼上並儲存後，您就可以到 GitHub 專案上方的 **Actions** 頁面查看自動編譯進度了。如果遇到任何問題，隨時告訴我：
* **需要重新顯示 `activity_main.xml` 或 `item_record.xml`** 的完整程式碼
* **GitHub Actions 編譯出現紅字錯誤**，需要我協助排錯修正
</FollowUp>
