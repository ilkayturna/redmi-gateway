import AVFoundation
import CallKit
import Combine
import Contacts
import CoreLocation
import Foundation
import Network
import UIKit
import UserNotifications

public enum ConnectionState: String {
    case disconnected, connecting, connected, authenticated, failed
}

/// What the person sees about the link to the Redmi.
enum LinkStatus: Equatable {
    case unpaired
    case pairing
    case searching
    case connecting
    case ready
    case offline(String)
    case incompatible(String)
}

/// Which phone carries the conversation right now (the Redmi decides and reports it).
enum AudioLocation: Equatable {
    case redmi
    case movingToIPhone
    case iphone
}

/// The authenticated link to the Redmi (protocol 2, docs/PROTOCOL.md).
///
/// The Redmi is found on the local network with Bonjour, with its Bluetooth hint, or at the
/// last address that worked; a manual address is only used when set under Advanced. Every
/// frame after authentication is sealed, and the Redmi's call and SMS journals are replayed
/// from the last sequence this iPhone has seen.
@MainActor
public final class GatewayConnection: ObservableObject {
    public static let shared = GatewayConnection()

    @Published public private(set) var state: ConnectionState = .disconnected
    @Published private(set) var link: LinkStatus = .searching
    @Published public private(set) var currentCall: GSMCall?
    @Published private(set) var audioLocation: AudioLocation = .redmi
    /// Short, human explanation when the call audio went back to the Redmi on its own.
    @Published var audioNotice: String?
    @Published public var lastCallError: String?
    @Published var pairingError: String?
    @Published private(set) var compatibility: ProtocolCompatibility = .supported
    @Published private(set) var gatewayDevice: String?
    @Published private(set) var gatewayAppVersion: String?
    @Published private(set) var remoteDiagnostics: String?
    @Published private(set) var logs: [String] = []
    @Published private(set) var isWiFiConnected = false
    @Published private(set) var isNetworkViable = false
    @Published private(set) var pairing: GatewayPairing?
    /// True while the Keychain could not be opened because this iPhone has not been unlocked since
    /// it restarted. The pairing is still there; it is read again as soon as the iPhone is unlocked,
    /// and until then nothing treats this iPhone as unpaired.
    @Published private(set) var pairingLocked = false
    /// A second call ringing during the current one.
    @Published private(set) var waitingCall: GSMCall?
    /// Every call the Redmi holds (the `calls` event, Redmi 2.0.12): a call on hold, the conference
    /// a merge built. Empty for an older Redmi and when no call is left. Kept when the link drops,
    /// because the calls go on on the Redmi; the next authentication brings a fresh list.
    @Published private(set) var calls: [GatewayCallInfo] = []
    /// The network is building a conference (~20 s after merge_calls).
    @Published private(set) var callsMerging = false
    @Published private(set) var callsPrimaryId: String?

    public var onCallEvent: ((CallEventMessage) -> Void)?
    public var connectedHost: String { currentHost }
    /// Key for this connection's sealed call audio; nil until authenticated.
    private(set) var mediaKey: Data?

    /// A locked Keychain counts as paired: showing the pairing screen then would ask for a code
    /// the person does not need, for a pairing that is only waiting for the first unlock.
    public var isPaired: Bool { pairing != nil || pairingLocked }
    public var isAuthenticated: Bool { state == .authenticated }
    /// The healthy resting state: the network link sleeps on purpose while the app is off screen,
    /// and the paired Redmi is still in touch over Bluetooth, which wakes this iPhone for calls and
    /// messages. Views that show it also observe BLECentralManager so they follow the Bluetooth link.
    var restsOnBluetooth: Bool {
        link == .searching && pairing != nil && BLECentralManager.shared.isConnected
    }
    var isIPhoneAudioConfirmed: Bool { audioLocation == .iphone }

    private let kLastHost = "gateway_ip"
    private let kLastPort = "gateway_port"
    private let kManualHost = "manual_gateway_ip"
    private let kManualPort = "manual_gateway_port"
    private let kLegacyToken = "pairing_token"
    private let kKnownAddresses = "gateway_addresses"

    /// How long the socket is held after the app leaves the screen. iOS grants about half a minute
    /// of background execution, and this stays inside it: long enough to press "iPhone'a aktar" on
    /// the Redmi after putting the iPhone down, short enough that nothing runs while it sleeps.
    private static let backgroundGrace: TimeInterval = 25

    /// A Redmi address to try. The Redmi can have several at once (Wi-Fi, its own hotspot, VPN).
    private struct Endpoint: Hashable {
        let host: String
        let port: Int
    }

    private let urlSession: URLSession = {
        let config = URLSessionConfiguration.default
        config.timeoutIntervalForRequest = 8
        config.waitsForConnectivity = false
        return URLSession(configuration: config)
    }()
    private var webSocketTask: URLSessionWebSocketTask?
    /// Addresses the Redmi was seen at, newest first; all are tried together on every connect.
    private var candidates: [Endpoint] = []
    /// Connection attempts still waiting for the Redmi's hello; the first to answer wins.
    private var attempts: [(task: URLSessionWebSocketTask, endpoint: Endpoint)] = []
    private var channel: SecureChannel?
    private var serverNonce: Data?
    private var clientNonce: Data?
    private var currentHost = ""
    private var currentPort = 8787
    private var pendingPairCode: String?
    private var pairClientId = ""
    private var migratingLegacyCode = false
    private var ignoredHosts = Set<String>()
    private var started = false
    private var reconnectAttempt = 0
    /// True once the current reconnect cycle has had all attempts fail (or found no endpoints).
    /// Cleared on a fresh reconnect or once a Redmi answers; lets the push ring watchdog distinguish
    /// an unreachable Redmi from a connection still in flight.
    private(set) var hasFailedConnectAttempt = false
    private var reconnectTask: Task<Void, Never>?
    private var pingTask: Task<Void, Never>?
    private var pingUsingCallCadence = false
    private var syncCallsHasMore = false
    private var smsTimeouts: [String: Task<Void, Never>] = [:]
    /// Retried sends waiting for the next journal sync before they may go out again; see retrySms.
    private var smsRetriesAfterSync = Set<String>()
    /// New sends made while the link was down (a notification reply); see sendSms(waitForLink:).
    private var smsAwaitingLink: [(requestId: String, recipient: String, message: String)] = []
    /// A background catch-up holds the link until its SMS results are in; see finishCatchUp.
    private var closeAfterSmsResults = false
    /// A decline or hang-up that reached neither link; see keepCallCommand.
    private var pendingCallCommand: (action: String, callId: String, at: Date)?
    /// When this iPhone last ran a "carry the call audio" request.
    ///
    /// The Redmi broadcasts the request on every authenticated socket, and this iPhone genuinely
    /// holds more than one for a moment while it reconnects. Measured on 17.10.2026 at 14:10: the
    /// single request the Redmi sent reached the app three times, and every copy ran the whole
    /// transfer again - audio_start, engine start, an audio route change and dropped downlink
    /// frames - so one 1.9 s handover was really three competing starts. An identical request that
    /// arrives within two seconds of the last one is now ignored; the Redmi re-sends a kept
    /// request only after a real reconnect, which takes longer than this window.
    private var lastTransferRequestAt: Date?
    /// Call commands waiting for their ack, oldest first; see startControlWatchdog.
    private var controlWatchdogs: [(key: String, action: String, task: Task<Void, Never>)] = []
    private var lastPathSignature = ""
    private var catchUpTask: UIBackgroundTaskIdentifier = .invalid
    private var closeAfterCatchUp = false
    /// The bounded grace that keeps the socket alive just after the app leaves the screen.
    private var idleLinkTask: UIBackgroundTaskIdentifier = .invalid
    /// What woke the app, and when, for the wake latency line.
    private var wakeAt: Date?
    private var wakeReason: String?
    /// VoIP push token (PushKit); sent to the Redmi for calls while this iPhone is away.
    private var pushToken: String?
    private var alertPushToken: String?
    /// When each of the Redmi's calls became active, for the call timer: with two calls the primary
    /// call changes (a second call, a swap, a conference) and the timer must stay with its own call.
    private var connectedAtByCallId: [String: Date] = [:]

    let discovery = NWGatewayDiscovery()
    private let pathMonitor = NWPathMonitor()
    private var history: HistoryStore { HistoryStore.shared }

    private init() {
        let defaults = UserDefaults.standard
        currentHost = defaults.string(forKey: kLastHost) ?? ""
        let port = defaults.integer(forKey: kLastPort)
        currentPort = port > 0 ? port : 8787
        for entry in defaults.stringArray(forKey: kKnownAddresses) ?? [] {
            let parts = entry.split(separator: "|", maxSplits: 1).map(String.init)
            if parts.count == 2, let entryPort = Int(parts[1]) {
                candidates.append(Endpoint(host: parts[0], port: entryPort))
            }
        }
        if !currentHost.isEmpty, !candidates.contains(Endpoint(host: currentHost, port: currentPort)) {
            candidates.insert(Endpoint(host: currentHost, port: currentPort), at: 0)
        }
        switch PairingKeychain.read() {
        case .found(let stored): pairing = stored
        case .absent: break
        case .locked: pairingLocked = true
        }
        link = (pairing == nil && !pairingLocked) ? .unpaired : .searching
        installTelemetryObservers()

        discovery.onEndpointFound = { [weak self] host, port, deviceId in
            Task { @MainActor [weak self] in self?.endpointsFound([host], port: port, deviceId: deviceId, source: "Bonjour") }
        }
        let ble = BLECentralManager.shared
        ble.onEndpointHint = { [weak self] hosts, port, deviceId in
            Task { @MainActor [weak self] in self?.endpointsFound(hosts, port: port, deviceId: deviceId, source: "Bluetooth") }
        }
        ble.onStateUpdate = { [weak self] update in
            Task { @MainActor [weak self] in self?.applyBluetoothCallState(update) }
        }
        setupPathMonitoring()
        setupLifecycleObservers()
    }

    // MARK: - Start, pairing and reset

    /// Called at launch. Carries a protocol 1 pairing code into a keyed pairing automatically.
    func start() {
        guard !started else { return }
        started = true
        if pairingLocked { log("Pairing locked until the first unlock after a restart; waiting for it") }
        // Sends saved as pending by an earlier run lost their result window with that run.
        for pending in history.expirePendingSends(timeout: Self.smsResultTimeout) {
            startSmsTimeout(requestId: pending.requestId, after: pending.remaining)
        }
        if pairing == nil, !pairingLocked, let legacy = UserDefaults.standard.string(forKey: kLegacyToken),
           !legacy.trimmingCharacters(in: .whitespaces).isEmpty {
            // Builds up to 1.0 (33) stored the Redmi's code; it is still valid until the
            // first keyed pairing, so the update needs no action from the person.
            pendingPairCode = legacy.uppercased()
            migratingLegacyCode = true
            link = .pairing
            log("Moving the existing pairing to protocol 2")
        }
        if let pairing { history.bind(gatewayId: pairing.gatewayId) }
        installContactsSyncObserver()
        discovery.start()
        BLECentralManager.shared.start()
        guard pairing != nil || pendingPairCode != nil else { return }
        connectToBestEndpoint()
    }

    /// Pair with the six-character code shown on the Redmi.
    func pair(code: String) {
        let clean = code.uppercased().filter { $0.isLetter || $0.isNumber }
        guard clean.count == 6 else {
            pairingError = "Kod 6 karakterdir."
            return
        }
        pairingError = nil
        pendingPairCode = clean
        migratingLegacyCode = false
        ignoredHosts.removeAll()
        link = .pairing
        discovery.start()
        BLECentralManager.shared.start()
        connectToBestEndpoint()
    }

    /// Forget this Redmi on both phones. History from it is removed from the iPhone.
    func unpair() {
        if state == .authenticated { send(["type": "unpair"]) }
        if let gatewayId = pairing?.gatewayId { clearLastSyncedContactsDigest(for: gatewayId) }
        contactsSyncDebounceTask?.cancel()
        contactsSyncDebounceTask = nil
        abortContactsSync()
        PairingKeychain.delete()
        UserDefaults.standard.removeObject(forKey: kLegacyToken)
        pairing = nil
        pairingLocked = false
        pendingPairCode = nil
        history.reset()
        BLECentralManager.shared.forgetGateway()
        CallWakeMonitor.shared.refresh()
        cancelReconnect()
        closeSocket()
        link = .unpaired
        log("Pairing removed")
    }

    /// Reads the pairing again when the Keychain was locked at the last read.
    ///
    /// Called when iOS reports that protected data is available, and before anything that needs
    /// the key (a Bluetooth state, a VoIP push, a beacon wake, the app opening): a suspended app
    /// does not receive the unlock notification, so it would otherwise stay without its pairing
    /// until the next launch. Cheap when nothing was locked.
    func reloadPairingIfLocked(reason: String) {
        guard pairingLocked else { return }
        switch PairingKeychain.read() {
        case .locked:
            return
        case .absent:
            pairingLocked = false
            if pendingPairCode == nil { link = .unpaired }
            log("Keychain readable after the unlock (\(reason)); no pairing stored")
        case .found(let stored):
            pairingLocked = false
            pairing = stored
            log("Pairing read after the unlock (\(reason))")
            history.bind(gatewayId: stored.gatewayId)
            CallWakeMonitor.shared.refresh()
            guard started else { return }
            // Exactly what a launch with a readable pairing does, through the wake path: Bluetooth
            // reads the call state again, now with the key, and the link connects, fetches what
            // was missed and goes back to sleep in the background.
            discovery.start()
            BLECentralManager.shared.start()
            catchUp(reason: "pairing unlocked")
        }
    }

    func setManualAddress(host: String, port: Int) {
        let clean = host.trimmingCharacters(in: .whitespacesAndNewlines)
        let defaults = UserDefaults.standard
        if clean.isEmpty {
            defaults.removeObject(forKey: kManualHost)
            defaults.removeObject(forKey: kManualPort)
        } else {
            defaults.set(clean, forKey: kManualHost)
            defaults.set(port, forKey: kManualPort)
        }
        reconnectNow(reason: "manual address")
    }

