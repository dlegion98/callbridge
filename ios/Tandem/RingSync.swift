import Foundation
import HealthKit

/// Ring sync, iPhone side: sends what RingConn wrote to Apple Health, saves what the Fold sent.
/// Saved samples carry Tandem as their source, so they're never sent back.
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
    ]
    private static let sleepType = HKCategoryType(.sleepAnalysis)
    private static var readTypes: Set<HKObjectType> {
        Set(quantities.map { HKQuantityType($0.id) as HKObjectType } + [sleepType])
    }
    // HRV isn't saved: the Fold sends RMSSD, HealthKit only takes SDNN (a different measure).
    private static var shareTypes: Set<HKSampleType> {
        Set(quantities.filter { $0.wire != "hrv_sdnn" }.map { HKQuantityType($0.id) as HKSampleType } + [sleepType])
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
    private static var exportedOnce: Bool {
        get { UserDefaults.standard.bool(forKey: "exported") }
        set { UserDefaults.standard.set(newValue, forKey: "exported") }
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

    @discardableResult
    func sync() async -> String {
        guard !running, let pairing = Pairing.saved else { return Self.lastStatus }
        running = true
        defer { running = false }
        let time = Date().formatted(date: .omitted, time: .shortened)
        let status: String
        do {
            status = try await ServerLink.with(pairing) { link in
                let (sent, ringHere) = try await self.export(link)
                let got = try await self.importRecords(link)
                return "\(time) — sent \(sent), received \(got)" + (ringHere ? "" : " (ring isn't paired to this phone)")
            }
        } catch {
            status = "\(time) — \(error.localizedDescription)"
        }
        Self.lastStatus = status
        return status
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

    private func export(_ link: ServerLink) async throws -> (Int, Bool) {
        let sources = try await ringConnSources()
        guard !sources.isEmpty else { return (0, false) }
        let from = Date().addingTimeInterval(-(Self.exportedOnce ? 3 : 30) * 86_400)
        let pred = NSCompoundPredicate(andPredicateWithSubpredicates: [
            HKQuery.predicateForSamples(withStart: from, end: nil),
            HKQuery.predicateForObjects(from: sources),
        ])
        var out: [[String: Any]] = []

        for q in Self.quantities {
            let samples = try await HKSampleQueryDescriptor(
                predicates: [.quantitySample(type: HKQuantityType(q.id), predicate: pred)], sortDescriptors: []
            ).result(for: store)
            for s in samples {
                var v = s.quantity.doubleValue(for: q.unit)
                if q.wire == "spo2" { v *= 100 }
                out.append(["uid": s.uuid.uuidString, "type": q.wire,
                            "start_ms": s.startDate.ms, "end_ms": s.endDate.ms, "value": v])
            }
        }
        let sleep = try await HKSampleQueryDescriptor(
            predicates: [.categorySample(type: Self.sleepType, predicate: pred)], sortDescriptors: []
        ).result(for: store)
        for s in sleep {
            out.append(["uid": s.uuid.uuidString, "type": "sleep_stage", "start_ms": s.startDate.ms,
                        "end_ms": s.endDate.ms, "stage": Self.stageName(s.value), "session": Self.nightKey(s.endDate)])
        }

        for chunk in out.chunked(300) {
            _ = try await link.request(["type": "ring_push", "records": chunk])
        }
        Self.exportedOnce = true
        return (out.count, true)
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

    private func importRecords(_ link: ServerLink) async throws -> Int {
        var total = 0
        while true {
            let page = try await link.request(["type": "ring_pull", "since": Self.cursor])
            guard let recs = page["records"] as? [[String: Any]], let cursor = page["cursor"] as? Int else {
                throw LinkError.protocolError
            }
            try await save(recs)
            total += recs.count
            Self.cursor = cursor                       // committed per page, so a dropped connection resumes
            if page["more"] as? Bool != true { break }
        }
        return total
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

            if type == "sleep_stage", let stage = r["stage"] as? String {
                guard store.authorizationStatus(for: Self.sleepType) == .sharingAuthorized else { continue }
                objects.append(HKCategorySample(type: Self.sleepType, value: Self.stageValue(stage).rawValue,
                                                start: start, end: end, metadata: meta))
            } else if let q = byWire[type], q.wire != "hrv_sdnn", var v = (r["value"] as? NSNumber)?.doubleValue {
                let qt = HKQuantityType(q.id)
                guard store.authorizationStatus(for: qt) == .sharingAuthorized else { continue }
                if q.wire == "spo2" { v /= 100 }
                if [.stepCount, .activeEnergyBurned].contains(q.id), end <= start { continue }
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
