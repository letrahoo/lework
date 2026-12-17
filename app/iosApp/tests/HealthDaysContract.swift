// Test-only destination matching the Codable shape. No portal, device or health store access.
import Foundation

struct ArchiveDestination: Codable { let host: String }

@main
struct HealthDaysContract {
    static func main() throws {
        let fmt = ISO8601DateFormatter()
        let midnight = fmt.date(from: "2025-01-01T00:00:00+08:00")!
        let noon = fmt.date(from: "2024-12-31T12:00:00+08:00")!
        let end = HealthDays.day(midnight)
        precondition(HealthDays.start(end) == midnight)
        precondition(HealthDays.day(midnight.addingTimeInterval(-1)) == end - 1)
        precondition(HealthDays.start(end, sleep: true) == noon)
        precondition(HealthDays.day(noon.addingTimeInterval(-1), sleep: true) == end - 1)
        precondition(HealthDays.day(noon, sleep: true) == end)
        let range = HealthDays.recent(7, now: midnight)
        precondition(range.first == end - 6 && range.last == end)
        precondition(HealthDays.label(range.first) == "2024-12-26")
        let tomorrow = midnight.addingTimeInterval(86400)
        let saved = [end - 2: Data([1]), end - 10: Data([1])]
        precondition(range.nextDay(through: end, latest: nil, saved: saved.keys) == end - 2)
        precondition(range.nextDay(through: end - 3, latest: nil, saved: saved.keys) == nil)
        precondition(range.nextDay(through: end, latest: end - 1, saved: saved.keys) == end - 1)
        precondition(range.nextDay(through: end, latest: end - 4, saved: saved.keys) == end - 2)

        let old = #"{"target":{"host":"example.invalid"},"groups":["A"],"cursors":{"StepCount":"AQ=="}}"#
        var state = try JSONDecoder().decode(ArchiveState.self, from: Data(old.utf8))
        let expected: Set<String> = ["StepCount", "HeartRate"]
        precondition(state.enabled && state.days == nil && state.window == nil)
        precondition(state.cursors?["StepCount"] == Data([1]))
        precondition(state.suggestion(for: expected) == nil)
        state.confirm(kind: "StepCount", day: nil, cursor: Data([2]), count: 400, uploaded: 0)
        state.finishChecks(expected: expected, drained: ["StepCount"], now: midnight)
        precondition(state.suggestion(for: expected) == nil)
        state.finishChecks(expected: expected, drained: expected, now: midnight)
        precondition(state.suggestion(for: expected, now: tomorrow) == HealthDays(first: end, last: end+1))
        precondition(state.suggestion(for: expected, now: midnight) == HealthDays(first: end, last: end))
        state.finishChecks(expected: expected, drained: expected, now: tomorrow)
        precondition(state.completedAt == midnight)
        precondition(state.suggestion(for: ["StepCount"], now: tomorrow) == nil)
        state.apply(range, groups: ["A"])
        state.finishChecks(expected: expected, drained: expected, now: tomorrow)
        precondition(state.completedAt == midnight)
        state.confirm(kind: "StepCount", day: end, cursor: Data([3]), count: 400, uploaded: 12)
        state.paused = true
        let persisted = try JSONEncoder().encode(state)
        state = try JSONDecoder().decode(ArchiveState.self, from: persisted)
        precondition(!state.enabled && state.sent == 12 && state.skipped == 788)
        precondition(state.resumeDay?["StepCount"] == end)
        state.apply(range, groups: ["A"])
        precondition(state.enabled && state.resumeDay?["StepCount"] == end)
        state.apply(HealthDays.recent(1, now: midnight), groups: ["A", "B"])
        precondition(state.completedAt == nil && state.cursors?["StepCount"] == Data([2]))
        precondition(state.resumeDay == nil && state.days?["StepCount"]?[end] == Data([3]))
        precondition(state.days?["StepCount"]?[end - 1] == nil && state.days?["HeartRate"] == nil)

        let day = HealthDays.label(end)
        let a = ArchiveSample(id: UUID(), start: midnight, end: midnight, unit: "count", source: "test", version: nil, product: nil, zone: nil, manual: nil)
        let b = ArchiveSample(id: UUID(), start: midnight, end: midnight, unit: "count", source: "test", version: nil, product: nil, zone: nil, manual: nil)
        let page = ArchivePage(kind: "StepCount", samples: [a,b], deleted: [UUID()])
        func mask(_ samples: String, _ deleted: String = "0") -> ArchivePlan {
            ArchivePlan(kind: page.kind, day: day, samples: samples, deleted: deleted)
        }
        let need = try mask("01","1").needed(page, for: day)
        precondition(need.count == 2 && need.samples[0].id == b.id && need.deleted == page.deleted)
        let empty = try mask("00").needed(page, for: day)
        precondition(empty.count == 0)
        for invalid in [mask("01",""),mask("x1"),mask("111"),mask("1"),mask("00","2")] {
            precondition((try? invalid.needed(page, for: day)) == nil)
        }
        precondition((try? mask("11").needed(page, for: "2024-12-31")) == nil)
        let query = ArchiveSelection(kind: page.kind, day: day, samples: [a.id,b.id], deleted: page.deleted)
        let data = try JSONEncoder().encode(query)
        let object = try JSONSerialization.jsonObject(with: data) as! [String:Any]
        precondition(Set(object.keys) == ["kind","day","samples","deleted"])
        precondition(object["samples"] as? [String] == [a.id.uuidString,b.id.uuidString])
        print("Passed day boundaries, sparse scan, deletion, migration, pause, resume, overlap and plan validation")
    }
}
