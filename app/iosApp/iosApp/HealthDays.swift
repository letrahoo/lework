import Foundation

/// Parameterized fixed-offset calendar for manual date-range partitioning.
/// Defaults to pure UTC with midnight boundaries; plugins supply custom offsets via `PortalItem.healthArchive`.
struct HealthDayCalendar: Codable, Equatable {
    let utcOffsetMinutes: Int
    let dayStartOffsetMinutesByKind: [String: Int]

    static let utc = HealthDayCalendar(utcOffsetMinutes: 0, dayStartOffsetMinutesByKind: [:])

    init(utcOffsetMinutes: Int = 0, dayStartOffsetMinutesByKind: [String: Int] = [:]) {
        self.utcOffsetMinutes = min(max(utcOffsetMinutes, -720), 840)
        self.dayStartOffsetMinutesByKind = dayStartOffsetMinutesByKind.mapValues { min(max($0, -720), 720) }
    }

    var timeZone: TimeZone {
        TimeZone(secondsFromGMT: utcOffsetMinutes * 60) ?? TimeZone(secondsFromGMT: 0)!
    }

    var utcOffsetLabel: String {
        if utcOffsetMinutes == 0 { return "UTC" }
        let sign = utcOffsetMinutes > 0 ? "+" : "-"
        let total = abs(utcOffsetMinutes)
        return String(format: "UTC%@%02d:%02d", sign, total / 60, total % 60)
    }

    private func shiftSeconds(for kind: String? = nil) -> Double {
        let dayStart = kind.flatMap { dayStartOffsetMinutesByKind[$0] } ?? 0
        return Double(utcOffsetMinutes - dayStart) * 60.0
    }

    func day(_ date: Date, kind: String? = nil) -> Int {
        Int(floor((date.timeIntervalSince1970 + shiftSeconds(for: kind)) / 86400))
    }

    func start(_ day: Int, kind: String? = nil) -> Date {
        Date(timeIntervalSince1970: Double(day) * 86400 - shiftSeconds(for: kind))
    }

    func label(_ day: Int) -> String {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = timeZone
        let parts = calendar.dateComponents([.year, .month, .day], from: start(day))
        return String(format: "%04d-%02d-%02d", parts.year!, parts.month!, parts.day!)
    }

    func recent(_ days: Int, now: Date = Date()) -> HealthDays {
        let today = day(now)
        return HealthDays(first: today - days + 1, last: today)
    }
}

struct HealthArchiveGroupConfig: Codable, Equatable, Identifiable {
    let id: String
    let label: String
    let metrics: [String]
    let defaultEnabled: Bool?
}

/// Plugin-declared native HealthKit archive capability (`PortalItem.healthArchive`).
struct HealthArchiveConfig: Codable, Equatable {
    let sessionPath: String
    let missingPath: String
    let ingestPath: String
    let groups: [HealthArchiveGroupConfig]
    let utcOffsetMinutes: Int?
    let timeZoneLabel: String?
    let dayStartOffsetMinutesByKind: [String: Int]?
    let dayBoundaryNote: String?
    let actionTitle: String?
    let purpose: String?

    var calendar: HealthDayCalendar {
        HealthDayCalendar(
            utcOffsetMinutes: utcOffsetMinutes ?? 0,
            dayStartOffsetMinutesByKind: dayStartOffsetMinutesByKind ?? [:]
        )
    }

    var defaultSelectedGroupIds: Set<String> {
        Set(groups.filter { $0.defaultEnabled == true }.map(\.id))
    }

    var resolvedActionTitle: String {
        let trimmed = actionTitle?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return trimmed.isEmpty ? "同步 Apple 健康" : trimmed
    }

    var resolvedTimeZoneLabel: String {
        let trimmed = timeZoneLabel?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return trimmed.isEmpty ? calendar.utcOffsetLabel : trimmed
    }

    var resolvedDayBoundaryNote: String? {
        let trimmed = dayBoundaryNote?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return trimmed.isEmpty ? nil : trimmed
    }

    var resolvedPurpose: String {
        let trimmed = purpose?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return trimmed.isEmpty
            ? "先用记录编号核对缺口，再将缺少的样本、来源和设备型号发往此私人主机。只读 Apple 健康。对话中的 AI 读取需另行授权。"
            : trimmed
    }

    /// Maps saved group identifiers (or legacy group labels from earlier versions) onto current group IDs.
    func resolveSelectedGroups(_ saved: Set<String>?) -> Set<String> {
        guard let saved else { return defaultSelectedGroupIds }
        var out = Set<String>()
        for group in groups {
            if saved.contains(group.id) || saved.contains(group.label) {
                out.insert(group.id)
            }
        }
        return out
    }

