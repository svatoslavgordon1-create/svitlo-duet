package io.github.svatoslavgordon1create.svitloduet

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Android side of the navigator.bluetooth shim (assets/ble-polyfill.js).
 * The page calls AndroidBle.post(json) and gets answers through window.__bleReply(id, ok, value).
 */
@SuppressLint("MissingPermission")
class BleBridge(private val activity: MainActivity, private val web: WebView) {
    private val main = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter?
        get() = (activity.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private val found = LinkedHashMap<String, BluetoothDevice>()
    private val names = HashMap<String, String>()
    private val stickLike = HashSet<String>()
    // touched from the UI thread, the Bluetooth callbacks and the writer thread
    private val gatts = ConcurrentHashMap<String, BluetoothGatt>()
    private val ready: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
    private val connectReplies = HashMap<String, Int>()
    private val busySince = ConcurrentHashMap<String, Long>()

    @JavascriptInterface
    fun post(json: String) {
        // colour frames skip the (often busy) UI thread entirely
        val m0 = try { JSONObject(json) } catch (_: Exception) { return }
        if (m0.optString("cmd") == "write" && m0.optInt("id") == 0) {
            try { queueWrite(m0.optJSONObject("args") ?: JSONObject()) } catch (_: Exception) {}
            return
        }
        main.post {
            val m = m0
            val id = m.getInt("id")
            try {
                handle(id, m.getString("cmd"), m.optJSONObject("args") ?: JSONObject())
            } catch (e: SecurityException) {
                reply(id, false, "Немає дозволу Bluetooth: Налаштування → Додатки → Світло Дует → Дозволи")
            } catch (e: Exception) {
                reply(id, false, "NetworkError: " + (e.message ?: e.toString()))
            }
        }
    }

    private fun handle(id: Int, cmd: String, a: JSONObject) {
        when (cmd) {
            "request" -> request(id)
            "connect" -> connect(a.getString("dev"), id)
            "disconnect" -> {
                gatts[a.getString("dev")]?.disconnect()
                reply(id, true, null)
            }
            "service" -> {
                val ok = service(a.getString("dev"), a.opt("svc")) != null
                reply(id, ok, if (ok) null else "service not found")
            }
            "char" -> {
                val ok = characteristic(a.getString("dev"), a.opt("svc"), a.opt("char")) != null
                reply(id, ok, if (ok) null else "characteristic not found")
            }
            "write" -> write(a, id)
            "bgmode" -> reply(id, true, null)
            else -> reply(id, false, "unknown command $cmd")
        }
    }

    // ---------- choose a stick ----------

    private fun request(id: Int) {
        val ad = adapter
        if (ad == null || !ad.isEnabled) {
            reply(id, false, "Bluetooth вимкнений: увімкни його в шторці телефона")
            return
        }
        val scanner = ad.bluetoothLeScanner
        if (scanner == null) {
            reply(id, false, "Bluetooth вимкнений")
            return
        }
        val fff0 = ParcelUuid(uuidOf("fff0"))
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val d = result.device
                val addr = d.address
                found[addr] = d
                val n = (result.scanRecord?.deviceName ?: d.name)?.trim()
                if (!n.isNullOrEmpty()) names[addr] = n
                val u = (n ?: "").uppercase()
                val services = result.scanRecord?.serviceUuids ?: emptyList()
                if (u.startsWith("MELK") || u.startsWith("ELK") || u.contains("BLEDOM") || u.startsWith("LEDBLE") ||
                    u.contains("OC21") || services.contains(fff0)) stickLike += addr
            }
        }
        scanner.startScan(cb)
        main.postDelayed({
            try { scanner.stopScan(cb) } catch (_: Exception) {}
            var list = found.keys.filter { it in stickLike && it !in ready }
            if (list.isEmpty()) list = found.keys.filter { names[it] != null && it !in ready }
            showPicker(list.sortedBy { names[it] ?: it }, id)
        }, 4000)
    }

    private fun showPicker(list: List<String>, id: Int) {
        var answered = false
        fun answer(ok: Boolean, value: Any?) {
            if (answered) return
            answered = true
            reply(id, ok, value)
        }
        val b = AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        if (list.isEmpty()) {
            b.setTitle("Палок не знайдено")
                .setMessage("Увімкни палки, закрий Magic Lantern і спробуй ще раз.")
                .setPositiveButton("OK") { _, _ -> answer(false, "NotFoundError: User cancelled the requestDevice() chooser.") }
        } else {
            val labels = list.map { names[it] ?: it }.toTypedArray()
            b.setTitle("Вибери палку")
                .setItems(labels) { _, which ->
                    val addr = list[which]
                    answer(true, JSONObject().put("id", addr).put("name", names[addr] ?: "Палка"))
                }
                .setNegativeButton("Скасувати") { _, _ -> answer(false, "NotFoundError: User cancelled the requestDevice() chooser.") }
        }
        b.setOnCancelListener { answer(false, "NotFoundError: User cancelled the requestDevice() chooser.") }
        b.show()
    }

    // ---------- connect ----------

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            val addr = g.device.address
            main.post {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    try { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) } catch (_: Exception) {}
                    g.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    ready -= addr
                    busySince.remove(addr)
                    writeChar.remove(addr); latest.remove(addr); urgent.remove(addr)
                    if (gatts[addr] === g) gatts.remove(addr)
                    try { g.close() } catch (_: Exception) {}
                    connectReplies.remove(addr)?.let { reply(it, false, "NetworkError: disconnected (status $status)") }
                    js("window.__bleEvent&&window.__bleEvent('disconnected','$addr')")
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val addr = g.device.address
            main.post {
                if (status == BluetoothGatt.GATT_SUCCESS) ready += addr
                connectReplies.remove(addr)?.let {
                    reply(it, status == BluetoothGatt.GATT_SUCCESS, if (status == BluetoothGatt.GATT_SUCCESS) null else "NetworkError: service discovery failed")
                }
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            val addr = g.device.address
            busySince.remove(addr)
            schedulePump(addr, 0)   // the stick is ready: send the newest frame right away
        }
    }

    private fun connect(addr: String, id: Int) {
        if (addr in ready && gatts[addr] != null) {
            reply(id, true, null)
            return
        }
        val ad = adapter ?: run { reply(id, false, "Bluetooth вимкнений"); return }
        val dev = found[addr] ?: ad.getRemoteDevice(addr)
        gatts.remove(addr)?.let { try { it.close() } catch (_: Exception) {} }
        connectReplies[addr] = id
        val g = if (Build.VERSION.SDK_INT >= 23) dev.connectGatt(activity, false, callback, BluetoothDevice.TRANSPORT_LE)
                else dev.connectGatt(activity, false, callback)
        gatts[addr] = g
        main.postDelayed({
            connectReplies.remove(addr)?.let {
                try { g.disconnect(); g.close() } catch (_: Exception) {}
                if (gatts[addr] === g) gatts.remove(addr)
                reply(it, false, "NetworkError: Connection timeout")
            }
        }, 15000)
    }

    // ---------- services / characteristics / writes ----------

    private fun uuidOf(v: Any?): UUID? = when (v) {
        is Number -> UUID.fromString(String.format("0000%04x-0000-1000-8000-00805f9b34fb", v.toInt()))
        is String -> if (v.length == 4) UUID.fromString("0000$v-0000-1000-8000-00805f9b34fb") else UUID.fromString(v)
        else -> null
    }

    private fun service(addr: String, svc: Any?): BluetoothGattService? {
        val u = uuidOf(svc) ?: return null
        return gatts[addr]?.getService(u)
    }

    private fun characteristic(addr: String, svc: Any?, ch: Any?): BluetoothGattCharacteristic? {
        val u = uuidOf(ch) ?: return null
        return service(addr, svc)?.getCharacteristic(u)
    }

    // ---------- smooth writes ----------
    // Colour frames never wait for the UI thread or for a reply: the page hands over frames,
    // this writer thread keeps only the newest one per stick and sends it as soon as the
    // previous write is done (≈ the stick's own pace, up to ~50 frames per second).
    private val writerThread = HandlerThread("svitlo-ble-writer").apply { start() }
    private val writer = Handler(writerThread.looper)
    private val latest = ConcurrentHashMap<String, ByteArray>()
    private val urgent = ConcurrentHashMap<String, ConcurrentLinkedQueue<ByteArray>>()
    private val writeChar = ConcurrentHashMap<String, BluetoothGattCharacteristic>()
    private val pumpQueued = ConcurrentHashMap<String, Boolean>()

    private fun queueWrite(a: JSONObject): Boolean {
        val addr = a.getString("dev")
        val ch = writeChar[addr] ?: characteristic(addr, a.opt("svc"), a.opt("char"))?.also { writeChar[addr] = it }
        if (ch == null || addr !in ready) return false
        val arr: JSONArray = a.getJSONArray("data")
        val bytes = ByteArray(arr.length()) { arr.getInt(it).toByte() }
        val isColour = bytes.size > 3 && bytes[2] == 0x05.toByte()
        if (isColour) latest[addr] = bytes                                  // older unsent frames are simply replaced
        else urgent.getOrPut(addr) { ConcurrentLinkedQueue() }.add(bytes)   // power, modes, brightness: never dropped
        schedulePump(addr, 0)
        return true
    }

    private fun schedulePump(addr: String, delayMs: Long) {
        if (pumpQueued.putIfAbsent(addr, true) != null) return
        writer.postDelayed({ pumpQueued.remove(addr); pump(addr) }, delayMs)
    }

    private fun pump(addr: String) {
        val g = gatts[addr] ?: return
        val ch = writeChar[addr] ?: return
        if (addr !in ready) return
        val since = busySince[addr]
        val now = SystemClock.elapsedRealtime()
        // one GATT operation at a time; if the stack never confirms, give up waiting after 60 ms
        if (since != null && now - since < 60) { schedulePump(addr, 8); return }
        val bytes = urgent[addr]?.poll() ?: latest.remove(addr) ?: return
        val noResp = ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
        val type = if (noResp) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        busySince[addr] = now
        val ok = try {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(ch, bytes, type) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run {
                    ch.writeType = type
                    ch.value = bytes
                    g.writeCharacteristic(ch)
                }
            }
        } catch (_: Exception) { false }
        if (!ok) {
            busySince.remove(addr)
            // the stack was busy: put the frame back (unless a newer one arrived) and retry shortly
            if (bytes.size > 3 && bytes[2] == 0x05.toByte()) latest.putIfAbsent(addr, bytes) else urgent[addr]?.add(bytes)
            schedulePump(addr, 6)
        } else if (latest.containsKey(addr) || urgent[addr]?.isNotEmpty() == true) {
            schedulePump(addr, 4)
        }
    }

    private fun write(a: JSONObject, id: Int) {
        if (queueWrite(a)) reply(id, true, null) else reply(id, false, "NetworkError: not connected")
    }

    // ---------- answers to the page ----------

    private fun reply(id: Int, ok: Boolean, value: Any?) {
        if (id == 0) return
        val v = when (value) {
            null -> "null"
            is JSONObject -> value.toString()
            else -> JSONObject.quote(value.toString())
        }
        js("window.__bleReply&&window.__bleReply($id,$ok,$v)")
    }

    private fun js(code: String) {
        main.post { web.evaluateJavascript(code, null) }
    }
}