    var manualAddress: (host: String, port: Int)? {
        let defaults = UserDefaults.standard
        guard let host = defaults.string(forKey: kManualHost), !host.isEmpty else { return nil }
        let port = defaults.integer(forKey: kManualPort)
        return (host, port > 0 ? port : 8787)
    }

    /// Reconnect immediately (app foregrounded, Bluetooth woke the app, network changed).
    func reconnectNow(reason: String) {
        guard pairing != nil || pendingPairCode != nil else { return }
        guard state != .authenticated, webSocketTask == nil else { return }
        log("Reconnecting: \(reason)")
        reconnectAttempt = 0
        hasFailedConnectAttempt = false
        connectToBestEndpoint()
    }

    /// Tries every known address of the Redmi at once (manual address first); the first one
    /// that answers wins. A stale address can never hold up a fresh one.
    private func connectToBestEndpoint() {
        var list: [Endpoint] = []
        if let manual = manualAddress { list.append(Endpoint(host: manual.host, port: manual.port)) }
        list += networkRouter
        list += candidates
        race(list)
    }

    /// The router of the network the iPhone is on. On the Redmi's hotspot that router is the Redmi,
    /// so this finds it with no saved address, no Bonjour and no Bluetooth. On 30.10.2026 08:06 the
    /// hotspot was up, Bluetooth was broken and the hotspot's address was not among the saved ones:
    /// the iPhone rang, had no way to the Redmi and the answer was refused. Any other router simply
    /// does not answer on this port, and only an address that answers is remembered.
    private var networkRouter: [Endpoint] {
        pathMonitor.currentPath.gateways.compactMap { gateway in
            guard case let .hostPort(host, _) = gateway, case let .ipv4(ip) = host else { return nil }
            var address = "\(ip)"
            if let percent = address.firstIndex(of: "%") { address = String(address[..<percent]) }
            return Endpoint(host: address, port: currentPort)
        }
    }

    private func endpointsFound(_ hosts: [String], port: Int, deviceId: String?, source: String) {
        if let pairing, let deviceId, !deviceId.isEmpty, deviceId != pairing.gatewayId { return }
        let found = hosts.filter { !$0.isEmpty && !ignoredHosts.contains($0) }.map { Endpoint(host: $0, port: port) }
        guard !found.isEmpty else { return }
        let fresh = found.contains { !candidates.contains($0) }
        remember(found)
        guard pairing != nil || pendingPairCode != nil, state != .authenticated, webSocketTask == nil else { return }
        if fresh { log("Redmi address found via \(source)") }
        // Joins a race in progress, or starts one.
        race(found + candidates)
    }

    private func remember(_ endpoints: [Endpoint]) {
        for endpoint in endpoints.reversed() {
            candidates.removeAll { $0 == endpoint }
            candidates.insert(endpoint, at: 0)
        }
        if candidates.count > 10 { candidates.removeLast(candidates.count - 10) }
        UserDefaults.standard.set(candidates.map { "\($0.host)|\($0.port)" }, forKey: kKnownAddresses)
    }

    // MARK: - Socket

