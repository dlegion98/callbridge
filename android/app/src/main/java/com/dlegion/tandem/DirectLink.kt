package com.dlegion.tandem

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Direct mode: the Fold talks to the iPhone itself over Bluetooth Low Energy, the way a
 * smartwatch does, using Apple's ANCS. No server and no Wi-Fi needed, so it works when
 * both phones are with you.
 *
 * The Fold advertises asking for ANCS; you pair it once from the iPhone's Bluetooth settings.
 * From then on the iPhone connects whenever it's in range and the Fold reads its notifications,
 * including incoming calls (with Answer/Decline) and texts.
 */
@SuppressLint("MissingPermission") // checked in hasPermissions() before anything runs
class DirectLink(private val ctx: Context) {
    enum class Status { OFF, NEEDS_PERMISSION, BLUETOOTH_OFF, WAITING, CONNECTING, CONNECTED }

    private val tag = "DirectLink"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CrashReporter.handler)
    private val manager = ctx.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? get() = manager?.adapter

    private val _status = MutableStateFlow(Status.OFF)
    val status: StateFlow<Status> = _status
    private val _phone = MutableStateFlow<String?>(null)
    /** Name of the connected iPhone. */
    val phone: StateFlow<String?> = _phone
    private val _notifications = MutableStateFlow<List<IosNotification>>(emptyList())
    val notifications: StateFlow<List<IosNotification>> = _notifications
    private val _battery = MutableStateFlow<Int?>(null)
    /** iPhone battery %, from the standard Bluetooth Battery Service. */
    val battery: StateFlow<Int?> = _battery
    private val _nowPlaying = MutableStateFlow<NowPlaying?>(null)
    /** What's playing on the iPhone, from Apple Media Service. Null if nothing or not supported. */
    val nowPlaying: StateFlow<NowPlaying?> = _nowPlaying
    private var media = Ams.State()

    @Volatile var listener: BridgeClient.Listener? = null
    val connected get() = _status.value == Status.CONNECTED

    private var running = false
    private var server: BluetoothGattServer? = null
    /** GATT links to LE devices that connected to us. Only the iPhone (the one with ANCS) becomes `gatt`;
     *  others, like a Galaxy Watch, stay idle here. */
    private val candidates = ConcurrentHashMap<String, BluetoothGatt>()
    @Volatile private var gatt: BluetoothGatt? = null
    private var advertising = false
    private var session: Job? = null

    private val items = ConcurrentHashMap<Long, IosNotification>()
    private val flags = ConcurrentHashMap<Long, Ancs.Source>()
    private val appNames = ConcurrentHashMap<String, String>()
    private val fetch = Channel<Long>(Channel.UNLIMITED)
    private var assembler = Ancs.Assembler()
    private val waitingNotif = ConcurrentHashMap<Long, CompletableDeferred<Map<Int, String>>>()
    private val waitingApp = ConcurrentHashMap<String, CompletableDeferred<String>>()

    // One GATT operation at a time; callbacks complete `pending`.
    private val gattLock = Mutex()
    @Volatile private var pending: CompletableDeferred<Int>? = null

    init {
        ctx.getSharedPreferences("ios-apps", Context.MODE_PRIVATE).all.forEach { (k, v) -> (v as? String)?.let { appNames[k] = it } }
    }

    // ---------------------------------------------------------------- lifecycle
    fun hasPermissions(): Boolean = Build.VERSION.SDK_INT < 31 || listOf(
        Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE,
    ).all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }

    @Synchronized
    fun start() {
        if (running) return
        if (Build.VERSION.SDK_INT < 31) {
            Log.w(tag, "direct mode needs Android 12+")
            return
        }
        if (!hasPermissions()) {
            _status.value = Status.NEEDS_PERMISSION
            return
        }
        running = true
        ContextCompat.registerReceiver(
            ctx, btReceiver,
            IntentFilter().apply {
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        scope.launch { fetchWorker() }
        bringUp()
    }

    @Synchronized
    fun stop() {
        if (!running) {
            _status.value = Status.OFF
            return
        }
        running = false
        try { ctx.unregisterReceiver(btReceiver) } catch (_: Exception) {}
        tearDown()
        _status.value = Status.OFF
    }

    /** Battery mode changed: restart advertising with the new power level (no effect while connected). */
    fun applyPower() {
        if (!running || !advertising) return
        stopAdvertising()
        advertise()
    }

    /** Call after permissions are granted or the setting changes. */
    fun restart() {
        stop()
        if (Prefs.directMode(ctx)) start()
    }

    private fun bringUp() {
        val a = adapter
        if (a == null || !a.isEnabled) {
            _status.value = Status.BLUETOOTH_OFF
            return
        }
        if (server == null) server = manager.openGattServer(ctx, serverCallback)
        // Already connected (e.g. the app restarted): look at those links straight away.
        manager.getConnectedDevices(BluetoothProfile.GATT).filter(::isCandidate).forEach(::attach)
        _status.value = Status.WAITING
        advertise()
    }

    private fun tearDown() {
        stopAdvertising()
        session?.cancel()
        session = null
        candidates.values.forEach { try { it.close() } catch (_: Exception) {} }
        candidates.clear()
        gatt = null
        try { server?.close() } catch (_: Exception) {}
        server = null
        clearAll()
    }

    private fun isCandidate(d: BluetoothDevice) = d.type != BluetoothDevice.DEVICE_TYPE_CLASSIC

    private val btReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(c: Context, i: Intent): Unit = CrashReporter.guard {
            when (i.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val st = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
                    if (st == BluetoothAdapter.STATE_ON) { tearDown(); bringUp() }
                    if (st == BluetoothAdapter.STATE_OFF) { tearDown(); _status.value = Status.BLUETOOTH_OFF }
                }
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val d = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    else i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                    val st = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
                    val g = d?.let { candidates[it.address] }
                    if (g != null && st == BluetoothDevice.BOND_BONDED) {
                        Log.i(tag, "bonded with ${d.address}; looking for notifications again")
                        g.discoverServices()
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- advertising
    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?): Unit = CrashReporter.guard {
            advertising = true
            Log.i(tag, "advertising for iPhone notifications")
        }

        override fun onStartFailure(errorCode: Int): Unit = CrashReporter.guard {
            advertising = errorCode == ADVERTISE_FAILED_ALREADY_STARTED
            Log.w(tag, "advertising failed: $errorCode")
        }
    }

    private fun advertise() {
        if (advertising || Build.VERSION.SDK_INT < 31) return
        val adv = adapter?.bluetoothLeAdvertiser ?: return
        val settings = AdvertiseSettings.Builder()
            // Low-power advertising: the iPhone reconnects within a few seconds anyway, at a fraction of the cost.
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
            .setTxPowerLevel(if (Power.saving.value) AdvertiseSettings.ADVERTISE_TX_POWER_LOW else AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        // Flags (3) + 128-bit solicitation (18) fit the 31 bytes; the name goes in the scan response.
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceSolicitationUuid(ParcelUuid(Ancs.SERVICE))
            .build()
        val scanResponse = AdvertiseData.Builder().setIncludeDeviceName(true).build()
        try {
            adv.startAdvertising(settings, data, scanResponse, advertiseCallback)
        } catch (e: Exception) {
            Log.w(tag, "startAdvertising: $e")
        }
    }

    private fun stopAdvertising() {
        if (!advertising) return
        advertising = false
        try { adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback) } catch (_: Exception) {}
    }

    // ---------------------------------------------------------------- connections
    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(d: BluetoothDevice, status: Int, newState: Int): Unit = CrashReporter.guard {
            Log.i(tag, "iPhone link ${d.address}: state $newState")
            if (newState == BluetoothProfile.STATE_CONNECTED && isCandidate(d)) {
                attach(d)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                drop(d.address)
            }
        }
    }

    /** Opens our own GATT client on a device that connected, to see whether it's the iPhone. */
    @Synchronized
    private fun attach(d: BluetoothDevice) {
        if (!running || candidates.containsKey(d.address)) return
        d.connectGatt(ctx, false, clientCallback, BluetoothDevice.TRANSPORT_LE)?.let { candidates[d.address] = it }
    }

    @Synchronized
    private fun drop(address: String) {
        val g = candidates.remove(address) ?: return
        try { g.close() } catch (_: Exception) {}
        if (g != gatt) return
        Log.i(tag, "iPhone disconnected")
        session?.cancel()
        session = null
        gatt = null
        _phone.value = null
        _status.value = if (running) Status.WAITING else Status.OFF
        clearAll()
        if (running) advertise()
    }

    @Synchronized
    private fun activate(g: BluetoothGatt) {
        if (gatt != null || session != null) return
        gatt = g
        _status.value = Status.CONNECTING
        stopAdvertising()
        session = scope.launch { subscribe(g) }
    }

    private fun clearAll() {
        _battery.value = null
        _nowPlaying.value = null
        media = Ams.State()
        items.clear()
        flags.clear()
        _notifications.value = emptyList()
        listener?.onNotificationsReset(emptyList())
        pending?.cancel()
        waitingNotif.values.forEach { it.cancel() }
        waitingNotif.clear()
        waitingApp.values.forEach { it.cancel() }
        waitingApp.clear()
    }

    private val clientCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int): Unit = CrashReporter.guard {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                g.requestMtu(185)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                drop(g.device.address)
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int): Unit = CrashReporter.guard {
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int): Unit = CrashReporter.guard {
            if (g.getService(Ancs.SERVICE) != null) {
                activate(g)
            } else if (g.device.bondState == BluetoothDevice.BOND_NONE && g.getService(APPLE_CONTINUITY) != null) {
                // iOS only shows ANCS to a bonded device you've allowed notifications for.
                Log.i(tag, "iPhone found but not paired yet; pairing")
                g.device.createBond()
            }
        }

        override fun onServiceChanged(g: BluetoothGatt): Unit = CrashReporter.guard {
            g.discoverServices()
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int): Unit = CrashReporter.guard {
            pending?.complete(status)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int): Unit = CrashReporter.guard {
            pending?.complete(status)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray): Unit = CrashReporter.guard {
            onPacket(c.uuid, value)
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int): Unit = CrashReporter.guard {
            if (status == BluetoothGatt.GATT_SUCCESS) onPacket(c.uuid, value)
            pending?.complete(status)
        }

        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int): Unit = CrashReporter.guard {
            if (Build.VERSION.SDK_INT < 33) {
                if (status == BluetoothGatt.GATT_SUCCESS) c.value?.let { onPacket(c.uuid, it) }
                pending?.complete(status)
            }
        }

        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic): Unit = CrashReporter.guard {
            if (Build.VERSION.SDK_INT < 33) onPacket(c.uuid, c.value ?: return)
        }
    }

    // ---------------------------------------------------------------- GATT operations
    private suspend fun op(block: () -> Boolean): Int = gattLock.withLock {
        val d = CompletableDeferred<Int>()
        pending = d
        if (!block()) return@withLock -1
        try { withTimeout(6000) { d.await() } } catch (e: Exception) { -2 }
    }

    @Suppress("DEPRECATION")
    private suspend fun enableNotify(g: BluetoothGatt, c: BluetoothGattCharacteristic): Int {
        g.setCharacteristicNotification(c, true)
        val cccd = c.getDescriptor(Ancs.CCCD) ?: return -3
        return op {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothGatt.GATT_SUCCESS
            } else {
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                g.writeDescriptor(cccd)
            }
        }
    }

    private suspend fun writeControl(bytes: ByteArray): Int = write(Ancs.SERVICE, Ancs.CONTROL_POINT, bytes)

    @Suppress("DEPRECATION")
    private suspend fun write(service: UUID, char: UUID, bytes: ByteArray): Int {
        val g = gatt ?: return -1
        val c = g.getService(service)?.getCharacteristic(char) ?: return -1
        return op {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothGatt.GATT_SUCCESS
            } else {
                c.value = bytes
                g.writeCharacteristic(c)
            }
        }
    }

    private suspend fun subscribe(g: BluetoothGatt) {
        val svc = g.getService(Ancs.SERVICE) ?: return
        val data = svc.getCharacteristic(Ancs.DATA_SOURCE)
        val source = svc.getCharacteristic(Ancs.NOTIFICATION_SOURCE)
        if (data == null || source == null) return
        assembler = Ancs.Assembler()
        // Data Source first, so no attribute reply is missed. A security error here makes Android bond and we retry.
        for (attempt in 1..5) {
            val a = enableNotify(g, data)
            val b = if (a == 0) enableNotify(g, source) else a
            if (a == 0 && b == 0) {
                _status.value = Status.CONNECTED
                _phone.value = (try { g.device.name } catch (_: Exception) { null }) ?: "iPhone"
                Log.i(tag, "iPhone notifications connected")
                listener?.onNotificationsReset(emptyList())
                extras(g)
                // Notifications are small and infrequent: a slow connection interval saves a lot of radio time.
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER)
                return
            }
            Log.i(tag, "subscribe attempt $attempt failed ($a/$b); waiting for pairing")
            delay(3000)
        }
        Log.w(tag, "could not subscribe to iPhone notifications")
        synchronized(this) {
            session = null
            gatt = null
        }
    }

    /** Battery level and music controls, when the iPhone offers them. Best effort. */
    @Suppress("DEPRECATION")
    private suspend fun extras(g: BluetoothGatt) {
        g.getService(BATTERY_SERVICE)?.getCharacteristic(BATTERY_LEVEL)?.let { c ->
            enableNotify(g, c)
            op { g.readCharacteristic(c) }
        }
        val ams = g.getService(Ams.SERVICE) ?: return
        ams.getCharacteristic(Ams.REMOTE_COMMAND)?.let { enableNotify(g, it) }
        val eu = ams.getCharacteristic(Ams.ENTITY_UPDATE) ?: return
        if (enableNotify(g, eu) != 0) return
        write(Ams.SERVICE, Ams.ENTITY_UPDATE, Ams.subscribePlayer())
        write(Ams.SERVICE, Ams.ENTITY_UPDATE, Ams.subscribeTrack())
        Log.i(tag, "iPhone media controls connected")
    }

    // ---------------------------------------------------------------- packets
    private fun onPacket(uuid: UUID, value: ByteArray): Unit = CrashReporter.guard {
        when (uuid) {
            BATTERY_LEVEL -> if (value.isNotEmpty()) _battery.value = value[0].toInt() and 0xff
            Ams.ENTITY_UPDATE -> {
                media = Ams.apply(media, value)
                _nowPlaying.value = media.toNowPlaying()
            }
            Ams.REMOTE_COMMAND -> media = media.copy(commands = value.map { it.toInt() and 0xff }.toSet())
            Ancs.NOTIFICATION_SOURCE -> Ancs.parseSource(value)?.let(::onSource)
            Ancs.DATA_SOURCE -> assembler.feed(value).forEach { r ->
                when (r) {
                    is Ancs.Reply.Notification -> waitingNotif.remove(r.uid)?.complete(r.attrs)
                    is Ancs.Reply.App -> waitingApp.remove(r.app)?.complete(r.name)
                }
            }
        }
    }

    private fun onSource(s: Ancs.Source) {
        if (s.event == 2) {
            flags.remove(s.uid)
            if (items.remove(s.uid) != null) {
                publish()
                listener?.onNotificationRemoved(s.uid)
            }
            return
        }
        flags[s.uid] = s
        fetch.trySend(s.uid)
    }

    private suspend fun fetchWorker() {
        for (uid in fetch) {
            val s = flags[uid] ?: continue
            if (gatt == null) continue
            val d = CompletableDeferred<Map<Int, String>>()
            waitingNotif[uid] = d
            val attrs = try {
                if (writeControl(Ancs.getNotificationAttributes(uid)) != 0) throw IllegalStateException("write failed")
                withTimeout(5000) { d.await() }
            } catch (e: Exception) {
                waitingNotif.remove(uid)
                assembler = Ancs.Assembler()
                continue
            }
            val app = attrs[Ancs.A_APP].orEmpty()
            val n = IosNotification(
                uid = uid,
                app = app,
                appName = appName(app),
                title = attrs[Ancs.A_TITLE].orEmpty(),
                subtitle = attrs[Ancs.A_SUBTITLE].orEmpty(),
                message = attrs[Ancs.A_MESSAGE].orEmpty(),
                time = Ancs.parseDate(attrs[Ancs.A_DATE].orEmpty()) ?: System.currentTimeMillis(),
                category = s.category,
                silent = s.silent,
                preexisting = s.preexisting,
                positive = if (s.positive) attrs[Ancs.A_POS].orEmpty().ifBlank { "Accept" } else "",
                negative = if (s.negative) attrs[Ancs.A_NEG].orEmpty().ifBlank { "Clear" } else "",
                direct = true,
            )
            if (flags.containsKey(uid)) {
                items[uid] = n
                publish()
                listener?.onNotification(n)
            }
        }
    }

    private suspend fun appName(app: String): String {
        if (app.isBlank()) return ""
        appNames[app]?.let { return it }
        val d = CompletableDeferred<String>()
        waitingApp[app] = d
        val name = try {
            if (writeControl(Ancs.getAppAttributes(app)) != 0) throw IllegalStateException()
            withTimeout(4000) { d.await() }
        } catch (_: Exception) {
            waitingApp.remove(app)
            ""
        }
        if (name.isNotBlank()) {
            appNames[app] = name
            ctx.getSharedPreferences("ios-apps", Context.MODE_PRIVATE).edit().putString(app, name).apply()
            return name
        }
        return app.substringAfterLast('.')
    }

    private fun publish() {
        _notifications.value = items.values.sortedByDescending { it.time }
    }

    // ---------------------------------------------------------------- commands
    /** Play/pause, next track etc. on the iPhone. See [Ams] for the command numbers. */
    fun media(command: Int) {
        scope.launch { write(Ams.SERVICE, Ams.REMOTE_COMMAND, byteArrayOf(command.toByte())) }
    }

    /** Taps a notification's button on the iPhone (e.g. Answer/Decline, Clear). */
    fun act(uid: Long, positive: Boolean) {
        scope.launch { writeControl(Ancs.performAction(uid, positive)) }
    }
}

