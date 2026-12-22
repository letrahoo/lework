// Compile with PickerLifecycle.swift using the macOS SDK:
//   swiftc -parse-as-library app/iosApp/iosApp/PickerLifecycle.swift app/iosApp/tests/PickerLifecycleContract.swift -o /tmp/lework-picker-contract && /tmp/lework-picker-contract
import Foundation

@main
struct PickerLifecycleContract {
    static func main() throws {
        try testTrackerAutoDismissRace()
        try testTrackerCancelAndSupersede()
        try testStagingAndEncodingContract()
        print("PickerLifecycleContract: all assertions passed")
    }

    private static func testTrackerAutoDismissRace() throws {
        var tracker = PickerRequestTracker()
        precondition(tracker.phase == .idle)
        precondition(tracker.begin(reqId: 101) == .none)
        precondition(tracker.phase == .presenting(reqId: 101))

        // Simulate UIDocumentPickerViewController selecting a file:
        // 1) didPickDocumentsAt synchronously marks processing BEFORE async encode starts.
        precondition(tracker.markProcessing(reqId: 101))
        precondition(tracker.phase == .processing(reqId: 101))

        // 2) Auto-dismiss fires while encoding is still running -> MUST NOT cancel or clear reqId.
        precondition(tracker.handleDismissed(reqId: 101) == .none)
        precondition(tracker.handleDismissed(reqId: nil) == .none)
        precondition(tracker.activeReqId == 101)

        // 3) Background encode completes -> payload MUST be delivered cleanly.
        let payload = #"{"files":[],"skippedOversizedCount":0,"skippedUnreadableCount":0}"#
        precondition(tracker.complete(reqId: 101, payload: payload) == .deliver(reqId: 101, payload: payload))
        precondition(tracker.phase == .idle)

        // 4) Duplicate completion or late dismissal is a no-op.
        precondition(tracker.complete(reqId: 101, payload: payload) == .none)
        precondition(tracker.handleDismissed(reqId: 101) == .none)
    }

    private static func testTrackerCancelAndSupersede() throws {
        var tracker = PickerRequestTracker()
        precondition(tracker.begin(reqId: 201) == .none)
        // User swipes down without picking -> cancels cleanly.
        precondition(tracker.handleDismissed(reqId: 201) == .deliver(reqId: 201, payload: nil))
        precondition(tracker.phase == .idle)
        // Late callback for cancelled request is ignored.
        precondition(!tracker.markProcessing(reqId: 201))
        precondition(tracker.complete(reqId: 201, payload: "late") == .none)

        // Rapid re-open supersedes an older in-flight request without leaking its callback.
        precondition(tracker.begin(reqId: 301) == .none)
        precondition(tracker.markProcessing(reqId: 301))
        precondition(tracker.begin(reqId: 302) == .deliver(reqId: 301, payload: nil))
        // Stale dismiss/completion from reqId 301 must NEVER disturb reqId 302.
        precondition(tracker.handleDismissed(reqId: 301) == .none)
        precondition(tracker.complete(reqId: 301, payload: "stale") == .none)
        precondition(tracker.phase == .presenting(reqId: 302))
        // Request 302 completes normally.
        precondition(tracker.complete(reqId: 302, payload: "fresh") == .deliver(reqId: 302, payload: "fresh"))
        precondition(tracker.phase == .idle)
    }

