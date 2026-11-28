import CoreBluetooth
import SwiftUI
import UIKit
import WebKit

/// CoreBluetooth side of the navigator.bluetooth shim (Web/ble-polyfill.js).
/// The page calls window.webkit.messageHandlers.ble.postMessage({id, cmd, args})
/// and gets answers through window.__bleReply(id, ok, value).
final class BLE: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate, WKScriptMessageHandler {
    static let shared = BLE()

    weak var webView: WKWebView?

    private var central: CBCentralManager!
    private var peripherals: [UUID: CBPeripheral] = [:]
    private var names: [UUID: String] = [:]
    private var looksLikeStick: Set<UUID> = []
    private var connectReplies: [UUID: Int] = [:]
    private var servicesLeft: [UUID: Int] = [:]
    private var whenPoweredOn: [() -> Void] = []
    private var lastModeWrite = Date.distantPast
    private var backgroundTask: UIBackgroundTaskIdentifier = .invalid
    /// what the sticks should run on their own while the app is in the background
    private var backgroundMode: Int = 0x8A   // smooth rainbow; -1 = keep the current colour

    private let base = "-0000-1000-8000-00805f9b34fb"

    override init() {
        super.init()
        central = CBCentralManager(delegate: self, queue: .main)
    }

    // MARK: - messages from the page

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        guard let body = message.body as? [String: Any],
              let id = body["id"] as? Int,
              let cmd = body["cmd"] as? String else { return }
        let args = body["args"] as? [String: Any] ?? [:]

