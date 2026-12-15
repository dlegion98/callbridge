import Foundation
import HealthKit

/// Ring sync, iPhone side: sends what RingConn wrote to Apple Health, saves what the Fold sent.
/// Saved samples carry Tandem as their source, so they're never sent back.
/// What one sync did. Kept for the status card and the history list.
struct SyncReport: Codable, Identifiable {
    var id = UUID()
    var date = Date()
    var route: String?
    var sent: [String: Int] = [:]
    var received: [String: Int] = [:]
    var ringHere = false
    var error: String?

    var ok: Bool { error == nil }
    var sentTotal: Int { sent.values.reduce(0, +) }
    var receivedTotal: Int { received.values.reduce(0, +) }

    /// One line, e.g. "Sent 412, received 0 via home Wi-Fi".
    var summary: String {
        if let error { return error }
        var s = "Sent \(sentTotal), received \(receivedTotal)"
        if let route { s += " via \(route)" }
        return s
    }

    static let names = ["heart_rate": "Heart rate", "resting_heart_rate": "Resting heart rate", "spo2": "Blood oxygen",
                        "respiratory_rate": "Breathing rate", "steps": "Steps", "active_energy": "Active calories",
                        "sleep_stage": "Sleep stages", "hrv_sdnn": "HRV", "hrv_rmssd": "HRV",
                        "distance": "Distance", "body_temperature": "Body temperature", "workout": "Workouts"]
}

extension Notification.Name {
    static let ringSyncFinished = Notification.Name("ringSyncFinished")
}