    private func race(_ list: [Endpoint]) {
        guard webSocketTask == nil else { return }
        cancelReconnect()
        var seen = Set<Endpoint>()
        let unique = list.filter { seen.insert($0).inserted && !ignoredHosts.contains($0.host) }
        let local = unique.filter { !Self.isVpnAddress($0.host) }
        let vpn = unique.filter { Self.isVpnAddress($0.host) }
        for endpoint in local.prefix(6) where !attempts.contains(where: { $0.endpoint == endpoint }) {
            startAttempt(endpoint)
        }
        // Away from home the Redmi is reached through the VPN (Tailscale); at home the direct
        // path should win, so VPN addresses start a moment later.
        for endpoint in vpn.prefix(2) where !attempts.contains(where: { $0.endpoint == endpoint }) {
            if attempts.isEmpty {
                startAttempt(endpoint)
            } else {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) {
                    Task { @MainActor in
                        let connection = GatewayConnection.shared
                        guard connection.webSocketTask == nil, connection.state != .authenticated,
                              !connection.attempts.contains(where: { $0.endpoint == endpoint }) else { return }
                        connection.startAttempt(endpoint)
                    }
                }
            }
        }
        state = .connecting
        if attempts.isEmpty {
            hasFailedConnectAttempt = true
            if link != .pairing { link = .searching }
            scheduleReconnect()
            return
        }
        if link != .pairing { link = .connecting }
        // An address that does not answer can keep "connecting" for a long time. Say what is
        // wrong while the attempts go on; the first one that answers still wins.
        connectHint += 1
        let hint = connectHint
        DispatchQueue.main.asyncAfter(deadline: .now() + 6) {
            Task { @MainActor in
                let connection = GatewayConnection.shared
                guard connection.connectHint == hint, connection.link == .connecting,
                      connection.state != .authenticated else { return }
                connection.link = .offline(connection.unreachableReason)
            }
        }
    }

    private var connectHint = 0

    /// Why the Redmi cannot be reached, in terms of what to do. The iPhone has no mobile service of
    /// its own, so without Wi-Fi it is offline; with Wi-Fi and the Redmi still in Bluetooth range,
    /// the two phones are almost always on different networks.
    var unreachableReason: String {
        guard isNetworkViable else { return "Wi-Fi yok · Redmi'nin hotspot'una bağlan" }
        if BLECentralManager.shared.isConnected {
            return "Redmi başka bir ağda · iPhone'u Redmi'nin Wi-Fi'ına ya da hotspot'una bağla"
        }
        return "Redmi'ye ulaşılamıyor"
    }

    /// Tailscale and similar VPNs use the shared address space 100.64.0.0/10.
    /// The link runs through the VPN (away from home); the audio side is more patient there.
    var isRemoteLink: Bool { Self.isVpnAddress(currentHost) }

    static func isVpnAddress(_ host: String) -> Bool {
        let parts = host.split(separator: ".").compactMap { Int($0) }
        return parts.count == 4 && parts[0] == 100 && (64...127).contains(parts[1])
    }

    private func startAttempt(_ endpoint: Endpoint) {
        let host = endpoint.host.contains(":") && !endpoint.host.hasPrefix("[") ? "[\(endpoint.host)]" : endpoint.host
        guard let url = URL(string: "ws://\(host):\(endpoint.port)") else { return }
        let task = urlSession.webSocketTask(with: url)
        task.maximumMessageSize = 1 << 20
        attempts.append((task, endpoint))
        task.resume()
        task.receive { [weak self] result in
            Task { @MainActor [weak self] in self?.attemptAnswered(task, endpoint: endpoint, result: result) }
        }
    }

    private func attemptAnswered(_ task: URLSessionWebSocketTask, endpoint: Endpoint,
                                 result: Result<URLSessionWebSocketTask.Message, Error>) {
        guard let index = attempts.firstIndex(where: { $0.task === task }) else { return }
        attempts.remove(at: index)
        switch result {
        case .success(let message):
            guard webSocketTask == nil else {
                task.cancel(with: .goingAway, reason: nil)
                return
            }
            // The first Redmi address to answer wins; the other attempts end here.
            for other in attempts { other.task.cancel(with: .goingAway, reason: nil) }
            attempts.removeAll()
            webSocketTask = task
            currentHost = endpoint.host
            currentPort = endpoint.port
            if !candidates.contains(endpoint), networkRouter.contains(endpoint) {
                log("Redmi address found via the network's router")
            }
            remember([endpoint])
            switch message {
            case .string(let text): handleFrame(text)
            case .data(let data): handleFrame(String(decoding: data, as: UTF8.self))
            @unknown default: break
            }
            if webSocketTask === task { receive(on: task) }
        case .failure:
            guard attempts.isEmpty, webSocketTask == nil else { return }
            hasFailedConnectAttempt = true
            state = .failed
            switch link {
            case .unpaired, .incompatible, .pairing: break
            default: link = .offline(unreachableReason)
            }
            scheduleReconnect()
        }
    }

    private func closeSocket() {
        authenticatedAt = nil
        lastFrameAt = nil
        stopTelemetry()
        abortContactsSync()
        contactsSyncUnsupported = false
        for attempt in attempts { attempt.task.cancel(with: .goingAway, reason: nil) }
        attempts.removeAll()
        pingTask?.cancel()
        pingTask = nil
        pingUsingCallCadence = false
        webSocketTask?.cancel(with: .goingAway, reason: nil)
        webSocketTask = nil
        channel = nil
        mediaKey = nil
        serverNonce = nil
        clientNonce = nil
        if state != .disconnected { state = .disconnected }
    }

    /// After a network change an authenticated socket may be dead without knowing it yet.
    private func validateLink() {
        probeLink(deadline: isRemoteLink ? 5 : 3, reason: "link check")
    }

    private var probeCounter = 0
    private var lastAnsweredProbe = 0
    /// Missed probes in a row while call audio still arrived; logged on the first and every 15th.
    private var probeMissesWithAudio = 0

    /// Pings the Redmi and drops the socket when no pong arrives within `deadline` seconds.
    ///
    /// A plain ping only fails when TCP gives up. On 29.10.2026 21:34 the Redmi's Wi-Fi stalled
    /// and reconnected within 5 s, but this side noticed the dead socket 7 s after the last frame,
    /// so the call audio stayed on the Redmi for 9 s. A missing pong is the earliest sign.
    private func probeLink(deadline: Double, reason: String) {
        guard let task = webSocketTask, state == .authenticated else { return }
        probeCounter += 1
        let probe = probeCounter
        task.sendPing { error in
            Task { @MainActor in
                let connection = GatewayConnection.shared
                if probe > connection.lastAnsweredProbe {
                    connection.lastAnsweredProbe = probe
                    connection.probeMissesWithAudio = 0
                }
                if error != nil { connection.handleDrop(task) }
            }
        }
        Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(deadline * 1_000_000_000))
            guard let self, self.lastAnsweredProbe < probe, self.webSocketTask === task,
                  self.state == .authenticated else { return }
            // The control socket is TCP: after a burst of loss it can stall for seconds while the
            // call audio, on UDP, already flows again. The Redmi keeps the audio here as long as
            // frames arrive (CallAudioRelay.onControlLinkLost), and dropping the socket stops the
            // engine, so a slow pong must not cut a working conversation. A link with no audio
            // either is the dead one.
            if let age = AudioEngine.shared.secondsSinceDownlink, age < 1.0 {
                self.probeMissesWithAudio += 1
                if self.probeMissesWithAudio % 15 == 1 {
                    self.log("Link probe (\(reason)): no answer in \(Int(deadline * 1000)) ms but call audio " +
                             "still arrives; keeping the link (\(self.probeMissesWithAudio) in a row)")
                }
                return
            }
            self.log("Link probe (\(reason)): no answer in \(Int(deadline * 1000)) ms; reconnecting")
            self.handleDrop(task)
        }
    }

    private func receive(on task: URLSessionWebSocketTask) {
        task.receive { [weak self] result in
            Task { @MainActor [weak self] in
                guard let self, self.webSocketTask === task else { return }
                switch result {
                case .success(let message):
                    switch message {
                    case .string(let text): self.handleFrame(text)
                    case .data(let data): self.handleFrame(String(decoding: data, as: UTF8.self))
                    @unknown default: break
                    }
                    if self.webSocketTask === task { self.receive(on: task) }
                case .failure:
                    self.handleDrop(task)
                }
            }
        }
    }

    private func handleDrop(_ task: URLSessionWebSocketTask) {
        guard webSocketTask === task else { return }
        let wasAuthenticated = state == .authenticated
        closeSocket()
        state = .failed
        if wasAuthenticated {
            log("Connection to Redmi lost")
            CallKitManager.shared.handleGatewayLinkLost()
        }
        audioLocation = .redmi
        switch link {
        case .unpaired, .incompatible: return
        case .pairing: break
        default: link = .offline(unreachableReason)
        }
        scheduleReconnect()
    }

    private func scheduleReconnect(delay custom: Double? = nil) {
        guard pairing != nil || pendingPairCode != nil else { return }
        // In the background only a call justifies reconnecting; Bluetooth covers the rest. A call
        // CallKit shows counts even before the link knows it: a ring from an Apple push has no
        // current call yet, and giving up after one failed attempt left it ringing with no way to
        // learn that the caller had hung up.
        let callInProgress = currentCall != nil || CallKitManager.shared.hasCalls
        guard UIApplication.shared.applicationState != .background || callInProgress else {
            log("Reconnect not scheduled: in the background without a call")
            return
        }
        cancelReconnect()
        // During a call every second without the link is a second of the conversation on the
        // Redmi in the pocket: retry within half a second, never more than 2 s apart. Otherwise
        // back off as before so an absent Redmi costs no battery.
        let delay = custom ?? (callInProgress
            ? min(0.5 * Double(reconnectAttempt + 1), 2)
            : min(Double(1 << min(reconnectAttempt + 1, 5)), 30))
        reconnectTask = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(delay * 1_000_000_000))
            guard let self, !Task.isCancelled, self.state != .authenticated else { return }
            self.reconnectAttempt += 1
            self.discovery.start()
            BLECentralManager.shared.start()
            BLECentralManager.shared.refreshDeviceInfo()
            self.connectToBestEndpoint()
        }
    }

    private func cancelReconnect() {
        reconnectTask?.cancel()
        reconnectTask = nil
    }

    private var isCallActiveForLink: Bool {
        currentCall != nil || CallKitManager.shared.hasCalls
    }

    /// Keeps ping and telemetry timers matched to call activity:
    /// 2 s ping / 5 s telemetry during a call; 15 s ping / 30 s fallback telemetry while idle.
    func updateCallCadence() {
        guard state == .authenticated else { return }
        let callActive = isCallActiveForLink
        if callActive, contactsSyncState != nil {
            log("Contacts sync: aborted because a call started")
            abortContactsSync()
        }
        let changed = callActive != pingUsingCallCadence || callActive != telemetryUsingCallCadence
        if callActive != pingUsingCallCadence {
            startPing()
        }
        updateTelemetryTimer()
        if changed {
            telemetryTick()
            if !callActive {
                if UIApplication.shared.applicationState == .active {
                    maybeSyncContacts(reason: "call ended")
                } else {
                    enterBackground()
                }
            }
        }
    }

    private func startPing() {
        pingTask?.cancel()
        let callCadence = isCallActiveForLink
        pingUsingCallCadence = callCadence
        let intervalNs: UInt64 = callCadence ? 2_000_000_000 : 15_000_000_000
        pingTask = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: intervalNs)
                guard let self, !Task.isCancelled, let task = self.webSocketTask,
                      self.state == .authenticated else { return }
                if self.isCallActiveForLink {
                    // In a call a dead socket costs the conversation; find it within seconds. The
                    // deadline is generous for a local link (pongs take tens of ms) so a slow
                    // moment never cuts working audio.
                    self.probeLink(deadline: self.isRemoteLink ? 5 : 3, reason: "call")
                    if !callCadence {
                        self.startPing()
                        return
                    }
                } else {
                    if callCadence {
                        self.startPing()
                        return
                    }
                    task.sendPing { error in
                        guard error != nil else { return }
                        Task { @MainActor in GatewayConnection.shared.handleDrop(task) }
                    }
                }
            }
        }
    }

    // MARK: - Frames

    private func handleFrame(_ text: String) {
        lastFrameAt = Date()
        guard let object = (try? JSONSerialization.jsonObject(with: Data(text.utf8))) as? [String: Any] else { return }
        if let channel {
            guard object["t"] as? String == "s",
                  let counter = (object["c"] as? NSNumber)?.uint64Value,
                  let body = object["d"] as? String,
                  let plain = channel.open(counter: counter, data: body),
                  let inner = (try? JSONSerialization.jsonObject(with: plain)) as? [String: Any],
                  let type = inner["type"] as? String else {
                log("Dropped a frame that failed authentication")
                return
            }
            dispatch(type: type, data: plain)
        } else if let type = object["type"] as? String {
            // Before authentication only the handshake travels in clear text.
            guard ["hello", "pair_result", "auth_result", "error"].contains(type) else { return }
            dispatch(type: type, data: Data(text.utf8))
        }
    }

    private func decode<T: Decodable>(_ type: T.Type, _ data: Data) -> T? {
        try? JSONDecoder().decode(type, from: data)
    }

    private func dispatch(type: String, data: Data) {
        switch type {
        case "hello":
            if let hello = decode(HelloMessage.self, data) { handleHello(hello) }
        case "pair_result":
            if let result = decode(PairResultMessage.self, data) { handlePairResult(result) }
        case "auth_result":
            if let result = decode(AuthResultMessage.self, data) { handleAuthResult(result) }
        case "call":
            if let event = decode(CallEventMessage.self, data) { applyCallEvent(event) }
        case "calls":
            if let list = decode(CallsMessage.self, data) {
                applyCalls(list)
            } else {
                log("Dropped a calls list that could not be read")
            }
        case "state":
            if let response = decode(StateResponseMessage.self, data) { handleStateResponse(response) }
        case "ack":
            if let ack = decode(AckMessage.self, data) {
                // Report parts and contact sync parts have acks of their own; call command watchdogs never see them.
                if ack.action == "client_diag" {
                    DiagnosticsOutbox.shared.handleAck(ack)
                } else if ack.action == "contacts_sync" {
                    handleContactsSyncAck(ack)
                } else {
                    handleAck(ack)
                }
            }
        case "audio_ready":
            if let ready = decode(AudioReadyMessage.self, data) {
                CallKitManager.shared.handleAudioReady(session: ready.session, port: ready.port,
                                                      key: ready.sealed == true ? mediaKey : nil,
                                                      redundancy: ready.redundancy ?? 0)
            }
        case "audio_state":
            if let audio = decode(AudioStateMessage.self, data) { handleAudioState(audio) }
        case "sync_calls":
            if let sync = decode(SyncCallsMessage.self, data) {
                // Entries the Redmi already announced through Apple are not announced twice.
                let pushed = decode(JournalPushMarks.self, data)?.ids ?? []
                Notifier.shared.post(missed: history.applyCallSync(sync.items, lastSeq: sync.lastSeq, pushed: pushed),
                                     pushed: pushed)
                syncCallsHasMore = sync.hasMore
            }
        case "sync_sms":
            if let sync = decode(SyncSmsMessage.self, data) {
                let pushed = decode(JournalPushMarks.self, data)?.ids ?? []
                Notifier.shared.post(sms: history.applySmsSync(sync.items, lastSeq: sync.lastSeq, pushed: pushed),
                                     pushed: pushed)
                if sync.hasMore || syncCallsHasMore {
                    requestSync()
                } else {
                    resendRetriedSms()
                    transmitSmsAwaitingLink()
                    finishCatchUp()
                    maybeSyncContacts(reason: "after sync")
                }
            }
        case "call_log":
            if let push = decode(CallLogPush.self, data) {
                let pushed = decode(JournalPushMarks.self, data)?.ids ?? []
                Notifier.shared.post(missed: history.applyCallPush(push.item, pushed: pushed), pushed: pushed)
                // The icon follows live entries too, not only the end of a sync.
                Notifier.shared.updateBadge()
            }
        case "sms":
            if let push = decode(SmsPush.self, data) {
                let pushed = decode(JournalPushMarks.self, data)?.ids ?? []
                Notifier.shared.post(sms: history.applySmsPush(push.item, pushed: pushed), pushed: pushed)
                Notifier.shared.updateBadge()
            }
        case "call_waiting":
            if let waiting = decode(CallWaitingMessage.self, data) { handleWaiting(waiting) }
        case "sms_send_result":
            if let result = decode(SmsSendResultMessage.self, data), let requestId = result.requestId {
                if !result.success, smsRetriesAfterSync.contains(requestId) {
                    // The first attempt is reported failed while its retry waits for the journal
                    // check: nothing went out, so the retry goes ahead as planned.
                    log("SMS send failed: \(result.error ?? "unknown"); its retry goes ahead")
                } else {
                    smsTimeouts.removeValue(forKey: requestId)?.cancel()
                    // A success for a retry still waiting for its journal check settles it, and
                    // the message is not sent a second time.
                    smsRetriesAfterSync.remove(requestId)
                    history.completePending(requestId: requestId, success: result.success)
                    if !result.success { log("SMS send failed: \(result.error ?? "unknown")") }
                    closeLinkIfSmsSettled()
                }
            }
        case "diagnostics_result":
            if let object = try? JSONSerialization.jsonObject(with: data),
               let pretty = try? JSONSerialization.data(withJSONObject: object, options: [.prettyPrinted, .sortedKeys]) {
                remoteDiagnostics = String(decoding: pretty, as: UTF8.self)
            }
        case "resolve_contact":
            if let request = decode(ResolveContactMessage.self, data) {
                // This can arrive in the background, where a permission prompt would wait unseen and
                // the full contact read is costly, so it never asks: before the list is loaded (on
                // screen, PhoneContactDirectory) the one number is looked up directly.
                let directory = PhoneContactDirectory.shared
                let name = directory.name(for: request.number) ?? directory.lookUpName(request.number)
                var reply: [String: Any] = [
                    "type": "contact_info",
                    "number": request.number
                ]
                if let name { reply["name"] = name }
                if let requestId = request.requestId { reply["requestId"] = requestId }
                send(reply)
            }
        case "contact_upsert":
            if let upsert = decode(ContactUpsertMessage.self, data) {
                handleContactUpsert(upsert)
            }
        case "error":
            if let error = decode(ErrorMessage.self, data) {
                log("Redmi error: \(error.code ?? error.message ?? "unknown")")
                // These two codes answer audio_start only (docs/PROTOCOL.md).
                if let code = error.code, code == "no_call" || code == "audio_busy" {
                    CallKitManager.shared.audioStartRefused(code: code)
                }
                // An older Redmi does not know the report or contact-sync types; wait for a newer one.
                if error.code == "unknown_command", error.command == "client_diag" {
                    DiagnosticsOutbox.shared.handleUnsupported()
                }
                if error.code == "unknown_command", error.command == "contacts_sync" {
                    handleContactsSyncUnsupported()
                }
            }
        case "health":
            handleHealth(data)
        default:
            break
        }
    }

    // MARK: - Handshake

    private func handleHello(_ hello: HelloMessage) {
        hasFailedConnectAttempt = false
        state = .connected
        gatewayDevice = hello.device
        gatewayAppVersion = hello.appVersion
        let serverProtocol = hello.protocolVersion ?? 1
        let minProtocol = hello.minProtocol ?? 1
        if minProtocol > BridgeProtocol.version {
            setIncompatible("Redmi'deki uygulama bu iPhone sürümünden yeni. iPhone uygulamasını TestFlight'tan güncelle.")
            return
        }
        if serverProtocol < BridgeProtocol.version {
            setIncompatible("Redmi'deki Telefon Geçidi eski. Redmi uygulamasını güncelle.")
            return
        }
        compatibility = serverProtocol > BridgeProtocol.version ? .degraded : .supported
        if let addresses = hello.addresses, pairing == nil || hello.gatewayId == pairing?.gatewayId {
            remember(addresses.map { Endpoint(host: $0, port: currentPort) } + [Endpoint(host: currentHost, port: currentPort)])
        }
        guard let nonceText = hello.nonce, let nonce = Data(base64Encoded: nonceText) else { return }
        serverNonce = nonce

        if let code = pendingPairCode {
            let clientNonce = BridgeCrypto.random(16)
            self.clientNonce = clientNonce
            pairClientId = pairing?.clientId ?? UUID().uuidString
            let proof = BridgeCrypto.hmac(Data(code.utf8), Data("pair".utf8), nonce, clientNonce)
            sendPlain([
                "type": "pair",
                "clientId": pairClientId,
                "clientName": UIDevice.current.name,
                "nonce": clientNonce.base64EncodedString(),
                "proof": proof.base64EncodedString()
            ])
            return
        }
        guard let pairing else {
            closeSocket()
            link = .unpaired
            return
        }
        if let gatewayId = hello.gatewayId, gatewayId != pairing.gatewayId {
            log("Ignoring a different Redmi on this network")
            ignoredHosts.insert(currentHost)
            closeSocket()
            scheduleReconnect(delay: 3)
            return
        }
        authenticate(pairing: pairing, serverNonce: nonce)
    }

    private func setIncompatible(_ message: String) {
        compatibility = .incompatible(message)
        link = .incompatible(message)
        cancelReconnect()
        closeSocket()
        log("Incompatible protocol")
    }

    private func handlePairResult(_ result: PairResultMessage) {
        guard let code = pendingPairCode, let serverNonce, let clientNonce else { return }
        let socket = webSocketTask
        guard result.success,
              let sealedKey = result.key.flatMap({ Data(base64Encoded: $0) }),
              let gatewayProof = result.gatewayProof.flatMap({ Data(base64Encoded: $0) }),
              let gatewayId = result.gatewayId else {
            pairingFailed(code: result.code)
            return
        }
        Task { @MainActor in
            let wrapKey = await Task.detached(priority: .userInitiated) {
                BridgeCrypto.pbkdf2(code, salt: serverNonce + clientNonce)
            }.value
            guard let wrapKey,
                  let key = BridgeCrypto.open(wrapKey, sealedKey, aad: Data("pair".utf8)),
                  key.count == BridgeCrypto.keyBytes,
                  BridgeCrypto.constantTimeEquals(
                    BridgeCrypto.hmac(key, Data("gw".utf8), clientNonce, serverNonce), gatewayProof) else {
                self.pairingFailed(code: "bad_gateway")
                return
            }
            let newPairing = GatewayPairing(clientId: self.pairClientId, key: key, gatewayId: gatewayId, pairedAt: Date())
            PairingKeychain.save(newPairing)
            UserDefaults.standard.removeObject(forKey: self.kLegacyToken)
            self.pairing = newPairing
            self.pendingPairCode = nil
            self.migratingLegacyCode = false
            self.pairingError = nil
            self.history.bind(gatewayId: gatewayId)
            BLECentralManager.shared.setGateway(id: gatewayId)
            CallWakeMonitor.shared.refresh()
            self.log("Paired with the Redmi")
            self.link = .connecting
            if let socket, self.webSocketTask === socket, self.serverNonce == serverNonce {
                // The same connection continues with keyed authentication.
                self.authenticate(pairing: newPairing, serverNonce: serverNonce)
            } else {
                // The connection changed while the key was being unwrapped; start a fresh one.
                self.reconnectNow(reason: "paired")
            }
        }
    }

    private func pairingFailed(code: String?) {
        if pairing != nil {
            // An earlier attempt on another connection already paired; just connect with it.
            pendingPairCode = nil
            migratingLegacyCode = false
            closeSocket()
            reconnectNow(reason: "already paired")
            return
        }
        let wasMigration = migratingLegacyCode
        pendingPairCode = nil
        migratingLegacyCode = false
        closeSocket()
        cancelReconnect()
        if wasMigration {
            // The stored code is no longer the Redmi's current code; ask once.
            UserDefaults.standard.removeObject(forKey: kLegacyToken)
            pairingError = "Güncellemeden sonra bir kez eşleştirme gerekiyor."
        } else {
            switch code {
            case "wrong_code": pairingError = "Kod eşleşmedi. Redmi'deki güncel kodu gir."
            case "locked_out": pairingError = "Çok fazla hatalı deneme. Bir dakika sonra tekrar dene."
            default: pairingError = "Eşleştirme tamamlanamadı. Tekrar dene."
            }
        }
        link = pairing == nil ? .unpaired : .offline("Eşleştirme başarısız")
        log("Pairing failed: \(code ?? "unknown")")
    }

    private func authenticate(pairing: GatewayPairing, serverNonce: Data) {
        let clientNonce = BridgeCrypto.random(16)
        self.clientNonce = clientNonce
        let proof = BridgeCrypto.hmac(pairing.key, Data("auth".utf8), serverNonce, clientNonce)
        sendPlain([
            "type": "auth",
            "protocol": BridgeProtocol.version,
            "clientId": pairing.clientId,
            "nonce": clientNonce.base64EncodedString(),
            "proof": proof.base64EncodedString(),
            // The Redmi records this. Without it a ring that failed cannot be tied to a build, and
            // "the new one is installed" stays a guess made from the TestFlight screen.
            "appVersion": appVersionNumber,
            "appBuild": appBuildNumber
        ])
    }

    private func handleAuthResult(_ result: AuthResultMessage) {
        guard let pairing, let serverNonce, let clientNonce else { return }
        guard result.success else {
            switch result.code {
            case "not_paired", "bad_proof":
                // The Redmi no longer has this iPhone's key (pairing removed there).
                clearLastSyncedContactsDigest(for: pairing.gatewayId)
                PairingKeychain.delete()
                self.pairing = nil
                CallWakeMonitor.shared.refresh()
                history.reset()
                closeSocket()
                cancelReconnect()
                pairingError = "Redmi bu iPhone'u artık tanımıyor. Redmi'deki kodla yeniden eşleştir."
                link = .unpaired
            case "locked_out":
                closeSocket()
                link = .offline("Çok fazla deneme; bir dakika bekleniyor")
                scheduleReconnect(delay: 61)
            default:
                closeSocket()
                scheduleReconnect()
            }
            log("Authentication refused: \(result.code ?? "unknown")")
            return
        }
        let expected = BridgeCrypto.hmac(pairing.key, Data("gw".utf8), clientNonce, serverNonce)
        guard let proofText = result.gatewayProof, let proof = Data(base64Encoded: proofText),
              BridgeCrypto.constantTimeEquals(expected, proof) else {
            // Something answered that does not hold the key: never trust it.
            log("Gateway proof mismatch; connection closed")
            ignoredHosts.insert(currentHost)
            closeSocket()
            scheduleReconnect()
            return
        }
        let sessionKey = BridgeCrypto.hmac(pairing.key, Data("session".utf8), serverNonce, clientNonce)
        channel = SecureChannel(key: BridgeCrypto.derive(sessionKey, "ws"))
        mediaKey = BridgeCrypto.derive(sessionKey, "media")
        state = .authenticated
        authenticatedAt = Date()
        link = .ready
        reconnectAttempt = 0
        hasFailedConnectAttempt = false
        let defaults = UserDefaults.standard
        defaults.set(currentHost, forKey: kLastHost)
        defaults.set(currentPort, forKey: kLastPort)
        log("Connected to the Redmi")
        reportWakeLatency()
        // The wake is over: stop spending radio time on beacon ranging.
        CallWakeMonitor.shared.stopRanging()
        CallKitManager.shared.handleGatewayLinkRestored()
        sendPushToken()
        startPing()
        startTelemetry()
        send(["type": "get_state"])
        requestSync()
    }

    func requestSync() {
        guard state == .authenticated else { return }
        syncCallsHasMore = false
        send(["type": "sync", "callsAfter": history.callsSeq, "smsAfter": history.smsSeq])
    }

    /// Remembers what woke the app, so the link-up log can say how long the wake took.
    ///
    /// The person's complaint was "the iPhone never hears about it until I open the app"; the only
    /// way to tell a slow wake from a missed one is to measure region entry (or a Bluetooth
    /// notification) against the moment the socket authenticates.
    func noteWake(reason: String) {
        wakeAt = Date()
        wakeReason = reason
    }

    private func reportWakeLatency() {
        guard let started = wakeAt, let reason = wakeReason else { return }
        wakeAt = nil
        wakeReason = nil
        let ms = Int(Date().timeIntervalSince(started) * 1000)
        log("Wake latency: \(reason) -> authenticated in \(ms) ms")
    }

    // MARK: - Calls

    private func applyCallEvent(_ event: CallEventMessage) {
        let callState = GSMCallState(rawValue: event.state) ?? .idle
        if callState == .idle || callState == .disconnected {
            if !calls.isEmpty {
                // The Redmi says no call is left (a state reply or Bluetooth "idle") while the last
                // calls list still shows some: close the ones only that list knew, such as a call on
                // hold. The primary call is left to onCallEvent below, exactly as before.
                log("No call left on the Redmi; clearing the kept list of \(calls.count) call(s)")
                calls = []
                callsMerging = false
                callsPrimaryId = nil
                CallKitManager.shared.reconcile(with: [], primaryId: event.callId ?? currentCall?.rawCallId, merging: false)
            }
            currentCall = nil
            waitingCall = nil
            lastCallError = nil
            // The call a kept decline or hang-up was meant for is over.
            pendingCallCommand = nil
            audioLocation = .redmi
            audioNotice = nil
            connectedAtByCallId.removeAll()
        } else {
            let existing = currentCall
            let rawCallId = event.callId ?? existing?.rawCallId ?? ""
            // With two calls the primary call can change under the same screen; nothing of the other
            // call (its number, its timer) may carry over to this one.
            let sameCall = existing?.rawCallId == rawCallId
            var connectedAt = connectedAtByCallId[rawCallId] ?? (sameCall ? existing?.connectedAt : nil)
            if callState == .active, connectedAt == nil { connectedAt = Date() }
            if let connectedAt { connectedAtByCallId[rawCallId] = connectedAt }
            currentCall = GSMCall(
                id: existing?.id ?? UUID(),
                rawCallId: rawCallId,
                number: event.number ?? (sameCall ? existing?.number : nil) ?? "",
                state: callState,
                isIncoming: event.direction.map { $0 == "incoming" } ?? existing?.isIncoming ?? (callState == .ringing),
                connectedAt: connectedAt
            )
            // A failure from an earlier step must not stay on screen once the call is up: after one
            // late duplicate answer command the person saw "could not be answered" for the whole
            // call even though it was connected.
            if callState == .active { lastCallError = nil }
        }
        onCallEvent?(event)
        updateCallCadence()
    }

    /// Every call the Redmi holds; it arrives just before the `call` event for the primary call.
    private func applyCalls(_ list: CallsMessage) {
        let primary = (list.primaryId ?? "").isEmpty ? nil : list.primaryId
        let merging = list.merging ?? false
        if list.items != calls || merging != callsMerging || primary != callsPrimaryId {
            // Ids are shortened and numbers left out: the log is shared for diagnosis.
            let summary = list.items.map { item -> String in
                var text = "\(item.callId.prefix(8)):\(item.state)"
                if item.isConference { text += ":conf" }
                if item.isConferenceChild { text += ":child" }
                if item.isWaiting { text += ":waiting" }
                return text
            }.joined(separator: ", ")
            log("Calls on the Redmi: [\(summary)] primary=\(primary.map { String($0.prefix(8)) } ?? "none") merging=\(merging)")
        }
        calls = list.items
        callsMerging = merging
        callsPrimaryId = primary
        CallKitManager.shared.reconcile(with: list.items, primaryId: primary, merging: merging)
        updateCallCadence()
    }

    private func handleStateResponse(_ response: StateResponseMessage) {
        if let call = response.call {
            applyCallEvent(CallEventMessage(state: call.state, number: call.number, callId: call.callId, direction: call.direction))
        } else {
            if let previous = currentCall {
                applyCallEvent(CallEventMessage(state: "disconnected", number: nil, callId: previous.rawCallId))
            }
            // A ring that came only from an Apple push is not the current call, so the line above
            // never reaches it.
            CallKitManager.shared.endRingingCallsWithoutRedmiCall(source: "state")
            updateCallCadence()
        }
        // The state answers the get_state sent right after authentication, so this is the first
        // moment a kept decline or hang-up can be checked against the Redmi's real call.
        retryPendingCallCommand(liveCall: response.call)
    }

    /// Call state from Bluetooth. In the foreground the network link is authoritative; in the
    /// background (network link closed, see didEnterBackground) Bluetooth is how a locked iPhone
    /// learns about calls.
    private func applyBluetoothCallState(_ update: BLECallState) {
        log("Bluetooth call state: \(update.state)")
        // The network link is authoritative in the foreground, but only while it is really carrying
        // messages. A socket that merely looks authenticated after the network changed would hide a
        // new incoming call, so a ringing call is applied from Bluetooth as well; the call id
        // deduplicates the second copy when both transports deliver it.
        let networkIsAuthoritative = state == .authenticated && UIApplication.shared.applicationState == .active
        if networkIsAuthoritative && update.state != "ringing" { return }
        if (update.smsSeq ?? 0) > history.smsSeq || (update.callsSeq ?? 0) > history.callsSeq {
            catchUp(reason: "new messages or calls")
        }
        if update.state == "idle" {
            // Notifications can coalesce; "idle" alone still means the call is over.
            if let previous = currentCall {
                applyCallEvent(CallEventMessage(state: "disconnected", number: nil, callId: previous.rawCallId))
            }
            // Including a ring that came only from an Apple push and never became the current call.
            CallKitManager.shared.endRingingCallsWithoutRedmiCall(source: "Bluetooth")
            updateCallCadence()
            return
        }
        if let wid = update.waitingCallId, !wid.isEmpty {
            waitingCall = GSMCall(rawCallId: wid, number: update.waitingNumber ?? "", state: .ringing, isIncoming: true)
            CallKitManager.shared.handleWaitingCall(callId: wid, number: update.waitingNumber, ringing: true)
        } else if let previousWaiting = waitingCall {
            waitingCall = nil
            CallKitManager.shared.handleWaitingCall(callId: previousWaiting.rawCallId, number: nil, ringing: false)
        }
        applyCallEvent(CallEventMessage(state: update.state, number: update.number, callId: update.callId,
                                        direction: update.direction))
        // Every live call brings the socket up, not just a ringing or active one: a call dialed on
        // the Redmi reaches this iPhone while it is still dialing, and waiting for "active" kept
        // the person from hearing about it - and from moving the audio over - for 18.5 s.
        if ["ringing", "dialing", "connecting", "active"].contains(update.state) {
            reconnectNow(reason: "Bluetooth call state")
        }
    }

    private func handleAck(_ ack: AckMessage) {
        // The command reached the Redmi; the watchdog must not send it over Bluetooth as well.
        settleControlWatchdog(action: ack.action)
        // A kept decline or hang-up has arrived too; the Redmi's answer to it stands.
        if let kept = pendingCallCommand, kept.action == ack.action { pendingCallCommand = nil }
        guard !ack.success else { return }
        switch ack.action {
        case "dial":
            lastCallError = "Arama Redmi'de başlatılamadı. Numarayı ve hattı kontrol et."
            CallKitManager.shared.handleDialFailed()
        case "answer":
            lastCallError = "Arama Redmi'de yanıtlanamadı."
        default:
            break
        }
    }

    private func handleAudioState(_ audio: AudioStateMessage) {
        // "iPhone'a aktar" on the Redmi's call screen asks this iPhone to carry the conversation.
        // The request already rides on the audio_state message the Redmi sends for every owner
        // change, so no new type, no new command and no protocol bump is needed: an older iPhone
        // reads it as "the audio stays on the Redmi" and behaves exactly as before.
        if audio.detail == "request_iphone_audio" {
            let now = Date()
            if let previous = lastTransferRequestAt, now.timeIntervalSince(previous) < 2.0 {
                log("Ignoring a repeated take-the-audio request (\(Int(now.timeIntervalSince(previous) * 1000)) ms after the last one)")
                return
            }
            lastTransferRequestAt = now
            log("The Redmi asked this iPhone to take the call audio")
            CallKitManager.shared.takeCallOnIPhone()
            return
        }
        switch audio.owner ?? (audio.running ? "iphone" : "redmi") {
        case "iphone":
            audioLocation = .iphone
            audioNotice = nil
            // The audio is here: the post-answer retry loop can stop asking.
            CallKitManager.shared.audioMovedToIPhone()
        case "preparing_iphone":
            audioLocation = .movingToIPhone
        default:
            let wasOnIPhone = audioLocation != .redmi
            audioLocation = .redmi
            CallKitManager.shared.handleAudioReturnedToRedmi(reason: audio.detail)
            if wasOnIPhone, currentCall?.state.isLive == true {
                audioNotice = Self.fallbackText(audio.detail)
            }
        }
    }

    private static func fallbackText(_ reason: String) -> String? {
        switch reason {
        case "manual_redmi", "iphone_stopped", "call_ended", "idle": return nil
        case "iphone_audio_lost", "iphone_not_receiving", "iphone_disconnected", "iphone_reconnected":
            return "Bağlantı zayıfladı; görüşme Redmi'ye döndü."
        default:
            return "Görüşme sesi Redmi'ye döndü."
        }
    }

    // MARK: - Commands

    /// `holdCurrent` answers a waiting call without ending the current one, which the Redmi's
    /// Telecom puts on hold ("Beklet ve yanıtla", Redmi 2.0.13). Without it an answer for the waiting
    /// call ends the current call first, as before.
    func sendAnswer(callId: String, holdCurrent: Bool = false) { control("answer", callId: callId, holdCurrent: holdCurrent) }
    func sendReject(callId: String) { control("reject", callId: callId) }
    func sendHangup(callId: String) { control("hangup", callId: callId) }

    /// Tells the Redmi this iPhone shows the incoming call, so it can ring quietly.
    func sendRingingAck(callId: String) { control("ringing_ack", callId: callId) }

    private func control(_ action: String, callId: String, holdCurrent: Bool = false) {
        // An answer or decline must reach the Redmi, or the other phone keeps ringing. The sealed
        // frame is lost both when the socket or its key is not ready (checked here) and when the
        // socket has died without the handshake noticing, which shows up only in the send
        // completion; the Bluetooth link carries the command in either case.
        var payload: [String: Any] = ["type": action, "callId": callId]
        if holdCurrent { payload["holdCurrent"] = true }
        if state == .authenticated, sendOverSealedLink(payload) {
            startControlWatchdog(action: action, callId: callId, holdCurrent: holdCurrent)
            return
        }
        sendOverBluetooth(action: action, callId: callId, reportFailure: Self.isEndCommand(action),
                          holdCurrent: holdCurrent)
    }

    /// A decline or hang-up that cannot reach the Redmi leaves its call going on there, so the
    /// person is told and the command is kept for the link; see keepCallCommand.
    private static func isEndCommand(_ action: String) -> Bool {
        action == "reject" || action == "hangup"
    }

    /// Sends one command over the authenticated socket; false when nothing could carry it.
    private func sendOverSealedLink(_ payload: [String: Any]) -> Bool {
        guard let task = webSocketTask, let channel,
              let json = try? JSONSerialization.data(withJSONObject: payload),
              let frame = channel.seal(json) else { return false }
        let action = payload["type"] as? String ?? ""
        let callId = payload["callId"] as? String ?? ""
        let holdCurrent = payload["holdCurrent"] as? Bool ?? false
        task.send(.string(frame)) { [weak self] error in
            guard error != nil else { return }
            Task { @MainActor in
                self?.log("\(action) frame not sent; trying Bluetooth")
                self?.sendOverBluetooth(action: action, callId: callId,
                                        reportFailure: GatewayConnection.isEndCommand(action),
                                        holdCurrent: holdCurrent)
            }
        }
        return true
    }

    /// The Redmi answers every command with an ack. No ack means the frame died on the way even
    /// though the socket accepted it, so the command goes over Bluetooth once: without this a lost
    /// answer left the other phone ringing while this iPhone showed the call as answered.
    private func startControlWatchdog(action: String, callId: String, holdCurrent: Bool = false) {
        let key = "\(action)|\(callId)"
        cancelControlWatchdog(key: key)
        let task = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: 700_000_000)
            guard let self, !Task.isCancelled else { return }
            self.cancelControlWatchdog(key: key)
            self.log("No ack for \(action); sending it over Bluetooth")
            self.sendOverBluetooth(action: action, callId: callId, reportFailure: true, holdCurrent: holdCurrent)
        }
        controlWatchdogs.append((key: key, action: action, task: task))
    }

    /// The ack names the action only and acks arrive in the order the commands were sent, so the
    /// oldest command still waiting for that action is the one it answers.
    private func settleControlWatchdog(action: String) {
        guard let index = controlWatchdogs.firstIndex(where: { $0.action == action }) else { return }
        controlWatchdogs.remove(at: index).task.cancel()
    }

    private func cancelControlWatchdog(key: String) {
        guard let index = controlWatchdogs.firstIndex(where: { $0.key == key }) else { return }
        controlWatchdogs.remove(at: index).task.cancel()
    }

    /// Bluetooth carries a control command when the sealed link cannot.
    private func sendOverBluetooth(action: String, callId: String, reportFailure: Bool = false,
                                   holdCurrent: Bool = false) {
        // This command's own watchdog is done with, so it is never delivered twice; other commands
        // waiting for an ack of the same action keep their watchdog.
        cancelControlWatchdog(key: "\(action)|\(callId)")
        guard BLECentralManager.shared.isReady else {
            log("\(action) not sent: Redmi unreachable")
            if reportFailure { reportControlFailure(action, callId: callId) }
            return
        }
        BLECentralManager.shared.sendCallControl(action: action, callId: callId, holdCurrent: holdCurrent) { [weak self] success in
            Task { @MainActor in
                guard let self else { return }
                self.log("Bluetooth \(action): \(success ? "ok" : "failed")")
                if !success, reportFailure { self.reportControlFailure(action, callId: callId) }
            }
        }
    }

    /// The person has to know when a call command never reached the Redmi.
    private func reportControlFailure(_ action: String, callId: String) {
        guard ["answer", "reject", "hangup"].contains(action) else { return }
        guard Self.isEndCommand(action), !callId.isEmpty else {
            lastCallError = "Redmi'ye ulaşılamadı; komut iletilemedi."
            return
        }
        keepCallCommand(action, callId: callId)
    }

    /// Keeps a decline or hang-up that reached neither link and brings the link back for it.
    ///
    /// "Reddet" and "Bitir" on the call screen ended silently when the socket was asleep and
    /// Bluetooth could not carry them either: the call went on ringing or talking on the Redmi
    /// while this screen gave no sign. Now the screen says so, and the command goes out once the
    /// link is up again, if the Redmi still shows that same call (see retryPendingCallCommand).
    private func keepCallCommand(_ action: String, callId: String) {
        // A retry that fails again keeps the time of the first failure, so the 20 s limit in
        // retryPendingCallCommand bounds the whole attempt and nothing repeats for the length of a call.
        var firstFailure = Date()
        if let kept = pendingCallCommand, kept.action == action, kept.callId == callId { firstFailure = kept.at }
        pendingCallCommand = (action: action, callId: callId, at: firstFailure)
        lastCallError = "Redmi'ye ulaşılamadı; bağlantı gelince yeniden denenecek."
        log("\(action) kept until the link is back")
        if state == .authenticated {
            // Only the ack was missing: a fresh state says whether the call is still there. A socket
            // that merely looks authenticated is found dead by the ping and reconnects.
            validateLink()
            send(["type": "get_state"])
        } else {
            reconnectNow(reason: "call command waiting")
        }
    }

    /// Sends a kept decline or hang-up again, but only to the very call it was meant for.
    ///
    /// The Redmi's hang-up falls back to whatever call is live when it does not know the id, so a
    /// command kept from an earlier call must never reach a new one: it goes out only while it is
    /// recent and the Redmi's fresh state shows the same call, still ringing for a decline or still
    /// live for a hang-up.
    private func retryPendingCallCommand(liveCall: StateCallInfo?) {
        guard let pending = pendingCallCommand else { return }
        let callState = liveCall.flatMap { GSMCallState(rawValue: $0.state) } ?? .idle
        let stillApplies = (pending.action == "reject") ? (callState == .ringing) : callState.isLive
        guard Date().timeIntervalSince(pending.at) < 20, liveCall?.callId == pending.callId, stillApplies else {
            pendingCallCommand = nil
            log("Kept \(pending.action) dropped: its call is over or has changed")
            return
        }
        // The command stays kept until its ack arrives (handleAck), so a second failure counts from
        // the first one instead of starting a new 20 s.
        log("Sending the kept \(pending.action) now that the link is back")
        control(pending.action, callId: pending.callId)
    }

    func sendDial(number: String) {
        guard state == .authenticated else {
            lastCallError = "Redmi bağlantısı yok. Arama başlatılamadı."
            return
        }
        lastCallError = nil
        send(["type": "dial", "number": number])
    }

    func sendAudioStart() {
        guard state == .authenticated else { return }
        audioNotice = nil
        // rxRedundancy asks the Redmi to repeat the previous downlink frame in the next packet.
        // Without this field an older Redmi keeps sending type 1; a new one must never send type 2
        // to a build that would ignore the whole packet.
        send(["type": "audio_start", "rxRedundancy": 1])
    }

    func sendAudioStop() {
        guard state == .authenticated else { return }
        send(["type": "audio_stop"])
    }

    func sendAudioToRedmi() {
        guard state == .authenticated else { return }
        send(["type": "audio_to_redmi"])
    }

    func sendDtmf(digit: String, callId: String?) {
        guard state == .authenticated else { return }
        var payload: [String: Any] = ["type": "dtmf", "digit": digit]
        if let callId { payload["callId"] = callId }
        send(payload)
    }

    /// How long a send waits for the Redmi's result before it shows as failed.
    private static let smsResultTimeout: TimeInterval = 90
    /// How long a retried send waits after the journal check before it goes out again; see
    /// resendRetriedSms.
    private static let smsRetryGrace: TimeInterval = 3

    /// Queues an SMS; its status in HistoryStore follows the Redmi's real send result. Returns the
    /// request id of its pending copy.
    ///
    /// With `waitForLink` a send made while the link is down keeps its pending copy on
    /// "Gönderiliyor…", the link is woken, and it goes out after the next sync (see
    /// transmitSmsAwaitingLink), within the usual result timeout; otherwise it fails at once.
    @discardableResult
    func sendSms(recipient: String, message: String, waitForLink: Bool = false) -> String {
        let requestId = UUID().uuidString
        history.addPending(requestId: requestId, address: recipient, body: message)
        guard state == .authenticated else {
            if waitForLink {
                smsAwaitingLink.append((requestId: requestId, recipient: recipient, message: message))
                startSmsTimeout(requestId: requestId, after: Self.smsResultTimeout)
                log("SMS waits for the link to the Redmi")
                reconnectNow(reason: "SMS waiting")
            } else {
                log("SMS not sent: no link to the Redmi")
                history.completePending(requestId: requestId, success: false)
            }
            return requestId
        }
        transmitSms(requestId: requestId, recipient: recipient, message: message)
        return requestId
    }

    private func transmitSms(requestId: String, recipient: String, message: String) {
        send(["type": "send_sms", "recipient": recipient, "message": message, "requestId": requestId])
        startSmsTimeout(requestId: requestId, after: Self.smsResultTimeout)
    }

    /// Sends what waited for the link, once the sync after authentication is done: a new message
    /// needs no journal check, and the catch-up then holds the link for its result.
    private func transmitSmsAwaitingLink() {
        guard !smsAwaitingLink.isEmpty, state == .authenticated else { return }
        let waiting = smsAwaitingLink
        smsAwaitingLink.removeAll()
        log("Sending \(waiting.count) SMS that waited for the link")
        for entry in waiting {
            transmitSms(requestId: entry.requestId, recipient: entry.recipient, message: entry.message)
        }
    }

    /// Marks the send failed when no result came in time. A late result for the same requestId
    /// still settles it: completePending turns a failed copy into a sent one.
    private func startSmsTimeout(requestId: String, after delay: TimeInterval) {
        smsTimeouts.removeValue(forKey: requestId)?.cancel()
        let nanoseconds = UInt64(max(1, delay) * 1_000_000_000)
        smsTimeouts[requestId] = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: nanoseconds)
            guard let self, !Task.isCancelled else { return }
            self.smsTimeouts.removeValue(forKey: requestId)
            self.smsRetriesAfterSync.remove(requestId)
            if self.smsAwaitingLink.contains(where: { $0.requestId == requestId }) {
                // Never sent: a link that comes up later must not send a message already shown
                // as failed.
                self.smsAwaitingLink.removeAll { $0.requestId == requestId }
                self.log("SMS that waited for the link dropped: no link in time")
            }
            self.history.completePending(requestId: requestId, success: false)
            self.closeLinkIfSmsSettled()
        }
    }

    /// "Tekrar dene".
    ///
    /// A send that timed out may still have gone out: the Redmi had it and only its result was
    /// lost with the link. Sending it again at once could send the same text twice, so the copy
    /// waits ("Gönderiliyor…") for the next journal sync first. The Redmi records every message it
    /// sends and that entry replaces this copy (HistoryStore.upsertSms), and a result the Redmi kept
    /// for this requestId settles it. Only a copy that is still waiting after both is sent again,
    /// under the same requestId, so whichever result arrives last still lands on the one bubble.
    func retrySms(_ message: SmsRecord) {
        guard message.gatewayId == nil, let requestId = message.requestId else {
            // A failure the Redmi's own journal recorded: nothing went out, so a new send is safe.
            history.removeMessage(id: message.id)
            sendSms(recipient: message.address, message: message.body)
            return
        }
        history.restartPending(requestId: requestId, resent: false)
        smsRetriesAfterSync.insert(requestId)
        startSmsTimeout(requestId: requestId, after: Self.smsResultTimeout)
        log("SMS retry: checking the Redmi's journal before sending again")
        if state == .authenticated {
            requestSync()
        } else {
            // Authentication always starts a sync, which is the check this retry waits for.
            reconnectNow(reason: "SMS retry")
        }
    }

    /// Sends again the retried messages the journal sync did not account for.
    ///
    /// The Redmi delivers a send result it could not hand over earlier on the next authenticated
    /// link, so a short grace after the sync lets such a result arrive first; a retry that a late
    /// success settled is never sent a second time.
    private func resendRetriedSms() {
        guard !smsRetriesAfterSync.isEmpty else { return }
        let waiting = smsRetriesAfterSync
        Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(Self.smsRetryGrace * 1_000_000_000))
            guard let self else { return }
            for requestId in waiting where self.smsRetriesAfterSync.contains(requestId) {
                guard self.state == .authenticated else { return }
                self.smsRetriesAfterSync.remove(requestId)
                guard let pending = self.history.pendingMessage(requestId: requestId),
                      pending.status == .sending else { continue }
                self.log("SMS retry: not in the Redmi's journal; sending again")
                self.history.restartPending(requestId: requestId, resent: true)
                self.transmitSms(requestId: requestId, recipient: pending.address, message: pending.body)
            }
        }
    }

    func requestDiagnostics() {
        remoteDiagnostics = nil
        send(["type": "diagnostics"])
    }

    func send(_ payload: [String: Any]) {
        guard let task = webSocketTask, let channel,
              let json = try? JSONSerialization.data(withJSONObject: payload),
              let frame = channel.seal(json) else { return }
        task.send(.string(frame)) { [weak self, weak task] error in
            guard let error, let task else { return }
            Task { @MainActor [weak self] in
                self?.log("WebSocket send failed: \((error as NSError).code)")
                self?.handleDrop(task)
            }
        }
    }

    private func sendPlain(_ payload: [String: Any]) {
        guard let task = webSocketTask,
              let json = try? JSONSerialization.data(withJSONObject: payload) else { return }
        task.send(.string(String(decoding: json, as: UTF8.self))) { _ in }
    }

    // MARK: - Environment

    private func setupPathMonitoring() {
        pathMonitor.pathUpdateHandler = { path in
            Task { @MainActor in
                let connection = GatewayConnection.shared
                connection.isWiFiConnected = path.usesInterfaceType(.wifi)
                connection.isNetworkViable = path.status == .satisfied
                let signature = "\(path.status)|" + path.availableInterfaces.map { $0.name }.joined(separator: ",")
                guard signature != connection.lastPathSignature else { return }
                connection.lastPathSignature = signature
                connection.log("Network router: \(connection.networkRouter.first?.host ?? "none")")
                if path.status == .satisfied {
                    // New network: find the Redmi's addresses again and check the current link.
                    connection.ignoredHosts.removeAll()
                    connection.discovery.stop()
                    connection.discovery.start()
                    BLECentralManager.shared.refreshDeviceInfo()
                    connection.validateLink()
                    connection.reconnectNow(reason: "network changed")
                } else if connection.state != .authenticated, connection.link != .unpaired {
                    connection.link = .offline("Ağ bağlantısı yok")
                }
            }
        }
        pathMonitor.start(queue: DispatchQueue(label: "com.ilkay.redmigateway.path", qos: .utility))
    }

    private func setupLifecycleObservers() {
        NotificationCenter.default.addObserver(
            forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main
        ) { _ in
            Task { @MainActor in GatewayConnection.shared.enterBackground() }
        }
        NotificationCenter.default.addObserver(
            forName: UIApplication.willEnterForegroundNotification, object: nil, queue: .main
        ) { _ in
            Task { @MainActor in
                let connection = GatewayConnection.shared
                // Back on screen: the grace has done its job and the link stays.
                connection.endIdleLinkKeepOpen()
                connection.reloadPairingIfLocked(reason: "app opened")
                connection.discovery.start()
                connection.reconnectNow(reason: "app opened")
                connection.requestSync()
            }
        }
        // The first unlock after a restart makes the Keychain readable; a pairing that was locked at
        // launch is picked up here while the app is still running.
        NotificationCenter.default.addObserver(
            forName: UIApplication.protectedDataDidBecomeAvailableNotification, object: nil, queue: .main
        ) { _ in
            Task { @MainActor in GatewayConnection.shared.reloadPairingIfLocked(reason: "device unlocked") }
        }
    }

    /// iOS suspends the app shortly after it leaves the screen, and a suspended socket looks
    /// alive while nothing reads it. Without a call, hold it for a short grace and then close it
    /// deliberately: a person who puts the iPhone down to press "iPhone'a aktar" on the Redmi still
    /// finds a connected iPhone, and after the grace Bluetooth wakes the app for calls anyway.
    private func enterBackground() {
        guard currentCall == nil, !CallKitManager.shared.hasCalls else { return }
        cancelReconnect()
        guard webSocketTask != nil else {
            if pairing != nil { link = .searching }
            return
        }
        if idleLinkTask == .invalid {
            idleLinkTask = UIApplication.shared.beginBackgroundTask(withName: "idle-link") {
                Task { @MainActor in GatewayConnection.shared.endIdleLink(reason: "iOS ended the grace") }
            }
        }
        log("Network link held for \(Int(Self.backgroundGrace)) s after leaving the screen")
        Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(Self.backgroundGrace * 1_000_000_000))
            guard let self else { return }
            self.endIdleLink(reason: "grace elapsed")
        }
    }

    /// Closes the idle link once the grace is over, or the moment the app is back on screen.
    private func endIdleLink(reason: String) {
        if idleLinkTask != .invalid {
            // The grace may be the app's last background time; what changed must be on disk.
            history.flush()
            UIApplication.shared.endBackgroundTask(idleLinkTask)
            idleLinkTask = .invalid
        }
        guard UIApplication.shared.applicationState != .active else { return }
        guard currentCall == nil, !CallKitManager.shared.hasCalls else { return }
        if webSocketTask != nil {
            closeSocket()
            // Said as it is: the fixed "Bluetooth stays connected" ran for days while no Bluetooth
            // link existed (25-30.10.2026).
            let bluetooth = BLECentralManager.shared.isConnected ? "Bluetooth stays connected" : "no Bluetooth link"
            log("Network link closed after the grace (\(reason)); \(bluetooth)")
        }
        if pairing != nil { link = .searching }
    }

    /// The app is on screen again: retire the grace without touching the link.
    private func endIdleLinkKeepOpen() {
        guard idleLinkTask != .invalid else { return }
        UIApplication.shared.endBackgroundTask(idleLinkTask)
        idleLinkTask = .invalid
    }

    /// The Redmi's beacon woke the app: a call rings, or the app had lost its links (for example
    /// after being swiped away). Fetch state and journals; in the background the network link
    /// closes again afterwards unless a call turned up, and Bluetooth stays connected.
    func wakeFromBeacon() {
        if pairingLocked {
            // Reading the pairing starts the same catch-up when it succeeds; still locked, there is
            // no key to connect with yet.
            reloadPairingIfLocked(reason: "beacon wake")
            return
        }
        catchUp(reason: "beacon wake")
    }

    /// Bluetooth announced new SMS or calls while the app sleeps: connect, fetch, notify, sleep.
    private func catchUp(reason: String) {
        guard pairing != nil else { return }
        if catchUpTask == .invalid {
            catchUpTask = UIApplication.shared.beginBackgroundTask(withName: "catch-up") {
                Task { @MainActor in GatewayConnection.shared.catchUpExpired() }
            }
        }
        closeAfterCatchUp = UIApplication.shared.applicationState == .background && !isCallActiveForLink
        if state == .authenticated {
            // During a call CallKit keeps the app running and the call probe checks this socket every
            // 2 s, so it is never one "kept from before suspension". Pongs are not frames, so a quiet
            // call looked stale here, and a new SMS reported over Bluetooth would have closed and
            // reopened the control link in the middle of the conversation.
            let callInProgress = currentCall != nil || CallKitManager.shared.hasCalls
            if UIApplication.shared.applicationState == .active || linkIsFresh || callInProgress {
                requestSync()
                return
            }
            // A socket kept from before suspension may be dead; start clean.
            closeSocket()
        }
        reconnectNow(reason: reason)
    }

    /// When the current socket authenticated, and when it last delivered a frame.
    private var authenticatedAt: Date?
    private var lastFrameAt: Date?

    /// A socket this wake itself just opened, or one that is visibly alive, is not one "kept from
    /// before suspension". An incoming call wakes the app three ways within a second (beacon,
    /// silent push, VoIP push): on 29.10.2026 18:26 each wake closed the socket the previous one
    /// had authenticated 0.1-0.9 s earlier, three sessions in one second while the call rang.
    private var linkIsFresh: Bool {
        let now = Date()
        if let at = authenticatedAt, now.timeIntervalSince(at) < 10 { return true }
        if let at = lastFrameAt, now.timeIntervalSince(at) < 5 { return true }
        return false
    }

    private func finishCatchUp() {
        Notifier.shared.updateBadge()
        // Ending the background time lets iOS suspend and later end the app: what the catch-up
        // fetched must be on disk first, or the next sync announces it all again. On screen the
        // usual delayed save is enough, and leaving the screen saves as well.
        if UIApplication.shared.applicationState != .active { history.flush() }
        guard catchUpTask != .invalid else { return }
        if closeAfterCatchUp, UIApplication.shared.applicationState == .background, !isCallActiveForLink {
            if !smsTimeouts.isEmpty {
                // An SMS sent in this wake (a reply from a notification) waits for its result.
                // Closing now would leave it on "Gönderiliyor…" until the next link, and its
                // timeout could then report a message that went out as failed.
                if !closeAfterSmsResults { log("Background link held for \(smsTimeouts.count) SMS result(s)") }
                closeAfterSmsResults = true
                return
            }
            closeSocket()
            if pairing != nil { link = .searching }
        }
        closeAfterCatchUp = false
        closeAfterSmsResults = false
        endCatchUpTask()
    }

    /// Finishes a background catch-up that held the link for SMS results once the last is in.
    private func closeLinkIfSmsSettled() {
        guard closeAfterSmsResults, smsTimeouts.isEmpty else { return }
        closeAfterSmsResults = false
        finishCatchUp()
    }

    /// iOS ends the catch-up's background time. A link still held for SMS results closes now: a
    /// suspended app must not sit on a socket the Redmi takes as connected, or the Redmi would not
    /// fall back to an Apple push for the next message. The Redmi keeps the result for the next link.
    private func catchUpExpired() {
        if closeAfterSmsResults, UIApplication.shared.applicationState == .background, !isCallActiveForLink {
            log("Background time ended before the SMS result(s); link closed, the next link brings them")
            closeSocket()
            if pairing != nil { link = .searching }
        }
        endCatchUpTask()
    }

    private func endCatchUpTask() {
        closeAfterSmsResults = false
        guard catchUpTask != .invalid else { return }
        UIApplication.shared.endBackgroundTask(catchUpTask)
        catchUpTask = .invalid
    }

    // MARK: - Call waiting

    private func handleWaiting(_ message: CallWaitingMessage) {
        if message.state == "ringing", let callId = message.callId, !callId.isEmpty {
            waitingCall = GSMCall(rawCallId: callId, number: message.number ?? "", state: .ringing, isIncoming: true)
        } else {
            waitingCall = nil
        }
        CallKitManager.shared.handleWaitingCall(callId: message.callId ?? "", number: message.number,
                                                ringing: message.state == "ringing")
        updateCallCadence()
    }

    // MARK: - Away from home

    /// PushKit token for this iPhone; the Redmi uses it to ring the iPhone through Apple.
    func setPushToken(_ token: String) {
        pushToken = token
        sendPushToken()
    }

    /// Ordinary notification token; the Redmi sends SMS and missed-call alerts through Apple with it.
    func setAlertPushToken(_ token: String) {
        alertPushToken = token
        sendPushToken()
    }

    private func sendPushToken() {
        guard state == .authenticated else { return }
        if let pushToken {
            send(["type": "push_token", "token": pushToken, "environment": "production"])
        }
        if let alertPushToken {
            send(["type": "push_alert_token", "token": alertPushToken, "environment": "production"])
        }
    }

    /// Technical log for Advanced > Diagnostics. Never contains numbers, message text or keys.
    ///
    /// Every line also goes to a file. The failure worth explaining happens while the app is in the
    /// background, and iOS can kill it before anyone copies the memory ring: on 22.10.2026 a whole
    /// failed incoming call left nothing readable behind.
    func log(_ message: String) {
        // Milliseconds, so a line here can be matched against the Redmi's call log; one stamp for
        // the screen, the file and the Redmi copy.
        let stamp = DiagnosticsFormat.timestamp(Date())
        let line = "[\(stamp)] \(message)"
        logs.append(line)
        if logs.count > 200 { logs.removeFirst(logs.count - 200) }
        LogFile.append(line + "\n")
        appendTelemetryLine(message, stamp: stamp)
    }

    // MARK: - Telemetry to the Redmi

    /// The iPhone has no USB debugging, so its log has to travel to the Redmi or a failed ring leaves
    /// no evidence at all: the in-memory ring dies with the app and nobody can cable the phone to a
    /// computer. These lines are pushed over the same sealed socket and written to a file on the
    /// Redmi, which adb can read. Bounded on purpose - the phone is a communication device first.
    private var clientLogRing: [String] = []
    /// How many entries of the ring have already reached the Redmi.
    private var clientLogDelivered = 0
    /// Lines dropped because the ring wrapped before they were sent.
    private var clientLogDropped = 0
    /// Lines appended to the on-disk backlog since it was last rewritten; see trimTelemetryRing.
    private var clientLogBacklogLines = 0
    private var clientLogTimer: Timer?
    private var clientLogFlushTask: Task<Void, Never>?
    private var telemetryUsingCallCadence = false
    private var clientStatusTimer: Timer?
    private var lastClientLogSentAt = Date.distantPast
    private var telemetryObserversInstalled = false
    /// Calls, audio and mute as the last client_status reported them. The 5 s tick sends a fresh
    /// status when they change, so a call's start and end reach the Redmi within seconds and not
    /// only with the 60 s status.
    private var lastStatusSignature = ""
    /// Read-only view of the calls iOS reports through CallKit; CallKitManager keeps its own and is
    /// not touched from here.
    private let telemetryCallObserver = CXCallObserver()
    private static let clientLogRingLimit = 300
    /// Batches a forced flush may send at once; see flushTelemetry.
    private static let clientLogForcedBatches = 4
    private static let phoneNumberPattern = try? NSRegularExpression(pattern: "\\+?\\d[\\d\\s]{6,}\\d")
    private static let deviceModel = DiagnosticsFormat.machineIdentifier()

    private var appVersionNumber: String {
        Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "?"
    }

    private var appBuildNumber: String {
        Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? "?"
    }

    /// When CI built this app (Info.plist `RGBuildDate`); nil for a build made elsewhere.
    static var buildDateText: String? {
        guard let text = Bundle.main.infoDictionary?["RGBuildDate"] as? String, !text.isEmpty else { return nil }
        return text
    }

    /// Days until TestFlight stops opening this build, or nil when the build date is unknown.
    static var testFlightDaysLeft: Int? {
        guard let text = buildDateText, let built = DiagnosticsFormat.parseBuildDate(text) else { return nil }
        return DiagnosticsFormat.testFlightDaysLeft(buildDate: built, now: Date())
    }

    /// Removes anything that could identify a person before a line leaves the phone.
    static func sanitizeTelemetry(_ line: String) -> String {
        guard let regex = phoneNumberPattern else { return line }
        let range = NSRange(line.startIndex..., in: line)
        return regex.stringByReplacingMatches(in: line, range: range, withTemplate: "<numara>")
    }

    private func appendTelemetryLine(_ message: String, stamp: String) {
        // A long entry (a stack, a report summary) is split before it enters the ring: the Redmi cuts
        // a stored line at 4,000 chars, and one huge line could push a batch past its frame gate,
        // where the whole batch vanishes without a trace.
        let lines = DiagnosticsFormat.splitLine(GatewayConnection.sanitizeTelemetry(message)).map { "[\(stamp)] \($0)" }
        clientLogRing.append(contentsOf: lines)
        TelemetryBacklog.append(lines)
        clientLogBacklogLines += lines.count
        trimTelemetryRing()
        scheduleIdleTelemetryFlush()
    }

    /// Drops the oldest lines past the ring's limit; only lines the Redmi never got count as dropped.
    private func trimTelemetryRing() {
        let overflow = clientLogRing.count - GatewayConnection.clientLogRingLimit
        guard overflow > 0 else { return }
        clientLogRing.removeFirst(overflow)
        clientLogDropped += max(0, overflow - clientLogDelivered)
        clientLogDelivered = max(0, clientLogDelivered - overflow)
        // Without a link the backlog file only grows. Once it holds twice the ring it is rewritten
        // from the ring, so it stays near the ring's size however long the link is down.
        if clientLogBacklogLines > 2 * GatewayConnection.clientLogRingLimit {
            persistTelemetryBacklog()
        }
    }

    /// Rewrites the backlog file with exactly the lines the Redmi has not been handed yet.
    private func persistTelemetryBacklog() {
        let pending = Array(clientLogRing[clientLogDelivered...])
        TelemetryBacklog.replace(with: pending)
        clientLogBacklogLines = pending.count
    }

    /// Puts the lines the previous run never sent in front of this run's, tagged "[prev]", so the
    /// first batch after the relaunch carries them. Called once at launch.
    func restoreUnsentTelemetry(_ lines: [String]) {
        guard !lines.isEmpty else { return }
        let tagged = lines.suffix(GatewayConnection.clientLogRingLimit).map { DiagnosticsFormat.taggedAsPrevious($0) }
        clientLogRing.insert(contentsOf: tagged, at: clientLogDelivered)
        trimTelemetryRing()
        persistTelemetryBacklog()
        log("Telemetry: \(tagged.count) line(s) the previous run did not send go first, tagged [prev]")
    }

    /// Shows the end of the previous run's log file in the on-screen ring only.
    ///
    /// Those lines are in the file already, and the ones never sent reach the Redmi through the
    /// backlog. Logging them again wrote them into the file once more on every launch (background
    /// relaunches included), so later launches replayed earlier replays, and it sent the Redmi lines
    /// it already had.
    func showPreviousRunLog(_ lines: [String]) {
        guard !lines.isEmpty else { return }
        let block = ["Previous run (last \(lines.count) log lines)"] + lines.map { "  " + $0 }
        logs.insert(contentsOf: block, at: 0)
        if logs.count > 200 { logs.removeFirst(logs.count - 200) }
    }

    /// Sends the part of the ring the Redmi has not seen yet, in batches sized for its frame gate.
    private func flushTelemetry(force: Bool = false) {
        guard state == .authenticated else { return }
        guard clientLogRing.count > clientLogDelivered else { return }
        let now = Date()
        if !force, now.timeIntervalSince(lastClientLogSentAt) < 2 { return }
        // A forced flush (link up, app opened or leaving the screen) may be the only moment the socket
        // is up after a background wake, so it may send a few batches. During a call, and on the
        // timer, one batch is enough.
        let callUp = currentCall != nil || CallKitManager.shared.hasCalls
        let batches = (force && !callUp) ? GatewayConnection.clientLogForcedBatches : 1
        for _ in 0..<batches {
            let start = clientLogDelivered
            let count = DiagnosticsFormat.batchCount(clientLogRing[start...])
            guard count > 0 else { break }
            send([
                "type": "client_log",
                "appVersion": appVersionNumber,
                "appBuild": appBuildNumber,
                "dropped": clientLogDropped,
                "lines": Array(clientLogRing[start..<(start + count)])
            ])
            clientLogDelivered = start + count
            clientLogDropped = 0
        }
        lastClientLogSentAt = now
        persistTelemetryBacklog()
    }

    private func sendClientStatus() {
        guard state == .authenticated else { return }
        var status: [String: Any] = [
            "type": "client_status",
            "appVersion": appVersionNumber,
            "appBuild": appBuildNumber,
            "appState": GatewayConnection.appStateName(UIApplication.shared.applicationState),
            "mic": GatewayConnection.microphonePermission,
            "battery": GatewayConnection.batteryText,
            "thermal": GatewayConnection.thermalText,
            "lowPower": ProcessInfo.processInfo.isLowPowerModeEnabled,
            "os": UIDevice.current.systemVersion,
            "model": GatewayConnection.deviceModel,
            "callkit": callKitStatusText,
            "audio": audioStatusText,
            "notify": GatewayConnection.notificationStatusText,
            "ble": GatewayConnection.bluetoothStatusText,
            "network": networkStatusText,
            "location": GatewayConnection.locationStatusText
        ]
        if let built = GatewayConnection.buildDateText { status["buildDate"] = built }
        if let days = GatewayConnection.testFlightDaysLeft { status["tfDaysLeft"] = days }
        send(status)
        lastStatusSignature = callAudioSignature
    }

    private func startTelemetry() {
        installTelemetryObservers()
        // The first batch is the point of the whole channel: after a background wake it carries the
        // lines written while the socket was down, including a ring the Redmi never heard about.
        flushTelemetry(force: true)
        sendClientStatus()
        updateTelemetryTimer()
        if clientStatusTimer == nil {
            clientStatusTimer = Timer.scheduledTimer(withTimeInterval: 60, repeats: true) { [weak self] _ in
                Task { @MainActor [weak self] in self?.sendClientStatus() }
            }
        }
        // Reports wait in the outbox for a link like this one.
        DiagnosticsOutbox.shared.kick()
    }

    /// Runs telemetry every 5 s during a call, and falls back to a 30 s coalesced timer while idle
    /// so an idle authenticated socket does not wake the main actor every 5 s.
    private func updateTelemetryTimer() {
        guard state == .authenticated else { return }
        let callActive = isCallActiveForLink
        if clientLogTimer != nil, callActive == telemetryUsingCallCadence { return }
        clientLogTimer?.invalidate()
        telemetryUsingCallCadence = callActive
        let interval: TimeInterval = callActive ? 5 : 30
        let timer = Timer.scheduledTimer(withTimeInterval: interval, repeats: true) { [weak self] _ in
            Task { @MainActor [weak self] in self?.telemetryTick() }
        }
        if !callActive { timer.tolerance = 3 }
        clientLogTimer = timer
        if callActive {
            clientLogFlushTask?.cancel()
            clientLogFlushTask = nil
        }
    }

    /// Flushes newly logged lines shortly after they arrive while idle, without running a 5 s loop.
    private func scheduleIdleTelemetryFlush() {
        guard state == .authenticated, !isCallActiveForLink, clientLogFlushTask == nil else { return }
        clientLogFlushTask = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: 2_500_000_000)
            guard let self, !Task.isCancelled else { return }
            self.clientLogFlushTask = nil
            self.flushTelemetry()
        }
    }

    /// Sends waiting lines, reports a change in calls, audio or mute, keeps the run marker current
    /// and moves the report outbox along. Each step compares before it acts, so a quiet tick sends
    /// and writes nothing.
    private func telemetryTick() {
        flushTelemetry()
        if callAudioSignature != lastStatusSignature { sendClientStatus() }
        recordRunMarker()
        DiagnosticsOutbox.shared.kick()
    }

    private func stopTelemetry() {
        clientLogTimer?.invalidate()
        clientLogTimer = nil
        clientLogFlushTask?.cancel()
        clientLogFlushTask = nil
        telemetryUsingCallCadence = false
        clientStatusTimer?.invalidate()
        clientStatusTimer = nil
        DiagnosticsOutbox.shared.connectionClosed()
    }

    /// Keeps the run marker in step with the app (see ExitMarker); it is written on change only.
    func recordRunMarker() {
        let appState = UIApplication.shared.applicationState
        let engine = AudioEngine.shared
        ExitMarker.record(inForeground: appState != .background,
                          appState: GatewayConnection.appStateName(appState),
                          calls: callKitCallCount,
                          audioRunning: engine.isRunning,
                          muted: engine.isMuted,
                          build: appBuildNumber)
    }

    private func installTelemetryObservers() {
        guard !telemetryObserversInstalled else { return }
        telemetryObserversInstalled = true
        let center = NotificationCenter.default
        center.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.flushTelemetry(force: true)
                self?.sendClientStatus()
                self?.recordRunMarker()
                DiagnosticsOutbox.shared.kick()
            }
        }
        center.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor [weak self] in
                // Last chance before iOS freezes the app and the socket closes: the ring may hold the
                // only copy of the lines that explain a ring.
                self?.flushTelemetry(force: true)
                self?.sendClientStatus()
                self?.recordRunMarker()
            }
        }
        // Posted only when iOS ends an app it had not suspended. A hop to the main actor could run
        // after the process is gone, so the marker and the backlog are finished right here.
        center.addObserver(forName: UIApplication.willTerminateNotification, object: nil, queue: .main) { _ in
            ExitMarker.recordTerminated()
            TelemetryBacklog.drain()
        }
    }

    /// Calls iOS reports and has not ended yet: the Redmi's calls shown here (this iPhone has no
    /// cellular line of its own), and another app's call if one is up.
    private var callKitCallCount: Int {
        telemetryCallObserver.calls.filter { !$0.hasEnded }.count
    }

    /// What decides an early client_status: a call starting or ending, audio starting or stopping,
    /// the microphone muted or unmuted.
    private var callAudioSignature: String {
        let engine = AudioEngine.shared
        return "\(callKitCallCount)|\(CallKitManager.shared.hasCalls)|\(engine.isRunning)|\(engine.isMuted)"
    }

    private var callKitStatusText: String {
        let callKit = CallKitManager.shared
        return "calls=\(callKitCallCount) tracked=\(callKit.hasCalls ? 1 : 0) current=\(callKit.presentsCurrentCall ? 1 : 0)"
    }

    private var audioStatusText: String {
        let engine = AudioEngine.shared
        let outputs = AVAudioSession.sharedInstance().currentRoute.outputs.map { $0.portType.rawValue }
        var text = "engine=" + (engine.isRunning ? "running" : "stopped")
        text += " muted=\(engine.isMuted ? 1 : 0) speaker=\(engine.isSpeakerEnabled ? 1 : 0)"
        if engine.isWaitingForInput { text += " waitingInput=1" }
        text += " route=" + (outputs.isEmpty ? "none" : outputs.joined(separator: "+"))
        text += " owner=" + audioOwnerName
        return text
    }

    private var audioOwnerName: String {
        switch audioLocation {
        case .redmi: return "redmi"
        case .movingToIPhone: return "moving"
        case .iphone: return "iphone"
        }
    }

    private var networkStatusText: String {
        var text = "link=" + (isRemoteLink ? "remote" : "local")
        text += " wifi=\(isWiFiConnected ? 1 : 0) viable=\(isNetworkViable ? 1 : 0)"
        // Whether the tokens exist, never their values.
        text += " voipToken=\(pushToken == nil ? 0 : 1) alertToken=\(alertPushToken == nil ? 0 : 1)"
        return text
    }

    private static var notificationStatusText: String {
        switch Notifier.shared.authorization {
        case .authorized: return "authorized"
        case .denied: return "denied"
        case .notDetermined: return "notDetermined"
        case .provisional: return "provisional"
        case .ephemeral: return "ephemeral"
        default: return "unknown"
        }
    }

    private static var bluetoothStatusText: String {
        let ble = BLECentralManager.shared
        guard ble.isBluetoothPoweredOn else { return "off" }
        let seen = ble.lastSeenDate.map { "\(max(0, Int(Date().timeIntervalSince($0))))s" } ?? "never"
        return "on connected=\(ble.isConnected ? 1 : 0) seen=\(seen)"
    }

    private static var locationStatusText: String {
        let wake = CallWakeMonitor.shared
        var text: String
        switch wake.authorization {
        case .authorizedAlways: text = "always"
        case .authorizedWhenInUse: text = "whenInUse"
        case .denied: text = "denied"
        case .restricted: text = "restricted"
        case .notDetermined: text = "notDetermined"
        default: text = "unknown"
        }
        if wake.accuracy == .reducedAccuracy { text += " reduced" }
        return text
    }

    private static func appStateName(_ state: UIApplication.State) -> String {
        switch state {
        case .active: return "active"
        case .inactive: return "inactive"
        case .background: return "background"
        @unknown default: return "unknown"
        }
    }

    private static var microphonePermission: String {
        switch AVAudioSession.sharedInstance().recordPermission {
        case .granted: return "granted"
        case .denied: return "denied"
        case .undetermined: return "undetermined"
        @unknown default: return "unknown"
        }
    }

    private static var batteryText: String {
        UIDevice.current.isBatteryMonitoringEnabled = true
        let level = UIDevice.current.batteryLevel
        guard level >= 0 else { return "unknown" }
        let percent = Int((level * 100).rounded())
        switch UIDevice.current.batteryState {
        case .charging, .full: return "\(percent)% charging"
        case .unplugged: return "\(percent)%"
        default: return "\(percent)% unknown"
        }
    }

    private static var thermalText: String {
        switch ProcessInfo.processInfo.thermalState {
        case .nominal: return "nominal"
        case .fair: return "fair"
        case .serious: return "serious"
        case .critical: return "critical"
        @unknown default: return "unknown"
        }
    }

    // MARK: - Redmi health

    /// What the Redmi last reported about itself (`health`): problems, ROM, battery, updater. Nil
    /// until a Redmi that reports it connects; kept when the link drops, as the last thing known.
    @Published private(set) var redmiHealth: RedmiHealth?

    private func handleHealth(_ data: Data) {
        guard let health = decode(RedmiHealth.self, data) else {
            log("Dropped a health report that could not be read")
            return
        }
        let previous = redmiHealth
        redmiHealth = health
        // Every authentication brings the current health again; the log keeps changes only.
        if previous?.summary != health.summary { log("Redmi health: \(health.summary)") }
        RedmiHealthAlert.evaluate(health)
    }

    // MARK: - Contact sync (iPhone -> Redmi)

    private struct ContactsSyncState {
        let syncId: String
        let gatewayId: String
        let digest: String
        let chunks: [[[String: Any]]]
        var part: Int
    }

    private var contactsSyncState: ContactsSyncState?
    private var contactsSyncAckTask: Task<Void, Never>?
    private var contactsSyncDebounceTask: Task<Void, Never>?
    private var contactsSyncUnsupported = false
    private var contactsSyncCancellable: AnyCancellable?
    private static let contactsSyncMaxFrameBytes = 7_500
    private static let contactsSyncMaxParts = 200
    private static let contactsSyncAckTimeout: TimeInterval = 10

    private func contactsDigestKey(gatewayId: String) -> String {
        "contacts_sync_digest_\(gatewayId)"
    }

    private func lastSyncedContactsDigest(for gatewayId: String) -> String? {
        UserDefaults.standard.string(forKey: contactsDigestKey(gatewayId: gatewayId))
    }

    private func setLastSyncedContactsDigest(_ digest: String, for gatewayId: String) {
        UserDefaults.standard.set(digest, forKey: contactsDigestKey(gatewayId: gatewayId))
    }

    private func clearLastSyncedContactsDigest(for gatewayId: String) {
        UserDefaults.standard.removeObject(forKey: contactsDigestKey(gatewayId: gatewayId))
    }

    private func installContactsSyncObserver() {
        guard contactsSyncCancellable == nil else { return }
        contactsSyncCancellable = PhoneContactDirectory.shared.$contacts
            .dropFirst()
            .sink { [weak self] _ in
                Task { @MainActor [weak self] in
                    self?.scheduleContactsSyncDebounce()
                }
            }
    }

    private func scheduleContactsSyncDebounce() {
        contactsSyncDebounceTask?.cancel()
        contactsSyncDebounceTask = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: 1_500_000_000)
            guard let self, !Task.isCancelled else { return }
            self.contactsSyncDebounceTask = nil
            self.maybeSyncContacts(reason: "contacts changed")
        }
    }

    /// Mirrors the iPhone's contacts to the paired Redmi over the local encrypted link when the
    /// directory digest changed. Never runs over a remote/VPN link or during an active call.
    private func maybeSyncContacts(reason: String) {
        guard UIApplication.shared.applicationState == .active,
              state == .authenticated, !isRemoteLink, !isCallActiveForLink,
              !contactsSyncUnsupported, let gatewayId = pairing?.gatewayId else { return }
        let contacts = PhoneContactDirectory.shared.contacts
        guard !contacts.isEmpty else { return }
        let digest = Self.contactsDigest(for: contacts)
        guard digest != lastSyncedContactsDigest(for: gatewayId) else { return }
        if let active = contactsSyncState {
            if active.digest == digest && active.gatewayId == gatewayId { return }
            abortContactsSync()
        }
        var chunks = Self.buildContactSyncChunks(from: contacts)
        guard !chunks.isEmpty else { return }
        if chunks.count > Self.contactsSyncMaxParts {
            log("Contacts sync: clamping \(chunks.count) parts to \(Self.contactsSyncMaxParts)")
            chunks = Array(chunks.prefix(Self.contactsSyncMaxParts))
        }
        contactsSyncState = ContactsSyncState(
            syncId: UUID().uuidString,
            gatewayId: gatewayId,
            digest: digest,
            chunks: chunks,
            part: 0
        )
        log("Contacts sync: starting (\(contacts.count) contacts, \(chunks.count) part(s), \(reason))")
        sendCurrentContactsSyncPart()
    }

    private func sendCurrentContactsSyncPart() {
        guard let current = contactsSyncState,
              state == .authenticated, !isRemoteLink, !isCallActiveForLink,
              current.part < current.chunks.count else {
            abortContactsSync()
            return
        }
        send([
            "type": "contacts_sync",
            "syncId": current.syncId,
            "digest": current.digest,
            "part": current.part,
            "parts": current.chunks.count,
            "items": current.chunks[current.part]
        ])
        let syncId = current.syncId
        let part = current.part
        contactsSyncAckTask?.cancel()
        contactsSyncAckTask = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(Self.contactsSyncAckTimeout * 1_000_000_000))
            guard let self, !Task.isCancelled else { return }
            guard let active = self.contactsSyncState, active.syncId == syncId, active.part == part else { return }
            self.log("Contacts sync: no ack for part \(part + 1)/\(active.chunks.count) within \(Int(Self.contactsSyncAckTimeout)) s; aborting")
            self.abortContactsSync()
        }
    }

    private func handleContactsSyncAck(_ ack: AckMessage) {
        guard var current = contactsSyncState, contactsSyncAckTask != nil else { return }
        let ackSyncId = ack.syncId ?? ack.id
        guard ackSyncId == current.syncId, ack.part == current.part else {
            log("Contacts sync: ignored ack for mismatched part")
            return
        }
        contactsSyncAckTask?.cancel()
        contactsSyncAckTask = nil
        guard ack.success else {
            log("Contacts sync: Redmi refused part \(current.part + 1)/\(current.chunks.count) (\(ack.error ?? "unknown"))")
            abortContactsSync()
            return
        }
        if current.part + 1 < current.chunks.count {
            guard state == .authenticated, !isRemoteLink, !isCallActiveForLink else {
                log("Contacts sync: paused after part \(current.part + 1)/\(current.chunks.count)")
                abortContactsSync()
                return
            }
            current.part += 1
            contactsSyncState = current
            sendCurrentContactsSyncPart()
        } else {
            contactsSyncState = nil
            setLastSyncedContactsDigest(current.digest, for: current.gatewayId)
            log("Contacts sync: delivered \(current.chunks.count) part(s) (digest=\(current.digest))")
            maybeSyncContacts(reason: "updated during sync")
        }
    }

    private func handleContactsSyncUnsupported() {
        contactsSyncUnsupported = true
        abortContactsSync()
        log("Contacts sync: Redmi does not support contacts_sync (older build)")
    }

    private func abortContactsSync() {
        contactsSyncAckTask?.cancel()
        contactsSyncAckTask = nil
        contactsSyncState = nil
    }

    // MARK: - Contact upsert (Redmi -> iPhone)

    private func handleContactUpsert(_ message: ContactUpsertMessage) {
        guard !isRemoteLink else {
            log("Contact upsert ignored over remote link (syncId=\(message.syncId))")
            send([
                "type": "ack",
                "action": "contact_upsert",
                "syncId": message.syncId,
                "success": false,
                "error": "remote_link"
            ])
            return
        }
        guard CNContactStore.authorizationStatus(for: .contacts) == .authorized else {
            log("Contact upsert refused: contacts not authorized (syncId=\(message.syncId))")
            send([
                "type": "ack",
                "action": "contact_upsert",
                "syncId": message.syncId,
                "success": false,
                "error": "not_authorized"
            ])
            return
        }
        let gatewayId = pairing?.gatewayId
        let currentContacts = PhoneContactDirectory.shared.contacts
        let wasInSync: Bool
        if let gatewayId, !currentContacts.isEmpty {
            wasInSync = Self.contactsDigest(for: currentContacts) == lastSyncedContactsDigest(for: gatewayId)
        } else {
            wasInSync = false
        }
        Task { @MainActor [weak self] in
            let result = await PhoneContactDirectory.shared.importFromRedmi(message.items)
            guard let self else { return }
            switch result {
            case .success(let outcome):
                if outcome.added > 0 {
                    let updated = await PhoneContactDirectory.shared.refreshAndReturnContacts()
                    if wasInSync, let gatewayId, !updated.isEmpty {
                        self.setLastSyncedContactsDigest(Self.contactsDigest(for: updated), for: gatewayId)
                    }
                }
                self.log("Contact upsert applied: added=\(outcome.added) skipped=\(outcome.skipped) (syncId=\(message.syncId))")
                self.send([
                    "type": "ack",
                    "action": "contact_upsert",
                    "syncId": message.syncId,
                    "success": true
                ])
            case .failure(let error):
                self.log("Contact upsert failed: \(error.localizedDescription) (syncId=\(message.syncId))")
                self.send([
                    "type": "ack",
                    "action": "contact_upsert",
                    "syncId": message.syncId,
                    "success": false,
                    "error": "save_failed"
                ])
            }
        }
    }

    /// Deterministic 16-hex SHA-256 digest of sorted `(name, normalizedNumbers)`.
    private static func contactsDigest(for contacts: [PhoneContact]) -> String {
        let rows: [String] = contacts.compactMap { contact in
            let normalized = Array(Set(contact.numbers.map { PhoneIdentity.key($0) }.filter { !$0.isEmpty })).sorted()
            guard !normalized.isEmpty else { return nil }
            let name = contact.name.trimmingCharacters(in: .whitespacesAndNewlines)
            return "\(name)\t\(normalized.joined(separator: ","))"
        }.sorted()
        return BridgeCrypto.sha256Hex(Data(rows.joined(separator: "\n").utf8), prefixBytes: 8)
    }

    /// Splits contacts into JSON item arrays so each `contacts_sync` frame stays within 7,500 UTF-8 bytes.
    private static func buildContactSyncChunks(from contacts: [PhoneContact]) -> [[[String: Any]]] {
        let envelopeBudget = 160
        let maxItemsBytes = contactsSyncMaxFrameBytes - envelopeBudget
        var chunks: [[[String: Any]]] = []
        var current: [[String: Any]] = []
        var currentBytes = 0

        for contact in contacts {
            let cleanNumbers = contact.numbers
                .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
                .filter { !$0.isEmpty }
            guard !cleanNumbers.isEmpty else { continue }
            var item: [String: Any] = [
                "id": contact.id,
                "name": contact.name,
                "numbers": cleanNumbers
            ]
            guard var encoded = try? JSONSerialization.data(withJSONObject: item) else { continue }
            if encoded.count > maxItemsBytes {
                item = [
                    "id": String(contact.id.prefix(64)),
                    "name": String(contact.name.prefix(120)),
                    "numbers": Array(cleanNumbers.prefix(10)).map { String($0.prefix(32)) }
                ]
                guard let clamped = try? JSONSerialization.data(withJSONObject: item),
                      clamped.count <= maxItemsBytes else { continue }
                encoded = clamped
            }
            let itemBytes = encoded.count
            if !current.isEmpty, currentBytes + itemBytes + 1 > maxItemsBytes {
                chunks.append(current)
                current = []
                currentBytes = 0
            }
            current.append(item)
            currentBytes += itemBytes + 1
        }
        if !current.isEmpty { chunks.append(current) }
        return chunks
    }
}

