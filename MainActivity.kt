package com.example.vescwatch

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.*
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import java.util.UUID

// ===== EDIT THESE FOR YOUR SETUP =====
object Cfg {
    const val POLE_PAIRS = 7        // motor poles / 2
    const val WHEEL_MM = 90.0       // wheel diameter in mm
    const val GEAR_RATIO = 1.0      // motor turns per wheel turn (1.0 = hub / direct)
    const val CELLS = 12            // battery series count
    const val CELL_MIN = 3.2        // volts per cell at 0%
    const val CELL_MAX = 4.2        // volts per cell at 100%
    const val MPH = false           // true = mph, false = km/h
}
// =====================================

@SuppressLint("MissingPermission")
class MainActivity : Activity() {
    private val NUS = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
    private val RXC = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
    private val TXC = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
    private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private val h = Handler(Looper.getMainLooper())
    private lateinit var speedTv: TextView
    private lateinit var battTv: TextView
    private lateinit var infoTv: TextView
    private lateinit var statusTv: TextView
    private var gatt: BluetoothGatt? = null
    private var rx: BluetoothGattCharacteristic? = null
    private var scanner: BluetoothLeScanner? = null
    private var buf = ByteArray(0)
    private var polling = false

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(30, 30, 30, 30)
        }
        fun tv(size: Float, color: Int) = TextView(this).apply {
            textSize = size; setTextColor(color); gravity = Gravity.CENTER
            root.addView(this)
        }
        speedTv = tv(64f, Color.WHITE).apply { text = "--" }
        battTv = tv(22f, Color.GREEN).apply { text = "--%" }
        infoTv = tv(14f, Color.LTGRAY)
        statusTv = tv(12f, Color.GRAY)
        setContentView(root)
        requestPerms()
    }

    private fun requestPerms() {
        val p = if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (p.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) startScan()
        else requestPermissions(p, 1)
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) {
        if (r.isNotEmpty() && r.all { it == PackageManager.PERMISSION_GRANTED }) startScan()
        else status("Bluetooth permission denied")
    }

    private fun status(s: String) = h.post { statusTv.text = s }

    private fun startScan() {
        status("Scanning for VESC...")
        val ad = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (ad == null || !ad.isEnabled) { status("Turn Bluetooth on"); h.postDelayed({ startScan() }, 3000); return }
        scanner = ad.bluetoothLeScanner
        scanner?.startScan(scanCb)
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(t: Int, r: ScanResult) {
            val n = r.scanRecord?.deviceName ?: r.device.name ?: ""
            val has = r.scanRecord?.serviceUuids?.any { it.uuid == NUS } == true
            if (has || n.contains("vesc", true)) {
                scanner?.stopScan(this)
                status("Connecting ${if (n.isEmpty()) r.device.address else n}...")
                gatt = r.device.connectGatt(this@MainActivity, false, gattCb, BluetoothDevice.TRANSPORT_LE)
            }
        }
    }

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, s: Int, n: Int) {
            if (n == BluetoothProfile.STATE_CONNECTED) g.discoverServices()
            else {
                polling = false; rx = null; g.close(); gatt = null
                status("Disconnected, rescanning...")
                h.postDelayed({ startScan() }, 2000)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, s: Int) {
            val svc = g.getService(NUS)
            val tx = svc?.getCharacteristic(TXC)
            rx = svc?.getCharacteristic(RXC)
            if (tx == null || rx == null) { status("NUS service not found"); return }
            g.setCharacteristicNotification(tx, true)
            val d = tx.getDescriptor(CCCD)
            d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            g.writeDescriptor(d)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, s: Int) {
            status("Connected")
            buf = ByteArray(0)
            polling = true
            poll()
        }

        @Deprecated("old signature")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            feed(c.value ?: return)
        }
    }

    private fun poll() {
        if (!polling) return
        val c = rx; val g = gatt
        if (c != null && g != null) {
            val payload = byteArrayOf(4) // COMM_GET_VALUES
            val crc = crc16(payload)
            c.value = byteArrayOf(2, 1, 4, (crc shr 8).toByte(), crc.toByte(), 3)
            c.writeType = if (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            g.writeCharacteristic(c)
        }
        h.postDelayed({ poll() }, 250)
    }

    private fun crc16(d: ByteArray): Int {
        var crc = 0
        for (b in d) {
            crc = crc xor ((b.toInt() and 0xFF) shl 8)
            repeat(8) { crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1 }
            crc = crc and 0xFFFF
        }
        return crc
    }

    private fun feed(data: ByteArray) {
        buf += data
        while (true) {
            val start = buf.indexOf(2.toByte())
            if (start < 0) { buf = ByteArray(0); return }
            if (start > 0) buf = buf.copyOfRange(start, buf.size)
            if (buf.size < 2) return
            val len = buf[1].toInt() and 0xFF
            val total = len + 5
            if (buf.size < total) return
            val payload = buf.copyOfRange(2, 2 + len)
            val crc = ((buf[2 + len].toInt() and 0xFF) shl 8) or (buf[3 + len].toInt() and 0xFF)
            val ok = buf[total - 1] == 3.toByte() && crc == crc16(payload)
            buf = buf.copyOfRange(if (ok) total else 1, buf.size)
            if (ok) handle(payload)
        }
    }

    private fun i16(p: ByteArray, o: Int) = ((p[o].toInt() shl 8) or (p[o + 1].toInt() and 0xFF)).toShort().toInt()
    private fun i32(p: ByteArray, o: Int) = (p[o].toInt() shl 24) or ((p[o + 1].toInt() and 0xFF) shl 16) or
        ((p[o + 2].toInt() and 0xFF) shl 8) or (p[o + 3].toInt() and 0xFF)

    private fun handle(p: ByteArray) {
        if (p.size < 33 || p[0] != 4.toByte()) return
        val tFet = i16(p, 1) / 10.0
        val tMot = i16(p, 3) / 10.0
        val iMot = i32(p, 5) / 100.0
        val iIn = i32(p, 9) / 100.0
        val duty = i16(p, 21) / 10.0
        val erpm = i32(p, 23)
        val vin = i16(p, 27) / 10.0
        val ah = i32(p, 29) / 10000.0

        val wheelRpm = Math.abs(erpm) / Cfg.POLE_PAIRS / Cfg.GEAR_RATIO
        var spd = wheelRpm * Math.PI * Cfg.WHEEL_MM / 1000.0 * 60.0 / 1000.0
        if (Cfg.MPH) spd *= 0.621371
        val pct = (((vin / Cfg.CELLS) - Cfg.CELL_MIN) / (Cfg.CELL_MAX - Cfg.CELL_MIN) * 100).coerceIn(0.0, 100.0)

        h.post {
            speedTv.text = "%.0f".format(spd)
            battTv.text = "%.0f%%  %.1fV".format(pct, vin)
            battTv.setTextColor(if (pct < 15) Color.RED else if (pct < 30) Color.YELLOW else Color.GREEN)
            infoTv.text = "%.0fA  duty %.0f%%\nFET %.0f°  Mot %.0f°  %.2fAh".format(iIn, duty, tFet, tMot, ah)
        }
    }

    override fun onDestroy() {
        polling = false
        h.removeCallbacksAndMessages(null)
        gatt?.close()
        super.onDestroy()
    }
}
