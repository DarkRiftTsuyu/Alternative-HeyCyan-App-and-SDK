import AVFoundation
import CoreBluetooth
import CyanBridgeShared
import MediaPlayer
import UIKit

/// Hears the AI button of glasses the app has no protocol for:
/// - AIMB glasses: their own Bluetooth messages (C5A2), on a link of its own next to the app's. iOS wakes the app for
///   those, so this works with the screen off. IosServerButton starts the question and hears it through the glasses;
/// - other glasses, only while the app is on screen: as a media key (iOS gives those to the app that is playing, so
///   silence plays in a loop), or as a raw Bluetooth message. IosServerButton decides which message is the button.
/// Only with the user's own server (IosServerButton.isActive). It never plays over other audio, and only writes what
/// IosServerButton asks for (AimbCamera: the photo for a question, the end of the microphone).
@MainActor
final class GlassesButtonListener: NSObject {
    static let shared = GlassesButtonListener()

    private var timer: Timer?
    private var silence: AVAudioPlayer?
    private var quietSince = Date()
    private var keysOn = false
    private var lastKey = Date.distantPast

    private var central: CBCentralManager?
    private var glasses: CBPeripheral?
    /// The linked glasses have the characteristic whose messages are known: no media keys, no silence.
    private var knowsButton = false
    private static let button = CBUUID(string: "C5A2")
    private static let requests = CBUUID(string: "C5A1")
    private static let lastGlasses = "yukiButtonGlasses"
    private var scanUntil = Date.distantPast
    private var nextLook = Date.distantPast
    private var seen: [String: Date] = [:]
    private var windowStart = Date()
    private var sentInWindow = 0

    private static let commonServices = [
        "180A", "180F", "1812", "1800", "1801", "FFF0", "FFE0", "FEE7", "FEE0", "FF00", "FFB0", "FF10", "C5A0", "AE00", "AE30", "AF30",
        "7905FFF0-B5CE-4E99-A40F-4B1E122D00D0", "6E40FFF0-B5A3-F393-E0A9-E50E24DCCA9E",
        "6E400001-B5A3-F393-E0A9-E50E24DCCA9E", "DE5BF728-D711-4E47-AF26-65E3012A5DC7",
    ].map { CBUUID(string: $0) }

