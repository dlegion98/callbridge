import BackgroundTasks
import SwiftUI
import VisionKit

@main
struct TandemApp: App {
    @Environment(\.scenePhase) private var phase
    static let refreshID = "com.dlegion.tandem.refresh"

    init() {
        BGTaskScheduler.shared.register(forTaskWithIdentifier: Self.refreshID, using: nil) { task in
            Self.scheduleRefresh()
            let work = Task { await RingSync.shared.sync(); task.setTaskCompleted(success: true) }
            task.expirationHandler = { work.cancel() }
        }
        if Pairing.saved != nil { Task { await RingSync.shared.enableBackgroundDelivery() } }
    }

    var body: some Scene {
        WindowGroup { ContentView() }
            .onChange(of: phase) { _, p in
                if p == .background, Pairing.saved != nil { Self.scheduleRefresh() }
            }
    }

    /// Picks up the Fold's data even when RingConn on this phone writes nothing new.
    static func scheduleRefresh() {
        let req = BGAppRefreshTaskRequest(identifier: refreshID)
        req.earliestBeginDate = Date(timeIntervalSinceNow: 30 * 60)
        try? BGTaskScheduler.shared.submit(req)
    }
}

struct ContentView: View {
    @Environment(\.scenePhase) private var phase
    @State private var paired = Pairing.saved != nil
    @State private var scanning = false
    @State private var message = ""

    var body: some View {
        Group {
            if paired {
                RingDashboard(onUnpair: { Pairing.saved = nil; RingSync.resetState(); paired = false })
            } else {
                welcome
            }
        }
        .sheet(isPresented: $scanning) {
            QRScanner { code in
                scanning = false
                Task { await pair(code) }
            }
            .ignoresSafeArea()
        }
    }

    private var welcome: some View {
        VStack(spacing: 20) {
            Spacer()
            Image(systemName: "circle.circle").font(.system(size: 56)).foregroundStyle(.tint)
            Text("Tandem").font(.largeTitle.bold())
            Text("Ring sync").font(.headline).foregroundStyle(.secondary)
            Text("On the Fold, open Tandem › Settings › Ring sync › Pair iPhone, then scan the code it shows.")
                .multilineTextAlignment(.center).foregroundStyle(.secondary)
            Button { scanning = true } label: {
                Text("Scan").frame(maxWidth: .infinity).padding(.vertical, 8)
            }
            .buttonStyle(.borderedProminent)
            if !message.isEmpty { Text(message).font(.footnote).foregroundStyle(.secondary) }
            Spacer()
        }
        .padding(32)
    }

    private func pair(_ code: String) async {
        guard let p = Pairing.parse(code) else { message = "That isn't a Tandem pairing code"; return }
        if p != Pairing.saved { RingSync.resetState() }   // new server: start from scratch
        Pairing.saved = p
        try? await RingSync.shared.requestAuthorization()
        await RingSync.shared.enableBackgroundDelivery()
        paired = true
    }
}

/// The main screen once paired: status, today's ring data, last night, the last sync and history.
/// Syncs as soon as it appears and every minute while Tandem stays open.
struct RingDashboard: View {
    let onUnpair: () -> Void
    @Environment(\.scenePhase) private var phase
    @State private var history = RingSync.history
    @State private var summary = RingSummary()
    @State private var syncing = false
    @State private var canWrite = RingSync.shared.canWriteHealth()
    @State private var confirmUnpair = false

    private var last: SyncReport? { history.first }

