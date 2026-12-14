package dev.watchlink.watch_link

import android.annotation.SuppressLint
import android.app.*
import android.bluetooth.*
import android.content.*
import android.content.pm.ServiceInfo
import android.os.*
import android.util.Log
import com.veryfit.multi.nativeprotocol.Protocol
import com.veryfit.multi.nativeprotocol.ProtocolSetCmd
import org.json.JSONObject
import java.util.*
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Foreground service that owns the single BLE link to the watch and keeps it alive.
 *
 * Reliability strategy (the part Realme Link gets wrong):
 *  - lives in a foreground service (START_STICKY), restarted on boot / app update
 *  - one GATT object at a time, always close()d on disconnect (avoids status 133 leaks)
 *  - reconnect: fast direct attempts with exponential backoff, then a background
 *    autoConnect=true GATT that lets the controller wait for the watch at no cost
 *  - adapter OFF/ON and bond changes are observed and trigger a clean reconnect
 *  - watchdog: periodic battery query; no answer => link is a zombie => reconnect
 *  - every native/GATT operation runs on one HandlerThread (no races in the .so)
 */
@SuppressLint("MissingPermission")
class WatchBleService : Service(), Protocol.Sink {

    companion object {
        const val TAG = "WatchLink"
        const val EXTRA_MAC = "mac"
        const val ACTION_STOP = "dev.watchlink.STOP"
        private const val CHANNEL = "watch_link"
        private const val NOTIF_ID = 1

        val SERVICE: UUID = UUID.fromString("00000af0-0000-1000-8000-00805f9b34fb")
        val WRITE_CMD: UUID = UUID.fromString("00000af6-0000-1000-8000-00805f9b34fb")
        val NOTIFY_CMD: UUID = UUID.fromString("00000af7-0000-1000-8000-00805f9b34fb")
        val WRITE_HEALTH: UUID = UUID.fromString("00000af1-0000-1000-8000-00805f9b34fb")
        val NOTIFY_HEALTH: UUID = UUID.fromString("00000af2-0000-1000-8000-00805f9b34fb")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // IDO event codes (from decompiled com.wear.ble / u0.b)
        const val EVT_GET = 9472
        const val GET_BASIC_INFO = 301
        const val GET_FUNC_TABLE = 302
        const val GET_MAC = 303
        const val GET_BATTERY = 321      // sent via WriteJsonData("{}")
        const val SET_TIME = 104

        @Volatile var instance: WatchBleService? = null

        fun start(ctx: Context, mac: String) {
            Prefs.setMac(ctx, mac)
            val i = Intent(ctx, WatchBleService::class.java).putExtra(EXTRA_MAC, mac)
            ctx.startForegroundService(i)
        }

        fun stop(ctx: Context) {
            Prefs.setMac(ctx, null)
            ctx.startService(Intent(ctx, WatchBleService::class.java).setAction(ACTION_STOP))
        }
    }

    enum class State { IDLE, CONNECTING, DISCOVERING, READY, WAITING }