private val BATTERY_SERVICE: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
private val BATTERY_LEVEL: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")

/** What's playing on the iPhone. */
data class NowPlaying(
    val player: String,
    val title: String,
    val artist: String,
    val album: String,
    val playing: Boolean,
    val durationSec: Double,
    val elapsedSec: Double,
    val at: Long, // when elapsedSec was reported
)

/** Apple Media Service: now-playing info and remote control. */
object Ams {
    val SERVICE: UUID = UUID.fromString("89d3502b-0f36-433a-8ef4-c502ad55f8dc")
    val REMOTE_COMMAND: UUID = UUID.fromString("9b3c81d8-57b1-4a8a-b8df-0e56f7ca51c2")
    val ENTITY_UPDATE: UUID = UUID.fromString("2f7cabce-808d-411f-9a0c-bb92ba96c102")

    const val PLAY = 0
    const val PAUSE = 1
    const val TOGGLE = 2
    const val NEXT = 3
    const val PREVIOUS = 4
    const val VOLUME_UP = 5
    const val VOLUME_DOWN = 6

    private const val PLAYER = 0
    private const val TRACK = 2

    fun subscribePlayer() = byteArrayOf(PLAYER.toByte(), 0, 1) // name, playback info
    fun subscribeTrack() = byteArrayOf(TRACK.toByte(), 0, 1, 2, 3) // artist, album, title, duration