    var body: some View {
        NavigationStack {
            List {
                statusSection
                if let warn = freshnessWarning { freshnessSection(warn) }
                if !canWrite { healthSection }
                todaySection
                if let n = summary.lastNight { sleepSection(n) }
                if summary.nights.count > 1 { nightsSection }
                if !summary.workouts.isEmpty { workoutsSection }
                if let last, last.ok, last.sentTotal + last.receivedTotal > 0 { lastSyncSection(last) }
                historySection
                Section {
                    Button("Unpair from home server", role: .destructive) { confirmUnpair = true }
                } footer: {
                    Text("Syncs every minute while Tandem is open, when RingConn adds new data, and in the background.")
                }
            }
            .navigationTitle("Ring sync")
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    if syncing { ProgressView() } else {
                        Button { Task { await syncNow() } } label: { Image(systemName: "arrow.triangle.2.circlepath") }
                    }
                }
            }
            .refreshable { await syncNow() }
            .confirmationDialog("Unpair from your home server?", isPresented: $confirmUnpair, titleVisibility: .visible) {
                Button("Unpair", role: .destructive, action: onUnpair)
            } message: {
                Text("Ring data already in Apple Health stays. To sync again, scan Pair iPhone on the Fold.")
            }
        }
        // Sync on open and every minute while the app is in the foreground.
        .task(id: phase) {
            guard phase == .active else { return }
            // New data types were added in an update: ask for just those.
            if await RingSync.shared.needsAuthorization() { try? await RingSync.shared.requestAuthorization() }
            await reload()
            while !Task.isCancelled {
                await syncNow()
                try? await Task.sleep(for: .seconds(60))
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: .ringSyncFinished)) { _ in
            Task { await reload() }
        }
    }

    // MARK: sections

    private var statusSection: some View {
        Section {
            HStack(spacing: 12) {
                Image(systemName: last?.ok == false ? "exclamationmark.triangle.fill" : "checkmark.circle.fill")
                    .font(.title2)
                    .foregroundStyle(last?.ok == false ? .orange : (last == nil ? .secondary : .green))
                VStack(alignment: .leading, spacing: 2) {
                    if let last {
                        Text(last.ok ? "Synced \(last.date.formatted(.relative(presentation: .named)))"
                                     : "Last sync failed \(last.date.formatted(.relative(presentation: .named)))")
                            .font(.headline)
                        Text(last.ok ? (last.route.map { "Via \($0)" } ?? "") : (last.error ?? ""))
                            .font(.subheadline).foregroundStyle(.secondary)
                        if last.ok {
                            Text(last.ringHere ? "Ring data on this iPhone is being shared with the Fold."
                                               : "No RingConn data on this iPhone; receiving from the Fold.")
                                .font(.footnote).foregroundStyle(.secondary)
                        }
                    } else {
                        Text(syncing ? "Syncing…" : "Not synced yet").font(.headline)
                    }
                }
            }
            .padding(.vertical, 4)
        }
    }

    private var healthSection: some View {
        Section {
            Label("Tandem can't save to Apple Health", systemImage: "heart.slash").foregroundStyle(.orange)
            Button("Allow Health access") {
                Task {
                    try? await RingSync.shared.requestAuthorization()
                    canWrite = RingSync.shared.canWriteHealth()
                }
            }
            if let url = URL(string: "x-apple-health://") {
                Link("Open Health › Profile › Apps › Tandem", destination: url)
            }
        } footer: {
            Text("Without it, data from the Fold can't be saved here. If no prompt appears, turn the categories on in the Health app.")
        }
    }

    private var todaySection: some View {
        Section("Today from your ring") {
            if summary.isEmpty {
                Text("No ring data in Apple Health yet.").foregroundStyle(.secondary)
            }
            if let r = summary.heartRate { metric("Heart rate", "heart.fill", .red, "\(Int(r.value)) bpm", r.date) }
            if let r = summary.restingHeartRate { metric("Resting heart rate", "bed.double.fill", .pink, "\(Int(r.value)) bpm", r.date) }
            if let r = summary.spo2 { metric("Blood oxygen", "lungs.fill", .teal, "\(Int(r.value.rounded()))%", r.date) }
            if let r = summary.hrv { metric("HRV", "waveform.path.ecg", .purple, "\(Int(r.value)) ms", r.date) }
            if let s = summary.stepsToday { metric("Steps", "figure.walk", .orange, s.formatted(.number.precision(.fractionLength(0))), nil) }
            if let d = summary.distanceToday {
                metric("Distance", "point.topleft.down.to.point.bottomright.curvepath", .green,
                       Measurement(value: d, unit: UnitLength.meters).formatted(.measurement(width: .abbreviated, usage: .road)), nil)
            }
            if let t = summary.bodyTemperature {
                metric("Temperature", "thermometer.medium", .orange,
                       Measurement(value: t.value, unit: UnitTemperature.celsius).formatted(.measurement(width: .abbreviated)), t.date)
            }
        }
    }

    private func metric(_ title: String, _ icon: String, _ color: Color, _ value: String, _ date: Date?) -> some View {
        HStack {
            Label { Text(title) } icon: { Image(systemName: icon).foregroundStyle(color) }
            Spacer()
            VStack(alignment: .trailing, spacing: 0) {
                Text(value).font(.body.monospacedDigit().weight(.semibold))
                if let date { Text(date.formatted(.relative(presentation: .named))).font(.caption2).foregroundStyle(.secondary) }
            }
        }
    }

    private func sleepSection(_ n: RingSummary.Night) -> some View {
        Section("Last night") {
            HStack {
                Label { Text("Asleep") } icon: { Image(systemName: "moon.zzz.fill").foregroundStyle(.indigo) }
                Spacer()
                Text(n.asleep.hoursMinutes).font(.body.monospacedDigit().weight(.semibold))
            }
            SleepBar(night: n)
            HStack(spacing: 14) {
                legend("Deep", .indigo, n.deep)
                legend("Core", .blue, n.core)
                legend("REM", .cyan, n.rem)
                legend("Awake", .orange, n.awake)
            }
            .font(.caption)
            Text("\(n.start.formatted(date: .omitted, time: .shortened)) – \(n.end.formatted(date: .omitted, time: .shortened))")
                .font(.caption).foregroundStyle(.secondary)
        }
    }

    private func legend(_ name: String, _ color: Color, _ t: TimeInterval) -> some View {
        HStack(spacing: 4) {
            Circle().fill(color).frame(width: 8, height: 8)
            Text("\(name) \(t.hoursMinutes)").foregroundStyle(.secondary)
        }
    }

    /// Shown when RingConn hasn't copied the ring's data into Apple Health for a while.
    private var freshnessWarning: String? {
        guard let latest = summary.ringConnLatest, Date().timeIntervalSince(latest) > 6 * 3600 else { return nil }
        return "RingConn last added ring data to Apple Health \(latest.formatted(.relative(presentation: .named)))."
    }

    private func freshnessSection(_ text: String) -> some View {
        Section {
            Label(text, systemImage: "clock.badge.exclamationmark").foregroundStyle(.orange)
        } footer: {
            Text("Tandem can only share what's in Apple Health. Open RingConn so it syncs with the ring; Tandem picks the new data up within a minute.")
        }
    }

    private var nightsSection: some View {
        Section("Last 7 nights") {
            let longest = max(summary.nights.map(\.asleep).max() ?? 1, 1)
            ForEach(summary.nights, id: \.end) { n in
                HStack(spacing: 10) {
                    Text(n.end.formatted(.dateTime.weekday(.abbreviated).day()))
                        .font(.subheadline).frame(width: 56, alignment: .leading)
                    GeometryReader { g in
                        RoundedRectangle(cornerRadius: 3).fill(.indigo.gradient)
                            .frame(width: max(4, g.size.width * n.asleep / longest))
                    }
                    .frame(height: 10)
                    Text(n.asleep.hoursMinutes).font(.subheadline.monospacedDigit()).frame(width: 64, alignment: .trailing)
                }
            }
            let avg = summary.nights.map(\.asleep).reduce(0, +) / Double(summary.nights.count)
            HStack {
                Text("Average").foregroundStyle(.secondary)
                Spacer()
                Text(avg.hoursMinutes).monospacedDigit().foregroundStyle(.secondary)
            }
            .font(.subheadline)
        }
    }

    private var workoutsSection: some View {
        Section("Workouts this week") {
            ForEach(summary.workouts) { w in
                HStack {
                    Label(w.activity.capitalized, systemImage: Self.workoutIcon(w.activity))
                    Spacer()
                    VStack(alignment: .trailing, spacing: 0) {
                        Text(w.end.timeIntervalSince(w.start).hoursMinutes
                             + (w.kcal.map { " · \(Int($0)) kcal" } ?? ""))
                            .font(.subheadline.monospacedDigit())
                        Text(w.start.formatted(date: .abbreviated, time: .shortened)).font(.caption2).foregroundStyle(.secondary)
                    }
                }
            }
        }
    }

    static func workoutIcon(_ a: String) -> String {
        switch a {
        case "walking": "figure.walk"
        case "running": "figure.run"
        case "cycling": "figure.outdoor.cycle"
        case "swimming": "figure.pool.swim"
        case "hiking": "figure.hiking"
        case "yoga": "figure.yoga"
        case "strength": "figure.strengthtraining.traditional"
        case "hiit": "figure.highintensity.intervaltraining"
        case "elliptical": "figure.elliptical"
        case "rowing": "figure.rower"
        case "dance": "figure.dance"
        default: "figure.mixed.cardio"
        }
    }

    private func lastSyncSection(_ r: SyncReport) -> some View {
        Section("Last sync") {
            if !r.sent.isEmpty {
                ForEach(r.sent.sorted(by: { $0.value > $1.value }), id: \.key) { item in
                    countRow("arrow.up.circle", "Sent", item.key, item.value)
                }
            }
            if !r.received.isEmpty {
                ForEach(r.received.sorted(by: { $0.value > $1.value }), id: \.key) { item in
                    countRow("arrow.down.circle", "Received", item.key, item.value)
                }
            }
        }
    }

    private func countRow(_ icon: String, _ dir: String, _ type: String, _ n: Int) -> some View {
        HStack {
            Label("\(dir): \(SyncReport.names[type] ?? type)", systemImage: icon)
            Spacer()
            Text("\(n)").monospacedDigit().foregroundStyle(.secondary)
        }
        .font(.subheadline)
    }

    private var historySection: some View {
        Section("History") {
            if history.isEmpty { Text("No syncs yet.").foregroundStyle(.secondary) }
            ForEach(history.prefix(15)) { r in
                HStack(alignment: .top) {
                    Image(systemName: r.ok ? "checkmark.circle" : "xmark.circle")
                        .foregroundStyle(r.ok ? .green : .orange)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(r.date.formatted(date: .abbreviated, time: .shortened)).font(.subheadline)
                        Text(r.summary).font(.caption).foregroundStyle(.secondary)
                    }
                }
            }
        }
    }

    // MARK: actions

    private func syncNow() async {
        syncing = true
        _ = await RingSync.shared.sync()
        syncing = false
        await reload()
    }

    private func reload() async {
        history = RingSync.history
        canWrite = RingSync.shared.canWriteHealth()
        summary = await RingSync.shared.summary()
    }
}

