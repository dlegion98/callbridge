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
    var lastNight: Night?

    var isEmpty: Bool { heartRate == nil && restingHeartRate == nil && spo2 == nil && hrv == nil && stepsToday == nil && lastNight == nil }

    static func load(_ store: HKHealthStore) async -> RingSummary {
        let bpm = HKUnit.count().unitDivided(by: .minute())
        async let hr = latest(store, .heartRate, bpm)
        async let rhr = latest(store, .restingHeartRate, bpm)
        async let ox = latest(store, .oxygenSaturation, .percent())
        async let hv = latest(store, .heartRateVariabilitySDNN, .secondUnit(with: .milli))
        async let steps = stepsToday(store)
        async let night = lastNight(store)
        var s = RingSummary()
        s.heartRate = await hr
        s.restingHeartRate = await rhr
        s.spo2 = await ox.map { Reading(value: $0.value * 100, date: $0.date) }
        s.hrv = await hv
        s.stepsToday = await steps
        s.lastNight = await night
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

    /// Today's steps from the ring only (the iPhone's own step count isn't added in).
    private static func stepsToday(_ store: HKHealthStore) async -> Double? {
        let today = HKQuery.predicateForSamples(withStart: Calendar.current.startOfDay(for: Date()), end: nil)
        guard let samples = try? await HKSampleQueryDescriptor(
            predicates: [.quantitySample(type: HKQuantityType(.stepCount), predicate: today)], sortDescriptors: []
        ).result(for: store) else { return nil }
        let ring = samples.filter(fromRing)
        return ring.isEmpty ? nil : ring.reduce(0) { $0 + $1.quantity.doubleValue(for: .count()) }
    }

    /// The most recent night from the ring: sleep that ended in the last 24 hours.
    private static func lastNight(_ store: HKHealthStore) async -> Night? {
        let since = HKQuery.predicateForSamples(withStart: Date().addingTimeInterval(-30 * 3600), end: nil)
        guard let samples = try? await HKSampleQueryDescriptor(
            predicates: [.categorySample(type: HKCategoryType(.sleepAnalysis), predicate: since)],
            sortDescriptors: [SortDescriptor(\.startDate)]
        ).result(for: store) else { return nil }
        let ring = samples.filter(fromRing).filter { $0.endDate > Date().addingTimeInterval(-24 * 3600) }
        guard let first = ring.first, let last = ring.max(by: { $0.endDate < $1.endDate }) else { return nil }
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
}

extension TimeInterval {
    /// "7h 32m"
    var hoursMinutes: String {
        let m = Int(self / 60)
        return m >= 60 ? "\(m / 60)h \(m % 60)m" : "\(m)m"
    }
}