    data class State(
        val player: String = "", val title: String = "", val artist: String = "", val album: String = "",
        val playback: String = "", val duration: String = "", val commands: Set<Int> = emptySet(),
    ) {
        fun toNowPlaying(): NowPlaying? {
            if (title.isBlank() && player.isBlank()) return null
            // Playback info is "state,rate,elapsed", state 1 = playing.
            val p = playback.split(',')
            return NowPlaying(
                player = player, title = title, artist = artist, album = album,
                playing = p.getOrNull(0)?.trim() == "1",
                durationSec = duration.toDoubleOrNull() ?: 0.0,
                elapsedSec = p.getOrNull(2)?.toDoubleOrNull() ?: 0.0,
                at = System.currentTimeMillis(),
            )
        }
    }

    /** Entity Update packet: entity, attribute, flags, UTF-8 value. */
    fun apply(s: State, v: ByteArray): State {
        if (v.size < 3) return s
        val entity = v[0].toInt() and 0xff
        val attr = v[1].toInt() and 0xff
        val value = String(v, 3, v.size - 3, Charsets.UTF_8)
        return when (entity) {
            PLAYER -> when (attr) { 0 -> s.copy(player = value); 1 -> s.copy(playback = value); else -> s }
            TRACK -> when (attr) {
                0 -> s.copy(artist = value); 1 -> s.copy(album = value); 2 -> s.copy(title = value); 3 -> s.copy(duration = value)
                else -> s
            }
            else -> s
        }
    }
}