actor RingSync {
    static let shared = RingSync()
    let store = HKHealthStore()

    private static let bpm = HKUnit.count().unitDivided(by: .minute())
    private static let quantities: [(wire: String, id: HKQuantityTypeIdentifier, unit: HKUnit)] = [
        ("heart_rate", .heartRate, bpm),
        ("resting_heart_rate", .restingHeartRate, bpm),
        ("hrv_sdnn", .heartRateVariabilitySDNN, .secondUnit(with: .milli)),
        ("spo2", .oxygenSaturation, .percent()),          // HealthKit stores 0–1, the wire uses 0–100
        ("respiratory_rate", .respiratoryRate, bpm),
        ("steps", .stepCount, .count()),
        ("active_energy", .activeEnergyBurned, .kilocalorie()),
        ("distance", .distanceWalkingRunning, .meter()),
        ("body_temperature", .bodyTemperature, .degreeCelsius()),
    ]
    static let workoutType = HKObjectType.workoutType()
    private static let sleepType = HKCategoryType(.sleepAnalysis)
    private static var readTypes: Set<HKObjectType> {
        Set(quantities.map { HKQuantityType($0.id) as HKObjectType } + [sleepType, workoutType])
    }
    // HRV isn't saved: the Fold sends RMSSD, HealthKit only takes SDNN (a different measure).
    private static var shareTypes: Set<HKSampleType> {
        Set(quantities.filter { $0.wire != "hrv_sdnn" }.map { HKQuantityType($0.id) as HKSampleType } + [sleepType, workoutType])
    }

    private var running = false

    static var lastStatus: String {
        get { UserDefaults.standard.string(forKey: "status") ?? "" }
        set { UserDefaults.standard.set(newValue, forKey: "status") }
    }
    private static var cursor: Int {
        get { UserDefaults.standard.integer(forKey: "cursor") }
        set { UserDefaults.standard.set(newValue, forKey: "cursor") }
    }

    /// Forget everything tied to the old server (cursor, HealthKit anchors, history), e.g. when pairing again.
    static func resetState() {
        let d = UserDefaults.standard
        for k in d.dictionaryRepresentation().keys where k.hasPrefix("anchor.") { d.removeObject(forKey: k) }
        for k in ["cursor", "history", "status"] { d.removeObject(forKey: k) }
    }

    /// Whether Tandem may save to Apple Health (iOS never reveals whether reading was allowed).
    nonisolated func canWriteHealth() -> Bool {
        store.authorizationStatus(for: HKQuantityType(.heartRate)) == .sharingAuthorized
    }

    func summary() async -> RingSummary { await RingSummary.load(store) }

    /// True if some data type was added since Health access was last granted (iOS then asks only about those).
    func needsAuthorization() async -> Bool {
        (try? await store.statusForAuthorizationRequest(toShare: Self.shareTypes, read: Self.readTypes)) == .shouldRequest
    }

    func requestAuthorization() async throws {
        try await store.requestAuthorization(toShare: Self.shareTypes, read: Self.readTypes)
    }

    /// Wakes the app when RingConn writes new heart rate or sleep data.
    func enableBackgroundDelivery() {
        for t in [HKQuantityType(.heartRate) as HKSampleType, Self.sleepType] {
            store.execute(HKObserverQuery(sampleType: t, predicate: nil) { _, done, _ in
                Task { await RingSync.shared.sync(); done() }
            })
            store.enableBackgroundDelivery(for: t, frequency: .hourly) { _, _ in }
        }
    }

    /// Last 30 syncs, newest first.
    static var history: [SyncReport] {
        get { (UserDefaults.standard.data(forKey: "history")).flatMap { try? JSONDecoder().decode([SyncReport].self, from: $0) } ?? [] }
        set { UserDefaults.standard.set(try? JSONEncoder().encode(Array(newValue.prefix(30))), forKey: "history") }
    }

    var isRunning: Bool { running }

    @discardableResult
    func sync() async -> SyncReport? {
        guard !running, let pairing = Pairing.saved else { return nil }
        running = true
        defer { running = false }
        var report = SyncReport()
        do {
            try await ServerLink.with(pairing) { link in
                report.route = routeName(link.host)
                let (sent, ringHere) = try await self.export(link)
                report.sent = sent
                report.ringHere = ringHere
                report.received = try await self.importRecords(link)
            }
        } catch {
            report.error = error.localizedDescription
        }
        Self.lastStatus = "\(report.date.formatted(date: .omitted, time: .shortened)) — \(report.summary)"
        Self.history = [report] + Self.history
        await MainActor.run { NotificationCenter.default.post(name: .ringSyncFinished, object: nil) }
        return report
    }

    // MARK: send (RingConn samples on this phone -> server)

    private func ringConnSources() async throws -> Set<HKSource> {
        var found = Set<HKSource>()
        for t in [HKQuantityType(.heartRate) as HKSampleType, Self.sleepType] {
            let sources = try await HKSourceQueryDescriptor(predicate: .sample(type: t)).result(for: store)
            found.formUnion(sources.filter {
                $0.name.lowercased().contains("ringconn") || $0.bundleIdentifier.lowercased().contains("ringconn")
            })
        }
        return found
    }

    /// Sends only what RingConn added or changed since the last successful sync, using HealthKit anchors
    /// (the first sync sends the last 30 days). Returns counts per type and whether RingConn writes here.
    private func export(_ link: ServerLink) async throws -> ([String: Int], Bool) {
        let sources = try await ringConnSources()
        guard !sources.isEmpty else { return ([:], false) }
        let pred = NSCompoundPredicate(andPredicateWithSubpredicates: [
            HKQuery.predicateForSamples(withStart: Date().addingTimeInterval(-30 * 86_400), end: nil),
            HKQuery.predicateForObjects(from: sources),
        ])
        var out: [[String: Any]] = []
        var newAnchors: [String: HKQueryAnchor] = [:]

        for q in Self.quantities {
            let res = try await HKAnchoredObjectQueryDescriptor(
                predicates: [.quantitySample(type: HKQuantityType(q.id), predicate: pred)],
                anchor: Self.anchor(q.wire)
            ).result(for: store)
            for s in res.addedSamples {
                var v = s.quantity.doubleValue(for: q.unit)
                if q.wire == "spo2" { v *= 100 }
                out.append(["uid": s.uuid.uuidString, "type": q.wire,
                            "start_ms": s.startDate.ms, "end_ms": s.endDate.ms, "value": v])
            }
            newAnchors[q.wire] = res.newAnchor
        }
        let sleep = try await HKAnchoredObjectQueryDescriptor(
            predicates: [.categorySample(type: Self.sleepType, predicate: pred)], anchor: Self.anchor("sleep_stage")
        ).result(for: store)
        for s in sleep.addedSamples {
            out.append(["uid": s.uuid.uuidString, "type": "sleep_stage", "start_ms": s.startDate.ms,
                        "end_ms": s.endDate.ms, "stage": Self.stageName(s.value), "session": Self.nightKey(s.endDate)])
        }
        newAnchors["sleep_stage"] = sleep.newAnchor

        let workouts = try await HKAnchoredObjectQueryDescriptor(
            predicates: [.workout(pred)], anchor: Self.anchor("workout")
        ).result(for: store)
        for w in workouts.addedSamples {
            var rec: [String: Any] = ["uid": w.uuid.uuidString, "type": "workout", "start_ms": w.startDate.ms,
                                      "end_ms": w.endDate.ms, "stage": Self.activityName(w.workoutActivityType)]
            if let kcal = w.statistics(for: HKQuantityType(.activeEnergyBurned))?.sumQuantity()?.doubleValue(for: .kilocalorie()) {
                rec["value"] = kcal
            }
            out.append(rec)
        }
        newAnchors["workout"] = workouts.newAnchor

        for chunk in out.chunked(300) {
            _ = try await link.request(["type": "ring_push", "records": chunk])
        }
        // Only move the anchors once the server has everything, so a failed sync is retried in full.
        for (k, a) in newAnchors { Self.setAnchor(k, a) }
        var counts: [String: Int] = [:]
        for r in out { counts[r["type"] as! String, default: 0] += 1 }
        return (counts, true)
    }

    private static func anchor(_ key: String) -> HKQueryAnchor? {
        UserDefaults.standard.data(forKey: "anchor." + key)
            .flatMap { try? NSKeyedUnarchiver.unarchivedObject(ofClass: HKQueryAnchor.self, from: $0) }
    }

    private static func setAnchor(_ key: String, _ a: HKQueryAnchor) {
        UserDefaults.standard.set(try? NSKeyedArchiver.archivedData(withRootObject: a, requiringSecureCoding: true),
                                  forKey: "anchor." + key)
    }

    /// One night's stages share a key: anything ending before noon belongs to the previous evening.
    private static func nightKey(_ end: Date) -> String {
        let f = DateFormatter()
        f.dateFormat = "yyyy-MM-dd"
        return "ios-" + f.string(from: end.addingTimeInterval(-12 * 3600))
    }

    private static func stageName(_ v: Int) -> String {
        switch HKCategoryValueSleepAnalysis(rawValue: v) {
        case .inBed: "in_bed"
        case .awake: "awake"
        case .asleepCore: "light"
        case .asleepDeep: "deep"
        case .asleepREM: "rem"
        default: "asleep"
        }
    }

    static func activityName(_ t: HKWorkoutActivityType) -> String {
        switch t {
        case .walking: "walking"
        case .running: "running"
        case .cycling: "cycling"
        case .swimming: "swimming"
        case .hiking: "hiking"
        case .yoga: "yoga"
        case .traditionalStrengthTraining, .functionalStrengthTraining: "strength"
        case .highIntensityIntervalTraining: "hiit"
        case .elliptical: "elliptical"
        case .rowing: "rowing"
        case .socialDance, .cardioDance: "dance"
        default: "other"
        }
    }

    static func activityType(_ s: String) -> HKWorkoutActivityType {
        switch s {
        case "walking": .walking
        case "running": .running
        case "cycling": .cycling
        case "swimming": .swimming
        case "hiking": .hiking
        case "yoga": .yoga
        case "strength": .traditionalStrengthTraining
        case "hiit": .highIntensityIntervalTraining
        case "elliptical": .elliptical
        case "rowing": .rowing
        case "dance": .cardioDance
        default: .other
        }
    }

    private static func stageValue(_ s: String) -> HKCategoryValueSleepAnalysis {
        switch s {
        case "in_bed": .inBed
        case "awake": .awake
        case "light": .asleepCore
        case "deep": .asleepDeep
        case "rem": .asleepREM
        default: .asleepUnspecified
        }
    }

    // MARK: receive (the Fold's RingConn records -> Apple Health)

    private func importRecords(_ link: ServerLink) async throws -> [String: Int] {
        var counts: [String: Int] = [:]
        while true {
            let page = try await link.request(["type": "ring_pull", "since": Self.cursor])
            guard let recs = page["records"] as? [[String: Any]], let cursor = page["cursor"] as? Int else {
                throw LinkError.protocolError
            }
            try await save(recs)
            for r in recs { if let t = r["type"] as? String { counts[t, default: 0] += 1 } }
            Self.cursor = cursor                       // committed per page, so a dropped connection resumes
            if page["more"] as? Bool != true { break }
        }
        return counts
    }

    private func save(_ recs: [[String: Any]]) async throws {
        let version = NSNumber(value: Int64(Date().timeIntervalSince1970 * 1000))
        let byWire = Dictionary(uniqueKeysWithValues: Self.quantities.map { ($0.wire, $0) })
        var objects: [HKObject] = []

        for r in recs {
            guard let uid = r["uid"] as? String, let type = r["type"] as? String,
                  let startMs = (r["start_ms"] as? NSNumber)?.int64Value,
                  let endMs = (r["end_ms"] as? NSNumber)?.int64Value else { continue }
            // The sync identifier makes HealthKit replace rather than duplicate on re-import.
            let meta: [String: Any] = [HKMetadataKeySyncIdentifier: "ring:\(uid)", HKMetadataKeySyncVersion: version]
            let start = Date(ms: startMs), end = Date(ms: max(endMs, startMs))

            if type == "workout", end > start {
                guard store.authorizationStatus(for: Self.workoutType) == .sharingAuthorized else { continue }
                let kcal = (r["value"] as? NSNumber)?.doubleValue
                objects.append(HKWorkout(activityType: Self.activityType(r["stage"] as? String ?? "other"),
                                         start: start, end: end, duration: end.timeIntervalSince(start),
                                         totalEnergyBurned: kcal.map { HKQuantity(unit: .kilocalorie(), doubleValue: $0) },
                                         totalDistance: nil, metadata: meta))
            } else if type == "sleep_stage", let stage = r["stage"] as? String {
                guard store.authorizationStatus(for: Self.sleepType) == .sharingAuthorized else { continue }
                objects.append(HKCategorySample(type: Self.sleepType, value: Self.stageValue(stage).rawValue,
                                                start: start, end: end, metadata: meta))
            } else if let q = byWire[type], q.wire != "hrv_sdnn", var v = (r["value"] as? NSNumber)?.doubleValue {
                let qt = HKQuantityType(q.id)
                guard store.authorizationStatus(for: qt) == .sharingAuthorized else { continue }
                if q.wire == "spo2" { v /= 100 }
                if [.stepCount, .activeEnergyBurned, .distanceWalkingRunning].contains(q.id), end <= start { continue }
                objects.append(HKQuantitySample(type: qt, quantity: HKQuantity(unit: q.unit, doubleValue: v),
                                                start: start, end: end, metadata: meta))
            }
            // hrv_rmssd from the Fold has no HealthKit equivalent; skipped on purpose.
        }
        for chunk in objects.chunked(500) { try await store.save(chunk) }
    }
}

extension Date {
    var ms: Int64 { Int64(timeIntervalSince1970 * 1000) }
    init(ms: Int64) { self.init(timeIntervalSince1970: Double(ms) / 1000) }
}

extension Array {
    func chunked(_ n: Int) -> [[Element]] {
        stride(from: 0, to: count, by: n).map { Array(self[$0..<Swift.min($0 + n, count)]) }
    }
}
