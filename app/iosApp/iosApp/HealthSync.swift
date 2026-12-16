import Foundation
import HealthKit
import SwiftUI
import UIKit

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
    @Published private(set) var message = "自动接续历史记录，按类型补缺"
    @Published private(set) var backgroundNotice = ""
    @Published private(set) var lastUpload: Date?
    @Published private(set) var destination: ArchiveDestination?
    @Published private(set) var progress = ""
    var window: HealthDays? { state?.window }
    var suggestion: HealthDays? {
        state?.suggestion(for: Set(metrics.map(\.key)))
    }
    var completedAt: Date? { suggestion == nil ? nil : state?.completedAt }
    var paused: Bool { state?.paused == true }
    var selected: Set<String> {
        let initial: Set<String> = ["恢复与睡眠", "体成分", "活动与训练"]
        if let state { return state.groups }
        return initial
    }

    private init() {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        file = base.appendingPathComponent("HealthArchive/anchors.json")
        restore()
    }

    private func publish(_ value: ArchiveState) {
        state = value
        destination = value.target
        lastUpload = value.lastUpload
        progress = value.sent == nil ? "" :
            "升级后累计 · 已传 \(value.sent ?? 0) 条 · 已跳过 \(value.skipped ?? 0) 条"
    }

    private func restore() {
        guard state == nil, HKHealthStore.isHealthDataAvailable(),
              let data = try? Data(contentsOf: file),
              let saved = try? JSONDecoder().decode(ArchiveState.self, from: data) else { return }
        publish(saved)
        if saved.enabled {
            message = "已接续上次进度"
            observe()
        } else { message = "已暂停，点继续同步可恢复" }
    }

    private func save(_ value: ArchiveState) throws {
        var folder = file.deletingLastPathComponent()
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        var keys = URLResourceValues()
        keys.isExcludedFromBackup = true
        try folder.setResourceValues(keys)
        try JSONEncoder().encode(value).write(to: file, options: [.atomic, .completeFileProtection])
        publish(value)
    }

    func attach(_ presentation: PortalBrowserPresentation) {
        restore()
        guard let target = ArchiveDestination(presentation), destination == nil || target == destination else { return }
        if portal?.id != presentation.id && worker != nil { stopWorker() }
        portal = presentation
        if !busy { resume() }
    }

    func resume() {
        restore()
        guard state?.enabled == true, !busy || worker != nil else { return }
        if observers.isEmpty { observe() }
        schedule(Set(metrics.map(\.key)))
    }

    func continueSync() {
        guard !busy, var next = state else { return }
        next.paused = false
        do { try save(next); resume() }
        catch { message = "请解锁后重试。" }
    }

    func enable(_ presentation: PortalBrowserPresentation, groups: Set<String>, range: HealthDays?) async {
        restore()
        if let range, range.first > range.last || range.last > HealthDays.day(Date()) { return }
        guard !busy, let target = ArchiveDestination(presentation), destination == nil || target == destination,
              !groups.isEmpty else { return }
        busy = true
        let id = generation
        message = "正在请求只读权限…"
        let requested = HealthMetric.catalog.filter { groups.contains($0.group) }
        do {
            try await store.requestAuthorization(toShare: [], read: Set(requested.map(\.type)))
            guard id == generation else { return }
            var next = state ?? ArchiveState(target: target, groups: groups)
            next.apply(range, groups: groups)
            try save(next)
            stopWorker()
            portal = presentation
            resume()
        } catch {
            guard id == generation else { return }
            busy = false
            message = "无法启用。请解锁设备，检查「健康」中的读取权限后重试。"
        }
    }

    private func stopWorker() {
        generation = UUID()
        worker?.cancel()
        worker = nil
        upload?.stop()
        upload = nil
        pending.removeAll()
        observers.forEach { store.stop($0) }
        observers.removeAll()
        finishCallbacks()
        busy = false
    }

    func pause() {
        stopWorker()
        guard var next = state else { message = "已取消"; return }
        next.paused = true
        do { try save(next); message = "已暂停。点继续同步可从上次进度恢复。" }
        catch { publish(next); message = "只暂停了本次运行。请解锁后再暂停。" }
    }

    func disable() {
        stopWorker()
        store.disableAllBackgroundDelivery { _, _ in }
        do {
            if FileManager.default.fileExists(atPath: file.path) { try FileManager.default.removeItem(at: file) }
            state = nil
            destination = nil
            lastUpload = nil
            portal = nil
            progress = ""
            backgroundNotice = ""
            message = "已停止同步。已归档的记录保留在私人主机。"
        } catch {
            message = "未能清除本机同步设置，请解锁后重试。"
        }
    }

    private func observe() {
        guard state?.enabled == true else { return }
        backgroundNotice = ""
        let id = generation
        for metric in metrics {
            let filter = window.map { predicate(metric, $0.first, $0.last) }
            let query = HKObserverQuery(sampleType: metric.type, predicate: filter) { [weak self] _, done, error in
                Task { @MainActor in
                    guard error == nil, let self, self.generation == id, self.state?.enabled == true else {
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
        guard state?.enabled == true, !busy || worker != nil else { finishCallbacks(); return }
        pending.formUnion(keys)
        guard worker == nil, let target = state?.target else { return }
        let id = generation
        busy = true
        worker = Task {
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
                var changed = 0
                var unavailable = false
                let catalog = metrics
                let expected = Set(catalog.map(\.key))
                var drained = Set<String>()
                while !pending.isEmpty {
                    let keys = pending
                    pending.removeAll()
                    for metric in catalog where keys.contains(metric.key) {
                        try Task.checkCancellation()
                        drained.remove(metric.key)
                        do {
                            if let range = window {
                                changed += try await scan(metric, range: range, client: client)
                            } else if let sent = try await changePage(metric, client: client) {
                                changed += sent
                                pending.insert(metric.key)
                                continue
                            } else {
                                drained.insert(metric.key)
                            }
                        } catch ArchiveIssue.unavailable {
                            unavailable = true
                        }
                        try Task.checkCancellation()
                        if !pending.contains(metric.key) {
                            completions.removeValue(forKey: metric.key)?.forEach { $0() }
                        }
                    }
                }
                guard id == generation else { return }
                if !unavailable, var next = state, window == nil, UIApplication.shared.isProtectedDataAvailable {
                    next.finishChecks(expected: expected, drained: drained)
                    if next.completedAt != state?.completedAt { try save(next) }
                }
                message = changed > 0 ? "本次补齐 \(changed) 条变更" : "没有可同步的新记录。"
                if unavailable { message = "部分项目暂时无法读取。已保留进度，请解锁后继续。" }
            } catch {
                if id == generation {
                    message = "进度已保留。请解锁并确认私人主机已连接，再点继续同步。"
                }
            }
        }
    }

    // Automatic mode uses v1 anchors with the identical predicate. A timestamp
    // cannot represent a partial day, a late edit, or an undated deletion.
    // Return nil only after HealthKit has drained this type.
    private func changePage(_ metric: HealthMetric, client: HealthUpload) async throws -> Int? {
        let (page, anchor) = try await read(metric, day: nil)
        try Task.checkCancellation()
        guard !page.samples.isEmpty || !page.deleted.isEmpty else { return nil }
        let sleep = metric.key == "SleepAnalysis"
        let dates = page.samples.map { HealthDays.day($0.start, sleep: sleep) }
        let label: String
        if let first = dates.min(), let last = dates.max() {
            label = HealthDays(first: first, last: last).description
        } else { label = "删除变更" }
        message = "自动补缺 · " + metric.group + " · " + label
        let sent = try await client.sendMissing(page, day: nil)
        try Task.checkCancellation()
        guard var next = state, next.enabled, next.window == nil else { throw ArchiveIssue.changed }
        let cursor = try NSKeyedArchiver.archivedData(withRootObject: anchor, requiringSecureCoding: true)
        next.confirm(kind: metric.key, day: nil, cursor: cursor, count: page.count, uploaded: sent)
        try save(next)
        return sent
    }

    private func predicate(_ metric: HealthMetric, _ first: Int, _ last: Int) -> NSPredicate {
        let sleep = metric.key == "SleepAnalysis"
        return HKQuery.predicateForSamples(withStart: HealthDays.start(first, sleep: sleep),
            end: HealthDays.start(last + 1, sleep: sleep), options: .strictStartDate)
    }

    // Jump across empty dates with one local lookup. Only the start date is used.
    private func latest(_ metric: HealthMetric, _ first: Int, _ last: Int) async throws -> Int? {
        try await withCheckedThrowingContinuation { continuation in
            let order = NSSortDescriptor(key: HKSampleSortIdentifierStartDate, ascending: false)
            let query = HKSampleQuery(sampleType: metric.type, predicate: predicate(metric, first, last),
                                      limit: 1, sortDescriptors: [order]) { _, rows, error in
                if error != nil { continuation.resume(throwing: ArchiveIssue.unavailable); return }
                continuation.resume(returning: rows?.first.map {
                    HealthDays.day($0.startDate, sleep: metric.key == "SleepAnalysis")
                })
            }
            store.execute(query)
        }
    }

    private func scan(_ metric: HealthMetric, range: HealthDays, client: HealthUpload) async throws -> Int {
        let key = metric.key
        var count = 0
        let saved = state?.resumeDay?[key] ?? range.last
        var upper = (range.first...range.last).contains(saved) ? saved : range.last
        while upper >= range.first {
            try Task.checkCancellation()
            var day = upper
            if state?.days?[key]?[upper] == nil && upper > range.first {
                let found = try await latest(metric, range.first, upper)
                let anchors = state?.days?[key] ?? [:]
                guard let candidate = range.nextDay(through: upper, latest: found, saved: anchors.keys) else { break }
                day = candidate
            }
            try Task.checkCancellation()
            message = "正在核对 " + HealthDays.label(day) + " · " + metric.group
            while true {
                let (page, anchor) = try await read(metric, day: day)
                try Task.checkCancellation()
                guard page.count > 0 else { break }
                let sent = try await client.sendMissing(page, day: day)
                try Task.checkCancellation()
                guard var next = state, next.enabled else { throw ArchiveIssue.changed }
                let cursor = try NSKeyedArchiver.archivedData(withRootObject: anchor, requiringSecureCoding: true)
                next.confirm(kind: key, day: day, cursor: cursor, count: page.count, uploaded: sent)
                try save(next)
                count += sent
            }
            upper = day - 1
        }
        try Task.checkCancellation()
        if var next = state, next.resumeDay?.removeValue(forKey: key) != nil { try save(next) }
        if saved < range.last { pending.insert(key) } // catch newer days after resuming
        return count
    }

    private func read(_ metric: HealthMetric, day: Int?) async throws -> (ArchivePage, HKQueryAnchor) {
        let data: Data?
        if let day { data = state?.days?[metric.key]?[day] }
        else { data = state?.cursors?[metric.key] }
        let anchor = data.flatMap {
            try? NSKeyedUnarchiver.unarchivedObject(ofClass: HKQueryAnchor.self, from: $0)
        }
        return try await withCheckedThrowingContinuation { continuation in
            let query = HKAnchoredObjectQuery(type: metric.type, predicate: day.map { predicate(metric, $0, $0) },
                                              anchor: anchor, limit: 400) {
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
