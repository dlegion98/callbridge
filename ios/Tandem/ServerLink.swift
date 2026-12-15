import CryptoKit
import Foundation

/// The pairing code the server prints and the Fold shows as a QR: "callbridge:" + base64url(JSON).
struct Pairing: Codable, Equatable {
    let hosts: [String]
    let port: Int
    let token: String
    let fp: String

    static func parse(_ code: String) -> Pairing? {
        var body = code.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let prefix = ["tandem:", "callbridge:"].first(where: { body.hasPrefix($0) }) else { return nil }
        body = String(body.dropFirst(prefix.count))
            .replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        body += String(repeating: "=", count: (4 - body.count % 4) % 4)
        guard let data = Data(base64Encoded: body),
              let p = try? JSONDecoder().decode(Pairing.self, from: data),
              !p.hosts.isEmpty, !p.token.isEmpty else { return nil }
        return Pairing(hosts: p.hosts, port: p.port, token: p.token, fp: p.fp.lowercased())
    }

    private static let key = "pairing"
    static var saved: Pairing? {
        get { UserDefaults.standard.data(forKey: key).flatMap { try? JSONDecoder().decode(Pairing.self, from: $0) } }
        set { UserDefaults.standard.set(newValue.flatMap { try? JSONEncoder().encode($0) }, forKey: key) }
    }
}

enum LinkError: LocalizedError {
    case unreachable, unreachableAt([String]), server(String), protocolError
    var errorDescription: String? {
        switch self {
        case .unreachable: "Can't reach your home server (on Wi-Fi or Tailscale)"
        case .unreachableAt(let why): "Can't reach your home server: " + why.joined(separator: "; ")
        case .server(let m): m
        case .protocolError: "Unexpected reply from the home server"
        }
    }
}

/// One short-lived TLS WebSocket to the Tandem server, as a ring-sync-only "iphone" client.
/// The server's self-signed certificate is pinned by the SHA-256 fingerprint from the pairing code.
final class ServerLink: NSObject, URLSessionDelegate {
    private let pairing: Pairing
    private var session: URLSession!
    private var task: URLSessionWebSocketTask?
    private var nextReq = 1
    /// The address that answered, e.g. 192.168.1.249 (home) or 100.x (Tailscale).
    private(set) var host = ""

    private init(_ pairing: Pairing) {
        self.pairing = pairing
        super.init()
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 8
        session = URLSession(configuration: cfg, delegate: self, delegateQueue: nil)
    }

    /// Opens a connection (home address first, then Tailscale), runs `body`, then closes.
    static func with<T>(_ pairing: Pairing, _ body: (ServerLink) async throws -> T) async throws -> T {
        let link = ServerLink(pairing)
        defer { link.close() }
        try await link.open()
        return try await body(link)
    }

    private var certMismatch = false

    private func open() async throws {
        var why: [String] = []
        for host in pairing.hosts {
            let h = host.contains(":") ? "[\(host)]" : host
            guard let url = URL(string: "wss://\(h):\(pairing.port)/") else { continue }
            let t = session.webSocketTask(with: url)
            t.maximumMessageSize = 4 << 20
            t.resume()
            do {
                try await send(t, ["type": "auth", "token": pairing.token, "ring": "iphone"])
                try await send(t, ["type": "ping"])
                let pong = try await withTimeout(6) { try await self.receive(t) }
                guard pong["type"] as? String == "pong" else { throw LinkError.protocolError }
                task = t
                self.host = host
                return
            } catch {
                t.cancel(with: .goingAway, reason: nil)
                why.append("\(host) " + Self.describe(error, certMismatch: certMismatch, task: t))
                certMismatch = false
            }
        }
        throw why.isEmpty ? LinkError.unreachable : LinkError.unreachableAt(why)
    }

    /// Short, readable reason a connection attempt failed.
    private static func describe(_ error: Error, certMismatch: Bool, task: URLSessionWebSocketTask) -> String {
        if certMismatch { return "certificate doesn't match the pairing code (pair again)" }
        if task.closeCode.rawValue == 4003 { return "pairing code rejected (pair again)" }
        if let e = error as? URLError {
            switch e.code {
            case .timedOut: return "timed out"
            case .cannotConnectToHost: return "refused (is the server running?)"
            case .notConnectedToInternet: return "no network (Local Network access off?)"
            case .cannotFindHost, .dnsLookupFailed: return "address not found"
            case .secureConnectionFailed, .serverCertificateUntrusted: return "secure connection failed"
            default: return "error \(e.code.rawValue)"
            }
        }
        if case LinkError.unreachable = error { return "timed out" }
        return (error as NSError).localizedDescription
    }

    func close() {
        task?.cancel(with: .normalClosure, reason: nil)
        session.invalidateAndCancel()
    }

    /// Sends a message and waits for the reply carrying the same "req" id.
    func request(_ msg: [String: Any]) async throws -> [String: Any] {
        guard let t = task else { throw LinkError.unreachable }
        let id = nextReq
        nextReq += 1
        var m = msg
        m["req"] = id
        try await send(t, m)
        return try await withTimeout(30) {
            while true {
                let reply = try await self.receive(t)
                guard reply["req"] as? Int == id else { continue }
                if reply["type"] as? String == "error" {
                    throw LinkError.server(reply["message"] as? String ?? "Server error")
                }
                return reply
            }
        }
    }

    private func send(_ t: URLSessionWebSocketTask, _ msg: [String: Any]) async throws {
        let data = try JSONSerialization.data(withJSONObject: msg)
        try await t.send(.string(String(decoding: data, as: UTF8.self)))
    }

    private func receive(_ t: URLSessionWebSocketTask) async throws -> [String: Any] {
        while true {
            if case .string(let s) = try await t.receive(),
               let obj = try JSONSerialization.jsonObject(with: Data(s.utf8)) as? [String: Any] {
                return obj
            }
        }
    }

    // MARK: certificate pinning

    func urlSession(_ session: URLSession, didReceive challenge: URLAuthenticationChallenge,
                    completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        guard challenge.protectionSpace.authenticationMethod == NSURLAuthenticationMethodServerTrust,
              let trust = challenge.protectionSpace.serverTrust,
              let leaf = (SecTrustCopyCertificateChain(trust) as? [SecCertificate])?.first else {
            return completionHandler(.cancelAuthenticationChallenge, nil)
        }
        let der = SecCertificateCopyData(leaf) as Data
        let fp = SHA256.hash(data: der).map { String(format: "%02x", $0) }.joined()
        if fp == pairing.fp {
            completionHandler(.useCredential, URLCredential(trust: trust))
        } else {
            certMismatch = true
            completionHandler(.cancelAuthenticationChallenge, nil)
        }
    }
}

/// "home Wi-Fi", "Tailscale" or the address itself.
func routeName(_ host: String) -> String {
    let p = host.split(separator: ".").compactMap { Int($0) }
    guard p.count == 4 else { return host }
    if p[0] == 10 || (p[0] == 192 && p[1] == 168) || (p[0] == 172 && (16...31).contains(p[1])) { return "home Wi-Fi" }
    if p[0] == 100 && (64...127).contains(p[1]) { return "Tailscale" }
    return host
}

func withTimeout<T>(_ seconds: Double, _ op: @escaping () async throws -> T) async throws -> T {
    try await withThrowingTaskGroup(of: T.self) { group in
        group.addTask { try await op() }
        group.addTask {
            try await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
            throw LinkError.unreachable
        }
        defer { group.cancelAll() }
        return try await group.next()!
    }
}
