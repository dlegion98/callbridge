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
                guard Pairing.saved != nil else { return }
                if p == .active { Task { await RingSync.shared.sync() } }
                if p == .background { Self.scheduleRefresh() }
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
    @State private var paired = Pairing.saved != nil
    @State private var status = RingSync.lastStatus
    @State private var busy = false
    @State private var scanning = false

    var body: some View {
        VStack(spacing: 20) {
            Spacer()
            Image(systemName: "circle.circle").font(.system(size: 56)).foregroundStyle(.tint)
            Text("Tandem").font(.largeTitle.bold())
            Text("Ring sync").font(.headline).foregroundStyle(.secondary)
            Text(paired
                 ? "Your RingConn data is shared with your Fold automatically."
                 : "On the Fold, open Tandem → Settings → Ring sync → Pair iPhone, then scan the code it shows.")
                .multilineTextAlignment(.center).foregroundStyle(.secondary)

            Button {
                if paired { Task { await syncNow() } } else { scanning = true }
            } label: {
                Text(busy ? "Working…" : paired ? "Sync now" : "Scan")
                    .frame(maxWidth: .infinity).padding(.vertical, 8)
            }
            .buttonStyle(.borderedProminent).disabled(busy)

            Text(status).font(.footnote).multilineTextAlignment(.center).foregroundStyle(.secondary)
            Spacer()
            if paired {
                Button("Unpair", role: .destructive) { Pairing.saved = nil; paired = false; status = "" }
                    .font(.footnote)
            }
        }
        .padding(32)
        .sheet(isPresented: $scanning) {
            QRScanner { code in
                scanning = false
                Task { await pair(code) }
            }
            .ignoresSafeArea()
        }
    }

    private func pair(_ code: String) async {
        guard let p = Pairing.parse(code) else { status = "That isn't a Tandem pairing code"; return }
        Pairing.saved = p
        busy = true
        defer { busy = false }
        do {
            try await RingSync.shared.requestAuthorization()
        } catch {
            status = error.localizedDescription
        }
        await RingSync.shared.enableBackgroundDelivery()
        paired = true
        status = "Syncing…"
        status = await RingSync.shared.sync()
    }

    private func syncNow() async {
        busy = true
        defer { busy = false }
        status = "Syncing…"
        status = await RingSync.shared.sync()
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
