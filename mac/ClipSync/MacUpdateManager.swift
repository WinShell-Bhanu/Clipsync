import Foundation
import AppKit
import Combine

class MacUpdateManager: NSObject, ObservableObject, URLSessionDownloadDelegate {
    static let shared = MacUpdateManager()
    
    @Published var isCheckingForUpdate = false
    @Published var updateAvailable: GithubRelease? = nil
    @Published var isDownloading = false
    @Published var downloadProgress: Double = 0.0
    @Published var isDownloadComplete = false
    @Published var updateError: String? = nil
    @Published var isUpToDate = false
    
    private static let allowedDownloadHosts: Set<String> = [
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    ]
    private static let trustedRepoPathPrefix = "/winshell-bhanu/clipsync/"

    private var pendingTempDir: URL?
    private var pendingAppBundleURL: URL?

    private func isTrustedDownloadURL(_ url: URL) -> Bool {
        guard url.scheme?.lowercased() == "https",
              url.user == nil,
              url.password == nil,
              let host = url.host?.lowercased(),
              Self.allowedDownloadHosts.contains(host) else {
            return false
        }
        if host == "github.com" {
            return url.path.lowercased().hasPrefix(Self.trustedRepoPathPrefix)
        }
        return true
    }

    private func codesignTeamIdentifier(for bundleURL: URL) -> String? {
        let task = Process()
        task.executableURL = URL(fileURLWithPath: "/usr/bin/codesign")
        task.arguments = ["-dv", "--verbose=2", bundleURL.path]
        let errPipe = Pipe()
        task.standardError = errPipe
        task.standardOutput = Pipe()
        guard (try? task.run()) != nil else { return nil }
        task.waitUntilExit()
        let output = String(data: errPipe.fileHandleForReading.readDataToEndOfFile(), encoding: .utf8) ?? ""
        for line in output.split(separator: "\n") {
            if line.hasPrefix("TeamIdentifier=") {
                let value = String(line.dropFirst("TeamIdentifier=".count)).trimmingCharacters(in: .whitespacesAndNewlines)
                return (value.isEmpty || value == "not set") ? nil : value
            }
        }
        return nil
    }

    private func verifyExtractedAppBundle(_ appURL: URL) -> String? {
        let verifyTask = Process()
        verifyTask.executableURL = URL(fileURLWithPath: "/usr/bin/codesign")
        verifyTask.arguments = ["--verify", "--deep", "--strict", appURL.path]
        verifyTask.standardOutput = Pipe()
        verifyTask.standardError = Pipe()
        do {
            try verifyTask.run()
            verifyTask.waitUntilExit()
        } catch {
            return "Could not run code signature verification: \(error.localizedDescription)"
        }
        guard verifyTask.terminationStatus == 0 else {
            return "Update code signature verification failed."
        }

        let plistURL = appURL.appendingPathComponent("Contents/Info.plist")
        guard let info = NSDictionary(contentsOf: plistURL),
              let candidateBundleId = info["CFBundleIdentifier"] as? String else {
            return "Update bundle is missing Info.plist metadata."
        }
        if let expectedBundleId = Bundle.main.bundleIdentifier, candidateBundleId != expectedBundleId {
            return "Update bundle identifier mismatch."
        }

        if let expectedTeamId = codesignTeamIdentifier(for: Bundle.main.bundleURL) {
            guard let candidateTeamId = codesignTeamIdentifier(for: appURL),
                  candidateTeamId == expectedTeamId else {
                return "Update signing TeamIdentifier does not match this app."
            }
        }
        return nil
    }
    
    private let repoURL = "https://api.github.com/repos/WinShell-Bhanu/Clipsync/releases/latest"
    private var downloadTask: URLSessionDownloadTask?
    private var session: URLSession!
    
    struct GithubRelease {
        let version: String
        let downloadUrl: String
        let releaseNotes: String
    }
    
    override private init() {
        super.init()
        let config = URLSessionConfiguration.default
        self.session = URLSession(configuration: config, delegate: self, delegateQueue: .main)
    }
    
