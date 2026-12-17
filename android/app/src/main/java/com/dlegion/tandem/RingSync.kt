package com.dlegion.tandem

import android.content.Context
import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Temperature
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
import java.time.LocalDate
import java.time.ZoneId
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
        DistanceRecord::class, BodyTemperatureRecord::class, ExerciseSessionRecord::class,
    )
    /** The original types; the extra ones (distance, temperature, workouts) are optional. */
    private val CORE_TYPES = READ_TYPES - setOf(DistanceRecord::class, BodyTemperatureRecord::class, ExerciseSessionRecord::class)
    // HRV isn't saved: Health Connect only has RMSSD and the iPhone sends SDNN, a different measure.
    private val WRITE_TYPES = READ_TYPES - HeartRateVariabilityRmssdRecord::class
    private val EXPORT_TYPES = READ_TYPES

    val PERMISSIONS: Set<String> =
        READ_TYPES.map { HealthPermission.getReadPermission(it) }.toSet() +
            WRITE_TYPES.map { HealthPermission.getWritePermission(it) } +
            HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
    private val CORE_PERMISSIONS: Set<String> =
        CORE_TYPES.map { HealthPermission.getReadPermission(it) }.toSet() +
            (CORE_TYPES - HeartRateVariabilityRmssdRecord::class).map { HealthPermission.getWritePermission(it) }

    private val RING = Device(manufacturer = "RingConn", model = "Gen 2", type = Device.TYPE_RING)
    /** Bumped when the way records are written changes; older ones are then cleared and rewritten once. */
    private const val FORMAT = 2
    private const val CHUNK = 300   // records per message, well under the server's frame limit

    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status
    private val _history = MutableStateFlow<List<SyncReport>>(emptyList())
    /** Recent syncs, newest first. */
    val history: StateFlow<List<SyncReport>> = _history
    private val _syncing = MutableStateFlow(false)
    val syncing: StateFlow<Boolean> = _syncing
    private val foreground = MutableStateFlow(false)
    private val trigger = Channel<Unit>(Channel.CONFLATED)

    fun available(ctx: Context) = HealthConnectClient.getSdkStatus(ctx) == HealthConnectClient.SDK_AVAILABLE

    suspend fun hasPermissions(ctx: Context): Boolean = available(ctx) &&
        HealthConnectClient.getOrCreate(ctx).permissionController.getGrantedPermissions().containsAll(CORE_PERMISSIONS)

    /** True when ring sync is on but newer data types (distance, temperature, workouts) haven't been allowed yet. */
    suspend fun missingExtras(ctx: Context): Boolean = available(ctx) &&
        !HealthConnectClient.getOrCreate(ctx).permissionController.getGrantedPermissions()
            .containsAll(PERMISSIONS - HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND)

    fun syncNow() { trigger.trySend(Unit) }

    /** Tandem's screen is showing: sync straight away, then every minute until it's closed. */
    fun setForeground(on: Boolean) {
        foreground.value = on
        if (on) syncNow()
    }

    /** Forget everything tied to the old server (cursor, change tokens, history), e.g. after pairing again. */
    fun resetState(ctx: Context) {
        ctx.getSharedPreferences("ring", Context.MODE_PRIVATE).edit().clear().apply()
        _history.value = emptyList()
        _status.value = ""
    }

    /**
     * Runs for the life of BridgeService: syncs on start, every minute while Tandem is open,
     * otherwise every 15 minutes (hourly in battery saver), and on request.
     */
    suspend fun loop(ctx: Context) {
        val prefs = ctx.getSharedPreferences("ring", Context.MODE_PRIVATE)
        _status.value = prefs.getString("status", "")!!
        _history.value = SyncReport.listFrom(prefs.getString("history", null))
        while (true) {
            if (Pairing.load(ctx) != null && available(ctx) && hasPermissions(ctx)) {
                _syncing.value = true
                val report = try {
                    withContext(Dispatchers.Default) { RingLink.use(ctx) { Worker(ctx, it).run() } }
                } catch (e: Exception) {
                    Log.w(TAG, "sync failed", e)
                    SyncReport(error = e.message ?: e.javaClass.simpleName)
                }
                _syncing.value = false
                val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(report.time))
                _status.value = "$time — ${report.summary}"
                _history.value = (listOf(report) + _history.value).take(30)
                prefs.edit().putString("status", _status.value)
                    .putString("history", SyncReport.listTo(_history.value)).apply()
            }
            val minutes = when {
                foreground.value -> 1L
                Power.saving.value -> 60L
                else -> 15L
            }
            withTimeoutOrNull(Duration.ofMinutes(minutes).toMillis()) { trigger.receive() }
        }
    }

    // ---------- today's ring data, for the Ring sync card ----------

    data class Reading(val value: Double, val time: Instant)
    data class Night(
        val start: Instant, val end: Instant,
        val deep: Duration, val light: Duration, val rem: Duration, val other: Duration, val awake: Duration,
    ) {
        val asleep: Duration get() = deep + light + rem + other
    }
    data class Workout(val activity: String, val start: Instant, val end: Instant)
    data class Summary(
        val heartRate: Reading? = null, val restingHeartRate: Reading? = null, val spo2: Reading? = null,
        val hrv: Reading? = null, val stepsToday: Long? = null, val lastNight: Night? = null,
        val distanceToday: Double? = null, val bodyTemperature: Reading? = null,
        /** Up to 7 recent nights, newest first. */
        val nights: List<Night> = emptyList(),
        /** Workouts in the last 7 days, newest first. */
        val workouts: List<Workout> = emptyList(),
    ) {
        val isEmpty get() = heartRate == null && restingHeartRate == null && spo2 == null && hrv == null &&
            stepsToday == null && lastNight == null && distanceToday == null && bodyTemperature == null
    }

    /** Latest ring readings in Health Connect: RingConn's own, plus what Tandem saved from the iPhone. */
    suspend fun summary(ctx: Context): Summary? = withContext(Dispatchers.Default) {
        if (!hasPermissions(ctx)) return@withContext null
        val hc = HealthConnectClient.getOrCreate(ctx)
        val pkg = ctx.getSharedPreferences("ring", Context.MODE_PRIVATE).getString("pkg", "").orEmpty()
        val origins = setOfNotNull(pkg.takeIf { it.isNotBlank() }?.let { DataOrigin(it) }, DataOrigin(ctx.packageName))
        val week = TimeRangeFilter.after(Instant.now().minus(Duration.ofDays(7)))
        suspend fun <T : Record> newest(t: KClass<T>, range: TimeRangeFilter = week): T? = runCatching {
            hc.readRecords(ReadRecordsRequest(recordType = t, timeRangeFilter = range, dataOriginFilter = origins,
                ascendingOrder = false, pageSize = 1)).records.firstOrNull()
        }.getOrNull()

        val hr = newest(HeartRateRecord::class)?.samples?.maxByOrNull { it.time }
        val rhr = newest(RestingHeartRateRecord::class)
        val ox = newest(OxygenSaturationRecord::class)
        val hrv = newest(HeartRateVariabilityRmssdRecord::class)
        val dayStart = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant()
        val steps = runCatching {
            hc.aggregate(AggregateRequest(setOf(StepsRecord.COUNT_TOTAL),
                TimeRangeFilter.between(dayStart, Instant.now()), origins))[StepsRecord.COUNT_TOTAL]
        }.getOrNull()
        val nights = runCatching {
            hc.readRecords(ReadRecordsRequest(recordType = SleepSessionRecord::class,
                timeRangeFilter = TimeRangeFilter.after(Instant.now().minus(Duration.ofDays(8))),
                dataOriginFilter = origins, ascendingOrder = false, pageSize = 20)).records
        }.getOrDefault(emptyList()).map { s ->
            fun total(vararg types: Int) = s.stages.filter { it.stage in types }
                .fold(Duration.ZERO) { acc, st -> acc + Duration.between(st.startTime, st.endTime) }
            Night(
                start = s.startTime, end = s.endTime,
                deep = total(SleepSessionRecord.STAGE_TYPE_DEEP),
                light = total(SleepSessionRecord.STAGE_TYPE_LIGHT),
                rem = total(SleepSessionRecord.STAGE_TYPE_REM),
                other = if (s.stages.isEmpty()) Duration.between(s.startTime, s.endTime)
                        else total(SleepSessionRecord.STAGE_TYPE_SLEEPING, SleepSessionRecord.STAGE_TYPE_UNKNOWN),
                awake = total(SleepSessionRecord.STAGE_TYPE_AWAKE, SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED,
                    SleepSessionRecord.STAGE_TYPE_OUT_OF_BED),
            )
        }.filter { it.asleep > Duration.ZERO }.sortedByDescending { it.end }.take(7)
        val night = nights.firstOrNull()?.takeIf { it.end.isAfter(Instant.now().minus(Duration.ofHours(24))) }
        val distance = runCatching {
            hc.aggregate(AggregateRequest(setOf(DistanceRecord.DISTANCE_TOTAL),
                TimeRangeFilter.between(dayStart, Instant.now()), origins))[DistanceRecord.DISTANCE_TOTAL]?.inMeters
        }.getOrNull()
        val temp = newest(BodyTemperatureRecord::class)
        val workouts = runCatching {
            hc.readRecords(ReadRecordsRequest(recordType = ExerciseSessionRecord::class,
                timeRangeFilter = TimeRangeFilter.after(Instant.now().minus(Duration.ofDays(7))),
                dataOriginFilter = origins, ascendingOrder = false, pageSize = 20)).records
                .map { Workout(activityName(it.exerciseType), it.startTime, it.endTime) }
        }.getOrDefault(emptyList())
        Summary(
            heartRate = hr?.let { Reading(it.beatsPerMinute.toDouble(), it.time) },
            restingHeartRate = rhr?.let { Reading(it.beatsPerMinute.toDouble(), it.time) },
            spo2 = ox?.let { Reading(it.percentage.value, it.time) },
            hrv = hrv?.let { Reading(it.heartRateVariabilityMillis, it.time) },
            stepsToday = steps,
            lastNight = night,
            distanceToday = distance,
            bodyTemperature = temp?.let { Reading(it.temperature.inCelsius, it.time) },
            nights = nights,
            workouts = workouts,
        )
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

        suspend fun run(): SyncReport {
            val granted = hc.permissionController.getGrantedPermissions()
            if (prefs.getInt("format", 1) < FORMAT) rebuild(granted)
            if (ringPkg.isBlank()) ringPkg = findRingConn(granted).orEmpty()
            val sent = if (ringPkg.isNotBlank()) export(granted) else emptyMap()
            val got = import(granted)
            return SyncReport(route = routeName(link.host), sent = sent, received = got, ringHere = ringPkg.isNotBlank())
        }

        /** Deletes only records Tandem wrote (Health Connect never lets an app touch others'), then re-pulls them all. */
        private suspend fun rebuild(granted: Set<String>) {
            for (t in WRITE_TYPES) if (HealthPermission.getWritePermission(t) in granted) {
                runCatching { hc.deleteRecords(t, TimeRangeFilter.after(Instant.EPOCH)) }
                    .onFailure { Log.w(TAG, "rebuild: couldn't clear ${t.simpleName}", it) }
            }
            File(ctx.filesDir, "ring_sleep.json").delete()
            File(ctx.filesDir, "ring_hr.json").delete()
            prefs.edit().putLong("cursor", 0).putInt("format", FORMAT).apply()
            Log.i(TAG, "rebuilt Health Connect records in format $FORMAT")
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
        /**
         * Sends only what RingConn added or changed since the last successful sync, using a Health Connect
         * change token (the first sync, or one after the token expires, sends the last 30 days).
         */
        private suspend fun export(granted: Set<String>): Map<String, Int> {
            val types = EXPORT_TYPES.filter { HealthPermission.getReadPermission(it) in granted }.toSet()
            if (types.isEmpty()) return emptyMap()
            val origin = setOf(DataOrigin(ringPkg))
            val key = "changes:$ringPkg:" + types.map { it.simpleName.orEmpty() }.sorted().joinToString(",").hashCode()
            val records = mutableListOf<Record>()
            var next: String? = null
            prefs.getString(key, null)?.let { saved ->
                var token = saved
                while (true) {
                    val resp = hc.getChanges(token)
                    if (resp.changesTokenExpired) { records.clear(); next = null; break }
                    resp.changes.forEach { if (it is UpsertionChange) records += it.record }
                    token = resp.nextChangesToken
                    next = token
                    if (!resp.hasMore) break
                }
            }
            if (next == null) {
                // Take the token first, so nothing written during the full read is missed.
                next = hc.getChangesToken(ChangesTokenRequest(types, origin))
                val from = Instant.now().minus(Duration.ofDays(30))
                for (t in types) records += readAll(t, from, origin)
            }
            val out = records.flatMap { toWire(it) }
            for (chunk in out.chunked(CHUNK)) {
                link.request(JSONObject().put("type", "ring_push").put("records", JSONArray(chunk)))
            }
            prefs.edit().putString(key, next).apply()   // only once the server has everything
            return out.groupingBy { it.getString("type") }.eachCount()
        }

        private fun toWire(r: Record): List<JSONObject> = when (r) {
            is HeartRateRecord -> r.samples.mapIndexed { i, s -> point("${r.metadata.id}:$i", "heart_rate", s.time, s.beatsPerMinute.toDouble()) }
            is RestingHeartRateRecord -> listOf(point(r.metadata.id, "resting_heart_rate", r.time, r.beatsPerMinute.toDouble()))
            is HeartRateVariabilityRmssdRecord -> listOf(point(r.metadata.id, "hrv_rmssd", r.time, r.heartRateVariabilityMillis))
            is OxygenSaturationRecord -> listOf(point(r.metadata.id, "spo2", r.time, r.percentage.value))
            is RespiratoryRateRecord -> listOf(point(r.metadata.id, "respiratory_rate", r.time, r.rate))
            is StepsRecord -> listOf(span(r.metadata.id, "steps", r.startTime, r.endTime, r.count.toDouble()))
            is ActiveCaloriesBurnedRecord -> listOf(span(r.metadata.id, "active_energy", r.startTime, r.endTime, r.energy.inKilocalories))
            is SleepSessionRecord -> r.stages.ifEmpty {
                listOf(SleepSessionRecord.Stage(startTime = r.startTime, endTime = r.endTime, stage = SleepSessionRecord.STAGE_TYPE_SLEEPING))
            }.mapIndexed { i, st ->
                JSONObject().put("uid", "${r.metadata.id}:$i").put("type", "sleep_stage")
                    .put("start_ms", st.startTime.toEpochMilli()).put("end_ms", st.endTime.toEpochMilli())
                    .put("stage", hcToStage(st.stage)).put("session", r.metadata.id)
            }
            is DistanceRecord -> listOf(span(r.metadata.id, "distance", r.startTime, r.endTime, r.distance.inMeters))
            is BodyTemperatureRecord -> listOf(point(r.metadata.id, "body_temperature", r.time, r.temperature.inCelsius))
            is ExerciseSessionRecord -> listOf(
                JSONObject().put("uid", r.metadata.id).put("type", "workout")
                    .put("start_ms", r.startTime.toEpochMilli()).put("end_ms", r.endTime.toEpochMilli())
                    .put("stage", activityName(r.exerciseType))
            )
            else -> emptyList()
        }

        private fun point(uid: String, type: String, t: Instant, v: Double) = span(uid, type, t, t, v)
        private fun span(uid: String, type: String, s: Instant, e: Instant, v: Double) = JSONObject()
            .put("uid", uid).put("type", type).put("start_ms", s.toEpochMilli()).put("end_ms", e.toEpochMilli()).put("value", v)

        // ---------- receive: the iPhone's RingConn records -> Health Connect ----------
        private suspend fun import(granted: Set<String>): Map<String, Int> {
            val counts = mutableMapOf<String, Int>()
            do {
                val page = link.request(JSONObject().put("type", "ring_pull").put("since", cursor))
                val arr = page.getJSONArray("records")
                val recs = List(arr.length()) { arr.getJSONObject(it) }
                write(recs, granted)
                recs.forEach { counts.merge(it.getString("type"), 1, Int::plus) }
                cursor = page.getLong("cursor")       // committed per page, so a dropped connection resumes
            } while (page.optBoolean("more"))
            return counts
        }

        private suspend fun write(recs: List<JSONObject>, granted: Set<String>) {
            val version = System.currentTimeMillis()
            fun meta(uid: String) = Metadata.autoRecorded(device = RING, clientRecordId = "ring:$uid", clientRecordVersion = version)
            fun inst(ms: Long) = Instant.ofEpochMilli(ms)
            val zone = ZoneId.systemDefault()
            fun off(ms: Long) = zone.rules.getOffset(inst(ms))

            val out = mutableListOf<Record>()
            val sleepTouched = mutableSetOf<String>()
            val hrTouched = mutableSetOf<String>()
            for (r in recs) {
                val uid = r.getString("uid")
                val start = r.getLong("start_ms")
                val end = r.getLong("end_ms")
                val v = if (r.has("value") && !r.isNull("value")) r.getDouble("value") else null
                when (r.getString("type")) {
                    "heart_rate" -> if (v != null && v in 20.0..300.0) {
                        val hour = (start / 3_600_000L).toString()
                        hrCache.put(hour, r); hrTouched += hour
                    }
                    "resting_heart_rate" -> if (v != null) {
                        out += RestingHeartRateRecord(time = inst(start), zoneOffset = off(start), beatsPerMinute = v.toLong(), metadata = meta(uid))
                    }
                    "spo2" -> if (v != null) {
                        out += OxygenSaturationRecord(time = inst(start), zoneOffset = off(start), percentage = Percentage(v), metadata = meta(uid))
                    }
                    "respiratory_rate" -> if (v != null) {
                        out += RespiratoryRateRecord(time = inst(start), zoneOffset = off(start), rate = v, metadata = meta(uid))
                    }
                    "steps" -> if (v != null && v >= 1 && end > start) {
                        out += StepsRecord(startTime = inst(start), startZoneOffset = off(start), endTime = inst(end), endZoneOffset = off(end),
                            count = v.toLong(), metadata = meta(uid))
                    }
                    "active_energy" -> if (v != null && end > start) {
                        out += ActiveCaloriesBurnedRecord(startTime = inst(start), startZoneOffset = off(start), endTime = inst(end),
                            endZoneOffset = off(end), energy = Energy.kilocalories(v), metadata = meta(uid))
                    }
                    "distance" -> if (v != null && end > start) {
                        out += DistanceRecord(startTime = inst(start), startZoneOffset = off(start), endTime = inst(end),
                            endZoneOffset = off(end), distance = Length.meters(v), metadata = meta(uid))
                    }
                    "body_temperature" -> if (v != null) {
                        out += BodyTemperatureRecord(time = inst(start), zoneOffset = off(start), temperature = Temperature.celsius(v),
                            measurementLocation = BodyTemperatureMeasurementLocation.MEASUREMENT_LOCATION_FINGER, metadata = meta(uid))
                    }
                    "workout" -> if (end > start) {
                        val activity = r.optString("stage", "other")
                        out += ExerciseSessionRecord(startTime = inst(start), startZoneOffset = off(start), endTime = inst(end),
                            endZoneOffset = off(end), metadata = meta(uid), exerciseType = exerciseType(activity),
                            title = activity.replaceFirstChar { it.uppercase() })
                    }
                    "sleep_stage" -> r.optString("session").takeIf { it.isNotEmpty() }?.let { s ->
                        sleepCache.put(s, r); sleepTouched += s
                    }
                    // hrv_sdnn has no Health Connect equivalent; skipped on purpose.
                }
            }
            for (hour in hrTouched) {
                val samples = hrCache.stages(hour).sortedBy { it.getLong("start_ms") }.distinctBy { it.getLong("start_ms") }
                if (samples.isEmpty()) continue
                val first = samples.first().getLong("start_ms")
                val last = maxOf(samples.last().getLong("start_ms"), first + 1000)
                out += HeartRateRecord(
                    startTime = inst(first), startZoneOffset = off(first), endTime = inst(last), endZoneOffset = off(last),
                    samples = samples.map { HeartRateRecord.Sample(time = inst(it.getLong("start_ms")), beatsPerMinute = it.getDouble("value").toLong()) },
                    metadata = meta("hr:$hour"))
            }
            hrCache.save()
            // A night is one Health Connect session holding all its stages, rebuilt from every stage seen.
            for (session in sleepTouched) {
                val all = sleepCache.stages(session).sortedBy { it.getLong("start_ms") }
                if (all.isEmpty()) continue
                // Use the detailed stages when there are any; "in bed" and plain "asleep" only fill in otherwise.
                val detailed = all.filter { it.getString("stage") in setOf("light", "deep", "rem", "awake") }
                val stages = detailed.ifEmpty { all.filter { it.getString("stage") != "in_bed" }.ifEmpty { all } }
                var lastEnd = Long.MIN_VALUE
                val hcStages = stages.mapNotNull { s ->
                    val st = maxOf(s.getLong("start_ms"), lastEnd)   // clip overlaps
                    val en = s.getLong("end_ms")
                    if (en <= st) return@mapNotNull null
                    lastEnd = en
                    SleepSessionRecord.Stage(startTime = inst(st), endTime = inst(en), stage = stageToHc(s.getString("stage")))
                }
                if (hcStages.isEmpty()) continue
                val sStart = hcStages.first().startTime.toEpochMilli()
                val sEnd = hcStages.maxOf { it.endTime.toEpochMilli() }
                out += SleepSessionRecord(
                    startTime = inst(sStart), startZoneOffset = off(sStart), endTime = inst(sEnd), endZoneOffset = off(sEnd),
                    metadata = meta("sleep:$session"), title = "RingConn", stages = hcStages)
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
        private val hrCache by lazy { SleepCache(File(ctx.filesDir, "ring_hr.json")) }
    }

    fun activityName(t: Int) = when (t) {
        ExerciseSessionRecord.EXERCISE_TYPE_WALKING -> "walking"
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL -> "running"
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING, ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY -> "cycling"
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL, ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER -> "swimming"
        ExerciseSessionRecord.EXERCISE_TYPE_HIKING -> "hiking"
        ExerciseSessionRecord.EXERCISE_TYPE_YOGA -> "yoga"
        ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING, ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING -> "strength"
        ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING -> "hiit"
        ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL -> "elliptical"
        ExerciseSessionRecord.EXERCISE_TYPE_ROWING_MACHINE, ExerciseSessionRecord.EXERCISE_TYPE_ROWING -> "rowing"
        ExerciseSessionRecord.EXERCISE_TYPE_DANCING -> "dance"
        else -> "other"
    }

    private fun exerciseType(a: String) = when (a) {
        "walking" -> ExerciseSessionRecord.EXERCISE_TYPE_WALKING
        "running" -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING
        "cycling" -> ExerciseSessionRecord.EXERCISE_TYPE_BIKING
        "swimming" -> ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL
        "hiking" -> ExerciseSessionRecord.EXERCISE_TYPE_HIKING
        "yoga" -> ExerciseSessionRecord.EXERCISE_TYPE_YOGA
        "strength" -> ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING
        "hiit" -> ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING
        "elliptical" -> ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL
        "rowing" -> ExerciseSessionRecord.EXERCISE_TYPE_ROWING_MACHINE
        "dance" -> ExerciseSessionRecord.EXERCISE_TYPE_DANCING
        else -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT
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
