#if canImport(Network)
import Foundation
import Network

/// Pure endpoint parsing and candidate ordering for Wi-Fi / hotspot TCP links (unit-tested).
public enum WifiEndpoints {
    public static let defaultPort: UInt16 = 47820

    public struct Endpoint: Equatable, Hashable, Sendable {
        public let host: String
        public let port: UInt16

        public init(host: String, port: UInt16 = WifiEndpoints.defaultPort) {
            self.host = host
            self.port = port
        }

        public var text: String { "\(host):\(port)" }
    }

    public static func parse(_ raw: String) -> Endpoint? {
        let s = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !s.isEmpty else { return nil }
        if let idx = s.lastIndex(of: ":"), !s[s.index(after: idx)...].contains("]") {
            let h = String(s[..<idx]).trimmingCharacters(in: CharacterSet(charactersIn: "[]"))
            guard !h.isEmpty, let p = UInt16(s[s.index(after: idx)...]), p > 0 else { return nil }
            return Endpoint(host: h, port: p)
        }
        return Endpoint(host: s, port: defaultPort)
    }

    public static func parseList(_ raw: [String]) -> [Endpoint] {
        var seen = Set<Endpoint>()
        var out: [Endpoint] = []
        for item in raw {
            if let ep = parse(item), seen.insert(ep).inserted { out.append(ep) }
        }
        return out
    }
}
#endif

#if canImport(Network) && canImport(CoreBluetooth)
/// Manages local Wi-Fi / hotspot discovery (`_tether._tcp`) and TCP socket connections on the link queue.
final class WifiLink {
    private let queue: DispatchQueue
    private let log: (String) -> Void
    private var browser: NWBrowser?
    private var active: NWConnection?
    private var probing: NWConnection?
    private var knownHints: [WifiEndpoints.Endpoint] = []
    private var discovered: [NWEndpoint] = []
    private var running = false
    private var retryTimer: DispatchWorkItem?
    private var probeTimer: DispatchWorkItem?
    private var roundRobin = 0

    var onReady: ((NWConnection, String) -> Void)?
    var onData: ((Data) -> Void)?
    var onEnded: ((String) -> Void)?

    var isReady: Bool { active?.state == .ready }

    init(queue: DispatchQueue, log: @escaping (String) -> Void) {
        self.queue = queue
        self.log = log
    }

    func setHints(_ raw: [String]) {
        let eps = WifiEndpoints.parseList(raw)
        if eps != knownHints {
            knownHints = eps
            if running && active == nil && probing == nil { tryConnectSoon(delay: 0.1) }
        }
    }

    func start() {
        guard !running else { return }
        running = true
        startBrowser()
        tryConnectSoon(delay: 0.2)
    }

    func stop() {
        running = false
        retryTimer?.cancel(); retryTimer = nil
        probeTimer?.cancel(); probeTimer = nil
        browser?.cancel(); browser = nil
        probing?.cancel(); probing = nil
        active?.cancel(); active = nil
        discovered.removeAll()
    }

    func closeConnection() {
        probeTimer?.cancel(); probeTimer = nil
        probing?.cancel(); probing = nil
        active?.cancel(); active = nil
    }

    func kick() {
        guard running, active == nil, probing == nil else { return }
        tryConnectSoon(delay: 0.05)
    }

    func send(_ data: Data) {
        guard let conn = active, conn.state == .ready, !data.isEmpty else { return }
        conn.send(content: data, completion: .contentProcessed { [weak self] err in
            if let err, let self, self.active === conn {
                self.log("wifi send failed: \(err.localizedDescription)")
                self.dropActive("wifi send failed")
            }
        })
    }

