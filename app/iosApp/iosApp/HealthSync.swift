import Foundation
import HealthKit
import SwiftUI

private struct ArchiveState: Codable {
    let target: ArchiveDestination
    let groups: Set<String>
    var cursors: [String: Data] = [:]
    var lastUpload: Date?
}

@MainActor
final class HealthSync: ObservableObject {
    static let shared = HealthSync()
    private let store = HKHealthStore()
    private let file: URL
    private var state: ArchiveState?
    private var observers = [HKObserverQuery]()
    private var worker: Task<Void, Never>?
    private var pending = Set<String>()
    private var completions = [String: [() -> Void]]()
    private var portal: PortalBrowserPresentation?
    private var upload: HealthUpload?
    private var generation = UUID()
    private var metrics: [HealthMetric] {
        HealthMetric.catalog.filter { state?.groups.contains($0.group) == true }
    }
    @Published private(set) var busy = false
    @Published private(set) var message = "尚未开启同步"
    @Published private(set) var backgroundNotice = ""
    @Published private(set) var lastUpload: Date?
    @Published private(set) var destination: ArchiveDestination?
    var selected: Set<String> { state?.groups ?? Set(HealthMetric.groups.map(\.0)) }

    private init() {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        file = base.appendingPathComponent("HealthArchive/anchors.json")
        restore()
    }

    private func restore() {
        guard state == nil, HKHealthStore.isHealthDataAvailable(),
              let data = try? Data(contentsOf: file),
              let saved = try? JSONDecoder().decode(ArchiveState.self, from: data) else { return }
        state = saved
        destination = saved.target
        lastUpload = saved.lastUpload
        message = "已开启，有新记录时自动同步"
        observe()
    }

    private func save(_ value: ArchiveState) throws {
        var folder = file.deletingLastPathComponent()
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        var keys = URLResourceValues()
        keys.isExcludedFromBackup = true
        try folder.setResourceValues(keys)
        try JSONEncoder().encode(value).write(to: file, options: [.atomic, .completeFileProtection])
        state = value
        destination = value.target
        lastUpload = value.lastUpload
    }

    func attach(_ presentation: PortalBrowserPresentation) {
        guard let target = ArchiveDestination(presentation), destination == nil || target == destination else { return }
        if portal?.id != presentation.id && worker != nil { cancel() }
        portal = presentation
        if !busy { resume() }
    }

    func resume() {
        restore()
        if state != nil && !busy { schedule(Set(metrics.map(\.key))) }
    }

    func enable(_ presentation: PortalBrowserPresentation, groups: Set<String>) async {
        guard !busy, let target = ArchiveDestination(presentation),
              destination == nil || target == destination, !groups.isEmpty else { return }
        busy = true
        let id = generation
        message = "正在请求只读权限…"
        let requested = HealthMetric.catalog.filter { groups.contains($0.group) }
        do {
            try await store.requestAuthorization(toShare: [], read: Set(requested.map(\.type)))
            guard id == generation else { return }
            // iOS deliberately doesn't disclose which read permissions were denied.
            let next = ArchiveState(target: target, groups: groups, lastUpload: lastUpload)
            try save(next)
            stopObservers()
            if id == generation { generation = UUID() }
            portal = presentation
            observe()
            busy = false
            resume()
        } catch {
            guard id == generation else { return }
            busy = false
            message = "无法启用。请解锁设备，检查「健康」中的读取权限后重试。"
        }
    }

    func cancel() {
        generation = UUID()
        worker?.cancel()
        worker = nil
        upload?.stop()
        upload = nil
        pending.removeAll()
        finishCallbacks()
        busy = false
        message = "本次已暂停，下次将从已确认的位置继续"
    }

    func disable() {
        cancel()
        stopObservers()
        store.disableAllBackgroundDelivery { _, _ in }
        do {
            if FileManager.default.fileExists(atPath: file.path) { try FileManager.default.removeItem(at: file) }
            state = nil
            destination = nil
            lastUpload = nil
            portal = nil
            backgroundNotice = ""
            message = "已停止同步。已归档的记录保留在私人主机。"
        } catch {
            message = "未能清除本机同步设置，请解锁后重试。"
        }
    }

