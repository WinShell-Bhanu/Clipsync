


import Foundation
import FirebaseFirestore
import AppKit
import Combine
import CryptoKit

protocol OTPNotificationDelegate: AnyObject {
    var statusItem: NSStatusItem? { get }
}


class OTPNotificationManager: ObservableObject {
    static let shared = OTPNotificationManager()
    private var listener: ListenerRegistration?
    @Published var lastOTPCode: String? = nil
    @Published var showOTPIndicator = false
    private var lastOTPTime: Date?
    private let listenStateLock = NSLock()
    private var _shouldListen = false
    private var shouldListen: Bool {
        get {
            listenStateLock.lock()
            defer { listenStateLock.unlock() }
            return _shouldListen
        }
        set {
            listenStateLock.lock()
            _shouldListen = newValue
            listenStateLock.unlock()
        }
    }
    private var indicatorDismissWorkItem: DispatchWorkItem?
    private var bubbleDismissWorkItem: DispatchWorkItem?


    weak var delegate: OTPNotificationDelegate?


    private var currentBubbleWindow: OTPBubbleWindow?


    private var sharedSecretHex: String? {
        return KeychainHelper.getEncryptionKey()
    }


    var hasRecentOTP: Bool {
        guard let lastTime = lastOTPTime, lastOTPCode != nil else { return false }
        return Date().timeIntervalSince(lastTime) < 60
    }


    private init() {}


    func startListening(retryCount: Int = 0) {
        guard UserDefaults.standard.string(forKey: "sync_mode") != "local" else {
            stopListening()
            return
        }

        shouldListen = true

        guard let pairingId = PairingManager.shared.pairingId else {
            if retryCount < 5 {
                DispatchQueue.main.asyncAfter(deadline: .now() + 1.0) { [weak self] in
                    guard let self = self, self.shouldListen else { return }
                    self.startListening(retryCount: retryCount + 1)
                }
            }
            return
        }

        listener?.remove()

        listener = FirebaseManager.shared.db
            .collection("notifications")
            .whereField("pairingId", isEqualTo: pairingId)
            .whereField("type", isEqualTo: "OTP_NOTIFICATION")
            .addSnapshotListener { [weak self] snapshot, error in
                guard let self = self else { return }

                if error != nil {
                    DispatchQueue.main.asyncAfter(deadline: .now() + 5.0) { [weak self] in
                        guard let self = self, self.shouldListen else { return }
                        guard UserDefaults.standard.string(forKey: "sync_mode") != "local" else {
                            self.stopListening()
                            return
                        }
                        self.startListening(retryCount: 0)
                    }
                    return
                }

                guard let documents = snapshot?.documents else { return }

                // Check user preference
                let syncOTPs = UserDefaults.standard.object(forKey: "syncOTPs") as? Bool ?? true
                guard syncOTPs else { return }

                // Pick the single newest recent OTP document to avoid firing stale/duplicate bubbles.
                let newestDoc = documents
                    .compactMap { doc -> (date: Date, encryptedOTP: String)? in
                        let data = doc.data()
                        guard let timestamp = data["timestamp"] as? Timestamp,
                              let encryptedOTP = data["encryptedOTP"] as? String else { return nil }
                        return (timestamp.dateValue(), encryptedOTP)
                    }
                    .filter { Date().timeIntervalSince($0.date) < 30 }
                    .max(by: { $0.date < $1.date })

                guard let newestDoc,
                      let decryptedOTP = self.decrypt(newestDoc.encryptedOTP) else { return }

                DispatchQueue.main.async { [weak self] in
                    guard let self = self, self.shouldListen else { return }
                    guard self.lastOTPCode != decryptedOTP else { return }
                    self.handleOTPDetected(otpCode: decryptedOTP)
                }
            }
    }


    private func handleOTPDetected(otpCode: String) {
        let apply = { [weak self] in
            guard let self = self else { return }

            let pasteboard = NSPasteboard.general
            if pasteboard.string(forType: .string) != otpCode {
                ClipboardManager.shared.writeToPasteboardAndSuppress(content: otpCode)
            } else {
                // Prevent ClipboardManager from echoing the received OTP back to Android or saving it in history.
                ClipboardManager.shared.markPasteboardWrite(content: otpCode)
            }

            self.lastOTPCode = otpCode
            self.lastOTPTime = Date()
            self.showOTPIndicator = true

            self.pingMenuBar(with: otpCode)
            let playSound = UserDefaults.standard.object(forKey: "otp_sound_enabled") as? Bool ?? true
            if playSound {
                NSSound(named: "Tink")?.play()
            }

            self.indicatorDismissWorkItem?.cancel()
            let indicatorWork = DispatchWorkItem { [weak self] in
                self?.showOTPIndicator = false
            }
            self.indicatorDismissWorkItem = indicatorWork
            DispatchQueue.main.asyncAfter(deadline: .now() + 5.0, execute: indicatorWork)
        }

        if Thread.isMainThread {
            apply()
        } else {
            DispatchQueue.main.async(execute: apply)
        }
    }