    private lateinit var thread: HandlerThread
    private lateinit var h: Handler
    private val adapter: BluetoothAdapter? by lazy {
        (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
    }

    private var mac: String? = null
    private var gatt: BluetoothGatt? = null
    private var state = State.IDLE
    private var attempt = 0
    private var lastRx = 0L
    private var nativeReady = false

    private val txQueue = ConcurrentLinkedQueue<ByteArray>()
    private var writing = false
    private val pendingCccd = java.util.ArrayDeque<UUID>()

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate() {
        super.onCreate()
        instance = this
        thread = HandlerThread("watch-ble").apply { start() }
        h = Handler(thread.looper)
        createChannel()
        startForegroundCompat("Avvio…")
        registerReceiver(btReceiver, IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        })
        h.post {
            try {
                Protocol.sink = this
                Protocol.getInstance().callBackEnable()
                Protocol.getInstance().SetMode(0)
                nativeReady = true
            } catch (t: Throwable) {
                log("Native lib init failed: $t")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            h.post { teardown(); stopSelf() }
            return START_NOT_STICKY
        }
        val m = intent?.getStringExtra(EXTRA_MAC) ?: Prefs.getMac(this)
        if (m == null) { stopSelf(); return START_NOT_STICKY }
        h.post {
            if (m != mac || state == State.IDLE) {
                teardown(); mac = m; attempt = 0; connect(direct = true)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        unregisterReceiver(btReceiver)
        h.post { teardown() }
        thread.quitSafely()
        Protocol.sink = null
        instance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ------------------------------------------------------------------ connection

    private fun connect(direct: Boolean) {
        val a = adapter ?: return setState(State.IDLE, "Bluetooth non disponibile")
        if (!a.isEnabled) return setState(State.WAITING, "Bluetooth spento")
        val m = mac ?: return
        // The watch's BLE address (e.g. EF:..) is random static: the two top bits of the first
        // byte are 11. getRemoteDevice() would assume a public address (the phone knows the watch
        // as a classic/DUAL bonded device), and the LE connect would never complete.
        val randomStatic = (m.substring(0, 2).toInt(16) and 0xC0) == 0xC0
        val dev = if (Build.VERSION.SDK_INT >= 33 && randomStatic)
            a.getRemoteLeDevice(m, BluetoothDevice.ADDRESS_TYPE_RANDOM)
        else a.getRemoteDevice(m)
        closeGatt()
        setState(State.CONNECTING, if (direct) "Ricerca orologio… (tentativo ${attempt + 1})" else "In attesa dell'orologio…")
        if (!direct) {
            gatt = dev.connectGatt(this, true, gattCb, BluetoothDevice.TRANSPORT_LE)
            return
        }
        // Scan first (like Realme Link): the ScanResult's device has the right LE address type.
        val scanner = a.bluetoothLeScanner ?: return scheduleReconnect()
        // The bonded (classic) address and the BLE address differ in the first byte
        // (e.g. 50:71:.. vs EF:71:..): match the watch on the last 5 bytes.
        val tail = m.substring(3).uppercase()
        val settings = android.bluetooth.le.ScanSettings.Builder()
            .setScanMode(android.bluetooth.le.ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanCb = object : android.bluetooth.le.ScanCallback() {
            override fun onScanResult(type: Int, r: android.bluetooth.le.ScanResult) {
                h.post {
                    if (scanCb !== this || state != State.CONNECTING || gatt != null) return@post
                    if (!r.device.address.uppercase().endsWith(tail)) return@post
                    stopScan()
                    if (r.device.address != mac) {
                        log("indirizzo BLE ${r.device.address} (era $mac)")
                        mac = r.device.address; Prefs.setMac(this@WatchBleService, mac)
                    }
                    log("orologio trovato (rssi ${r.rssi}), connessione…")
                    gatt = r.device.connectGatt(this@WatchBleService, false, gattCb, BluetoothDevice.TRANSPORT_LE)
                }
            }
            override fun onScanFailed(code: Int) { h.post { log("scan failed $code") } }
        }
        scanner.startScan(null, settings, scanCb)
        // Not advertising (e.g. it still holds an LE link)? After 8s try a direct connect.
        h.postDelayed(directFallback, 8_000)
        h.removeCallbacks(connectTimeout)
        h.postDelayed(connectTimeout, 20_000)
    }

    private var scanCb: android.bluetooth.le.ScanCallback? = null

    private val directFallback = Runnable {
        val m = mac ?: return@Runnable
        if (state != State.CONNECTING || gatt != null) return@Runnable
        stopScan()
        val a = adapter ?: return@Runnable
        val randomStatic = (m.substring(0, 2).toInt(16) and 0xC0) == 0xC0
        val dev = if (Build.VERSION.SDK_INT >= 33 && randomStatic)
            a.getRemoteLeDevice(m, BluetoothDevice.ADDRESS_TYPE_RANDOM) else a.getRemoteDevice(m)
        log("non visibile in scansione, connessione diretta a $m")
        gatt = dev.connectGatt(this, false, gattCb, BluetoothDevice.TRANSPORT_LE)
    }

    private fun stopScan() {
        val cb = scanCb ?: return
        scanCb = null
        try { adapter?.bluetoothLeScanner?.stopScan(cb) } catch (_: Throwable) {}
    }

    private val connectTimeout = Runnable {
        if (state == State.CONNECTING) {
            log(if (gatt == null) "orologio non trovato nella scansione (non sta trasmettendo?)" else "connect timeout")
            scheduleReconnect()
        }
    }

    private fun scheduleReconnect() {
        closeGatt()
        if (mac == null) return
        attempt++
        if (attempt > 6) {
            // Stop hammering: let the BT controller wait for the watch in background.
            connect(direct = false)
            return
        }
        val delay = (1000L shl (attempt - 1)).coerceAtMost(30_000L)
        setState(State.WAITING, "Riconnessione tra ${delay / 1000}s")
        h.postDelayed({ connect(direct = true) }, delay)
    }

    private fun closeGatt() {
        stopScan()
        h.removeCallbacks(directFallback)
        h.removeCallbacks(connectTimeout)
        h.removeCallbacks(watchdog)
        gatt?.let { try { it.disconnect() } catch (_: Throwable) {}; try { it.close() } catch (_: Throwable) {} }
        gatt = null
        txQueue.clear(); writing = false; pendingCccd.clear()
    }

    private fun teardown() {
        h.removeCallbacksAndMessages(null)
        closeGatt()
        mac = null
        setState(State.IDLE, "Disconnesso")
    }

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) = h.post {
            if (g != gatt) { g.close(); return@post }
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                h.removeCallbacks(connectTimeout)
                setState(State.DISCOVERING, "Connesso, configurazione…")
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
                if (!g.requestMtu(247)) g.discoverServices()
            } else {
                log("disconnected status=$status")
                setState(State.WAITING, "Connessione persa (status $status)")
                scheduleReconnect()
            }
        }.let {}

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) = h.post {
            log("mtu=$mtu")
            // NB: Protocol.setMtu() blocks forever inside the native lib (seen on the realme
            // Watch S2), freezing this thread: don't call it, the stack uses 20-byte frames.
            g.discoverServices()
        }.let {}

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = h.post {
            val svc = g.getService(SERVICE)
            if (status != BluetoothGatt.GATT_SUCCESS || svc == null) {
                log("service 0AF0 missing (status $status)"); scheduleReconnect(); return@post
            }
            // Like Realme Link: read 0AF7 first. A 1-byte value 0xE1 means the watch talks
            // AES-encrypted frames (the 0x50 0x17.. packets), so the native lib must enable AES.
            val ch = svc.getCharacteristic(NOTIFY_CMD)
            if (ch == null || !g.readCharacteristic(ch)) startNotifications(g)
        }.let {}

        @Deprecated("pre-33 callback")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            val v = c.value?.copyOf()
            h.post { onEncryptRead(g, v) }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            val v = value.copyOf()
            h.post { onEncryptRead(g, v) }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) = h.post {
            enableNextNotify(g)
        }.let {}

        @Deprecated("pre-33 callback")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val v = c.value?.copyOf() ?: return
            h.post { onRx(v) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            val v = value.copyOf()
            h.post { onRx(v) }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) = h.post {
            writing = false
            if (nativeReady) Protocol.getInstance().tranDataSendComplete()
            pump()
        }.let {}
    }