    private func startBrowser() {
        browser?.cancel()
        let params = NWParameters.tcp
        params.includePeerToPeer = false
        let b = NWBrowser(for: .bonjour(type: "_tether._tcp", domain: nil), using: params)
        b.stateUpdateHandler = { [weak self] st in
            if case .failed(let e) = st { self?.log("wifi browser failed: \(e.localizedDescription)") }
        }
        b.browseResultsChangedHandler = { [weak self] results, _ in
            guard let self else { return }
            self.discovered = results.map(\.endpoint)
            if !self.discovered.isEmpty && self.active == nil && self.probing == nil {
                self.tryConnectSoon(delay: 0.05)
            }
        }
        b.start(queue: queue)
        browser = b
    }

    private func tryConnectSoon(delay: Double) {
        guard running, active == nil, probing == nil else { return }
        retryTimer?.cancel()
        let item = DispatchWorkItem { [weak self] in
            self?.retryTimer = nil
            self?.attemptNext()
        }
        retryTimer = item
        queue.asyncAfter(deadline: .now() + delay, execute: item)
    }

    private func attemptNext() {
        guard running, active == nil, probing == nil else { return }
        var candidates: [(NWEndpoint, String)] = []
        for ep in knownHints {
            if let port = NWEndpoint.Port(rawValue: ep.port) {
                candidates.append((.hostPort(host: .init(ep.host), port: port), ep.text))
            }
        }
        candidates.append(contentsOf: discovered.map { ($0, "bonjour") })
        guard !candidates.isEmpty else {
            tryConnectSoon(delay: 4.0)
            return
        }
        let idx = roundRobin % candidates.count
        roundRobin += 1
        let (endpoint, label) = candidates[idx]
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        tcp.enableKeepalive = true
        tcp.keepaliveIdle = 15
        tcp.keepaliveInterval = 5
        tcp.keepaliveCount = 3
        let params = NWParameters(tls: nil, tcp: tcp)
        let conn = NWConnection(to: endpoint, using: params)
        probing = conn

        probeTimer?.cancel()
        let timeout = DispatchWorkItem { [weak self, weak conn] in
            guard let self, let conn, self.probing === conn else { return }
            self.probing = nil
            conn.cancel()
            self.tryConnectSoon(delay: candidates.count > 1 ? 0.3 : 3.0)
        }
        probeTimer = timeout
        queue.asyncAfter(deadline: .now() + 2.5, execute: timeout)

        conn.stateUpdateHandler = { [weak self, weak conn] state in
            guard let self, let conn else { return }
            switch state {
            case .ready:
                guard self.probing === conn else { conn.cancel(); return }
                self.probeTimer?.cancel(); self.probeTimer = nil
                self.probing = nil
                self.active = conn
                self.log("wifi tcp connected (\(label))")
                self.receiveLoop(conn)
                self.onReady?(conn, label)
            case .failed(let err):
                if self.probing === conn {
                    self.probeTimer?.cancel(); self.probeTimer = nil
                    self.probing = nil
                    conn.cancel()
                    self.tryConnectSoon(delay: candidates.count > 1 ? 0.3 : 3.5)
                } else if self.active === conn {
                    self.dropActive("wifi error: \(err.localizedDescription)")
                }
            case .cancelled:
                if self.probing === conn { self.probing = nil }
                else if self.active === conn { self.dropActive("wifi closed") }
            default:
                break
            }
        }
        conn.start(queue: queue)
    }

    private func receiveLoop(_ conn: NWConnection) {
        conn.receive(minimumIncompleteLength: 1, maximumLength: 16384) { [weak self, weak conn] data, _, isComplete, error in
            guard let self, let conn, self.active === conn else { return }
            if let data, !data.isEmpty {
                self.onData?(data)
            }
            if isComplete || error != nil {
                self.dropActive(error.map { "wifi read: \($0.localizedDescription)" } ?? "wifi eof")
                return
            }
            self.receiveLoop(conn)
        }
    }

    private func dropActive(_ reason: String) {
        guard let conn = active else { return }
        active = nil
        conn.cancel()
        onEnded?(reason)
        if running { tryConnectSoon(delay: 1.5) }
    }
}
#endif
