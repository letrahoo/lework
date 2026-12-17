import Foundation
import Network

/// Destination is shown to the owner before authorizing. Never follow a web view navigation,
/// a server redirect, or another portal when transferring samples.
struct ArchiveDestination: Equatable, Codable {
    let host: String
    var origin: String { "https://" + host + ":8451" }

    init?(_ presentation: PortalBrowserPresentation) {
        guard presentation.portalId == "health-dashboard",
              let url = URLComponents(string: presentation.url),
              url.scheme == "https", url.port == 8451,
              url.user == nil, url.password == nil, let host = url.host?.lowercased(),
              host.range(of: #"^[a-z0-9-]+\.[a-z0-9-]+\.ts\.net$"#, options: .regularExpression) != nil
        else { return nil }
        self.host = host
    }
}

private final class NoRedirect: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

@MainActor
final class HealthUpload {
    let destination: ArchiveDestination
    private let session: URLSession
    private var ticket: String?
    private var renew = Date.distantPast
    private struct Ticket: Decodable { let ticket: String }

    init(_ destination: ArchiveDestination, portal: PortalBrowserPresentation?) throws {
        self.destination = destination
        let config = URLSessionConfiguration.ephemeral
        config.httpShouldSetCookies = false
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        config.urlCache = nil
        config.timeoutIntervalForResource = 25
        if let portal, portal.useTailnetProxy {
            guard ArchiveDestination(portal) == destination, #available(iOS 17, *),
                  let raw = portal.proxyPort, let value = UInt16(exactly: raw),
                  let port = NWEndpoint.Port(rawValue: value),
                  let user = portal.proxyUsername, let password = portal.proxyPassword
            else { throw ArchiveIssue.network }
            let proxy = ProxyConfiguration(httpCONNECTProxy: .hostPort(host: .ipv4(.loopback), port: port))
            proxy.applyCredential(username: user, password: password)
            config.proxyConfigurations = [proxy]
        }
        session = URLSession(configuration: config, delegate: NoRedirect(), delegateQueue: nil)
    }

    func stop() { session.invalidateAndCancel() }

    private func post(_ path: String, body: Data? = nil) async throws -> Data {
        try Task.checkCancellation()
        guard let url = URL(string: destination.origin + path) else { throw ArchiveIssue.changed }
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.setValue("2", forHTTPHeaderField: "X-Lework-Health")
        if let body {
            guard let ticket, !ticket.isEmpty else { throw ArchiveIssue.unconfirmed }
            request.setValue("Bearer " + ticket, forHTTPHeaderField: "Authorization")
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = body
        }
        let (response, meta) = try await session.data(for: request)
        guard (meta as? HTTPURLResponse)?.statusCode == 200, response.count <= 2048 else {
            throw ArchiveIssue.unconfirmed
        }
        return response
    }

    func sendMissing(_ page: ArchivePage, day: Int?) async throws -> Int {
        guard page.count > 0 else { return 0 }
        guard page.count <= 400, day == nil || page.samples.allSatisfy({
            HealthDays.day($0.start, sleep: page.kind == "SleepAnalysis") == day
        }) else { throw ArchiveIssue.changed }
        if Date() >= renew {
            let reply = try await post("/api/v1/healthkit/session")
            ticket = try JSONDecoder().decode(Ticket.self, from: reply).ticket
            renew = Date().addingTimeInterval(720)
        }
        let query = ArchiveSelection(kind: page.kind, day: day.map(HealthDays.label) ?? "changes",
                                     samples: page.samples.map(\.id), deleted: page.deleted)
        let answer = try await post("/api/v1/healthkit/missing", body: JSONEncoder().encode(query))
        let plan = try JSONDecoder().decode(ArchivePlan.self, from: answer)
        let needed = try plan.needed(page, for: query.day)
        guard needed.count > 0 else { return 0 }
        let data = try await post("/api/v1/ingest/apple-health", body: needed.encoded())
        guard try JSONDecoder().decode(ArchiveAck.self, from: data).confirms(needed) else {
            throw ArchiveIssue.unconfirmed
        }
        return needed.count
    }
}
