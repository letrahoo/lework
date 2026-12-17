// Test-only destination matching the Codable shape. No portal, device or health store access.
import Foundation

struct ArchiveDestination: Codable, Equatable {
    let host: String
    let port: Int?
    let sessionPath: String?
    let missingPath: String?
    let ingestPath: String?

    init(host: String, port: Int? = nil, sessionPath: String? = nil, missingPath: String? = nil, ingestPath: String? = nil) {
        self.host = host
        self.port = port
        self.sessionPath = sessionPath
        self.missingPath = missingPath
        self.ingestPath = ingestPath
    }
}

@main
struct HealthDaysContract {
    static func main() throws {
        let fmt = ISO8601DateFormatter()

        // Default calendar is pure UTC with midnight boundary.
        let utcCal = HealthDayCalendar.utc
        let utcMidnight = fmt.date(from: "2025-01-01T00:00:00Z")!
        let utcDay = utcCal.day(utcMidnight)
        precondition(utcCal.start(utcDay) == utcMidnight)
        precondition(utcCal.day(utcMidnight.addingTimeInterval(-1)) == utcDay - 1)
        precondition(utcCal.label(utcDay) == "2025-01-01")
        precondition(utcCal.utcOffsetLabel == "UTC")

        // Plugin-supplied positive offset with previous-day noon cutoff for a specific metric.
        let calPlus8 = HealthDayCalendar(
            utcOffsetMinutes: 480,
            dayStartOffsetMinutesByKind: ["SleepAnalysis": -720]
        )
        let midnight = fmt.date(from: "2025-01-01T00:00:00+08:00")!
        let noon = fmt.date(from: "2024-12-31T12:00:00+08:00")!
        let end = calPlus8.day(midnight)
        precondition(calPlus8.utcOffsetLabel == "UTC+08:00")
        precondition(calPlus8.start(end) == midnight)
        precondition(calPlus8.day(midnight.addingTimeInterval(-1)) == end - 1)
        precondition(calPlus8.start(end, kind: "SleepAnalysis") == noon)
        precondition(calPlus8.day(noon.addingTimeInterval(-1), kind: "SleepAnalysis") == end - 1)
        precondition(calPlus8.day(noon, kind: "SleepAnalysis") == end)
        precondition(calPlus8.day(noon, kind: "StepCount") == end - 1)

        // Plugin-supplied negative offset with after-midnight (04:00) cutoff.
        let calMinus5 = HealthDayCalendar(
            utcOffsetMinutes: -300,
            dayStartOffsetMinutesByKind: ["StepCount": 240]
        )
        precondition(calMinus5.utcOffsetLabel == "UTC-05:00")
        let beforeFour = fmt.date(from: "2025-01-01T03:59:59-05:00")!
        let atFour = fmt.date(from: "2025-01-01T04:00:00-05:00")!
        precondition(calMinus5.day(beforeFour, kind: "StepCount") == calMinus5.day(atFour, kind: "StepCount") - 1)
        precondition(calMinus5.label(calMinus5.day(atFour, kind: "StepCount")) == "2025-01-01")

        let range = calPlus8.recent(7, now: midnight)
        precondition(range.first == end - 6 && range.last == end)
        precondition(calPlus8.label(range.first) == "2024-12-26")
        let tomorrow = midnight.addingTimeInterval(86400)
        let saved = [end - 2: Data([1]), end - 10: Data([1])]
        precondition(range.nextDay(through: end, latest: nil, saved: saved.keys) == end - 2)
        precondition(range.nextDay(through: end - 3, latest: nil, saved: saved.keys) == nil)
        precondition(range.nextDay(through: end, latest: end - 1, saved: saved.keys) == end - 1)
        precondition(range.nextDay(through: end, latest: end - 4, saved: saved.keys) == end - 2)

        let cfg = HealthArchiveConfig(
            sessionPath: "/api/session",
            missingPath: "/api/missing",
            ingestPath: "/api/ingest",
            groups: [
                HealthArchiveGroupConfig(id: "activity", label: "Group A", metrics: ["StepCount", "HeartRate"], defaultEnabled: true),
                HealthArchiveGroupConfig(id: "extra", label: "Group B", metrics: ["BodyMass"], defaultEnabled: false),
            ],
            utcOffsetMinutes: 480,
            timeZoneLabel: "Test+8",
            dayStartOffsetMinutesByKind: ["SleepAnalysis": -720],
            dayBoundaryNote: "Noon cutoff.",
            actionTitle: "Sync Now",
            purpose: "Custom purpose."
        )
        precondition(cfg.defaultSelectedGroupIds == ["activity"])
        precondition(cfg.resolveSelectedGroups(["Group A"]) == ["activity"])
        precondition(cfg.resolveSelectedGroups(["activity"]) == ["activity"])
        precondition(cfg.resolvedActionTitle == "Sync Now")
        precondition(cfg.resolvedTimeZoneLabel == "Test+8")
        precondition(cfg.resolvedPurpose == "Custom purpose.")
        precondition(cfg.groupLabel(for: "HeartRate") == "Group A")

        let minimalCfg = HealthArchiveConfig(
            sessionPath: "/s", missingPath: "/m", ingestPath: "/i",
            groups: [HealthArchiveGroupConfig(id: "g", label: "G", metrics: ["StepCount"], defaultEnabled: nil)],
            utcOffsetMinutes: nil, timeZoneLabel: nil, dayStartOffsetMinutesByKind: nil,
            dayBoundaryNote: "  ", actionTitle: "", purpose: nil
        )
        precondition(minimalCfg.resolvedActionTitle == "同步 Apple 健康")
        precondition(minimalCfg.resolvedTimeZoneLabel == "UTC")
        precondition(minimalCfg.resolvedDayBoundaryNote == nil)
        precondition(minimalCfg.defaultSelectedGroupIds.isEmpty)

        // Legacy state decoding + migration preserving cursors, completedAt, and label->id group mapping.
        let old = #"{"target":{"host":"example.invalid"},"groups":["Group A"],"cursors":{"StepCount":"AQ=="}}"#
        var state = try JSONDecoder().decode(ArchiveState.self, from: Data(old.utf8))
        let expected: Set<String> = ["StepCount", "HeartRate"]
        precondition(state.enabled && state.days == nil && state.window == nil && state.config == nil)
        precondition(state.cursors?["StepCount"] == Data([1]))
        precondition(state.suggestion(for: expected, calendar: calPlus8) == nil)
        state.confirm(kind: "StepCount", day: nil, cursor: Data([2]), count: 400, uploaded: 0)
        state.finishChecks(expected: expected, drained: ["StepCount"], now: midnight)
        precondition(state.suggestion(for: expected, calendar: calPlus8) == nil)
        state.finishChecks(expected: expected, drained: expected, now: midnight)
        precondition(state.suggestion(for: expected, calendar: calPlus8, now: tomorrow) == HealthDays(first: end, last: end + 1))
        precondition(state.suggestion(for: expected, calendar: calPlus8, now: midnight) == HealthDays(first: end, last: end))

        let upgradedTarget = ArchiveDestination(host: "example.invalid", port: 9443, sessionPath: "/api/session", missingPath: "/api/missing", ingestPath: "/api/ingest")
        state.apply(range, groups: ["activity"], target: upgradedTarget, config: cfg)
        precondition(state.target == upgradedTarget && state.config == cfg)
        precondition(state.completedAt == midnight)
        precondition(state.cursors?["StepCount"] == Data([2]))
        state.confirm(kind: "StepCount", day: end, cursor: Data([3]), count: 400, uploaded: 12)
        state.paused = true
        let persisted = try JSONEncoder().encode(state)
        state = try JSONDecoder().decode(ArchiveState.self, from: persisted)
        precondition(!state.enabled && state.sent == 12 && state.skipped == 788)
        precondition(state.resumeDay?["StepCount"] == end)
        precondition(state.config == cfg)

        // Changing calendar drops per-day anchors while keeping predicate-free automatic cursors.
        state.apply(range, groups: ["activity"], target: upgradedTarget, config: minimalCfg)
        precondition(state.days == nil && state.resumeDay == nil)
        precondition(state.cursors?["StepCount"] == Data([2]))
        // Changing metrics resets completedAt.
        precondition(state.completedAt == nil)

        // Re-apply cfg & expand groups to verify completion resets cleanly.
        state.apply(nil, groups: ["activity", "extra"], target: upgradedTarget, config: cfg)
        precondition(state.completedAt == nil && state.window == nil)

        let day = calPlus8.label(end)
        let a = ArchiveSample(id: UUID(), start: midnight, end: midnight, unit: "count", source: "test", version: nil, product: nil, zone: nil, manual: nil)
        let b = ArchiveSample(id: UUID(), start: midnight, end: midnight, unit: "count", source: "test", version: nil, product: nil, zone: nil, manual: nil)
        let page = ArchivePage(kind: "StepCount", samples: [a, b], deleted: [UUID()])
        func mask(_ samples: String, _ deleted: String = "0") -> ArchivePlan {
            ArchivePlan(kind: page.kind, day: day, samples: samples, deleted: deleted)
        }
        let need = try mask("01", "1").needed(page, for: day)
        precondition(need.count == 2 && need.samples[0].id == b.id && need.deleted == page.deleted)
        let empty = try mask("00").needed(page, for: day)
        precondition(empty.count == 0)
        for invalid in [mask("01", ""), mask("x1"), mask("111"), mask("1"), mask("00", "2")] {
            precondition((try? invalid.needed(page, for: day)) == nil)
        }
        precondition((try? mask("11").needed(page, for: "2024-12-31")) == nil)
        let query = ArchiveSelection(kind: page.kind, day: day, samples: [a.id, b.id], deleted: page.deleted)
        let data = try JSONEncoder().encode(query)
        let object = try JSONSerialization.jsonObject(with: data) as! [String: Any]
        precondition(Set(object.keys) == ["kind", "day", "samples", "deleted"])
        precondition(object["samples"] as? [String] == [a.id.uuidString, b.id.uuidString])
        print("Passed day boundaries, sparse scan, deletion, migration, pause, resume, calendar change and plan validation")
    }
}