    func metricKeys(for groupIds: Set<String>) -> [String] {
        var seen = Set<String>()
        var out = [String]()
        for group in groups where groupIds.contains(group.id) {
            for key in group.metrics where seen.insert(key).inserted {
                out.append(key)
            }
        }
        return out
    }

    func groupLabel(for metricKey: String) -> String {
        groups.first { $0.metrics.contains(metricKey) }?.label ?? metricKey
    }
}

struct HealthDays: Codable, Equatable {
    var first: Int
    var last: Int

    func description(using calendar: HealthDayCalendar) -> String {
        if first == last { return calendar.label(first) }
        return calendar.label(first) + " 至 " + calendar.label(last)
    }

    // A day that is now empty may still have deletions. Never skip an existing cursor.
    func nextDay(through upper: Int, latest: Int?, saved: Dictionary<Int, Data>.Keys) -> Int? {
        let seen = saved.filter { $0 >= first && $0 <= upper }.max()
        return [seen, latest].compactMap { $0 }.filter { $0 >= first && $0 <= upper && $0 <= last }.max()
    }
}

struct ArchiveSelection: Encodable {
    let kind: String
    let day: String
    let samples: [UUID]
    let deleted: [UUID]
}

struct ArchivePlan: Decodable {
    let kind: String
    let day: String
    let samples: String
    let deleted: String

    func needed(_ page: ArchivePage, for date: String) throws -> ArchivePage {
        guard kind == page.kind, day == date else { throw ArchiveIssue.unconfirmed }
        func filter<T>(_ values: [T], _ mask: String) throws -> [T] {
            guard values.count == mask.utf8.count, mask.utf8.allSatisfy({ $0 == 48 || $0 == 49 }) else {
                throw ArchiveIssue.unconfirmed
            }
            return zip(values, mask.utf8).compactMap { $1 == 49 ? $0 : nil }
        }
        return ArchivePage(kind: kind, samples: try filter(page.samples, samples),
                           deleted: try filter(page.deleted, deleted))
    }
}

struct ArchiveState: Codable {
    var target: ArchiveDestination
    var groups: Set<String>
    var config: HealthArchiveConfig?
    var lastUpload: Date?
    // Reuse the original predicate-free anchor only for the same change stream.
    // A manual scan has independent per-day anchors and cannot finish the backfill.
    var cursors: [String: Data]?
    var completedAt: Date?
    var completedTypes: Set<String>?
    var hasChanges: Bool?
    var window: HealthDays?
    var days: [String: [Int: Data]]?
    var resumeDay: [String: Int]?
    var paused: Bool?
    var sent: Int?
    var skipped: Int?

    var enabled: Bool { paused != true }
    var calendar: HealthDayCalendar { config?.calendar ?? .utc }

    func suggestion(for types: Set<String>, calendar: HealthDayCalendar, now: Date = Date()) -> HealthDays? {
        guard let completedAt, completedTypes == types, !types.isEmpty else { return nil }
        let today = calendar.day(now)
        return HealthDays(first: min(today, calendar.day(completedAt)), last: today)
    }

    // A single observer callback, a partial page or a failed query must never advance the date.
    mutating func finishChecks(expected: Set<String>, drained: Set<String>, now: Date = Date()) {
        guard enabled, window == nil, !expected.isEmpty, expected == drained,
              hasChanges == true || lastUpload != nil else { return }
        if completedTypes != expected || completedAt == nil || hasChanges == true {
            completedAt = now
            completedTypes = expected
        }
        hasChanges = false
    }

    mutating func apply(
        _ range: HealthDays?,
        groups: Set<String>,
        target: ArchiveDestination,
        config: HealthArchiveConfig
    ) {
        let prevMetricKeys = self.config?.metricKeys(for: self.groups).sorted()
        let nextMetricKeys = config.metricKeys(for: groups).sorted()
        let metricsChanged = prevMetricKeys != nil
            ? prevMetricKeys != nextMetricKeys
            : config.resolveSelectedGroups(self.groups) != groups
        if metricsChanged {
            completedAt = nil
            completedTypes = nil
        }
        if let oldConfig = self.config, oldConfig.calendar != config.calendar {
            days = nil
            resumeDay = nil
        } else if window != range || metricsChanged {
            resumeDay = nil
        }
        self.target = target
        self.config = config
        window = range
        self.groups = groups
        paused = false
    }

    mutating func confirm(kind: String, day: Int?, cursor: Data, count: Int, uploaded: Int) {
        if let day {
            if days == nil { days = [:] }
            if resumeDay == nil { resumeDay = [:] }
            days?[kind, default: [:]][day] = cursor
            resumeDay?[kind] = day
        } else {
            if cursors == nil { cursors = [:] }
            cursors?[kind] = cursor
            if count > 0 { hasChanges = true }
        }
        sent = (sent ?? 0) + uploaded
        skipped = (skipped ?? 0) + count - uploaded
        if uploaded > 0 { lastUpload = Date() }
    }
}
