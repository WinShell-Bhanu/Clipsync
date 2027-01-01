


// PairingManager.swift
// Manages the full device pairing lifecycle: listening for a new QR-scan pairing
// from Android, persisting state to UserDefaults, watching for remote unpairs,
// and restoring a valid pairing on relaunch (within the same boot session).

import Foundation
import FirebaseFirestore
import Combine

// MARK: - PairingManager

class PairingManager: ObservableObject {
    static let shared = PairingManager()
    
    // MARK: - Published State
    
    @Published var isPaired: Bool = KeychainHelper.load(for: "current_pairing_id") != nil || UserDefaults.standard.string(forKey: "current_pairing_id") != nil
    @Published var pairedDeviceName: String = UserDefaults.standard.string(forKey: "paired_device_name") ?? ""
    @Published var pairingId: String? = KeychainHelper.load(for: "current_pairing_id") ?? UserDefaults.standard.string(forKey: "current_pairing_id")
    @Published var isSetupComplete: Bool = UserDefaults.standard.bool(forKey: "is_setup_complete")
    @Published var pairingError: String? = nil
    
    private var pairingListener: ListenerRegistration?
    private var unpairingListener: ListenerRegistration?
    private var db: Firestore { FirebaseManager.shared.db }
    private var listenStartTime: Date?

    private var isLocalOnlyMode: Bool {
        UserDefaults.standard.string(forKey: "sync_mode") == "local"
    }
    
    // MARK: - Pairing Listener
    
    /// Begins listening for a new pairing document in Firestore that matches this Mac's device ID.
    func listenForPairing(macDeviceId: String) {
        guard !isPaired else { return }
        guard !isLocalOnlyMode else {
            stopListening()
            return
        }
        
        listenStartTime = Date().addingTimeInterval(-3600)
        DispatchQueue.main.async { self.pairingError = nil }
        
        self.startFirestoreListener(macDeviceId: macDeviceId)
    }
    
    
    /// Creates (or replaces) the Firestore snapshot listener for pairing documents.
    private func startFirestoreListener(macDeviceId: String) {
        pairingListener?.remove()
        pairingListener = nil
        
        pairingListener = db.collection("pairings")
            .whereField("macId", isEqualTo: macDeviceId)
            .addSnapshotListener { [weak self] snapshot, error in
                guard let self = self else { return }
                
                if let error = error {
                    let nsError = error as NSError
                    if nsError.code == 7 {
                        DispatchQueue.main.async {
                            self.pairingError = "Permission denied. Check Firestore rules."
                        }
                    } else if nsError.code == 14 {
                        DispatchQueue.main.async {
                            self.pairingError = "Network error. Check connection."
                        }
                    }
                    return
                }
                
                guard let documents = snapshot?.documents else { return }
                
                if documents.isEmpty { return }
                
                self.processDocuments(documents)
            }
    }
    
    
    /// Filters the snapshot documents to find a valid pairing created after listenStartTime.
    private func processDocuments(_ documents: [QueryDocumentSnapshot]) {
        var validPairing: QueryDocumentSnapshot?
        
        for doc in documents {
            let data = doc.data()
            
            guard let timestamp = data["timestamp"] as? Timestamp else {
                continue
            }
            
            let pairingDate = timestamp.dateValue()
            
            if let startTime = self.listenStartTime {
                if pairingDate > startTime {
                    validPairing = doc
                    break
                }
            }
        }
        
        guard let pairingDoc = validPairing else { return }
        
        self.processPairingData(pairingDoc)
    }
    
    
    /// Extracts pairing fields from a Firestore document and updates published state + UserDefaults.
    private func processPairingData(_ doc: QueryDocumentSnapshot) {
        let data = doc.data()
        guard let androidDeviceName = data["androidDeviceName"] as? String else { return }
        let pairingId = doc.documentID
        
        DispatchQueue.main.async {
            self.pairingId = pairingId
            self.pairedDeviceName = androidDeviceName
            self.isPaired = true
            self.pairingError = nil
            
            ClipboardManager.shared.listenForAndroidClipboard()
        }
        
        _ = KeychainHelper.save(pairingId, for: "current_pairing_id")
        UserDefaults.standard.set(pairingId, forKey: "current_pairing_id")
        UserDefaults.standard.set(androidDeviceName, forKey: "paired_device_name")
        
        self.startMonitoringPairingStatus(pairingId: pairingId)
        
        self.pairingListener?.remove()
        self.pairingListener = nil
    }