/** Apple's "Continuity" GATT service, which iPhones expose before pairing. Used to spot an unpaired iPhone. */
private val APPLE_CONTINUITY: UUID = UUID.fromString("d0611e78-bbb4-4591-a5f8-487910ae4366")

/** Apple Notification Center Service wire format. */
object Ancs {
    val SERVICE: UUID = UUID.fromString("7905f431-b5ce-4e99-a40f-4b1e122d00d0")
    val NOTIFICATION_SOURCE: UUID = UUID.fromString("9fbf120d-6301-42d9-8c58-25e699a21dbd")
    val CONTROL_POINT: UUID = UUID.fromString("69d1d8f3-45e1-49a8-9821-9bbdfdaad9d9")
    val DATA_SOURCE: UUID = UUID.fromString("22eac6e9-24d6-4bb5-be44-b36ace7c7bfb")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val A_APP = 0
    const val A_TITLE = 1
    const val A_SUBTITLE = 2
    const val A_MESSAGE = 3
    const val A_DATE = 5
    const val A_POS = 6
    const val A_NEG = 7

    /** Attributes we ask for, with max lengths where the attribute takes one. */
    private val REQUESTED = listOf(A_APP to 0, A_TITLE to 128, A_SUBTITLE to 128, A_MESSAGE to 1024, A_DATE to 0, A_POS to 0, A_NEG to 0)