    private func stopObservers() {
        observers.forEach { store.stop($0) }
        observers.removeAll()
    }

    private func observe() {
        backgroundNotice = ""
        let id = generation
        for metric in metrics {
            let query = HKObserverQuery(sampleType: metric.type, predicate: nil) { [weak self] _, done, error in
                Task { @MainActor in
                    guard error == nil, let self, self.metrics.contains(where: { $0.key == metric.key }) else {
                        done()
                        return
                    }
                    self.completions[metric.key, default: []].append(done)
                    self.schedule([metric.key])
                }
            }
            observers.append(query)
            store.execute(query)
            store.enableBackgroundDelivery(for: metric.type, frequency: .hourly) { [weak self] ok, _ in
                Task { @MainActor in
                    guard let self, self.generation == id, !ok else { return }
                    self.backgroundNotice = "部分类型不支持后台更新，将在打开应用时补齐。"
                }
            }
        }
    }

    private func finishCallbacks() {
        let waiting = completions.values.flatMap { $0 }
        completions.removeAll()
        waiting.forEach { $0() }
    }

    private func schedule(_ keys: Set<String>) {
        guard !busy || worker != nil else { finishCallbacks(); return }
        pending.formUnion(keys)
        guard worker == nil, let target = state?.target else { return }
        let id = generation
        busy = true
        worker = Task {
            var count = 0
            var skipped = false
            defer {
                if id == generation {
                    upload?.stop()
                    upload = nil
                    worker = nil
                    busy = false
                    finishCallbacks()
                }
            }
            do {
                guard id == generation else { return }
                let client = try HealthUpload(target, portal: portal)
                upload = client
                while !pending.isEmpty {
                    let keys = pending
                    pending.removeAll()
                    // Round robin so a long heart-rate history can't starve other types.
                    for metric in metrics where keys.contains(metric.key) {
                        try Task.checkCancellation()
                        let callbacks = completions.removeValue(forKey: metric.key) ?? []
                        defer { callbacks.forEach { $0() } }
                        message = "正在同步" + metric.group + " · 已确认 " + String(count) + " 条"
                        let result: (ArchivePage, HKQueryAnchor)
                        do {
                            result = try await read(metric)
                        } catch {
                            skipped = true
                            continue
                        }
                        let (page, anchor) = result
                        try Task.checkCancellation()
                        if page.count > 0 { try await client.send(page) }
                        try Task.checkCancellation()
                        guard id == generation, var next = state else { return }
                        next.cursors[metric.key] = try NSKeyedArchiver.archivedData(
                            withRootObject: anchor, requiringSecureCoding: true)
                        if page.count > 0 {
                            next.lastUpload = Date()
                            pending.insert(metric.key)
                        }
                        if page.count > 0 || state?.cursors[metric.key] != next.cursors[metric.key] {
                            try save(next)
                        }
                        count += page.count
                    }
                }
                message = count > 0 ? "已确认 " + String(count) + " 条变更" : "没有可读取的新记录。可在「健康」中检查授权。"
                if skipped { message += " 部分类别暂时不可读，将稍后重试。" }
            } catch {
                if id == generation {
                    message = "本次同步尚未完成。请解锁并确认私人主机已连接，再点「继续同步」。"
                }
            }
        }
    }

    private func read(_ metric: HealthMetric) async throws -> (ArchivePage, HKQueryAnchor) {
        let anchor = state?.cursors[metric.key].flatMap {
            try? NSKeyedUnarchiver.unarchivedObject(ofClass: HKQueryAnchor.self, from: $0)
        }
        return try await withCheckedThrowingContinuation { continuation in
            let query = HKAnchoredObjectQuery(type: metric.type, predicate: nil, anchor: anchor, limit: 400) {
                _, samples, removed, next, error in
                guard error == nil, let next, let samples, let removed else {
                    continuation.resume(throwing: ArchiveIssue.unavailable)
                    return
                }
                do {
                    let page = ArchivePage(kind: metric.key, samples: try samples.map(metric.encode),
                                           deleted: removed.map(\.uuid))
                    continuation.resume(returning: (page, next))
                } catch { continuation.resume(throwing: error) }
            }
            store.execute(query)
        }
    }
}
