// Compile with HealthArchive.swift, HealthDays.swift, and HealthUpload.swift using the macOS SDK.
import Foundation

struct PortalBrowserPresentation: Identifiable, Equatable {
    let id = UUID()
    let portalId: String
    let title: String
    let url: String
    let useTailnetProxy: Bool
    let embeddedOnly: Bool
    let proxyPort: Int?
    let proxyUsername: String?
    let proxyPassword: String?
    let healthArchive: HealthArchiveConfig?
}

@main
struct HealthDestinationContract {
    static func main() throws {
        let cfg = HealthArchiveConfig(
            sessionPath: "/v2/session",
            missingPath: "/v2/missing",
            ingestPath: "/v2/ingest",
            groups: [HealthArchiveGroupConfig(id: "g", label: "G", metrics: ["StepCount"], defaultEnabled: true)],
            utcOffsetMinutes: -300,
            timeZoneLabel: "EST",
            dayStartOffsetMinutesByKind: nil,
            dayBoundaryNote: nil,
            actionTitle: nil,
            purpose: nil
        )
        func makePortal(_ url: String, id: String = "any-custom-portal", archive: HealthArchiveConfig? = cfg) -> PortalBrowserPresentation {
            PortalBrowserPresentation(
                portalId: id, title: "T", url: url, useTailnetProxy: true, embeddedOnly: false,
                proxyPort: nil, proxyUsername: nil, proxyPassword: nil, healthArchive: archive
            )
        }

        // Accepts arbitrary portal ID and arbitrary port on a Tailnet MagicDNS HTTPS origin.
        let custom = ArchiveDestination(makePortal("https://alice-box.tail9abc.ts.net:9443/dash"))
        precondition(custom != nil)
        precondition(custom?.origin == "https://alice-box.tail9abc.ts.net:9443")
        precondition(custom?.isLegacyHostOnly == false)
        precondition(custom?.sessionPath == "/v2/session")

        // Default HTTPS port 443 omits explicit :443 in origin.
        let port443 = ArchiveDestination(makePortal("https://alice-box.tail9abc.ts.net/dash"))
        precondition(port443?.origin == "https://alice-box.tail9abc.ts.net")

        // Rejects missing healthArchive even if portalId is called "health-dashboard" on :8451.
        precondition(ArchiveDestination(makePortal("https://box.tail1.ts.net:8451/", id: "health-dashboard", archive: nil)) == nil)

        // Rejects non-HTTPS, userinfo, non-tailnet hosts, and bad paths.
        precondition(ArchiveDestination(makePortal("http://box.tail1.ts.net:9443/")) == nil)
        precondition(ArchiveDestination(makePortal("https://user@box.tail1.ts.net:9443/")) == nil)
        precondition(ArchiveDestination(makePortal("https://public.example.com:9443/")) == nil)
        precondition(ArchiveDestination(makePortal("https://127.0.0.1:9443/")) == nil)
        let badCfg = HealthArchiveConfig(
            sessionPath: "/v2/../evil", missingPath: "/m", ingestPath: "/i",
            groups: cfg.groups, utcOffsetMinutes: nil, timeZoneLabel: nil,
            dayStartOffsetMinutesByKind: nil, dayBoundaryNote: nil, actionTitle: nil, purpose: nil
        )
        precondition(ArchiveDestination(makePortal("https://box.tail1.ts.net:9443/", archive: badCfg)) == nil)

        // Legacy host-only JSON decodes as legacy without guessing any port.
        let legacy = try JSONDecoder().decode(ArchiveDestination.self, from: Data(#"{"host":"box.tail1.ts.net"}"#.utf8))
        precondition(legacy.host == "box.tail1.ts.net")
        precondition(legacy.port == nil)
        precondition(legacy.origin == nil)
        precondition(legacy.isLegacyHostOnly == true)

        // New JSON round-trips port and relative paths.
        let encoded = try JSONEncoder().encode(custom!)
        let decoded = try JSONDecoder().decode(ArchiveDestination.self, from: encoded)
        precondition(decoded == custom && decoded.origin == "https://alice-box.tail9abc.ts.net:9443")

        print("Passed generic ArchiveDestination validation and legacy host-only migration contract")
    }
}
