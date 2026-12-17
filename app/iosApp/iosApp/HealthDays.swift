import Foundation

/// Same fixed UTC+8 day boundary as Connector. Sleep belongs to the day ending at noon.
struct HealthDays: Codable, Equatable {
    static let zone = TimeZone(secondsFromGMT: 8 * 3600)!
    var first: Int
    var last: Int

    static func day(_ date: Date, sleep: Bool = false) -> Int {
        Int(floor((date.timeIntervalSince1970 + Double(sleep ? 20 : 8) * 3600) / 86400))
    }

    static func start(_ day: Int, sleep: Bool = false) -> Date {
        Date(timeIntervalSince1970: Double(day) * 86400 - Double(sleep ? 20 : 8) * 3600)
    }

    static func label(_ day: Int) -> String {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        let parts = calendar.dateComponents([.year, .month, .day], from: start(day))
        return String(format: "%04d-%02d-%02d", parts.year!, parts.month!, parts.day!)
    }

    static func recent(_ days: Int, now: Date = Date()) -> Self {
        let today = day(now)
        return Self(first: today - days + 1, last: today)
    }

    var description: String {
        if first == last { return Self.label(first) }
        return Self.label(first) + " 至 " + Self.label(last)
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
    let target: ArchiveDestination
    var groups: Set<String>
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

    func suggestion(for types: Set<String>, now: Date = Date()) -> HealthDays? {
        guard let completedAt, completedTypes == types, !types.isEmpty else { return nil }
        let today = HealthDays.day(now)
        return HealthDays(first: min(today, HealthDays.day(completedAt)), last: today)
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

    mutating func apply(_ range: HealthDays?, groups: Set<String>) {
        if self.groups != groups {
            completedAt = nil
            completedTypes = nil
        }
        if window != range || self.groups != groups { resumeDay = nil }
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