    func start() {
        guard timer == nil else { return }
        timer = Timer.scheduledTimer(withTimeInterval: 0.5, repeats: true) { _ in
            Task { @MainActor in GlassesButtonListener.shared.tick() }
        }
        for name in [UIApplication.didEnterBackgroundNotification, UIApplication.willTerminateNotification] {
            NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) { _ in
                Task { @MainActor in GlassesButtonListener.shared.stopSilence(release: true) }
            }
        }
        NotificationCenter.default.addObserver(
            forName: AVAudioSession.interruptionNotification, object: nil, queue: .main
        ) { note in
            // Siri or a call took the sound: the glasses' button may have opened it.
            let type = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt ?? 99
            Task { @MainActor in
                let me = GlassesButtonListener.shared
                me.silence = nil
                me.quietSince = Date()
                me.report("audio", type == 1 ? "interruption began" : "interruption ended")
            }
        }
        // Launched in the background for the glasses: iOS hands the link back only if Bluetooth is asked for at once.
        tick()
    }

    private func tick() {
        let active = UIApplication.shared.applicationState == .active
        let mine = IosServerButton.shared.isActive()
        if mine { lookForGlasses(scan: active) }
        guard active, mine else {
            stopSilence(release: UIApplication.shared.applicationState == .background)
            return
        }
        if knowsButton { return stopSilence(release: !IosServerButton.shared.isBusy()) }
        if IosServerButton.shared.isBusy() {
            stopSilence(release: false)
            quietSince = Date()
            return
        }
        keepSilencePlaying()
    }

    // MARK: Media keys

    private func keepSilencePlaying() {
        if let silence, silence.isPlaying { return }
        let session = AVAudioSession.sharedInstance()
        // Recording, Live and a call own the session; music of another app is left alone.
        let ours: Set<AVAudioSession.Category> = [.ambient, .soloAmbient, .playback]
        guard Date().timeIntervalSince(quietSince) > 2, ours.contains(session.category), !session.isOtherAudioPlaying else { return }
        do {
            try session.setCategory(.playback, mode: .default, options: [])
            try session.setActive(true)
            let player = try AVAudioPlayer(data: Self.silentSound)
            player.numberOfLoops = -1
            guard player.play() else { return }
            silence = player
            listenForKeys()
            MPNowPlayingInfoCenter.default().nowPlayingInfo = [
                MPMediaItemPropertyTitle: "Yuki", MPNowPlayingInfoPropertyPlaybackRate: 1.0,
            ]
        } catch {
            quietSince = Date().addingTimeInterval(10)
            NSLog("GlassesButton: no media keys now (%@)", error.localizedDescription)
        }
    }

    /// Before a question the app sets the session up itself, so it is only let go of when the app leaves the screen.
    private func stopSilence(release: Bool) {
        guard let player = silence else { return }
        player.stop()
        silence = nil
        guard release else { return }
        MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }

    private func listenForKeys() {
        guard !keysOn else { return }
        keysOn = true
        let keys = MPRemoteCommandCenter.shared()
        for (command, name) in [
            (keys.togglePlayPauseCommand, "play/pause"), (keys.playCommand, "play"), (keys.pauseCommand, "pause"),
            (keys.stopCommand, "stop"), (keys.nextTrackCommand, "next"), (keys.previousTrackCommand, "previous"),
        ] {
            command.isEnabled = true
            command.addTarget { _ in
                Task { @MainActor in GlassesButtonListener.shared.key(name) }
                return .success
            }
        }
    }

    private func key(_ name: String) {
        report("media", name)
        // Glasses often send "pause" by themselves when a question or its answer ends.
        guard !knowsButton, silence != nil, Date().timeIntervalSince(lastKey) > 1.5, !IosServerButton.shared.isBusy() else { return }
        lastKey = Date()
        stopSilence(release: false)
        quietSince = Date().addingTimeInterval(3)
        IosServerButton.shared.ask(source: name)
    }

    /// One second of 16-bit silence.
    private static let silentSound: Data = {
        let rate: UInt32 = 8_000, bytes = rate * 2
        var wav = Data("RIFF".utf8)
        func add<T: FixedWidthInteger>(_ value: T) { withUnsafeBytes(of: value.littleEndian) { wav.append(contentsOf: $0) } }
        add(36 + bytes); wav.append(Data("WAVEfmt ".utf8)); add(UInt32(16)); add(UInt16(1)); add(UInt16(1))
        add(rate); add(rate * 2); add(UInt16(2)); add(UInt16(16)); wav.append(Data("data".utf8)); add(bytes)
        wav.append(Data(count: Int(bytes)))
        return wav
    }()

    // MARK: Bluetooth

    private func lookForGlasses(scan: Bool) {
        if central == nil {
            // iOS keeps the link when it ends the app to free memory, and starts the app again for the next press.
            central = CBCentralManager(delegate: self, queue: .main, options: [CBCentralManagerOptionRestoreIdentifierKey: "yuki.button"])
        }
        guard let central, central.state == .poweredOn else { return }
        if central.isScanning, Date() > scanUntil { central.stopScan() }
        if let glasses, glasses.state == .connected || glasses.state == .connecting { return }
        guard Date() > nextLook else { return }
        nextLook = Date().addingTimeInterval(30)
        if let id = IosServerButton.shared.linkedGlasses().flatMap(UUID.init(uuidString:)),
           let known = central.retrievePeripherals(withIdentifiers: [id]).first {
            return link(known)
        }
        if let near = central.retrieveConnectedPeripherals(withServices: Self.commonServices).first(where: { Self.isGlasses($0.name) }) {
            return link(near)
        }
        if let id = UserDefaults.standard.string(forKey: Self.lastGlasses).flatMap(UUID.init(uuidString:)),
           let known = central.retrievePeripherals(withIdentifiers: [id]).first {
            return link(known)
        }
        guard scan else { return }
        scanUntil = Date().addingTimeInterval(12)
        central.scanForPeripherals(withServices: nil)
    }

    private static func isGlasses(_ name: String?) -> Bool { name?.uppercased().hasPrefix("AIMB") == true }

    private func link(_ peripheral: CBPeripheral) {
        central?.stopScan()
        glasses = peripheral
        knowsButton = false
        peripheral.delegate = self
        central?.connect(peripheral) // Has no time limit: iOS connects once the glasses are near, also in the background.
    }

    private func connectWriter(_ peripheral: CBPeripheral, _ characteristic: CBCharacteristic) {
        IosServerButton.shared.connectWriter { [weak peripheral] data in
            guard let peripheral, peripheral.state == .connected else { return }
            peripheral.writeValue(data, for: characteristic, type: .withoutResponse)
        }
    }

    private func heard(_ characteristic: String, _ data: Data) {
        let detail = characteristic + " " + data.prefix(48).map { String(format: "%02x", $0) }.joined()
        let now = Date()
        if let last = seen[detail], now.timeIntervalSince(last) < 1 { return }
        if seen.count > 300 { seen.removeAll() }
        seen[detail] = now
        report("ble", detail)
    }

    private func report(_ kind: String, _ detail: String) {
        let now = Date()
        if now.timeIntervalSince(windowStart) > 60 { windowStart = now; sentInWindow = 0 }
        sentInWindow += 1
        // A stream (sound, a picture) is not a button.
        guard sentInWindow <= 60 else { return }
        IosServerButton.shared.report(kind: kind, detail: detail)
    }
}