    func reshowLastBubble() {
        let show = { [weak self] in
            guard let self = self, let otpCode = self.lastOTPCode, self.hasRecentOTP else { return }
            self.pingMenuBar(with: otpCode)
        }
        if Thread.isMainThread {
            show()
        } else {
            DispatchQueue.main.async(execute: show)
        }
    }


    /// Called by ClipSyncServer when an OTP arrives via the local TCP/BLE route instead of
    /// Firestore. Triggers the same bubble + sound + menu-bar animation as the Firestore path.
    func triggerBubble(otpCode: String) {
        handleOTPDetected(otpCode: otpCode)
    }


    private func pingMenuBar(with otpCode: String) {
        guard let appDelegate = self.delegate,
              let button = appDelegate.statusItem?.button else {
            return
        }

        button.contentTintColor = .systemGreen
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak button] in
            button?.contentTintColor = nil
        }

        bubbleDismissWorkItem?.cancel()
        bubbleDismissWorkItem = nil

        if let existingWindow = currentBubbleWindow {
            existingWindow.cleanup()
            currentBubbleWindow = nil
        }

        let bubbleWindow = OTPBubbleWindow(otpCode: otpCode, statusItemButton: button)
        self.currentBubbleWindow = bubbleWindow
        bubbleWindow.makeKeyAndOrderFront(nil)

        let dismissWork = DispatchWorkItem { [weak self, weak bubbleWindow] in
            bubbleWindow?.cleanup()
            if self?.currentBubbleWindow === bubbleWindow {
                self?.currentBubbleWindow = nil
            }
        }
        bubbleDismissWorkItem = dismissWork
        DispatchQueue.main.asyncAfter(deadline: .now() + 5.5, execute: dismissWork)

        animateMenuBarIcon(button: button)
    }


    private func animateMenuBarIcon(button: NSStatusBarButton) {
        let animation = CAKeyframeAnimation(keyPath: "transform.scale")
        animation.values = [1.0, 1.2, 0.9, 1.1, 1.0]
        animation.keyTimes = [0, 0.2, 0.4, 0.6, 0.8]
        animation.duration = 0.5
        animation.timingFunction = CAMediaTimingFunction(name: .easeInEaseOut)

        button.layer?.add(animation, forKey: "bounce")

        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak button] in
            button?.layer?.removeAnimation(forKey: "bounce")
        }
    }


    func stopListening() {
        shouldListen = false
        listener?.remove()
        listener = nil
        indicatorDismissWorkItem?.cancel()
        indicatorDismissWorkItem = nil
        bubbleDismissWorkItem?.cancel()
        bubbleDismissWorkItem = nil
    }


    deinit {
        stopListening()
    }


    private func decrypt(_ base64String: String) -> String? {
        guard let data = Data(base64Encoded: base64String) else { return nil }

        do {
            guard let secretHex = sharedSecretHex,
                  let keyData = hexToData(hex: secretHex) else { return nil }
            let key = SymmetricKey(data: keyData)
            let sealedBox = try AES.GCM.SealedBox(combined: data)
            let decryptedData = try AES.GCM.open(sealedBox, using: key)
            return String(data: decryptedData, encoding: .utf8)
        } catch {
            return nil
        }
    }


    private func hexToData(hex: String) -> Data? {
        let trimmed = hex.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.count % 2 == 0 else { return nil }
        var data = Data()
        data.reserveCapacity(trimmed.count / 2)
        var index = trimmed.startIndex
        while index < trimmed.endIndex {
            let nextIndex = trimmed.index(index, offsetBy: 2)
            guard let byte = UInt8(trimmed[index..<nextIndex], radix: 16) else {
                return nil
            }
            data.append(byte)
            index = nextIndex
        }
        guard data.count == 16 || data.count == 24 || data.count == 32 else { return nil }
        return data
    }
}
