// SharingShelfFolderArchiver.swift
// Packages a dropped macOS folder/package (e.g., .pvm bundles) into a temporary
// ZIP64 archive (STORE method) using bounded 1 MiB streaming I/O so large folders
// report exact percentage progress and cancel immediately inside App Sandbox.

import Foundation
import zlib

enum SharingShelfFolderArchiver {
    nonisolated private static let rootFolderName = "ClipSyncFolderArchives"

    nonisolated static var archivesRootDirectory: URL {
        FileManager.default.temporaryDirectory
            .appendingPathComponent(rootFolderName, isDirectory: true)
    }

    /// Removes any leftover folder ZIP archives from previous runs.
    static func sweepOrphanedArchives() {
        let root = archivesRootDirectory
        DispatchQueue.global(qos: .utility).async {
            try? FileManager.default.removeItem(at: root)
        }
    }

    /// Deletes a temporary folder archive and its UUID parent directory.
    static func cleanupArchive(at url: URL) {
        let rootPath = archivesRootDirectory.standardizedFileURL.path
        let parent = url.standardizedFileURL.deletingLastPathComponent()
        guard parent.deletingLastPathComponent().path == rootPath,
              UUID(uuidString: parent.lastPathComponent) != nil else {
            return
        }
        try? FileManager.default.removeItem(at: parent)
    }

    /// Streams `folderURL` into a ZIP64 archive on a background queue, preserving the
    /// original folder name and nested directory hierarchy. Reports exact byte progress
    /// and aborts immediately when `isCancelled()` returns `true`.
    nonisolated static func archiveFolder(
        at folderURL: URL,
        isCancelled: (() -> Bool)? = nil,
        onProgress: ((Int64, Int64, Bool) -> Void)? = nil
    ) throws -> URL {
        let accessing = folderURL.startAccessingSecurityScopedResource()
        defer {
            if accessing {
                folderURL.stopAccessingSecurityScopedResource()
            }
        }

        if isCancelled?() == true {
            throw CancellationError()
        }

        let fm = FileManager.default
        let stagingDir = archivesRootDirectory
            .appendingPathComponent(UUID().uuidString, isDirectory: true)
        try fm.createDirectory(at: stagingDir, withIntermediateDirectories: true)

        let destinationZip = stagingDir.appendingPathComponent("\(folderURL.lastPathComponent).zip")

        do {
            let (entries, totalBytes) = try collectEntries(at: folderURL, isCancelled: isCancelled)
            if isCancelled?() == true {
                throw CancellationError()
            }
            onProgress?(0, totalBytes, false)

            try writeZip64StoreArchive(
                rootName: folderURL.lastPathComponent,
                entries: entries,
                totalBytes: totalBytes,
                to: destinationZip,
                isCancelled: isCancelled,
                onProgress: { done, total in
                    onProgress?(done, total, false)
                }
            )
            return destinationZip
        } catch {
            try? fm.removeItem(at: stagingDir)
            throw error
        }
    }

    private struct ArchiveEntry {
        let fileURL: URL
        let relativePath: String
        let size: UInt64
    }

    private struct CentralDirRecord {
        let nameBytes: Data
        let crc32: UInt32
        let size: UInt64
        let localHeaderOffset: UInt64
    }

    nonisolated private static func collectEntries(
        at rootURL: URL,
        isCancelled: (() -> Bool)?
    ) throws -> ([ArchiveEntry], Int64) {
        let standardizedRoot = rootURL.standardizedFileURL
        let rootPathPrefix = standardizedRoot.path.hasSuffix("/")
            ? standardizedRoot.path
            : standardizedRoot.path + "/"

        guard let enumerator = FileManager.default.enumerator(
            at: standardizedRoot,
            includingPropertiesForKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey],
            options: []
        ) else {
            return ([], 0)
        }

        var entries: [ArchiveEntry] = []
        var totalBytes: Int64 = 0