    private fun onEncryptRead(g: BluetoothGatt, v: ByteArray?) {
        if (g != gatt || state != State.DISCOVERING) return
        if (v != null && v.size == 1 && nativeReady) {
            val watchAes = (v[0].toInt() and 0xFF) == 0xE1
            log("0AF7 = %02x, AES %s".format(v[0], if (watchAes) "attivo" else "spento"))
            if (Protocol.getInstance().getAesEnableStatus() != watchAes)
                Protocol.getInstance().setAesEnableStatus(watchAes)
        }
        startNotifications(g)
    }

    private fun startNotifications(g: BluetoothGatt) {
        pendingCccd.clear()
        pendingCccd.add(NOTIFY_CMD); pendingCccd.add(NOTIFY_HEALTH)
        enableNextNotify(g)
    }

    private fun enableNextNotify(g: BluetoothGatt) {
        val uuid: UUID? = pendingCccd.pollFirst()
        if (uuid == null) { onLinkReady(); return }
        val ch = g.getService(SERVICE)?.getCharacteristic(uuid)
        if (ch == null) { enableNextNotify(g); return }
        g.setCharacteristicNotification(ch, true)
        val d = ch.getDescriptor(CCCD)
        if (d == null) { enableNextNotify(g); return }
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        } else {
            @Suppress("DEPRECATION") run { d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; g.writeDescriptor(d) }
        }
    }

    private fun onLinkReady() {
        attempt = 0
        lastRx = SystemClock.elapsedRealtime()
        setState(State.READY, "Connesso")
        sendBindAuth()   // first thing, as Realme Link does: the watch drops unauthenticated links after 30 s
        syncTime()
        getBasicInfo()
        getBattery()
        getFuncTable()   // the native lib needs it to know the watch supports V3 sync; sync starts on reply
        h.postDelayed(watchdog, WATCHDOG_MS)
    }

    // Detects "connected but dead" links, the main cause of silent drops.
    private val WATCHDOG_MS = 5 * 60_000L
    private val HEALTH_SYNC_MS = 60 * 60_000L   // re-sync health data every hour
    private var lastHealthSync = 0L
    private val watchdog = object : Runnable {
        override fun run() {
            if (state != State.READY) return
            val silentFor = SystemClock.elapsedRealtime() - lastRx
            if (silentFor > WATCHDOG_MS + 60_000) {
                log("watchdog: no data for ${silentFor / 1000}s, reconnecting")
                scheduleReconnect(); return
            }
            getBattery()
            if (SystemClock.elapsedRealtime() - lastHealthSync > HEALTH_SYNC_MS) startHealthSync()
            h.postDelayed(this, WATCHDOG_MS)
        }
    }

    // ------------------------------------------------------------------ TX / RX

    private fun onRx(v: ByteArray) {
        lastRx = SystemClock.elapsedRealtime()
        Log.d(TAG, "RX ${v.joinToString("") { "%02x".format(it) }}")
        if (!nativeReady) return
        // The IDO stack expects at least 20-byte frames (zero padded), like the original app.
        val frame = if (v.size >= 20) v else v.copyOf(20)
        Protocol.getInstance().ReceiveDatafromBle(frame)
    }

    /** Called by the native stack (on our thread) with a framed packet to send. */
    override fun writeToBle(data: ByteArray): Int {
        Log.d(TAG, "TX ${data.joinToString("") { "%02x".format(it) }}")
        txQueue.add(data.copyOf())
        if (Looper.myLooper() == h.looper) pump() else h.post { pump() }
        return 0
    }

    private fun pump() {
        if (writing) return
        val g = gatt ?: return
        val data = txQueue.poll() ?: return
        val svc = g.getService(SERVICE) ?: return
        // Health/sync frames (first byte 0x08/0x09) use the dedicated channel.
        val uuid = if (data[0].toInt() == 8 || data[0].toInt() == 9) WRITE_HEALTH else WRITE_CMD
        val ch = svc.getCharacteristic(uuid) ?: svc.getCharacteristic(WRITE_CMD) ?: return
        writing = true
        val ok = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(ch, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION") run {
                ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                ch.value = data; g.writeCharacteristic(ch)
            }
        }
        if (!ok) { writing = false; txQueue.add(data); h.postDelayed({ pump() }, 50) }
    }

    override fun onJson(json: ByteArray, type: Int, err: Int) {
        val s = String(json, Charsets.UTF_8).trimEnd('\u0000')
        if (type in 7001..7020) {
            val day = HealthStore.save(this, type, s)
            log("salute $type -> ${day ?: "vuoto"}")
            return
        }
        log("json type=$type err=$err $s")
        try {
            val o = JSONObject(s)
            if (o.has("level")) Bridge.emit(mapOf("event" to "battery", "level" to o.optInt("level"), "raw" to s))
            else Bridge.emit(mapOf("event" to "json", "type" to type, "raw" to s))
        } catch (_: Throwable) {
            Bridge.emit(mapOf("event" to "json", "type" to type, "raw" to s))
        }
    }

    override fun onSysEvt(evt: Int, type: Int, a: Int, b: Int) {
        log("sysEvt evt=$evt type=$type a=$a b=$b")
        // The native lib asks the app to (re)send the bind auth code after every connect;
        // without it the watch drops the link after 30 s (as Realme Link's SoBaseRequest 202).
        if (evt == 9728 && type == 202) h.post { sendBindAuth() }
        if (evt == 8960 && type == GET_FUNC_TABLE) h.postDelayed({ startHealthSync() }, 500)
        if (evt == 8960 && type == 18) {
            log("sync salute finita: " + if (a == 0) "OK" else "errore $a")
            lastHealthSync = SystemClock.elapsedRealtime()
            Bridge.emit(mapOf("event" to "healthSynced", "ok" to (a == 0)))
        }
        if (evt == 8960 && type == 19) Bridge.emit(mapOf("event" to "healthProgress", "pct" to b))
        Bridge.emit(mapOf("event" to "sys", "evt" to evt, "type" to type, "a" to a, "b" to b))
    }

    override fun onLog(msg: String) { Log.v(TAG, "so: $msg") }

    // ------------------------------------------------------------------ commands (all thread-safe)

    private fun ready() = nativeReady && state == State.READY
    private fun run(f: () -> Unit) = h.post { if (ready()) f() }

    fun getBasicInfo() = run { Protocol.getInstance().SysEvtSet(EVT_GET, GET_BASIC_INFO, 0, 0) }
    fun getFuncTable() = run { Protocol.getInstance().SysEvtSet(EVT_GET, GET_FUNC_TABLE, 0, 0) }
    fun getBattery() = run { Protocol.getInstance().WriteJsonData("{}".toByteArray(), GET_BATTERY) }

    fun syncTime() = run {
        val c = Calendar.getInstance()
        var tz = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 3_600_000
        if (tz < 0) tz = Math.abs(tz - 12)          // same encoding as Realme Link
        val week = if (c.get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY) 6 else c.get(Calendar.DAY_OF_WEEK) - 2
        val j = JSONObject()
            .put("year", c.get(Calendar.YEAR)).put("monuth", c.get(Calendar.MONTH) + 1)
            .put("day", c.get(Calendar.DAY_OF_MONTH)).put("hour", c.get(Calendar.HOUR_OF_DAY))
            .put("minute", c.get(Calendar.MINUTE)).put("second", c.get(Calendar.SECOND))
            .put("week", week).put("time_zone", tz)
        Protocol.getInstance().WriteJsonData(j.toString().toByteArray(), SET_TIME)
    }

    fun notifyMessage(type: Int, title: String, content: String) = run {
        ProtocolSetCmd.getInstance().ProtocolSetNoticeEvt(
            type, title.take(32).toByteArray(), ByteArray(0), content.take(250).toByteArray())
    }

    fun notifyCall(name: String, number: String) = run {
        ProtocolSetCmd.getInstance().ProtocolSetCallEvt(name.toByteArray(), number.toByteArray())
    }

    fun stopCall() = run { ProtocolSetCmd.getInstance().ProtocolStopCallEvt() }

    /** V3 health sync, as Realme Link (SysEvtSet 9216/5002). The legacy StartSyncHealthData fails (err 13). */
    fun startHealthSync() = run {
        log("sync salute V3…")
        Protocol.getInstance().SysEvtSet(9216, 5002, 0, 0)
    }

    /**
     * Encrypted bind auth (command 04 05), as Realme Link sends right after connecting.
     * Without it the watch drops the link after 30 s. The 12-byte code was created at pairing
     * and taken from Realme Link's own traffic (HCI log). Frames are XOR 0x57 when AES is on.
     */
    private fun sendBindAuth() {
        val code = Prefs.authCode(this)
        if (code.isEmpty()) { log("auth code mancante (watch.authCode in android/local.properties)"); return }
        val plain = byteArrayOf(0x04, 0x05, code.size.toByte(), 0x00) + ByteArray(code.size) { code[it].toByte() }
        val aes = nativeReady && Protocol.getInstance().getAesEnableStatus()
        log("bind auth -> ${plain.joinToString("") { "%02x".format(it) }}")
        writeToBle(if (aes) ByteArray(plain.size) { (plain[it].toInt() xor 0x57).toByte() } else plain)
    }

    fun currentState() = state.name

    // ------------------------------------------------------------------ system events

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> when (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                    BluetoothAdapter.STATE_OFF -> h.post { closeGatt(); setState(State.WAITING, "Bluetooth spento") }
                    BluetoothAdapter.STATE_ON -> h.post { attempt = 0; if (mac != null) connect(direct = true) }
                }
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val d: BluetoothDevice? = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    if (d?.address == mac) log("bond state -> ${i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)}")
                }
            }
        }
    }

    // ------------------------------------------------------------------ UI plumbing

    private fun setState(s: State, text: String) {
        state = s
        log("state=$s $text")
        Bridge.emit(mapOf("event" to "state", "state" to s.name, "text" to text))
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotif(text))
    }

    private fun log(m: String) {
        Log.d(TAG, m)
        Bridge.emit(mapOf("event" to "log", "msg" to m))
    }

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL, "Connessione orologio", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun buildNotif(text: String): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("realme Watch S2")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true).setContentIntent(pi).build()
    }

    private fun startForegroundCompat(text: String) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, buildNotif(text), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else startForeground(NOTIF_ID, buildNotif(text))
    }
}