    private static func testStagingAndEncodingContract() throws {
        let fm = FileManager.default
        let fixtureRoot = fm.temporaryDirectory
            .appendingPathComponent("lework-picker-test-\(UUID().uuidString)", isDirectory: true)
        try fm.createDirectory(at: fixtureRoot, withIntermediateDirectories: true)
        defer { try? fm.removeItem(at: fixtureRoot) }

        // Create two identically named files in separate subdirectories + Chinese filename + 5 MiB exact + oversized + directory + SVG + PNG.
        let dirA = fixtureRoot.appendingPathComponent("a", isDirectory: true)
        let dirB = fixtureRoot.appendingPathComponent("b", isDirectory: true)
        let nestedFolder = fixtureRoot.appendingPathComponent("folder-not-file", isDirectory: true)
        try fm.createDirectory(at: dirA, withIntermediateDirectories: true)
        try fm.createDirectory(at: dirB, withIntermediateDirectories: true)
        try fm.createDirectory(at: nestedFolder, withIntermediateDirectories: true)

        let dupA = dirA.appendingPathComponent("report.md")
        let dupB = dirB.appendingPathComponent("report.md")
        let zhFile = fixtureRoot.appendingPathComponent("会议纪要 2026.txt")
        let svgFile = fixtureRoot.appendingPathComponent("diagram.svg")
        try Data("# Part A".utf8).write(to: dupA)
        try Data("# Part B".utf8).write(to: dupB)
        try Data("你好 Lework".utf8).write(to: zhFile)
        try Data("<svg/>".utf8).write(to: svgFile)

        let batch1 = PickedFileStaging.stage(urls: [dupA, dupB, zhFile, svgFile], limit: 4)
        precondition(batch1.files.count == 4)
        precondition(batch1.skippedOversizedCount == 0)
        precondition(batch1.skippedUnreadableCount == 0)
        precondition(batch1.files[3].isRasterImage == false, "SVG must be staged as regular file, not raster image")

        // Simulate UIKit deleting the original temporary inbox copies BEFORE background encoding runs!
        try? fm.removeItem(at: dupA)
        try? fm.removeItem(at: dupB)
        try? fm.removeItem(at: zhFile)
        try? fm.removeItem(at: svgFile)

        let json1 = PickedFileStaging.encode(batch: batch1)
        precondition(json1 != nil)
        let decoded1 = try JSONDecoder().decode(PickedFileStaging.EncodedOutcome.self, from: Data(json1!.utf8))
        precondition(decoded1.files.count == 4)
        precondition(Data(base64Encoded: decoded1.files[0].dataBase64) == Data("# Part A".utf8))
        precondition(Data(base64Encoded: decoded1.files[1].dataBase64) == Data("# Part B".utf8))
        precondition(decoded1.files[2].fileName == "会议纪要 2026.txt")
        precondition(Data(base64Encoded: decoded1.files[2].dataBase64) == Data("你好 Lework".utf8))
        precondition(decoded1.files[3].isImage == false)
        // Owned staging directory must be cleaned up after encode.
        if let stagingDir = batch1.stagingDir {
            precondition(!fm.fileExists(atPath: stagingDir.path))
        }

        // Test exact 5 MiB boundary, 5 MiB + 1 B oversized, and directory skipping.
        let exactFiveMb = fixtureRoot.appendingPathComponent("exact-5mb.bin")
        let overFiveMb = fixtureRoot.appendingPathComponent("over-5mb.bin")
        try Data(repeating: 0x41, count: PickedFileStaging.maxFileBytes).write(to: exactFiveMb)
        try Data(repeating: 0x42, count: PickedFileStaging.maxFileBytes + 1).write(to: overFiveMb)

        let batch2 = PickedFileStaging.stage(urls: [exactFiveMb, overFiveMb, nestedFolder], limit: 4)
        precondition(batch2.files.count == 1)
        precondition(batch2.skippedOversizedCount == 1)
        precondition(batch2.skippedUnreadableCount == 1)

        let json2 = PickedFileStaging.encode(batch: batch2)
        precondition(json2 != nil)
        let decoded2 = try JSONDecoder().decode(PickedFileStaging.EncodedOutcome.self, from: Data(json2!.utf8))
        precondition(decoded2.files.count == 1)
        precondition(decoded2.files[0].sizeBytes == Int64(PickedFileStaging.maxFileBytes))
        precondition(decoded2.files[0].dataBase64.count == 6_990_508)
        precondition(decoded2.skippedOversizedCount == 1)
        precondition(decoded2.skippedUnreadableCount == 1)

        // Test raster image hook routing.
        let pngFile = fixtureRoot.appendingPathComponent("shot.png")
        try Data([0x89, 0x50, 0x4E, 0x47]).write(to: pngFile)
        let batch3 = PickedFileStaging.stage(urls: [pngFile], limit: 4)
        precondition(batch3.files.count == 1 && batch3.files[0].isRasterImage)
        let json3 = PickedFileStaging.encode(batch: batch3) { _, name, _ in
            PickedFileStaging.EncodedFileItem(
                fileName: name,
                mimeType: "image/jpeg",
                dataBase64: "AAAA",
                sizeBytes: 3,
                thumbnailBase64: "BBBB",
                isImage: true
            )
        }
        let decoded3 = try JSONDecoder().decode(PickedFileStaging.EncodedOutcome.self, from: Data(json3!.utf8))
        precondition(decoded3.files.count == 1 && decoded3.files[0].isImage && decoded3.files[0].thumbnailBase64 == "BBBB")

        // Test all-skipped batch still emits non-nil JSON so UI surfaces clear error notices.
        let oversizedOnly = fixtureRoot.appendingPathComponent("huge.zip")
        try Data(repeating: 0x5A, count: PickedFileStaging.maxFileBytes + 128).write(to: oversizedOnly)
        let batch4 = PickedFileStaging.stage(urls: [oversizedOnly], limit: 4)
        precondition(batch4.files.isEmpty && batch4.skippedOversizedCount == 1)
        let json4 = PickedFileStaging.encode(batch: batch4)
        precondition(json4 != nil)
        let decoded4 = try JSONDecoder().decode(PickedFileStaging.EncodedOutcome.self, from: Data(json4!.utf8))
        precondition(decoded4.files.isEmpty && decoded4.skippedOversizedCount == 1)
    }
}
