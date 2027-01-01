// SharingShelfItem.swift
// Model representing a staged file or folder in the ClipSync V3 Sharing Shelf.

import AppKit
import Foundation

struct SharingShelfItem: Identifiable, Equatable {
    let id: UUID
    let url: URL
    let name: String
    let isDirectory: Bool
    let sizeBytes: Int64
    let isTemporaryPromise: Bool
    let icon: NSImage

    var standardizedPath: String {
        url.standardizedFileURL.path
    }

    var formattedSubtitle: String {
        if isDirectory {
            return "Folder"
        }
        return ByteCountFormatter.string(fromByteCount: max(0, sizeBytes), countStyle: .file)
    }

    static func == (lhs: SharingShelfItem, rhs: SharingShelfItem) -> Bool {
        lhs.id == rhs.id && lhs.standardizedPath == rhs.standardizedPath
    }

    static func make(from url: URL, isTemporaryPromise: Bool = false) -> SharingShelfItem? {
        let standardized = url.standardizedFileURL
        guard standardized.isFileURL else { return nil }

        let values = try? standardized.resourceValues(forKeys: [.isDirectoryKey, .isPackageKey, .fileSizeKey])
        let isDir = (values?.isDirectory ?? false) && !(values?.isPackage ?? false)
        let isPackage = values?.isPackage ?? false

        // Packages (e.g. .pages, .key, .rtfd) are directories on disk and must also be archived like folders.
        let treatAsFolder = isDir || isPackage
        let size = Int64(values?.fileSize ?? 0)
        let icon = NSWorkspace.shared.icon(forFile: standardized.path)
        icon.size = NSSize(width: 24, height: 24)

        return SharingShelfItem(
            id: UUID(),
            url: standardized,
            name: standardized.lastPathComponent,
            isDirectory: treatAsFolder,
            sizeBytes: size,
            isTemporaryPromise: isTemporaryPromise,
            icon: icon
        )
    }
}