/// Last night's stages as one proportional bar.
struct SleepBar: View {
    let night: RingSummary.Night
    var body: some View {
        let parts: [(TimeInterval, Color)] = [(night.deep, .indigo), (night.core + night.asleepOther, .blue),
                                              (night.rem, .cyan), (night.awake, .orange)]
        let total = max(parts.reduce(0) { $0 + $1.0 }, 1)
        GeometryReader { g in
            HStack(spacing: 2) {
                ForEach(Array(parts.enumerated()), id: \.offset) { _, p in
                    if p.0 > 0 {
                        RoundedRectangle(cornerRadius: 3).fill(p.1)
                            .frame(width: max(2, g.size.width * p.0 / total - 2))
                    }
                }
            }
        }
        .frame(height: 14)
    }
}

/// Camera QR scanner (VisionKit). Calls `onCode` once with the first QR it reads.
struct QRScanner: UIViewControllerRepresentable {
    let onCode: (String) -> Void

    func makeUIViewController(context: Context) -> DataScannerViewController {
        let vc = DataScannerViewController(recognizedDataTypes: [.barcode(symbologies: [.qr])],
                                           qualityLevel: .balanced, isHighlightingEnabled: true)
        vc.delegate = context.coordinator
        try? vc.startScanning()
        return vc
    }

    func updateUIViewController(_ vc: DataScannerViewController, context: Context) {}
    func makeCoordinator() -> Coordinator { Coordinator(onCode) }

    final class Coordinator: NSObject, DataScannerViewControllerDelegate {
        let onCode: (String) -> Void
        var done = false
        init(_ onCode: @escaping (String) -> Void) { self.onCode = onCode }

        func dataScanner(_ scanner: DataScannerViewController, didAdd items: [RecognizedItem], allItems: [RecognizedItem]) {
            guard !done else { return }
            for case .barcode(let b) in items {
                if let s = b.payloadStringValue {
                    done = true
                    scanner.stopScanning()
                    onCode(s)
                    return
                }
            }
        }
    }
}