    /// Completes a local-only pairing without creating or validating any Firebase document.
    func completeLocalPairing(pairingId: String, androidDeviceName: String = "Android Device") {
        stopListening()
        unpairingListener?.remove()
        unpairingListener = nil

        _ = KeychainHelper.save(pairingId, for: "current_pairing_id")
        UserDefaults.standard.set(pairingId, forKey: "current_pairing_id")
        UserDefaults.standard.set(androidDeviceName, forKey: "paired_device_name")
        UserDefaults.standard.set("local", forKey: "sync_mode")

        DispatchQueue.main.async {
            self.pairingId = pairingId
            self.pairedDeviceName = androidDeviceName
            self.isPaired = true
            self.pairingError = nil
            self.isSetupComplete = false

            // Re-publish Bonjour TXT record now that pairingId exists.
            // The server started at QRGen time had an empty pairingId in its TXT
            // record — Android uses this field to identify the correct Mac.
            ClipSyncServer.shared.stop()
            ClipSyncServer.shared.start()
        }

        WakeupReceiver.shared.start()
    }
    
    
    /// Completes a BLE-only pairing (both "local" and "hybrid" modes) after ECDH + SAS confirmation.
    func completeBlePairing(pairingId: String, androidDeviceName: String, syncMode: String) {
        stopListening()
        unpairingListener?.remove()
        unpairingListener = nil

        let normalizedMode = (syncMode == "local") ? "local" : "hybrid"
        let displayName = androidDeviceName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            ? "Android Device"
            : androidDeviceName

        let keySaved = KeychainHelper.save(pairingId, for: "current_pairing_id")
        if !keySaved {
            BlePairingLog.event(
                "PAIRING_PERSISTENCE_FAILED",
                state: "completeBlePairing",
                ok: false,
                error: "Failed to save pairingId to Keychain; falling back to UserDefaults"
            )
        }
        UserDefaults.standard.set(pairingId, forKey: "current_pairing_id")
        UserDefaults.standard.set(displayName, forKey: "paired_device_name")
        UserDefaults.standard.set(normalizedMode, forKey: "sync_mode")
        UserDefaults.standard.set(false, forKey: "is_setup_complete")

        let applyState: () -> Void = {
            self.pairingId = pairingId
            self.pairedDeviceName = displayName
            self.isPaired = true
            self.pairingError = nil
            self.isSetupComplete = false

            // Re-publish Bonjour TXT record now that pairingId exists.
            ClipSyncServer.shared.stop()
            ClipSyncServer.shared.start()
            WakeupReceiver.shared.start()

            if normalizedMode != "local" {
                _ = FirebaseManager.shared
                ClipboardManager.shared.listenForAndroidClipboard()
                self.startMonitoringPairingStatus(pairingId: pairingId)
            }
        }

        if Thread.isMainThread {
            applyState()
        } else {
            DispatchQueue.main.async(execute: applyState)
        }
    }

    // MARK: - Unpairing
    
