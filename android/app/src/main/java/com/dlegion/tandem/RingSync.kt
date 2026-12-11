package com.dlegion.tandem

import android.content.Context
import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Percentage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.DateFormat
import java.time.Duration
import java.time.Instant
import java.util.Date
import kotlin.reflect.KClass

/**
 * Ring sync: mirrors RingConn data between this phone's Health Connect and the iPhone's Apple Health,
 * through the home server (see server/tandem/ring.py). Each sync opens its own short [RingLink], so it
 * also works while the main server connection is paused because the iPhone is nearby.
 *
 * Sends only records RingConn wrote here; saves only records the iPhone sent. Its own saved records
 * are tagged with this app as the source, so they're never sent back.
 */
object RingSync {
    private const val TAG = "RingSync"
    private val READ_TYPES = listOf(
        HeartRateRecord::class, RestingHeartRateRecord::class, HeartRateVariabilityRmssdRecord::class,
        OxygenSaturationRecord::class, RespiratoryRateRecord::class, StepsRecord::class,
        ActiveCaloriesBurnedRecord::class, SleepSessionRecord::class,
    )
    // HRV isn't saved: Health Connect only has RMSSD and the iPhone sends SDNN, a different measure.
    private val WRITE_TYPES = READ_TYPES - HeartRateVariabilityRmssdRecord::class

    val PERMISSIONS: Set<String> =
        READ_TYPES.map { HealthPermission.getReadPermission(it) }.toSet() +
            WRITE_TYPES.map { HealthPermission.getWritePermission(it) } +
            HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND

    private val RING = Device(type = Device.TYPE_RING)
    private const val CHUNK = 300   // records per message, well under the server's frame limit

    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status
    private val trigger = Channel<Unit>(Channel.CONFLATED)

    fun available(ctx: Context) = HealthConnectClient.getSdkStatus(ctx) == HealthConnectClient.SDK_AVAILABLE

    suspend fun hasPermissions(ctx: Context): Boolean = available(ctx) &&
        HealthConnectClient.getOrCreate(ctx).permissionController.getGrantedPermissions()
            .containsAll(PERMISSIONS - HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND)

    fun syncNow() { trigger.trySend(Unit) }