        for case let fileURL as URL in enumerator {
            if isCancelled?() == true {
                throw CancellationError()
            }
            guard let values = try? fileURL.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey]),
                  values.isRegularFile == true,
                  values.isSymbolicLink != true else {
                continue
            }
            let fullPath = fileURL.standardizedFileURL.path
            guard fullPath.hasPrefix(rootPathPrefix) else { continue }
            let relative = String(fullPath.dropFirst(rootPathPrefix.count))
            guard !relative.isEmpty else { continue }
            let fileSize = max(0, Int64(values.fileSize ?? 0))
            entries.append(ArchiveEntry(fileURL: fileURL, relativePath: relative, size: UInt64(fileSize)))
            totalBytes += fileSize
        }

        return (entries, totalBytes)
    }

    nonisolated private static func writeZip64StoreArchive(
        rootName: String,
        entries: [ArchiveEntry],
        totalBytes: Int64,
        to destinationURL: URL,
        isCancelled: (() -> Bool)?,
        onProgress: (Int64, Int64) -> Void
    ) throws {
        FileManager.default.createFile(atPath: destinationURL.path, contents: nil)
        let writer = try FileHandle(forWritingTo: destinationURL)
        defer { try? writer.close() }

        let chunkSize = 1024 * 1024
        var currentOffset: UInt64 = 0
        var processedBytes: Int64 = 0
        var lastReport = Date.distantPast
        var centralRecords: [CentralDirRecord] = []
        centralRecords.reserveCapacity(entries.count)
        var usedZip64 = false

        for entry in entries {
            if isCancelled?() == true {
                throw CancellationError()
            }

            let archivePath = "\(rootName)/\(entry.relativePath)"
            let nameData = Data(archivePath.utf8)
            let localHeaderOffset = currentOffset
            let needsZip64Size = entry.size >= 0xFFFF_FFFF
            if needsZip64Size || localHeaderOffset >= 0xFFFF_FFFF {
                usedZip64 = true
            }

            // Build ZIP64 extra field if entry >= 4 GiB
            var extra = Data()
            if needsZip64Size {
                extra.appendLE(UInt16(0x0001)) // ZIP64 extra header ID
                extra.appendLE(UInt16(16))     // 8-byte uncompressed + 8-byte compressed
                extra.appendLE(entry.size)
                extra.appendLE(entry.size)
            }

            // Local File Header (30 bytes + name + extra)
            var lfh = Data(capacity: 30 + nameData.count + extra.count)
            lfh.appendLE(UInt32(0x04034b50)) // signature
            lfh.appendLE(UInt16(needsZip64Size ? 45 : 20)) // version needed
            lfh.appendLE(UInt16(0x0800)) // UTF-8 filename flag
            lfh.appendLE(UInt16(0)) // compression method: STORE
            lfh.appendLE(UInt16(0)) // mod time
            lfh.appendLE(UInt16(0)) // mod date
            lfh.appendLE(UInt32(0)) // CRC-32 placeholder (patched after streaming)
            lfh.appendLE(UInt32(needsZip64Size ? 0xFFFF_FFFF : entry.size))
            lfh.appendLE(UInt32(needsZip64Size ? 0xFFFF_FFFF : entry.size))
            lfh.appendLE(UInt16(nameData.count))
            lfh.appendLE(UInt16(extra.count))
            lfh.append(nameData)
            lfh.append(extra)

            try writer.write(contentsOf: lfh)
            currentOffset += UInt64(lfh.count)

            // Stream file contents in 1 MiB chunks while computing CRC-32
            let reader = try FileHandle(forReadingFrom: entry.fileURL)
            defer { try? reader.close() }

            var crc: uLong = zlib.crc32(0, nil, 0)
            var entryBytesWritten: UInt64 = 0

            while entryBytesWritten < entry.size {
                if isCancelled?() == true {
                    throw CancellationError()
                }
                let want = Int(min(UInt64(chunkSize), entry.size - entryBytesWritten))
                let chunk: Data = try autoreleasepool {
                    guard let data = try reader.read(upToCount: want) else { return Data() }
                    return data
                }
                if chunk.isEmpty { break }

                chunk.withUnsafeBytes { rawBuf in
                    if let base = rawBuf.bindMemory(to: Bytef.self).baseAddress {
                        crc = zlib.crc32(crc, base, uInt(chunk.count))
                    }
                }
                try writer.write(contentsOf: chunk)
                entryBytesWritten += UInt64(chunk.count)
                currentOffset += UInt64(chunk.count)
                processedBytes += Int64(chunk.count)

                let now = Date()
                if now.timeIntervalSince(lastReport) >= 0.08 || (totalBytes > 0 && processedBytes >= totalBytes) {
                    lastReport = now
                    onProgress(processedBytes, max(totalBytes, processedBytes))
                }
            }

            // Patch CRC-32 (and actual sizes if file shrank) in-place in Local File Header (offset + 14)
            let finalCrc = UInt32(crc & 0xFFFF_FFFF)
            if entryBytesWritten != entry.size && !needsZip64Size {
                try writer.seek(toOffset: localHeaderOffset + 14)
                var patch = Data(capacity: 12)
                patch.appendLE(finalCrc)
                patch.appendLE(UInt32(entryBytesWritten))
                patch.appendLE(UInt32(entryBytesWritten))
                try writer.write(contentsOf: patch)
                try writer.seek(toOffset: currentOffset)
            } else if entryBytesWritten != entry.size && needsZip64Size {
                throw NSError(
                    domain: "SharingShelfFolderArchiver",
                    code: 1,
                    userInfo: [NSLocalizedDescriptionKey: "Source file changed size while archiving: \(entry.relativePath)"]
                )
            } else {
                try writer.seek(toOffset: localHeaderOffset + 14)
                var crcBytes = Data(capacity: 4)
                crcBytes.appendLE(finalCrc)
                try writer.write(contentsOf: crcBytes)
                try writer.seek(toOffset: currentOffset)
            }

            centralRecords.append(
                CentralDirRecord(
                    nameBytes: nameData,
                    crc32: finalCrc,
                    size: entryBytesWritten,
                    localHeaderOffset: localHeaderOffset
                )
            )
        }

        if isCancelled?() == true {
            throw CancellationError()
        }

        // Central Directory
        let centralDirOffset = currentOffset
        var centralDirSize: UInt64 = 0

        for rec in centralRecords {
            let needsZip64Size = rec.size >= 0xFFFF_FFFF
            let needsZip64Offset = rec.localHeaderOffset >= 0xFFFF_FFFF
            var extra = Data()
            if needsZip64Size || needsZip64Offset {
                usedZip64 = true
                var payload = Data()
                if needsZip64Size {
                    payload.appendLE(rec.size)
                    payload.appendLE(rec.size)
                }
                if needsZip64Offset {
                    payload.appendLE(rec.localHeaderOffset)
                }
                extra.appendLE(UInt16(0x0001))
                extra.appendLE(UInt16(payload.count))
                extra.append(payload)
            }

            var cdh = Data(capacity: 46 + rec.nameBytes.count + extra.count)
            cdh.appendLE(UInt32(0x02014b50)) // signature
            cdh.appendLE(UInt16((needsZip64Size || needsZip64Offset) ? 45 : 20)) // version made by
            cdh.appendLE(UInt16((needsZip64Size || needsZip64Offset) ? 45 : 20)) // version needed
            cdh.appendLE(UInt16(0x0800)) // UTF-8
            cdh.appendLE(UInt16(0)) // STORE
            cdh.appendLE(UInt16(0)) // mod time
            cdh.appendLE(UInt16(0)) // mod date
            cdh.appendLE(rec.crc32)
            cdh.appendLE(UInt32(needsZip64Size ? 0xFFFF_FFFF : rec.size))
            cdh.appendLE(UInt32(needsZip64Size ? 0xFFFF_FFFF : rec.size))
            cdh.appendLE(UInt16(rec.nameBytes.count))
            cdh.appendLE(UInt16(extra.count))
            cdh.appendLE(UInt16(0)) // comment len
            cdh.appendLE(UInt16(0)) // disk start
            cdh.appendLE(UInt16(0)) // internal attrs
            cdh.appendLE(UInt32(0)) // external attrs
            cdh.appendLE(UInt32(needsZip64Offset ? 0xFFFF_FFFF : rec.localHeaderOffset))
            cdh.append(rec.nameBytes)
            cdh.append(extra)

            try writer.write(contentsOf: cdh)
            centralDirSize += UInt64(cdh.count)
            currentOffset += UInt64(cdh.count)
        }

        let entryCount = UInt64(centralRecords.count)
        let needsZip64EOCD = usedZip64
            || entryCount >= 0xFFFF
            || centralDirSize >= 0xFFFF_FFFF
            || centralDirOffset >= 0xFFFF_FFFF

        if needsZip64EOCD {
            let zip64EOCDOffset = currentOffset
            var z64eocd = Data(capacity: 56)
            z64eocd.appendLE(UInt32(0x06064b50)) // ZIP64 EOCD signature
            z64eocd.appendLE(UInt64(44))         // remaining size of record
            z64eocd.appendLE(UInt16(45))         // version made by
            z64eocd.appendLE(UInt16(45))         // version needed
            z64eocd.appendLE(UInt32(0))          // disk number
            z64eocd.appendLE(UInt32(0))          // central dir start disk
            z64eocd.appendLE(entryCount)         // entries on disk
            z64eocd.appendLE(entryCount)         // total entries
            z64eocd.appendLE(centralDirSize)     // central dir size
            z64eocd.appendLE(centralDirOffset)   // central dir offset
            try writer.write(contentsOf: z64eocd)

            var locator = Data(capacity: 20)
            locator.appendLE(UInt32(0x07064b50)) // ZIP64 EOCD locator signature
            locator.appendLE(UInt32(0))          // disk with ZIP64 EOCD
            locator.appendLE(zip64EOCDOffset)    // offset of ZIP64 EOCD
            locator.appendLE(UInt32(1))          // total disks
            try writer.write(contentsOf: locator)
        }

        // Standard EOCD (22 bytes)
        var eocd = Data(capacity: 22)
        eocd.appendLE(UInt32(0x06054b50))
        eocd.appendLE(UInt16(0)) // disk number
        eocd.appendLE(UInt16(0)) // start disk
        eocd.appendLE(UInt16(min(entryCount, 0xFFFF)))
        eocd.appendLE(UInt16(min(entryCount, 0xFFFF)))
        eocd.appendLE(UInt32(min(centralDirSize, 0xFFFF_FFFF)))
        eocd.appendLE(UInt32(min(centralDirOffset, 0xFFFF_FFFF)))
        eocd.appendLE(UInt16(0)) // comment length
        try writer.write(contentsOf: eocd)

        onProgress(max(totalBytes, processedBytes), max(totalBytes, processedBytes))
    }
}

private extension Data {
    nonisolated mutating func appendLE<T: FixedWidthInteger>(_ value: T) {
        var le = value.littleEndian
        Swift.withUnsafeBytes(of: &le) { append(contentsOf: $0) }
    }
}