    func checkForUpdate(manual: Bool = false) {
        DispatchQueue.main.async {
            guard !self.isCheckingForUpdate && !self.isDownloading else { return }
            
            self.isCheckingForUpdate = true
            self.updateError = nil
            self.isUpToDate = false
            
            guard let url = URL(string: self.repoURL) else {
                self.isCheckingForUpdate = false
                return
            }
            
            var request = URLRequest(url: url)
            request.timeoutInterval = 15
            request.cachePolicy = .reloadIgnoringLocalCacheData
            request.setValue("application/vnd.github.v3+json", forHTTPHeaderField: "Accept")
            request.setValue("ClipSync-Mac-App", forHTTPHeaderField: "User-Agent")
        
        URLSession.shared.dataTask(with: request) { [weak self] data, response, error in
            DispatchQueue.main.async {
                guard let self = self else { return }
                self.isCheckingForUpdate = false
                
                if let error = error {
                    if manual { self.updateError = "Failed to check for updates: \(error.localizedDescription)" }
                    return
                }

                if let http = response as? HTTPURLResponse, http.statusCode != 200 {
                    if manual {
                        if http.statusCode == 403 || http.statusCode == 429 {
                            self.updateError = "Rate-limited by GitHub. Please try again shortly."
                        } else {
                            self.updateError = "Update server returned HTTP \(http.statusCode)."
                        }
                    }
                    return
                }

                guard let data = data else {
                    if manual { self.updateError = "Failed to parse update data." }
                    return
                }

                guard let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
                    if manual { self.updateError = "Failed to parse update data." }
                    return
                }
                var tagName = json["tag_name"] as? String ?? ""
                if tagName.lowercased().hasPrefix("v") {
                    tagName = String(tagName.dropFirst())
                }
                guard !tagName.isEmpty else {
                    if manual { self.updateError = "Latest release is missing a version tag." }
                    return
                }

                let releaseNotes = json["body"] as? String ?? "New update available from GitHub!"
                let assets = json["assets"] as? [[String: Any]] ?? []

                var downloadUrl = ""
                // Strictly look for a macOS .zip archive (never fall back to an Android .apk).
                for asset in assets {
                    let name = (asset["name"] as? String ?? "").lowercased()
                    if name.hasSuffix(".zip") {
                        downloadUrl = asset["browser_download_url"] as? String ?? ""
                        break
                    }
                }

                guard !downloadUrl.isEmpty else {
                    if manual { self.updateError = "No macOS update archive (.zip) found in the latest release." }
                    return
                }

                let currentVersion = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "0.0.0"
                print("🔍 DEBUG: current: \(currentVersion), latest tag: \(tagName)")

                if self.isVersionNewer(currentVersion: currentVersion, newVersion: tagName) {
                    self.updateAvailable = GithubRelease(version: tagName, downloadUrl: downloadUrl, releaseNotes: releaseNotes)
                } else {
                    if manual { self.isUpToDate = true }
                }
            }
        }.resume()
        }
    }
    
    func startDownload(release: GithubRelease) {
        guard !isDownloading else { return }
        guard let url = URL(string: release.downloadUrl),
              isTrustedDownloadURL(url) else {
            updateError = "Refusing untrusted or insecure update download URL."
            return
        }
        isDownloading = true
        downloadProgress = 0.0
        isDownloadComplete = false
        updateError = nil
        
        downloadTask = session.downloadTask(with: url)
        downloadTask?.resume()
    }
    
    // MARK: - URLSessionDownloadDelegate

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        guard let url = request.url, isTrustedDownloadURL(url) else {
            completionHandler(nil)
            DispatchQueue.main.async {
                self.isDownloading = false
                self.updateError = "Refusing redirect to untrusted update host."
            }
            return
        }
        completionHandler(request)
    }
    
    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didWriteData bytesWritten: Int64, totalBytesWritten: Int64, totalBytesExpectedToWrite: Int64) {
        guard totalBytesExpectedToWrite > 0 else { return }
        DispatchQueue.main.async {
            self.downloadProgress = min(1.0, max(0.0, Double(totalBytesWritten) / Double(totalBytesExpectedToWrite)))
        }
    }
    
    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {
        // Stage inside a private 0700 temp directory (never ~/Downloads) to prevent TOCTOU tampering.
        let tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("ClipSync_Update_\(UUID().uuidString)", isDirectory: true)
        let zipDest = tempDir.appendingPathComponent("update.zip")

        // Move the ephemeral URLSession temp file synchronously before this delegate method returns,
        // because URLSession deletes `location` immediately after returning.
        do {
            try FileManager.default.createDirectory(
                at: tempDir,
                withIntermediateDirectories: true,
                attributes: [.posixPermissions: 0o700]
            )
            try FileManager.default.moveItem(at: location, to: zipDest)
        } catch {
            try? FileManager.default.removeItem(at: tempDir)
            DispatchQueue.main.async {
                self.isDownloading = false
                self.updateError = "Error saving update archive: \(error.localizedDescription)"
            }
            return
        }

        // Run blocking extraction and codesign verification off the main queue.
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            do {
                let extractTask = Process()
                extractTask.executableURL = URL(fileURLWithPath: "/usr/bin/unzip")
                extractTask.arguments = ["-q", zipDest.path, "-d", tempDir.path]
                try extractTask.run()
                extractTask.waitUntilExit()

                guard extractTask.terminationStatus == 0 else {
                    try? FileManager.default.removeItem(at: tempDir)
                    DispatchQueue.main.async {
                        self?.isDownloading = false
                        self?.updateError = "Failed to extract the update archive."
                    }
                    return
                }

                var foundAppURL: URL? = nil
                if let enumerator = FileManager.default.enumerator(
                    at: tempDir,
                    includingPropertiesForKeys: [.isDirectoryKey],
                    options: [.skipsHiddenFiles]
                ) {
                    for case let itemURL as URL in enumerator {
                        if itemURL.pathExtension == "app" {
                            foundAppURL = itemURL
                            enumerator.skipDescendants()
                            break
                        }
                    }
                }

                guard let appURL = foundAppURL else {
                    try? FileManager.default.removeItem(at: tempDir)
                    DispatchQueue.main.async {
                        self?.isDownloading = false
                        self?.updateError = "Could not find a valid ClipSync.app bundle in the downloaded archive."
                    }
                    return
                }

                guard let self = self else {
                    try? FileManager.default.removeItem(at: tempDir)
                    return
                }

                if let reason = self.verifyExtractedAppBundle(appURL) {
                    try? FileManager.default.removeItem(at: tempDir)
                    DispatchQueue.main.async {
                        self.isDownloading = false
                        self.updateError = reason
                    }
                    return
                }

                DispatchQueue.main.async {
                    self.pendingTempDir = tempDir
                    self.pendingAppBundleURL = appURL
                    self.isDownloading = false
                    self.isDownloadComplete = true
                }
            } catch {
                try? FileManager.default.removeItem(at: tempDir)
                DispatchQueue.main.async {
                    self?.isDownloading = false
                    self?.updateError = "Error processing update: \(error.localizedDescription)"
                }
            }
        }
    }
    
    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        if let error = error {
            let nsError = error as NSError
            if nsError.domain == NSURLErrorDomain && nsError.code == NSURLErrorCancelled {
                DispatchQueue.main.async {
                    self.isDownloading = false
                }
                return
            }
            DispatchQueue.main.async {
                self.isDownloading = false
                self.updateError = "Download failed: \(error.localizedDescription)"
            }
        }
    }
    
    // MARK: - Install Execution
    
    func executeInstall() {
        // Security fix (F-01): never strip quarantine, compile an unsandboxed helper app,
        // or execute downloaded shell scripts with administrator privileges.
        guard let appURL = pendingAppBundleURL,
              FileManager.default.fileExists(atPath: appURL.path) else {
            updateError = "No verified update bundle is ready to install."
            return
        }
        NSWorkspace.shared.activateFileViewerSelecting([appURL])
    }
    
    func cancelInstall() {
        downloadTask?.cancel()
        downloadTask = nil
        if let tempDir = pendingTempDir {
            try? FileManager.default.removeItem(at: tempDir)
        }
        
        isDownloading = false
        isDownloadComplete = false
        updateAvailable = nil
        pendingTempDir = nil
        pendingAppBundleURL = nil
        downloadProgress = 0.0
    }
    
    // MARK: - Version Comparison
    
    private func isVersionNewer(currentVersion: String, newVersion: String) -> Bool {
        let cur = currentVersion.hasPrefix("v") ? String(currentVersion.dropFirst()) : currentVersion
        let new = newVersion.hasPrefix("v") ? String(newVersion.dropFirst()) : newVersion
        
        let curParts = cur.components(separatedBy: "-")
        let newParts = new.components(separatedBy: "-")
        
        let curNums = curParts[0].split(separator: ".").compactMap { Int($0) }
        let newNums = newParts[0].split(separator: ".").compactMap { Int($0) }
        
        let maxLength = max(curNums.count, newNums.count)
        
        for i in 0..<maxLength {
            let curPart = i < curNums.count ? curNums[i] : 0
            let newPart = i < newNums.count ? newNums[i] : 0
            
            if newPart > curPart { return true }
            if newPart < curPart { return false }
        }
        
        // Numeric parts are exactly the same.
        // A version WITH a pre-release tag is OLDER than a version WITHOUT one (e.g., 3.0.0-beta < 3.0.0).
        let curIsPre = curParts.count > 1
        let newIsPre = newParts.count > 1
        
        if curIsPre && !newIsPre {
            return true
        } else if !curIsPre && newIsPre {
            return false
        } else if curIsPre && newIsPre {
            // Both are pre-release, compare tags lexicographically (e.g., "beta" > "alpha")
            return newParts[1] > curParts[1]
        }
        
        return false
    }
}