    /// Watches the pairing document for deletion so the Mac can react to a remote unpair from Android.
    func startMonitoringPairingStatus(pairingId: String) {
        guard !isLocalOnlyMode else { return }
        unpairingListener?.remove()
        var hasSeenDocumentExist = false
        
        unpairingListener = db.collection("pairings").document(pairingId)
            .addSnapshotListener { [weak self] snapshot, error in
                guard let self = self else { return }
                
                if error != nil { return }
                guard let snapshot = snapshot else { return }
                
                if snapshot.exists {
                    hasSeenDocumentExist = true
                    return
                }
                
                // Only unpair once we have observed this document exist at least once,
                // avoiding false unpairs while Android's initial Firestore write is in flight.
                if hasSeenDocumentExist {
                    self.unpair()
                }
            }
    }
    
    
    /// Tears down the active pairing Firestore listener.
    func stopListening() {
        pairingListener?.remove()
        pairingListener = nil
        listenStartTime = nil
    }
    
    
    /// Deletes the pairing document from Firestore, then calls unpair() regardless
    /// of whether the delete succeeded, so local state is always cleaned up.
    func clearPairing(onSuccess: @escaping () -> Void = {}, onFailure: @escaping (Error) -> Void = { _ in }) {
        if isLocalOnlyMode {
            unpair()
            DispatchQueue.main.async { onSuccess() }
            return
        }

        guard let pairingId = self.pairingId else {
            unpair()
            DispatchQueue.main.async { onSuccess() }
            return
        }
        
        var completed = false
        var timeoutWorkItem: DispatchWorkItem?
        let finishOnce: (Error?) -> Void = { [weak self] error in
            DispatchQueue.main.async {
                guard !completed else { return }
                completed = true
                timeoutWorkItem?.cancel()
                timeoutWorkItem = nil
                self?.unpair()
                if let error = error {
                    onFailure(error)
                } else {
                    onSuccess()
                }
            }
        }

        // Guard against hanging indefinitely when offline or Firestore is unreachable.
        let workItem = DispatchWorkItem {
            finishOnce(NSError(domain: "ClipSync", code: -1001, userInfo: [NSLocalizedDescriptionKey: "Remote pairing cleanup timed out."]))
        }
        timeoutWorkItem = workItem
        DispatchQueue.main.asyncAfter(deadline: .now() + 5.0, execute: workItem)

        db.collection("pairings")
            .document(pairingId)
            .delete { error in
                finishOnce(error)
            }
    }
    
    
    /// Resets all in-memory paired state, wipes UserDefaults keys, and stops clipboard sync.
    func unpair() {
        stopListening()
        unpairingListener?.remove()
        unpairingListener = nil
        
        DispatchQueue.main.async { [weak self] in
            guard let self = self else { return }
            self.isPaired = false
            self.pairedDeviceName = ""
            self.pairingId = nil
            self.isSetupComplete = false
            self.pairingError = nil
        }
        
        KeychainHelper.delete(for: "current_pairing_id")
        KeychainHelper.delete(for: "encryption_key")
        UserDefaults.standard.removeObject(forKey: "current_pairing_id")
        UserDefaults.standard.removeObject(forKey: "paired_device_name")
        UserDefaults.standard.removeObject(forKey: "is_setup_complete")
        UserDefaults.standard.removeObject(forKey: "selected_country_name")
        UserDefaults.standard.removeObject(forKey: "server_region")
        UserDefaults.standard.set(0, forKey: MacSettingsStore.sharedRevisionKey)
        
        ClipboardManager.shared.clearHistory()
        ClipboardManager.shared.stopMonitoring()
        ClipboardManager.shared.stopListening()
    }
    
    // MARK: - Launch Restoration
    
    func restorePairing() {
        if let savedPairingId = KeychainHelper.load(for: "current_pairing_id") ?? UserDefaults.standard.string(forKey: "current_pairing_id"),
           let savedDeviceName = UserDefaults.standard.string(forKey: "paired_device_name") {
            
            self.pairingId = savedPairingId
            self.pairedDeviceName = savedDeviceName
            self.isPaired = true
            self.isSetupComplete = UserDefaults.standard.bool(forKey: "is_setup_complete")

            if isLocalOnlyMode {
                ClipSyncServer.shared.start()
                WakeupReceiver.shared.start()
                return
            }
            
            // Validate the pairing still exists in Firestore; if the Android side
            // deleted it while the Mac was turned off, unpair gracefully.
            // Never unpair on transient network/auth errors (error != nil).
            db.collection("pairings").document(savedPairingId).getDocument { [weak self] snapshot, error in
                guard let self = self else { return }
                if error != nil {
                    // Transient network/auth error — keep local pairing and attach listener when ready.
                    self.startMonitoringPairingStatus(pairingId: savedPairingId)
                    return
                }
                
                if let snapshot = snapshot, snapshot.exists {
                    // Pairing is valid — start monitoring for remote unpairs
                    self.startMonitoringPairingStatus(pairingId: savedPairingId)
                } else {
                    // Pairing document was confirmed deleted remotely (error == nil && !exists).
                    DispatchQueue.main.async {
                        self.unpair()
                    }
                }
            }
        }
    }
    
    
    /// Marks onboarding as done.
    func completeSetup() {
        DispatchQueue.main.async {
            self.isSetupComplete = true
            ClipboardManager.shared.startMonitoring()
            ClipboardManager.shared.listenForAndroidClipboard()
            ClipSyncServer.shared.start()
            WakeupReceiver.shared.start()
        }
        UserDefaults.standard.set(true, forKey: "is_setup_complete")
    }

    /// Updates the pairing document status to "active" once connection is established
    func updateStatusToActive() {
        guard !isLocalOnlyMode else {
            return
        }
        guard let pairingId = self.pairingId else { return }
        db.collection("pairings").document(pairingId).updateData(["status": "active"]) { _ in
        }
    }
}