/// The diagnostics log on disk, written off the main actor.
///
/// Kept outside the connection type on purpose: that type is main-actor isolated, and a file write
/// from there would either block the interface or need an isolation hop per line. The file is
/// capped and rotated once, so it cannot grow without bound on a phone that runs for weeks.
enum LogFile {
    private static let queue = DispatchQueue(label: "com.ilkay.redmigateway.logfile", qos: .utility)
    private static let maxBytes = 512 * 1024

    static var url: URL? {
        FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first?
            .appendingPathComponent("app-log.txt")
    }

    static func append(_ text: String) {
        queue.async { write(text) }
    }

    private static func write(_ text: String) {
        guard let url else { return }
        if let size = (try? FileManager.default.attributesOfItem(atPath: url.path)[.size]) as? NSNumber,
           size.intValue > maxBytes {
            let previous = url.deletingLastPathComponent().appendingPathComponent("app-log.1.txt")
            try? FileManager.default.removeItem(at: previous)
            try? FileManager.default.moveItem(at: url, to: previous)
        }
        let data = Data(text.utf8)
        if let handle = try? FileHandle(forWritingTo: url) {
            defer { try? handle.close() }
            _ = try? handle.seekToEnd()
            try? handle.write(contentsOf: data)
        } else {
            try? data.write(to: url, options: .atomic)
        }
    }