extension GlassesButtonListener: @preconcurrency CBCentralManagerDelegate, @preconcurrency CBPeripheralDelegate {
    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        guard central.state == .poweredOn else {
            glasses = nil
            knowsButton = false
            return
        }
        // Given back by iOS after a relaunch.
        if let glasses, glasses.state == .connected { glasses.discoverServices(nil) }
    }

    func centralManager(_ central: CBCentralManager, willRestoreState dict: [String: Any]) {
        guard let kept = (dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral])?.first else { return }
        glasses = kept
        kept.delegate = self
        knowsButton = Self.hasButton(kept)
        let known = (kept.services ?? []).flatMap { $0.characteristics ?? [] }
        if let requests = known.first(where: { $0.uuid == Self.requests }) { connectWriter(kept, requests) }
    }

    private static func hasButton(_ peripheral: CBPeripheral) -> Bool {
        (peripheral.services ?? []).contains { ($0.characteristics ?? []).contains { $0.uuid == button } }
    }

    func centralManager(
        _ central: CBCentralManager, didDiscover peripheral: CBPeripheral, advertisementData: [String: Any], rssi RSSI: NSNumber
    ) {
        let name = advertisementData[CBAdvertisementDataLocalNameKey] as? String ?? peripheral.name
        if Self.isGlasses(name) { link(peripheral) }
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        report("link", "connected " + (peripheral.name ?? "?"))
        UserDefaults.standard.set(peripheral.identifier.uuidString, forKey: Self.lastGlasses)
        peripheral.discoverServices(nil)
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) { glasses = nil }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        report("link", "lost")
        IosServerButton.shared.connectWriter(write: nil)
        // At once: a suspended app gets no later chance.
        if IosServerButton.shared.isActive() { link(peripheral) } else { glasses = nil }
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        for service in peripheral.services ?? [] { peripheral.discoverCharacteristics(nil, for: service) }
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        let found = service.characteristics ?? []
        report("service", service.uuid.uuidString + ": " + found.map { "\($0.uuid.uuidString)/\($0.properties.rawValue)" }.joined(separator: " "))
        if found.contains(where: { $0.uuid == Self.button }) { knowsButton = true }
        if let requests = found.first(where: { $0.uuid == Self.requests }) { connectWriter(peripheral, requests) }
        for one in found where one.properties.contains(.notify) || one.properties.contains(.indicate) {
            peripheral.setNotifyValue(true, for: one)
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard error == nil, let data = characteristic.value else { return }
        if characteristic.uuid == Self.button, IosServerButton.shared.message(data: data) {
            if IosServerButton.shared.isBusy() { stopSilence(release: false) }
            return
        }
        heard(characteristic.uuid.uuidString, data)
    }
}