    private val CATEGORIES = listOf(
        "other", "incoming_call", "missed_call", "voicemail", "social", "schedule", "email",
        "news", "health", "business", "location", "entertainment",
    )

    data class Source(
        val event: Int, val uid: Long, val category: String,
        val silent: Boolean, val important: Boolean, val preexisting: Boolean,
        val positive: Boolean, val negative: Boolean,
    )

    sealed class Reply {
        data class Notification(val uid: Long, val attrs: Map<Int, String>) : Reply()
        data class App(val app: String, val name: String) : Reply()
    }

    private fun le(b: ByteArray) = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)

    fun parseSource(v: ByteArray): Source? {
        if (v.size < 8) return null
        val f = v[1].toInt() and 0xff
        val cat = v[2].toInt() and 0xff
        return Source(
            event = v[0].toInt() and 0xff,
            uid = le(v).getInt(4).toLong() and 0xffffffffL,
            category = CATEGORIES.getOrElse(cat) { "other" },
            silent = f and 1 != 0, important = f and 2 != 0, preexisting = f and 4 != 0,
            positive = f and 8 != 0, negative = f and 16 != 0,
        )
    }

    fun getNotificationAttributes(uid: Long): ByteArray {
        val b = ByteBuffer.allocate(5 + REQUESTED.size * 3).order(ByteOrder.LITTLE_ENDIAN)
        b.put(0).putInt(uid.toInt())
        for ((attr, max) in REQUESTED) {
            b.put(attr.toByte())
            if (max > 0) b.putShort(max.toShort())
        }
        return b.array().copyOf(b.position())
    }

    fun getAppAttributes(app: String): ByteArray = byteArrayOf(1) + app.toByteArray() + byteArrayOf(0, 0)

    fun performAction(uid: Long, positive: Boolean): ByteArray =
        ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN).put(2).putInt(uid.toInt()).put(if (positive) 0 else 1).array()

    fun parseDate(s: String): Long? = try {
        SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.US).parse(s)?.time
    } catch (_: Exception) { null }

    /** Data Source replies can be split over several packets; this joins them up. */
    class Assembler {
        private var buf = ByteArray(0)

        fun feed(chunk: ByteArray): List<Reply> {
            buf += chunk
            val out = mutableListOf<Reply>()
            while (buf.isNotEmpty()) {
                val r = tryParse() ?: break
                out += r.first
                buf = buf.copyOfRange(r.second, buf.size)
            }
            return out
        }

        private fun attrs(start: Int, count: Int): Pair<Map<Int, String>, Int>? {
            var p = start
            val m = HashMap<Int, String>()
            repeat(count) {
                if (p + 3 > buf.size) return null
                val id = buf[p].toInt() and 0xff
                val len = (buf[p + 1].toInt() and 0xff) or ((buf[p + 2].toInt() and 0xff) shl 8)
                p += 3
                if (p + len > buf.size) return null
                m[id] = String(buf, p, len, Charsets.UTF_8)
                p += len
            }
            return m to p
        }

        private fun tryParse(): Pair<Reply, Int>? = when (buf[0].toInt()) {
            0 -> {
                if (buf.size < 5) null
                else attrs(5, REQUESTED.size)?.let { (m, end) ->
                    Reply.Notification(le(buf).getInt(1).toLong() and 0xffffffffL, m) to end
                }
            }
            1 -> {
                val nul = (1 until buf.size).firstOrNull { buf[it] == 0.toByte() }
                if (nul == null) null
                else attrs(nul + 1, 1)?.let { (m, end) ->
                    Reply.App(String(buf, 1, nul - 1, Charsets.UTF_8), m[0].orEmpty()) to end
                }
            }
            else -> {
                buf = ByteArray(0)
                null
            }
        }
    }
}