    /// Puts the end of the previous run's file back on screen at launch, for Advanced > Diagnostics
    /// and the copied report. Screen only; see GatewayConnection.showPreviousRunLog.
    @MainActor
    static func replayTail(_ lines: Int = 40) {
        // No file yet: the first run of this install.
        guard let url, let text = try? String(contentsOf: url, encoding: .utf8) else { return }
        GatewayConnection.shared.showPreviousRunLog(text.split(separator: "\n").suffix(lines).map(String.init))
    }
}

/// Discovers the Redmi on the local network with Bonjour (_redmigateway._tcp).
public final class NWGatewayDiscovery {
    public var onEndpointFound: ((_ host: String, _ port: Int, _ deviceId: String?) -> Void)?

    private var browser: NWBrowser?
    private var activeResolvers: [NWEndpoint: NWConnection] = [:]
    private let queue = DispatchQueue(label: "com.ilkay.redmigateway.discovery", qos: .utility)
    public private(set) var isSearching = false

    public init() {}

    public func start() {
        queue.async { [weak self] in
            guard let self, !self.isSearching else { return }
            self.isSearching = true
            let parameters = NWParameters()
            parameters.includePeerToPeer = true
            let browser = NWBrowser(for: .bonjour(type: "_redmigateway._tcp", domain: "local."), using: parameters)
            self.browser = browser
            browser.stateUpdateHandler = { [weak self, weak browser] state in
                switch state {
                case .failed, .cancelled:
                    // Only the current browser ends the search. A network change runs stop() then
                    // start(), and the old browser's late .cancelled cleared isSearching for the new
                    // one: the next stop() did nothing and the next start() left another running.
                    self?.queue.async {
                        guard let self, self.browser === browser else { return }
                        self.browser?.cancel()
                        self.browser = nil
                        self.isSearching = false
                    }
                default:
                    break
                }
            }
            browser.browseResultsChangedHandler = { [weak self] _, changes in
                guard let self else { return }
                for change in changes {
                    switch change {
                    case .added(let result): self.resolve(result: result)
                    case .changed(_, let result, _): self.resolve(result: result)
                    default: break
                    }
                }
            }
            browser.start(queue: self.queue)
        }
    }

