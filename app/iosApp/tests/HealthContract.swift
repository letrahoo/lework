// Compile this file with HealthArchive.swift using the macOS SDK. No access to a health store.
import Foundation
import HealthKit

@main
struct HealthContract {
    static func main() throws {
        let metrics = HealthMetric.catalog
        precondition(Set(metrics.map(\.key)).count == metrics.count && metrics.count > 60)
        for metric in metrics {
            if let type = metric.type as? HKQuantityType {
                precondition(type.is(compatibleWith: metric.quantityUnit), metric.key)
            }
            let time = Date(timeIntervalSince1970: 1782976512.345)
            var sample = ArchiveSample(id: UUID(), start: time, end: time.addingTimeInterval(1800),
                                       unit: metric.symbol, source: "test.example", version: "1",
                                       product: "example", zone: "Asia/Shanghai", manual: false)
            sample.value = 1
            if metric.key == "Workout" { sample.activity = 20 }
            let page = ArchivePage(kind: metric.key, samples: [sample], deleted: [UUID()])
            let ok = ArchiveAck(ok: true, schema: page.schema, kind: page.kind, accepted: 2)
            precondition(ok.confirms(page))
            precondition(!ArchiveAck(ok: true, schema: page.schema, kind: page.kind, accepted: 1).confirms(page))
            precondition(!ArchiveAck(ok: false, schema: page.schema, kind: page.kind, accepted: 2).confirms(page))
            precondition(!ArchiveAck(ok: true, schema: page.schema, kind: "other", accepted: 2).confirms(page))
            let data = try page.encoded()
            let object = try JSONSerialization.jsonObject(with: data) as! [String: Any]
            precondition(object["schema"] as? String == "lework_healthkit_v2")
            if CommandLine.arguments.contains("--fixtures") {
                print(String(decoding: data, as: UTF8.self))
            }
        }
        if !CommandLine.arguments.contains("--fixtures") { print("Checked \(metrics.count) HealthKit types") }
    }
}