        switch cmd {
        case "request":
            whenReady(id) { self.request(id) }
        case "connect":
            withPeripheral(args, id) { p in self.connect(p, id) }
        case "disconnect":
            withPeripheral(args, id) { p in
                self.central.cancelPeripheralConnection(p)
                self.reply(id, true, nil)
            }
        case "service":
            withPeripheral(args, id) { p in
                let ok = self.service(p, args["svc"]) != nil
                self.reply(id, ok, ok ? nil : "service not found")
            }
        case "char":
            withPeripheral(args, id) { p in
                let ok = self.characteristic(p, args["svc"], args["char"]) != nil
                self.reply(id, ok, ok ? nil : "characteristic not found")
            }
        case "write":
            withPeripheral(args, id) { p in self.write(p, args, id) }
        case "bgmode":
            if let m = args["mode"] as? Int { backgroundMode = m }
            reply(id, true, nil)
        default:
            reply(id, false, "unknown command \(cmd)")
        }
    }

    private func whenReady(_ id: Int, _ action: @escaping () -> Void) {
        switch central.state {
        case .poweredOn:
            action()
        case .unauthorized:
            reply(id, false, "Bluetooth не дозволено: Параметри → Світло Дует → Bluetooth")
        case .poweredOff:
            reply(id, false, "Bluetooth вимкнений на iPhone")
        case .unsupported:
            reply(id, false, "Bluetooth LE не підтримується")
        default:
            whenPoweredOn.append(action)
            DispatchQueue.main.asyncAfter(deadline: .now() + 4) {
                if self.central.state != .poweredOn, !self.whenPoweredOn.isEmpty {
                    self.whenPoweredOn.removeAll()
                    self.reply(id, false, "Bluetooth ще не готовий, спробуй ще раз")
                }
            }
        }
    }

    private func withPeripheral(_ args: [String: Any], _ id: Int, _ action: (CBPeripheral) -> Void) {
        guard let s = args["dev"] as? String, let uuid = UUID(uuidString: s), let p = peripherals[uuid] else {
            reply(id, false, "device not found")
            return
        }
        action(p)
    }

    // MARK: - choose a stick

    private func request(_ id: Int) {
        central.scanForPeripherals(withServices: nil, options: [CBCentralManagerScanOptionAllowDuplicatesKey: false])
        DispatchQueue.main.asyncAfter(deadline: .now() + 3.5) {
            self.central.stopScan()
            var list = self.peripherals.values.filter { $0.state != .connected && self.looksLikeStick.contains($0.identifier) }
            if list.isEmpty {
                list = self.peripherals.values.filter { $0.state != .connected && self.names[$0.identifier] != nil }
            }
            list.sort { (self.names[$0.identifier] ?? "") < (self.names[$1.identifier] ?? "") }
            self.presentPicker(list, id)
        }
    }

    private func presentPicker(_ list: [CBPeripheral], _ id: Int) {
        guard let top = Self.topController() else {
            reply(id, false, "no window")
            return
        }
        let sheet = UIAlertController(
            title: list.isEmpty ? "Палок не знайдено" : "Вибери палку",
            message: list.isEmpty ? "Увімкни палки й закрий Magic Lantern, потім спробуй ще раз." : nil,
            preferredStyle: .actionSheet)
        for p in list {
            let name = names[p.identifier] ?? "Пристрій"
            sheet.addAction(UIAlertAction(title: name, style: .default) { _ in
                self.reply(id, true, ["id": p.identifier.uuidString, "name": name])
            })
        }
        sheet.addAction(UIAlertAction(title: "Скасувати", style: .cancel) { _ in
            self.reply(id, false, "NotFoundError: User cancelled the requestDevice() chooser.")
        })
        if let pop = sheet.popoverPresentationController {
            pop.sourceView = top.view
            pop.sourceRect = CGRect(x: top.view.bounds.midX, y: top.view.bounds.midY, width: 1, height: 1)
        }
        top.present(sheet, animated: true)
    }

    private static func topController() -> UIViewController? {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        var top = scenes.flatMap { $0.windows }.first { $0.isKeyWindow }?.rootViewController
        while let presented = top?.presentedViewController { top = presented }
        return top
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                        advertisementData: [String: Any], rssi RSSI: NSNumber) {
        let id = peripheral.identifier
        peripherals[id] = peripheral
        if let n = (advertisementData[CBAdvertisementDataLocalNameKey] as? String) ?? peripheral.name {
            names[id] = n.trimmingCharacters(in: .whitespaces)
        }
        let n = (names[id] ?? "").uppercased()
        let services = advertisementData[CBAdvertisementDataServiceUUIDsKey] as? [CBUUID] ?? []
        if n.hasPrefix("MELK") || n.hasPrefix("ELK") || n.contains("BLEDOM") || n.hasPrefix("LEDBLE")
            || n.contains("OC21") || services.contains(CBUUID(string: "FFF0")) {
            looksLikeStick.insert(id)
        }
    }

    // MARK: - connect

    private func connect(_ p: CBPeripheral, _ id: Int) {
        p.delegate = self
        if p.state == .connected, p.services != nil {
            reply(id, true, nil)
            return
        }
        connectReplies[p.identifier] = id
        central.connect(p, options: nil)
        DispatchQueue.main.asyncAfter(deadline: .now() + 15) {
            if let rid = self.connectReplies.removeValue(forKey: p.identifier) {
                self.central.cancelPeripheralConnection(p)
                self.reply(rid, false, "NetworkError: Connection timeout")
            }
        }
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        peripheral.delegate = self
        peripheral.discoverServices(nil)
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        if let rid = connectReplies.removeValue(forKey: peripheral.identifier) {
            reply(rid, false, "NetworkError: " + (error?.localizedDescription ?? "connection failed"))
        }
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        if let rid = connectReplies.removeValue(forKey: peripheral.identifier) {
            reply(rid, false, "NetworkError: disconnected")
        }
        js("window.__bleEvent&&window.__bleEvent('disconnected','\(peripheral.identifier.uuidString)')")
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        let services = peripheral.services ?? []
        if services.isEmpty {
            finishConnect(peripheral)
            return
        }
        servicesLeft[peripheral.identifier] = services.count
        for s in services { peripheral.discoverCharacteristics(nil, for: s) }
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        let left = (servicesLeft[peripheral.identifier] ?? 1) - 1
        servicesLeft[peripheral.identifier] = left
        if left <= 0 { finishConnect(peripheral) }
    }

    private func finishConnect(_ p: CBPeripheral) {
        if let rid = connectReplies.removeValue(forKey: p.identifier) { reply(rid, true, nil) }
    }

    // MARK: - services / characteristics / writes

    private func uuid(_ value: Any?) -> CBUUID? {
        var s: String
        if let n = value as? Int { s = String(format: "%04x", n) }
        else if let str = value as? String { s = str.lowercased() }
        else { return nil }
        if s.count == 36, s.hasPrefix("0000"), s.hasSuffix(base) {
            s = String(s.dropFirst(4).prefix(4))
        }
        return CBUUID(string: s)
    }

    private func service(_ p: CBPeripheral, _ svc: Any?) -> CBService? {
        guard let u = uuid(svc) else { return nil }
        return p.services?.first { $0.uuid == u }
    }

    private func characteristic(_ p: CBPeripheral, _ svc: Any?, _ ch: Any?) -> CBCharacteristic? {
        guard let s = service(p, svc), let u = uuid(ch) else { return nil }
        return s.characteristics?.first { $0.uuid == u }
    }

    private func write(_ p: CBPeripheral, _ args: [String: Any], _ id: Int) {
        guard p.state == .connected,
              let ch = characteristic(p, args["svc"], args["char"]),
              let bytes = args["data"] as? [Int] else {
            reply(id, false, "NetworkError: not connected")
            return
        }
        send(p, ch, bytes)
        reply(id, true, nil)
    }

    private func send(_ p: CBPeripheral, _ ch: CBCharacteristic, _ bytes: [Int]) {
        let data = Data(bytes.map { UInt8(truncatingIfNeeded: $0) })
        if bytes.count > 3, bytes[0] == 0x7E, bytes[2] == 0x03 { lastModeWrite = Date() }
        if ch.properties.contains(.writeWithoutResponse) {
            // newest frame wins: if the radio is busy this frame is skipped, the next one follows
            if p.canSendWriteWithoutResponse || (bytes.count > 2 && bytes[2] != 0x05) {
                p.writeValue(data, for: ch, type: .withoutResponse)
            }
        } else {
            p.writeValue(data, for: ch, type: .withResponse)
        }
    }

    // MARK: - background: hand the sticks their own built-in effect

    func appPhaseChanged(_ phase: ScenePhase) {
        switch phase {
        case .inactive:
            // the page is still alive here: ask it which built-in mode the user picked
            js("(function(){try{var m=S.bgMode==='mode'?mode:(+S.bgMode);window.webkit.messageHandlers.ble.postMessage({id:0,cmd:'bgmode',args:{mode:m}})}catch(e){}})()")
        case .background:
            backgroundTask = UIApplication.shared.beginBackgroundTask { self.endBackgroundTask() }
            let enteredAt = Date()
            js("typeof handOff==='function'&&handOff()")
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.7) {
                // if the page did not manage to do it before iOS paused it, do it natively
                if self.lastModeWrite < enteredAt { self.nativeHandOff() }
                DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) { self.endBackgroundTask() }
            }
        case .active:
            js("typeof takeBack==='function'&&takeBack()")
        @unknown default:
            break
        }
    }

    private func nativeHandOff() {
        guard backgroundMode >= 0 else { return }
        let cmd = [0x7E, 0x07, 0x03, backgroundMode, 0x03, 0xFF, 0xFF, 0x00, 0xEF]
        for p in peripherals.values where p.state == .connected {
            for s in p.services ?? [] {
                for ch in s.characteristics ?? [] where ch.uuid == CBUUID(string: "FFF3") || ch.uuid == CBUUID(string: "FFE1") || ch.uuid == CBUUID(string: "FFD9") {
                    send(p, ch, cmd)
                }
            }
        }
    }

    private func endBackgroundTask() {
        if backgroundTask != .invalid {
            UIApplication.shared.endBackgroundTask(backgroundTask)
            backgroundTask = .invalid
        }
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        if central.state == .poweredOn {
            let waiting = whenPoweredOn
            whenPoweredOn.removeAll()
            waiting.forEach { $0() }
        }
    }

    // MARK: - answers to the page

    private func reply(_ id: Int, _ ok: Bool, _ value: Any?) {
        guard id != 0 else { return }
        var json = "null"
        if let v = value, JSONSerialization.isValidJSONObject([v]),
           let d = try? JSONSerialization.data(withJSONObject: [v]),
           let s = String(data: d, encoding: .utf8) {
            json = String(s.dropFirst().dropLast())
        }
        js("window.__bleReply&&window.__bleReply(\(id),\(ok),\(json))")
    }

    private func js(_ code: String) {
        webView?.evaluateJavaScript(code, completionHandler: nil)
    }
}
