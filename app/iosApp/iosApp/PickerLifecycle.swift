import Foundation
import UniformTypeIdentifiers

/// Pure state machine governing a single-flight native picker request (document picker,
/// photo picker, camera capture, or QR scanner) across presentation, background encoding,
/// interactive dismissal, and superseding requests.
///
/// Prevents the iOS `UIDocumentPickerViewController` auto-dismissal race: once a picker
/// begins asynchronously reading/encoding selected files (`markProcessing`), any subsequent
/// sheet/presentation dismissal callback MUST NOT cancel the in-flight request or drop the
/// encoded payload.
struct PickerRequestTracker {
    enum Phase: Equatable {
        case idle
        case presenting(reqId: Int64)
        case processing(reqId: Int64)
    }

    enum Delivery: Equatable {
        case none
        case deliver(reqId: Int64, payload: String?)
    }

    private(set) var phase: Phase = .idle

    var activeReqId: Int64? {
        switch phase {
        case .idle:
            return nil
        case let .presenting(reqId), let .processing(reqId):
            return reqId
        }
    }

    var isPresenting: Bool {
        if case .presenting = phase { return true }
        return false
    }

    /// Starts a new picker request. If a previous request is still unfinished, returns a
    /// cancellation delivery for the superseded request ID so bridge callbacks never leak.
    mutating func begin(reqId: Int64) -> Delivery {
        let superseded = activeReqId
        phase = .presenting(reqId: reqId)
        if let prev = superseded, prev != reqId {
            return .deliver(reqId: prev, payload: nil)
        }
        return .none
    }

    /// Marks the active request as actively encoding selected assets in the background.
    /// After this transition, dismissal callbacks (`handleDismissed`) are ignored for this request.
    @discardableResult
    mutating func markProcessing(reqId: Int64) -> Bool {
        switch phase {
        case .presenting(reqId), .processing(reqId):
            phase = .processing(reqId: reqId)
            return true
        default:
            return false
        }
    }

    /// Called when the presented sheet or picker is dismissed by the user or system.
    /// - If the request is still in `.presenting`, treats dismissal as user cancellation.
    /// - If the request is already in `.processing`, ignores dismissal so the async result
    ///   is still delivered once encoding completes.
    mutating func handleDismissed(reqId: Int64? = nil) -> Delivery {
        guard case let .presenting(currentReqId) = phase else {
            return .none
        }
        if let expected = reqId, expected != currentReqId {
            return .none
        }
        phase = .idle
        return .deliver(reqId: currentReqId, payload: nil)
    }

    /// Completes the active request with its final payload (or `nil` on explicit cancel/error).
    /// Ignores stale completions whose `reqId` no longer matches the active request.
    mutating func complete(reqId: Int64, payload: String?) -> Delivery {
        guard let currentReqId = activeReqId, currentReqId == reqId else {
            return .none
        }
        phase = .idle
        return .deliver(reqId: reqId, payload: payload)
    }
}

/// Wire-compatible JSON DTOs and pure-Foundation file staging/encoding helpers for iOS document picking.
/// Separated from UIKit/SwiftUI so the staging & encoding contract can be unit-tested on macOS.
enum PickedFileStaging {
    static let maxFileBytes = 5 * 1024 * 1024
    static let maxRasterImageBytes = 25 * 1024 * 1024
    private static let rasterImageExtensions: Set<String> = [
        "png", "jpg", "jpeg", "webp", "gif", "heic", "heif", "bmp", "tif", "tiff",
    ]

    struct StagedFile: Equatable {
        let stagedUrl: URL
        let fileName: String
        let mimeType: String
        let isRasterImage: Bool
    }

    struct StagedBatch: Equatable {
        let stagingDir: URL?
        let files: [StagedFile]
        let skippedOversizedCount: Int
        let skippedUnreadableCount: Int
    }

    struct EncodedFileItem: Codable, Equatable {
        let fileName: String
        let mimeType: String
        let dataBase64: String
        let sizeBytes: Int64
        let thumbnailBase64: String?
        let isImage: Bool
    }

    struct EncodedOutcome: Codable, Equatable {
        let files: [EncodedFileItem]
        let skippedOversizedCount: Int
        let skippedUnreadableCount: Int
    }

