import Foundation
import HealthKit

/// Today's ring data, read from Apple Health. Covers the ring's data whichever phone it's paired to:
/// RingConn's own samples here, plus what Tandem saved from the Fold.
struct RingSummary {
    struct Reading { let value: Double; let date: Date }
    struct Night {
        let start: Date, end: Date
        var deep: TimeInterval = 0, core: TimeInterval = 0, rem: TimeInterval = 0
        var asleepOther: TimeInterval = 0, awake: TimeInterval = 0
        var asleep: TimeInterval { deep + core + rem + asleepOther }
    }

    var heartRate: Reading?
    var restingHeartRate: Reading?
    var spo2: Reading?
    var hrv: Reading?
    var stepsToday: Double?
    var distanceToday: Double?      // metres
    var bodyTemperature: Reading?   // °C
    var lastNight: Night?
    /// Up to 7 recent nights, newest first.
    var nights: [Night] = []
    /// Workouts from the last 7 days, newest first.
    var workouts: [Workout] = []
    /// When RingConn itself last wrote heart rate to Apple Health (nil if it never has on this phone).
    var ringConnLatest: Date?

    struct Workout: Identifiable {
        let id: UUID
        let activity: String, start: Date, end: Date
        let kcal: Double?
    }

    var isEmpty: Bool {
        heartRate == nil && restingHeartRate == nil && spo2 == nil && hrv == nil && stepsToday == nil &&
            lastNight == nil && distanceToday == nil && bodyTemperature == nil
    }

    static func load(_ store: HKHealthStore) async -> RingSummary {
        let bpm = HKUnit.count().unitDivided(by: .minute())
        async let hr = latest(store, .heartRate, bpm)
        async let rhr = latest(store, .restingHeartRate, bpm)
        async let ox = latest(store, .oxygenSaturation, .percent())
        async let hv = latest(store, .heartRateVariabilitySDNN, .secondUnit(with: .milli))
        async let steps = todayTotal(store, .stepCount, .count())
        async let dist = todayTotal(store, .distanceWalkingRunning, .meter())
        async let temp = latest(store, .bodyTemperature, .degreeCelsius())
        async let allNights = nights(store)
        async let wk = workouts(store)
        async let rc = ringConnLatest(store)
        var s = RingSummary()
        s.heartRate = await hr
        s.restingHeartRate = await rhr
        s.spo2 = await ox.map { Reading(value: $0.value * 100, date: $0.date) }
        s.hrv = await hv
        s.stepsToday = await steps
        s.distanceToday = await dist
        s.bodyTemperature = await temp
        s.nights = await allNights
        s.lastNight = s.nights.first.flatMap { $0.end > Date().addingTimeInterval(-24 * 3600) ? $0 : nil }
        s.workouts = await wk
        s.ringConnLatest = await rc
        return s
    }

    /// True if a sample came from the ring: written by RingConn, or saved by Tandem from the Fold.
    private static func fromRing(_ s: HKSample) -> Bool {
        let src = s.sourceRevision.source
        if src.name.lowercased().contains("ringconn") || src.bundleIdentifier.lowercased().contains("ringconn") { return true }
        return (s.metadata?[HKMetadataKeySyncIdentifier] as? String)?.hasPrefix("ring:") == true
    }

    private static func latest(_ store: HKHealthStore, _ id: HKQuantityTypeIdentifier, _ unit: HKUnit) async -> Reading? {
        let since = HKQuery.predicateForSamples(withStart: Date().addingTimeInterval(-7 * 86_400), end: nil)
        guard let samples = try? await HKSampleQueryDescriptor(
            predicates: [.quantitySample(type: HKQuantityType(id), predicate: since)],
            sortDescriptors: [SortDescriptor(\.endDate, order: .reverse)], limit: 50
        ).result(for: store) else { return nil }
        guard let s = samples.first(where: fromRing) else { return nil }
        return Reading(value: s.quantity.doubleValue(for: unit), date: s.endDate)
    }

