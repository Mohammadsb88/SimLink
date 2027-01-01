#if canImport(Network) && canImport(CoreBluetooth)
import Foundation
import Network
import XCTest
@testable import TetherCore

final class WifiLinkTests: XCTestCase {
    func testEndpointParsingAndDedup() {
        XCTAssertEqual(WifiEndpoints.parse("10.135.215.35:47820"), WifiEndpoints.Endpoint(host: "10.135.215.35", port: 47820))
        XCTAssertEqual(WifiEndpoints.parse("10.135.215.35"), WifiEndpoints.Endpoint(host: "10.135.215.35", port: 47820))
        XCTAssertEqual(WifiEndpoints.parse("[192.168.1.2]:9000")?.text, "192.168.1.2:9000")
        XCTAssertNil(WifiEndpoints.parse(""))
        XCTAssertNil(WifiEndpoints.parse("10.0.0.1:0"))
        XCTAssertNil(WifiEndpoints.parse("10.0.0.1:notaport"))

        let list = WifiEndpoints.parseList(["10.135.215.35:47820", "10.135.215.35", "192.168.43.1:5000", "bad:0"])
        XCTAssertEqual(list.count, 2)
        XCTAssertEqual(list[0].text, "10.135.215.35:47820")
        XCTAssertEqual(list[1].text, "192.168.43.1:5000")
    }

    func testWifiLinkConnectsToLoopbackListenerAndExchangesData() throws {
        let q = DispatchQueue(label: "test.wifilink")
        let listener = try NWListener(using: .tcp)
        let listening = expectation(description: "listener ready")
        let serverGotData = expectation(description: "server received")
        var serverConn: NWConnection?

        listener.stateUpdateHandler = { state in
            if case .ready = state { listening.fulfill() }
        }
        listener.newConnectionHandler = { conn in
            serverConn = conn
            conn.start(queue: q)
            conn.receive(minimumIncompleteLength: 1, maximumLength: 1024) { data, _, _, _ in
                if data == Data("ping-wifi".utf8) {
                    serverGotData.fulfill()
                    conn.send(content: Data("pong-wifi".utf8), completion: .contentProcessed { _ in })
                }
            }
        }
        listener.start(queue: q)
        wait(for: [listening], timeout: 5)
        let port = try XCTUnwrap(listener.port?.rawValue)

        let link = WifiLink(queue: q, log: { _ in })
        let clientReady = expectation(description: "client ready")
        let clientGotData = expectation(description: "client received")
        let clientEnded = expectation(description: "client ended")

        link.onReady = { _, _ in
            clientReady.fulfill()
            link.send(Data("ping-wifi".utf8))
        }
        link.onData = { data in
            if data == Data("pong-wifi".utf8) {
                clientGotData.fulfill()
            }
        }
        link.onEnded = { _ in
            clientEnded.fulfill()
        }

        link.setHints(["127.0.0.1:\(port)"])
        q.async {
            link.start()
            link.kick()
        }

        wait(for: [clientReady, serverGotData, clientGotData], timeout: 5)
        XCTAssertTrue(link.isReady)

        serverConn?.cancel()
        wait(for: [clientEnded], timeout: 5)

        let stopped = expectation(description: "stopped")
        q.async {
            link.stop()
            listener.cancel()
            stopped.fulfill()
        }
        wait(for: [stopped], timeout: 5)
    }

    func testTetherLinkWifiHintUpdatesAndStatusEndpointsDecode() throws {
        final class MemStore: IdentityStore {
            let key = TetherPrivateKey()
            func staticKey() -> TetherPrivateKey { key }
            var peerKey: Data?
            var peerName: String?
            var peripheralID: UUID?
            var wifiHint: String?
        }

        let store = MemStore()
        let link = TetherLink(store: store)
        XCTAssertFalse(link.isPaired)

        let peerPub = TetherPrivateKey().publicKey.x963Representation
        let code = PairingCode(peripheralKey: peerPub, token: Data(repeating: 7, count: 16), deviceName: "TestPhone", wifiHint: "10.135.215.35:47820")
        link.pair(with: code)
        let pairedExpect = expectation(description: "paired")
        link.queue.async {
            XCTAssertEqual(store.wifiHint, "10.135.215.35:47820")
            XCTAssertTrue(link.isPaired)
            pairedExpect.fulfill()
        }
        wait(for: [pairedExpect], timeout: 5)

        link.updateWifiHints(["192.168.43.1:47820"])
        link.appBecameActive()
        let activeExpect = expectation(description: "active")
        link.queue.async { activeExpect.fulfill() }
        wait(for: [activeExpect], timeout: 5)

        let rawStatus = Data(#"{"t":"status","b":{"device":"13T","battery":85,"charging":true,"sims":[],"dialer":true,"helper":{"state":"running","up":true,"down":true},"wifi":true,"adbWifi":false,"wifiEndpoints":["10.135.215.35:47820"]}}"#.utf8)
        let status = try Control.body(StatusBody.self, from: rawStatus)
        XCTAssertEqual(status.wifiEndpoints, ["10.135.215.35:47820"])

        link.unpair()
        let unpairedExpect = expectation(description: "unpaired")
        link.queue.asyncAfter(deadline: .now() + 0.5) {
            XCTAssertNil(store.wifiHint)
            XCTAssertFalse(link.isPaired)
            unpairedExpect.fulfill()
        }
        wait(for: [unpairedExpect], timeout: 5)
    }
}
#endif