    /// Synchronously validates and clones picked URLs into an owned temporary directory before
    /// `UIDocumentPickerDelegate.documentPicker(_:didPickDocumentsAt:)` returns, guaranteeing
    /// UIKit's Inbox cleanup can never delete temporary files while background encoding runs.
    static func stage(
        urls: [URL],
        limit: Int,
        fileManager: FileManager = .default
    ) -> StagedBatch {
        let clampedLimit = max(1, min(4, limit))
        var stagedFiles: [StagedFile] = []
        var skippedOversized = 0
        var skippedUnreadable = 0
        var stagingDir: URL?

        let resolvedTempRoot = fileManager.temporaryDirectory.resolvingSymlinksInPath().path
        let tempRootPrefix = resolvedTempRoot.hasSuffix("/") ? resolvedTempRoot : "\(resolvedTempRoot)/"

        for (idx, url) in urls.prefix(clampedLimit).enumerated() {
            let scoped = url.startAccessingSecurityScopedResource()
            defer {
                if scoped {
                    url.stopAccessingSecurityScopedResource()
                }
                let resolvedSrc = url.resolvingSymlinksInPath().path
                if resolvedSrc.hasPrefix(tempRootPrefix) {
                    if let ownedDir = stagingDir?.resolvingSymlinksInPath().path,
                       resolvedSrc.hasPrefix(ownedDir)
                    {
                        // Never remove our own staging copy in this defer block.
                    } else {
                        try? fileManager.removeItem(at: url)
                    }
                }
            }

            let values = try? url.resourceValues(forKeys: [.isDirectoryKey, .isPackageKey, .fileSizeKey])
            if values?.isDirectory == true || values?.isPackage == true {
                skippedUnreadable += 1
                continue
            }

            let rawName = url.lastPathComponent.trimmingCharacters(in: .whitespacesAndNewlines)
            let fileName = rawName.isEmpty ? "file_\(idx + 1)" : String(rawName.prefix(180))
            let lowerExt = url.pathExtension.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            let utType = UTType(filenameExtension: lowerExt)
            let mimeType = String((utType?.preferredMIMEType ?? "application/octet-stream").prefix(120))
            let isRasterImage =
                ((utType?.conforms(to: .image) == true) || rasterImageExtensions.contains(lowerExt))
                && (utType != .svg && lowerExt != "svg")

            if let reportedSize = values?.fileSize {
                let preCopyLimit = isRasterImage ? maxRasterImageBytes : maxFileBytes
                if reportedSize > preCopyLimit {
                    skippedOversized += 1
                    continue
                }
            }

            let dir: URL
            if let existing = stagingDir {
                dir = existing
            } else {
                let created = fileManager.temporaryDirectory
                    .appendingPathComponent("lework-pick-\(UUID().uuidString)", isDirectory: true)
                do {
                    try fileManager.createDirectory(at: created, withIntermediateDirectories: true)
                    stagingDir = created
                    dir = created
                } catch {
                    skippedUnreadable += 1
                    continue
                }
            }

            let slotDir = dir.appendingPathComponent("\(idx)", isDirectory: true)
            let ext = url.pathExtension.trimmingCharacters(in: .whitespacesAndNewlines)
            let safeStagingLeaf = ext.isEmpty ? "payload" : "payload.\(ext)"
            let destUrl = slotDir.appendingPathComponent(safeStagingLeaf)
            do {
                try fileManager.createDirectory(at: slotDir, withIntermediateDirectories: true)
                try fileManager.copyItem(at: url, to: destUrl)
                stagedFiles.append(
                    StagedFile(
                        stagedUrl: destUrl,
                        fileName: fileName,
                        mimeType: mimeType,
                        isRasterImage: isRasterImage
                    )
                )
            } catch {
                skippedUnreadable += 1
            }
        }

        return StagedBatch(
            stagingDir: stagingDir,
            files: stagedFiles,
            skippedOversizedCount: skippedOversized,
            skippedUnreadableCount: skippedUnreadable
        )
    }

    /// Reads and Base64-encodes a previously staged batch on a background queue, always
    /// removing the owned staging directory on completion.
    static func encode(
        batch: StagedBatch,
        fileManager: FileManager = .default,
        rasterImageEncoder: ((URL, String, Int) -> EncodedFileItem?)? = nil
    ) -> String? {
        defer {
            if let dir = batch.stagingDir {
                try? fileManager.removeItem(at: dir)
            }
        }

        var encoded: [EncodedFileItem] = []
        var skippedOversized = batch.skippedOversizedCount
        var skippedUnreadable = batch.skippedUnreadableCount

        for (idx, item) in batch.files.enumerated() {
            if item.isRasterImage,
               let imageEncoded = rasterImageEncoder?(item.stagedUrl, item.fileName, idx + 1)
            {
                encoded.append(imageEncoded)
                continue
            }

            guard let data = try? Data(contentsOf: item.stagedUrl) else {
                skippedUnreadable += 1
                continue
            }
            if data.count > maxFileBytes {
                skippedOversized += 1
                continue
            }

            encoded.append(
                EncodedFileItem(
                    fileName: item.fileName,
                    mimeType: item.mimeType,
                    dataBase64: data.base64EncodedString(),
                    sizeBytes: Int64(data.count),
                    thumbnailBase64: nil,
                    isImage: false
                )
            )
        }

        let outcome = EncodedOutcome(
            files: encoded,
            skippedOversizedCount: skippedOversized,
            skippedUnreadableCount: skippedUnreadable
        )
        guard let data = try? JSONEncoder().encode(outcome),
              let json = String(data: data, encoding: .utf8)
        else {
            return nil
        }
        return json
    }
}