    /** Runs for the life of BridgeService: syncs on start, every 15 minutes (hourly in battery saver), and on request. */
    suspend fun loop(ctx: Context) {
        val prefs = ctx.getSharedPreferences("ring", Context.MODE_PRIVATE)
        _status.value = prefs.getString("status", "")!!
        while (true) {
            if (Pairing.load(ctx) != null && available(ctx) && hasPermissions(ctx)) {
                val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())
                val result = try {
                    withContext(Dispatchers.Default) { RingLink.use(ctx) { Worker(ctx, it).run() } }
                } catch (e: Exception) {
                    Log.w(TAG, "sync failed", e)
                    e.message ?: e.javaClass.simpleName
                }
                _status.value = "$time — $result"
                prefs.edit().putString("status", _status.value).apply()
            }
            val minutes = if (Power.saving.value) 60L else 15L
            withTimeoutOrNull(Duration.ofMinutes(minutes).toMillis()) { trigger.receive() }
        }
    }

    private class Worker(private val ctx: Context, private val link: RingLink) {
        private val hc = HealthConnectClient.getOrCreate(ctx)
        private val prefs = ctx.getSharedPreferences("ring", Context.MODE_PRIVATE)
        private var cursor: Long
            get() = prefs.getLong("cursor", 0)
            set(v) { prefs.edit().putLong("cursor", v).apply() }
        private var ringPkg: String
            get() = prefs.getString("pkg", "")!!
            set(v) { prefs.edit().putString("pkg", v).apply() }

        suspend fun run(): String {
            val granted = hc.permissionController.getGrantedPermissions()
            if (ringPkg.isBlank()) ringPkg = findRingConn(granted).orEmpty()
            val sent = if (ringPkg.isNotBlank()) export(granted) else 0
            val got = import(granted)
            return "sent $sent, received $got" + if (ringPkg.isBlank()) " (ring isn't paired to this phone)" else ""
        }

        /** RingConn's package, found from whoever wrote heart rate or sleep in the last month. */
        private suspend fun findRingConn(granted: Set<String>): String? {
            val from = Instant.now().minus(Duration.ofDays(30))
            val pkgs = mutableSetOf<String>()
            if (HealthPermission.getReadPermission(HeartRateRecord::class) in granted)
                readAll(HeartRateRecord::class, from, emptySet()).mapTo(pkgs) { it.metadata.dataOrigin.packageName }
            if (HealthPermission.getReadPermission(SleepSessionRecord::class) in granted)
                readAll(SleepSessionRecord::class, from, emptySet()).mapTo(pkgs) { it.metadata.dataOrigin.packageName }
            return pkgs.firstOrNull { "ringconn" in it.lowercase() }
        }

        // ---------- send: RingConn records on this phone -> server ----------
        private suspend fun export(granted: Set<String>): Int {
            // A rolling window; the server ignores records that haven't changed.
            val firstRun = !prefs.getBoolean("exported", false)
            val from = Instant.now().minus(Duration.ofDays(if (firstRun) 30 else 3))
            val origin = setOf(DataOrigin(ringPkg))
            val out = mutableListOf<JSONObject>()
            suspend fun <T : Record> each(t: KClass<T>, f: (T) -> Unit) {
                if (HealthPermission.getReadPermission(t) in granted) readAll(t, from, origin).forEach(f)
            }

            each(HeartRateRecord::class) { r ->
                r.samples.forEachIndexed { i, s -> out += point("${r.metadata.id}:$i", "heart_rate", s.time, s.beatsPerMinute.toDouble()) }
            }
            each(RestingHeartRateRecord::class) { out += point(it.metadata.id, "resting_heart_rate", it.time, it.beatsPerMinute.toDouble()) }
            each(HeartRateVariabilityRmssdRecord::class) { out += point(it.metadata.id, "hrv_rmssd", it.time, it.heartRateVariabilityMillis) }
            each(OxygenSaturationRecord::class) { out += point(it.metadata.id, "spo2", it.time, it.percentage.value) }
            each(RespiratoryRateRecord::class) { out += point(it.metadata.id, "respiratory_rate", it.time, it.rate) }
            each(StepsRecord::class) { out += span(it.metadata.id, "steps", it.startTime, it.endTime, it.count.toDouble()) }
            each(ActiveCaloriesBurnedRecord::class) { out += span(it.metadata.id, "active_energy", it.startTime, it.endTime, it.energy.inKilocalories) }
            each(SleepSessionRecord::class) { s ->
                val stages = s.stages.ifEmpty {
                    listOf(SleepSessionRecord.Stage(startTime = s.startTime, endTime = s.endTime, stage = SleepSessionRecord.STAGE_TYPE_SLEEPING))
                }
                stages.forEachIndexed { i, st ->
                    out += JSONObject().put("uid", "${s.metadata.id}:$i").put("type", "sleep_stage")
                        .put("start_ms", st.startTime.toEpochMilli()).put("end_ms", st.endTime.toEpochMilli())
                        .put("stage", hcToStage(st.stage)).put("session", s.metadata.id)
                }
            }
            for (chunk in out.chunked(CHUNK)) {
                link.request(JSONObject().put("type", "ring_push").put("records", JSONArray(chunk)))
            }
            prefs.edit().putBoolean("exported", true).apply()
            return out.size
        }

        private fun point(uid: String, type: String, t: Instant, v: Double) = span(uid, type, t, t, v)
        private fun span(uid: String, type: String, s: Instant, e: Instant, v: Double) = JSONObject()
            .put("uid", uid).put("type", type).put("start_ms", s.toEpochMilli()).put("end_ms", e.toEpochMilli()).put("value", v)

        // ---------- receive: the iPhone's RingConn records -> Health Connect ----------
        private suspend fun import(granted: Set<String>): Int {
            var count = 0
            do {
                val page = link.request(JSONObject().put("type", "ring_pull").put("since", cursor))
                val arr = page.getJSONArray("records")
                write(List(arr.length()) { arr.getJSONObject(it) }, granted)
                count += arr.length()
                cursor = page.getLong("cursor")       // committed per page, so a dropped connection resumes
            } while (page.optBoolean("more"))
            return count
        }

        private suspend fun write(recs: List<JSONObject>, granted: Set<String>) {
            val version = System.currentTimeMillis()
            fun meta(uid: String) = Metadata.autoRecorded(device = RING, clientRecordId = "ring:$uid", clientRecordVersion = version)
            fun inst(ms: Long) = Instant.ofEpochMilli(ms)

            val out = mutableListOf<Record>()
            val sleepTouched = mutableSetOf<String>()
            for (r in recs) {
                val uid = r.getString("uid")
                val start = r.getLong("start_ms")
                val end = r.getLong("end_ms")
                val v = if (r.has("value") && !r.isNull("value")) r.getDouble("value") else null
                when (r.getString("type")) {
                    "heart_rate" -> if (v != null) {
                        out += HeartRateRecord(
                            startTime = inst(start), startZoneOffset = null, endTime = inst(start).plusSeconds(1), endZoneOffset = null,
                            samples = listOf(HeartRateRecord.Sample(time = inst(start), beatsPerMinute = v.toLong())), metadata = meta(uid))
                    }
                    "resting_heart_rate" -> if (v != null) {
                        out += RestingHeartRateRecord(time = inst(start), zoneOffset = null, beatsPerMinute = v.toLong(), metadata = meta(uid))
                    }
                    "spo2" -> if (v != null) {
                        out += OxygenSaturationRecord(time = inst(start), zoneOffset = null, percentage = Percentage(v), metadata = meta(uid))
                    }
                    "respiratory_rate" -> if (v != null) {
                        out += RespiratoryRateRecord(time = inst(start), zoneOffset = null, rate = v, metadata = meta(uid))
                    }
                    "steps" -> if (v != null && v >= 1 && end > start) {
                        out += StepsRecord(startTime = inst(start), startZoneOffset = null, endTime = inst(end), endZoneOffset = null,
                            count = v.toLong(), metadata = meta(uid))
                    }
                    "active_energy" -> if (v != null && end > start) {
                        out += ActiveCaloriesBurnedRecord(startTime = inst(start), startZoneOffset = null, endTime = inst(end),
                            endZoneOffset = null, energy = Energy.kilocalories(v), metadata = meta(uid))
                    }
                    "sleep_stage" -> r.optString("session").takeIf { it.isNotEmpty() }?.let { s ->
                        sleepCache.put(s, r); sleepTouched += s
                    }
                    // hrv_sdnn has no Health Connect equivalent; skipped on purpose.
                }
            }
            // A night is one Health Connect session holding all its stages, rebuilt from every stage seen.
            for (session in sleepTouched) {
                val stages = sleepCache.stages(session).sortedBy { it.getLong("start_ms") }
                if (stages.isEmpty()) continue
                var lastEnd = Long.MIN_VALUE
                val hcStages = stages.mapNotNull { s ->
                    val st = maxOf(s.getLong("start_ms"), lastEnd)   // clip overlaps
                    val en = s.getLong("end_ms")
                    if (en <= st) return@mapNotNull null
                    lastEnd = en
                    SleepSessionRecord.Stage(startTime = inst(st), endTime = inst(en), stage = stageToHc(s.getString("stage")))
                }
                out += SleepSessionRecord(
                    startTime = inst(stages.first().getLong("start_ms")), startZoneOffset = null,
                    endTime = inst(stages.maxOf { it.getLong("end_ms") }), endZoneOffset = null,
                    metadata = meta("sleep:$session"), title = "RingConn (from iPhone)", stages = hcStages)
            }
            sleepCache.save()
            out.filter { HealthPermission.getWritePermission(it::class) in granted }
                .chunked(200).forEach { hc.insertRecords(it) }   // same clientRecordId = replaced, not duplicated
        }

        private suspend fun <T : Record> readAll(t: KClass<T>, from: Instant, origins: Set<DataOrigin>): List<T> {
            val out = mutableListOf<T>()
            var token: String? = null
            do {
                val resp = hc.readRecords(ReadRecordsRequest(recordType = t, timeRangeFilter = TimeRangeFilter.after(from),
                    dataOriginFilter = origins, pageToken = token))
                out += resp.records
                token = resp.pageToken
            } while (token != null)
            return out
        }

        private val sleepCache by lazy { SleepCache(File(ctx.filesDir, "ring_sleep.json")) }
    }

    private fun hcToStage(s: Int) = when (s) {
        SleepSessionRecord.STAGE_TYPE_LIGHT -> "light"
        SleepSessionRecord.STAGE_TYPE_DEEP -> "deep"
        SleepSessionRecord.STAGE_TYPE_REM -> "rem"
        SleepSessionRecord.STAGE_TYPE_AWAKE, SleepSessionRecord.STAGE_TYPE_OUT_OF_BED -> "awake"
        SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED -> "in_bed"
        else -> "asleep"
    }

    private fun stageToHc(s: String) = when (s) {
        "light" -> SleepSessionRecord.STAGE_TYPE_LIGHT
        "deep" -> SleepSessionRecord.STAGE_TYPE_DEEP
        "rem" -> SleepSessionRecord.STAGE_TYPE_REM
        "awake" -> SleepSessionRecord.STAGE_TYPE_AWAKE
        "in_bed" -> SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED
        else -> SleepSessionRecord.STAGE_TYPE_SLEEPING
    }

    /** Stages per night, so a pull carrying only new stages still rebuilds the whole session. */
    private class SleepCache(private val file: File) {
        private val data: MutableMap<String, MutableMap<String, JSONObject>> = mutableMapOf()

        init {
            runCatching {
                val root = JSONObject(file.readText())
                for (session in root.keys()) {
                    val arr = root.getJSONArray(session)
                    data[session] = (0 until arr.length()).associate { arr.getJSONObject(it).let { r -> r.getString("uid") to r } }.toMutableMap()
                }
            }
        }

        fun put(session: String, r: JSONObject) { data.getOrPut(session) { mutableMapOf() }[r.getString("uid")] = r }
        fun stages(session: String): List<JSONObject> = data[session]?.values?.toList().orEmpty()

        fun save() {
            val cutoff = System.currentTimeMillis() - Duration.ofDays(21).toMillis()
            data.entries.removeAll { (_, v) -> v.values.maxOf { it.getLong("end_ms") } < cutoff }
            val root = JSONObject()
            data.forEach { (k, v) -> root.put(k, JSONArray(v.values.toList())) }
            file.writeText(root.toString())
        }
    }
}