    public func stop() {
        queue.async { [weak self] in
            guard let self, self.isSearching else { return }
            self.isSearching = false
            self.browser?.cancel()
            self.browser = nil
            for (_, connection) in self.activeResolvers { connection.cancel() }
            self.activeResolvers.removeAll()
        }
    }

    private func resolve(result: NWBrowser.Result) {
        var deviceId: String?
        if case let .bonjour(txtRecord) = result.metadata { deviceId = txtRecord["id"] }
        if deviceId == nil, case let .service(name, _, _, _) = result.endpoint, name.hasPrefix("RedmiGateway-") {
            deviceId = String(name.dropFirst("RedmiGateway-".count))
        }
        activeResolvers.removeValue(forKey: result.endpoint)?.cancel()

        let connection = NWConnection(to: result.endpoint, using: .tcp)
        activeResolvers[result.endpoint] = connection
        let timer = DispatchSource.makeTimerSource(queue: queue)
        timer.schedule(deadline: .now() + 3.0)
        timer.setEventHandler { [weak self, weak connection] in
            connection?.cancel()
            self?.activeResolvers.removeValue(forKey: result.endpoint)
        }
        timer.resume()

        connection.stateUpdateHandler = { [weak self, weak connection] state in
            guard let self, let connection else { return }
            switch state {
            case .ready:
                timer.cancel()
                if let remote = connection.currentPath?.remoteEndpoint, case let .hostPort(host, port) = remote {
                    var hostString: String
                    switch host {
                    case .ipv4(let ip): hostString = "\(ip)"
                    case .ipv6(let ip): hostString = "\(ip)"
                    case .name(let name, _): hostString = name
                    @unknown default: hostString = "\(host)"
                    }
                    if let percent = hostString.firstIndex(of: "%") { hostString = String(hostString[..<percent]) }
                    let portNumber = Int(port.rawValue)
                    if !hostString.isEmpty, portNumber > 0 {
                        DispatchQueue.main.async { self.onEndpointFound?(hostString, portNumber, deviceId) }
                    }
                }
                connection.cancel()
                self.activeResolvers.removeValue(forKey: result.endpoint)
            case .failed, .cancelled:
                timer.cancel()
                self.activeResolvers.removeValue(forKey: result.endpoint)
            default:
                break
            }
        }
        connection.start(queue: queue)
    }
}