    /// Today's total from the ring only (the iPhone's own counts aren't added in).
    private static func todayTotal(_ store: HKHealthStore, _ id: HKQuantityTypeIdentifier, _ unit: HKUnit) async -> Double? {
        let today = HKQuery.predicateForSamples(withStart: Calendar.current.startOfDay(for: Date()), end: nil)
        guard let samples = try? await HKSampleQueryDescriptor(
            predicates: [.quantitySample(type: HKQuantityType(id), predicate: today)], sortDescriptors: []
        ).result(for: store) else { return nil }
        let ring = samples.filter(fromRing)
        return ring.isEmpty ? nil : ring.reduce(0) { $0 + $1.quantity.doubleValue(for: unit) }
    }

    /// Ring sleep from the last 8 days, grouped into nights (a night ends before the next noon).
    private static func nights(_ store: HKHealthStore) async -> [Night] {
        let since = HKQuery.predicateForSamples(withStart: Date().addingTimeInterval(-8 * 86_400), end: nil)
        guard let samples = try? await HKSampleQueryDescriptor(
            predicates: [.categorySample(type: HKCategoryType(.sleepAnalysis), predicate: since)],
            sortDescriptors: [SortDescriptor(\.startDate)]
        ).result(for: store) else { return [] }
        let cal = Calendar.current
        let groups = Dictionary(grouping: samples.filter(fromRing)) {
            cal.startOfDay(for: $0.endDate.addingTimeInterval(-12 * 3600))
        }
        let result: [Night] = groups.values.compactMap { ring in
            guard let first = ring.min(by: { $0.startDate < $1.startDate }),
                  let last = ring.max(by: { $0.endDate < $1.endDate }) else { return nil }
            var n = Night(start: first.startDate, end: last.endDate)
            for s in ring {
                let d = s.endDate.timeIntervalSince(s.startDate)
                switch HKCategoryValueSleepAnalysis(rawValue: s.value) {
                case .asleepDeep: n.deep += d
                case .asleepCore: n.core += d
                case .asleepREM: n.rem += d
                case .asleepUnspecified: n.asleepOther += d
                case .awake: n.awake += d
                default: break   // in bed
                }
            }
            return n.asleep > 0 ? n : nil
        }
        return Array(result.sorted { $0.end > $1.end }.prefix(7))
    }

    private static func workouts(_ store: HKHealthStore) async -> [Workout] {
        let since = HKQuery.predicateForSamples(withStart: Date().addingTimeInterval(-7 * 86_400), end: nil)
        guard let ws = try? await HKSampleQueryDescriptor(
            predicates: [.workout(since)], sortDescriptors: [SortDescriptor(\.startDate, order: .reverse)]
        ).result(for: store) else { return [] }
        return ws.filter(fromRing).map {
            Workout(id: $0.uuid, activity: RingSync.activityName($0.workoutActivityType), start: $0.startDate, end: $0.endDate,
                    kcal: $0.statistics(for: HKQuantityType(.activeEnergyBurned))?.sumQuantity()?.doubleValue(for: .kilocalorie()))
        }
    }

    /// Newest heart rate written by RingConn itself, to tell whether RingConn is keeping Apple Health up to date.
    private static func ringConnLatest(_ store: HKHealthStore) async -> Date? {
        guard let samples = try? await HKSampleQueryDescriptor(
            predicates: [.quantitySample(type: HKQuantityType(.heartRate))],
            sortDescriptors: [SortDescriptor(\.endDate, order: .reverse)], limit: 200
        ).result(for: store) else { return nil }
        return samples.first(where: {
            let src = $0.sourceRevision.source
            return src.name.lowercased().contains("ringconn") || src.bundleIdentifier.lowercased().contains("ringconn")
        })?.endDate
    }
}

extension TimeInterval {
    /// "7h 32m"
    var hoursMinutes: String {
        let m = Int(self / 60)
        return m >= 60 ? "\(m / 60)h \(m % 60)m" : "\(m)m"
    }
}
