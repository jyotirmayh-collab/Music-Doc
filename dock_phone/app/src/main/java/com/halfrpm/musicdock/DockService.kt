package com.halfrpm.musicdock

import android.Manifest
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Lives as long as notification access is on. Reads the playing song from the phone's media sessions
 * (needs notification access) and sends it to the ESP32 dock over BLE, same protocol as the Windows bridge.
 */
class DockService : NotificationListenerService() {
    companion object {
        @Volatile var status = "Not running. Allow notification access (step 2)."
        const val NAME = "MusicDock"
        val SVC: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val RXU: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")   // we write here
        val TXU: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")   // dock notifies commands here
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val LRCLIB = "https://lrclib.net/api/get"
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    private var thread: Thread? = null

    // BLE state: 0 idle, 1 scanning, 2 connecting/pairing, 3 ready
    @Volatile private var state = 0
    @Volatile private var t0 = 0L
    @Volatile private var retryAt = 0L
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var rx: BluetoothGattCharacteristic? = null
    @Volatile private var mtu = 23
    private val cmds = ConcurrentLinkedQueue<String>()
    private val writeSem = Semaphore(0)
    @Volatile private var lastWs = -1      // status of the last write (0 = ok), shown on screen for debugging
    private var sentBytes = 0
    private var cmdCount = 0

    // song state
    private var key = ""
    private var artKey = ""
    @Volatile private var rows: List<Pair<Double, String>> = emptyList()
    private var lastNp = 0L

    // ---------- lifecycle ----------
    override fun onListenerConnected() {
        if (running) return
        running = true
        status = "Starting..."
        val f = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(bondRx, f, Context.RECEIVER_NOT_EXPORTED) else registerReceiver(bondRx, f)
        thread = Thread { loop() }.also { it.isDaemon = true; it.start() }
    }

    override fun onListenerDisconnected() {
        running = false
        try { unregisterReceiver(bondRx) } catch (e: Exception) {}
        drop("Notification access is off.")
    }

    // ---------- main loop ----------
    private fun hasBt(): Boolean {
        val p = if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        return p.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    private fun loop() {
        while (running) {
            try {
                val ad = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                when {
                    !hasBt() -> status = "Open the app and tap 'Allow Bluetooth'."
                    ad == null || !ad.isEnabled -> status = "Turn Bluetooth on."
                    else -> {
                        connectStep(ad)
                        if (state == 3) {
                            while (true) { val c = cmds.poll() ?: break; cmdCount++; handleCmd(c) }
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastNp >= 800) {
                                lastNp = now; push()
                                status = "Connected to the dock. Sent $sentBytes bytes (last write status $lastWs, chunk ${maxOf(20, mtu - 3)}). Dock commands: $cmdCount"
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                status = "Error: " + e.javaClass.simpleName + " " + (e.message ?: "")
            }
            Thread.sleep(100)
        }
    }

    // ---------- BLE connect ----------
    private fun connectStep(ad: BluetoothAdapter) {
        val now = SystemClock.elapsedRealtime()
        when (state) {
            0 -> {
                if (now < retryAt) return
                // already paired once? connect directly, no scan needed
                val bonded = ad.bondedDevices?.firstOrNull { it.name == NAME }
                if (bonded != null) { connect(bonded); return }
                val sc = ad.bluetoothLeScanner ?: return
                val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SVC)).build()
                sc.startScan(listOf(filter), ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCb)
                state = 1; t0 = now
                status = "Looking for the dock (is it on and showing 'Waiting'?)..."
            }
            1 -> if (now - t0 > 15000) { stopScan(ad); state = 0; retryAt = now + 1000 }
            2 -> if (now - t0 > 60000) drop("Connecting took too long. Retrying...")
        }
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(type: Int, r: ScanResult) {
            if (state != 1) return
            val ad = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
            stopScan(ad)
            connect(r.device)
        }
    }

    private fun stopScan(ad: BluetoothAdapter?) {
        try { ad?.bluetoothLeScanner?.stopScan(scanCb) } catch (e: Exception) {}
    }

    private fun connect(d: BluetoothDevice) {
        state = 2; t0 = SystemClock.elapsedRealtime()
        status = "Connecting..."
        gatt = d.connectGatt(this, false, gcb, BluetoothDevice.TRANSPORT_LE)
    }

    @Synchronized private fun drop(why: String) {
        try { gatt?.close() } catch (e: Exception) {}
        gatt = null; rx = null; state = 0
        retryAt = SystemClock.elapsedRealtime() + 3000
        cmds.clear()
        key = ""; artKey = ""
        status = why
    }

    private fun afterBond(g: BluetoothGatt) {
        main.postDelayed({ if (gatt === g && !g.requestMtu(185)) g.discoverServices() }, 800)
    }

    private val bondRx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val g = gatt ?: return
            val d = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
            if (d.address != g.device.address) return
            when (i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)) {
                BluetoothDevice.BOND_BONDED -> afterBond(g)
                BluetoothDevice.BOND_NONE -> if (i.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1) == BluetoothDevice.BOND_BONDING) {
                    // pairing refused or wrong PIN
                    g.disconnect()
                    status = "Pairing failed. If it keeps failing: phone Bluetooth settings > forget MusicDock, restart the dock."
                }
            }
        }
    }

    private val gcb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, st: Int, ns: Int) {
            if (g !== gatt) return
            if (ns == BluetoothProfile.STATE_CONNECTED) {
                when (g.device.bondState) {
                    BluetoothDevice.BOND_NONE -> { status = "Pairing: type the 6 digits shown on the dock into the phone's pairing box."; g.device.createBond() }
                    BluetoothDevice.BOND_BONDED -> afterBond(g)
                }
            } else {
                drop("Disconnected. Looking again...")
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, m: Int, st: Int) { mtu = m; g.discoverServices() }

        override fun onServicesDiscovered(g: BluetoothGatt, st: Int) {
            val s = g.getService(SVC)
            val t = s?.getCharacteristic(TXU)
            val r = s?.getCharacteristic(RXU)
            if (s == null || t == null || r == null) { status = "Dock service not found."; g.disconnect(); return }
            rx = r
            g.setCharacteristicNotification(t, true)
            val d = t.getDescriptor(CCCD)
            d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            g.writeDescriptor(d)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, st: Int) {
            if (st == BluetoothGatt.GATT_SUCCESS) { state = 3; lastNp = 0; status = "Connected to the dock." }
        }

        @Deprecated("old signature, still called on every Android version")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            cmds.add(String(c.value ?: return))
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, st: Int) { lastWs = st; writeSem.release() }
    }

    /** one packet, cut into chunks that fit the Bluetooth MTU, one at a time */
    private fun send(pkt: ByteArray, withReply: Boolean = false) {
        val g = gatt ?: return
        val r = rx ?: return
        val step = maxOf(20, mtu - 3)
        var i = 0
        while (i < pkt.size && state == 3) {
            r.writeType = if (withReply) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            r.value = pkt.copyOfRange(i, minOf(pkt.size, i + step))
            writeSem.drainPermits()
            if (g.writeCharacteristic(r)) { writeSem.tryAcquire(500, TimeUnit.MILLISECONDS); sentBytes += minOf(step, pkt.size - i); i += step } else Thread.sleep(20)
            Thread.sleep(5)
        }
    }

    // ---------- media ----------
    private fun controller(): MediaController? {
        val mgr = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        val l = mgr.getActiveSessions(ComponentName(this, DockService::class.java))
        return l.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: l.firstOrNull()
    }

    private fun vol(): Int {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / maxOf(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
    }

    private fun handleCmd(c: String) {
        val ctl = controller()
        when {
            c == "playpause" -> if (ctl?.playbackState?.state == PlaybackState.STATE_PLAYING) ctl.transportControls.pause() else ctl?.transportControls?.play()
            c == "next" -> ctl?.transportControls?.skipToNext()
            c == "prev" -> ctl?.transportControls?.skipToPrevious()
            c.startsWith("vol:") -> (getSystemService(Context.AUDIO_SERVICE) as AudioManager).adjustStreamVolume(
                AudioManager.STREAM_MUSIC, if (c.contains("-")) AudioManager.ADJUST_LOWER else AudioManager.ADJUST_RAISE, 0)
        }
    }

    private fun push() {
        val c = controller()
        if (c == null) { send(packet('N', np("Nothing playing", "", 0.0, 0.0, false, "", "", vol())), true); return }
        val md = c.metadata
        val rawTitle = md?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: ""
        val rawArtist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST) ?: ""
        val dur = (md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L) / 1000.0
        val ps = c.playbackState
        val playing = ps?.state == PlaybackState.STATE_PLAYING
        var pos = (ps?.position ?: 0L) / 1000.0
        if (playing && ps != null) pos += (SystemClock.elapsedRealtime() - ps.lastPositionUpdateTime) / 1000.0 * ps.playbackSpeed
        if (dur > 0) pos = pos.coerceIn(0.0, dur) else pos = maxOf(0.0, pos)

        val k = "$rawTitle\u0000$rawArtist"
        if (k != key) {
            key = k; rows = emptyList()
            Thread { val r = fetchLyrics(rawTitle, rawArtist, dur); if (key == k) rows = r }.start()
        }
        val (cur, nxt) = lyricAt(rows, pos)
        send(packet('N', np(asciiText(rawTitle), asciiText(rawArtist), dur, pos, playing, cur, nxt, vol())), true)

        val bmp = md?.getBitmap(MediaMetadata.METADATA_KEY_ART) ?: md?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        val ak = k + (bmp != null)
        if (ak != artKey) {                                          // cover often arrives a moment after the title
            artKey = ak
            send(packet('A', if (bmp != null) toJpeg(bmp) else ByteArray(0)))
        }
    }

    // ---------- helpers (same behaviour as dock_bridge.py) ----------
    private fun asciiText(s: String): String {
        val out = Normalizer.normalize(s, Normalizer.Form.NFKD).filter { it.code < 128 }.replace(Regex("\\s+"), " ").trim()
        return if (out.isEmpty() && s.isNotBlank()) "?" else out
    }

    private fun packet(kind: Char, payload: ByteArray) =
        byteArrayOf(kind.code.toByte(), (payload.size and 255).toByte(), (payload.size shr 8).toByte()) + payload

    private fun np(title: String, artist: String, dur: Double, pos: Double, playing: Boolean, l1: String, l2: String, vol: Int): ByteArray =
        listOf(title, artist, "%.1f".format(java.util.Locale.US, dur), "%.1f".format(java.util.Locale.US, pos),
            if (playing) "1" else "0", l1, l2, vol.toString()).joinToString("\n").toByteArray()

    /** cover -> centre-cropped 128x128 JPEG of at most 11500 bytes */
    private fun toJpeg(b: Bitmap): ByteArray {
        val m = minOf(b.width, b.height)
        val sq = Bitmap.createBitmap(b, (b.width - m) / 2, (b.height - m) / 2, m, m)
        val small = Bitmap.createScaledBitmap(sq, 128, 128, true)
        var out = ByteArray(0)
        for (q in intArrayOf(80, 65, 50, 35, 20)) {
            val o = ByteArrayOutputStream()
            small.compress(Bitmap.CompressFormat.JPEG, q, o)
            out = o.toByteArray()
            if (out.size <= 11500) break
        }
        return out
    }

    private fun parseLrc(text: String): List<Pair<Double, String>> {
        val line = Regex("^\\s*((?:\\[\\d+:\\d+(?:\\.\\d+)?\\])+)\\s*(.*)$")
        val stamp = Regex("\\[(\\d+):(\\d+(?:\\.\\d+)?)\\]")
        val out = ArrayList<Pair<Double, String>>()
        for (ln in text.lines()) {
            val m = line.find(ln) ?: continue
            for (t in stamp.findAll(m.groupValues[1])) out.add(Pair(t.groupValues[1].toInt() * 60 + t.groupValues[2].toDouble(), asciiText(m.groupValues[2])))
        }
        return out.sortedBy { it.first }
    }

    private fun lyricAt(r: List<Pair<Double, String>>, pos: Double): Pair<String, String> {
        var cur = ""; var nxt = ""
        for (i in r.indices) {
            if (r[i].first <= pos + 0.3) { cur = r[i].second; nxt = if (i + 1 < r.size) r[i + 1].second else "" }
            else { if (cur.isEmpty()) nxt = r[i].second; break }
        }
        return Pair(cur, nxt)
    }

    private fun fetchLyrics(title: String, artist: String, dur: Double): List<Pair<Double, String>> {
        if (title.isEmpty()) return emptyList()
        return try {
            fun e(s: String) = URLEncoder.encode(s, "UTF-8")
            val u = URL("$LRCLIB?track_name=${e(title)}&artist_name=${e(artist)}&duration=${dur.toInt()}")
            val cn = u.openConnection() as HttpURLConnection
            cn.connectTimeout = 6000; cn.readTimeout = 6000
            cn.setRequestProperty("User-Agent", "music-dock-phone")
            if (cn.responseCode != 200) emptyList()
            else parseLrc(JSONObject(cn.inputStream.bufferedReader().readText()).optString("syncedLyrics", ""))
        } catch (e: Exception) { emptyList() }
    }
}
