// SharingShelfPromiseReceiver.swift
// Handles asynchronous NSFilePromiseReceiver drops (Apple Photos, Mail, compatible browsers)
// by staging promised files safely into ClipSync's sandboxed temporary directory.

import AppKit
import Foundation

final class SharingShelfPromiseReceiver {
    private static let rootFolderName = "ClipSyncShelfPromises"

    private let operationQueue: OperationQueue = {
        let queue = OperationQueue()
        queue.name = "com.clipsync.shelf.filepromises"
        queue.qualityOfService = .userInitiated
        queue.maxConcurrentOperationCount = 1
        return queue
    }()

    static var promisesRootDirectory: URL {
        FileManager.default.temporaryDirectory
            .appendingPathComponent(rootFolderName, isDirectory: true)
    }

    /// Removes any leftover promised-file staging directories from previous app runs.
    static func sweepOrphanedTempFiles() {
        let root = promisesRootDirectory
        DispatchQueue.global(qos: .utility).async {
            try? FileManager.default.removeItem(at: root)
        }
    }

    /// Safely deletes a single temporary promised file and its UUID parent folder.
    static func cleanupPromisedFile(at url: URL) {
        let rootPath = promisesRootDirectory.standardizedFileURL.path
        let parent = url.standardizedFileURL.deletingLastPathComponent()
        guard parent.deletingLastPathComponent().path == rootPath,
              UUID(uuidString: parent.lastPathComponent) != nil else {
            return
        }
        try? FileManager.default.removeItem(at: parent)
    }

    /// Must be invoked synchronously inside `performDragOperation(_:)`.
    func receive(
        _ receivers: [NSFilePromiseReceiver],
        completion: @escaping ([URL], Int) -> Void
    ) {
        guard !receivers.isEmpty else {
            completion([], 0)
            return
        }

        let fm = FileManager.default
        let batchDir = Self.promisesRootDirectory
            .appendingPathComponent(UUID().uuidString, isDirectory: true)
        do {
            try fm.createDirectory(at: batchDir, withIntermediateDirectories: true)
        } catch {
            completion([], receivers.count)
            return
        }

        let group = DispatchGroup()
        let lock = NSLock()
        var receivedURLs: [URL] = []
        var failureCount = 0

        for receiver in receivers {
            let expected = max(1, receiver.fileNames.count)
            for _ in 0..<expected {
                group.enter()
            }

            var callbacksRemaining = expected
            receiver.receivePromisedFiles(
                atDestination: batchDir,
                options: [:],
                operationQueue: operationQueue
            ) { url, error in
                defer {
                    lock.lock()
                    let shouldLeave = callbacksRemaining > 0
                    if shouldLeave { callbacksRemaining -= 1 }
                    lock.unlock()
                    if shouldLeave { group.leave() }
                }

                if error != nil {
                    lock.lock()
                    failureCount += 1
                    lock.unlock()
                    return
                }

                if let validated = Self.validatePromisedURL(url, inside: batchDir) {
                    lock.lock()
                    receivedURLs.append(validated)
                    lock.unlock()
                } else {
                    lock.lock()
                    failureCount += 1
                    lock.unlock()
                }
            }
        }

        group.notify(queue: .main) {
            if receivedURLs.isEmpty {
                try? FileManager.default.removeItem(at: batchDir)
            }
            completion(receivedURLs, failureCount)
        }
    }

    nonisolated private static func validatePromisedURL(_ url: URL, inside directory: URL) -> URL? {
        let source = url.standardizedFileURL
        let basePath = directory.resolvingSymlinksInPath().standardizedFileURL.path
        let resolvedPath = source.resolvingSymlinksInPath().path

        guard source.isFileURL,
              resolvedPath.hasPrefix(basePath + "/"),
              !source.lastPathComponent.isEmpty,
              source.lastPathComponent != ".",
              source.lastPathComponent != ".." else {
            return nil
        }

        if (try? source.resourceValues(forKeys: [.isSymbolicLinkKey]).isSymbolicLink) == true {
            return nil
        }

        return source
    }
}
