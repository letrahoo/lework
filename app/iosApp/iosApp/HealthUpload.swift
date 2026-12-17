import Foundation
import Network

/// Destination is derived from the plugin-declared `PortalItem.healthArchive` contract and pinned
/// to the portal's HTTPS Tailnet origin. Shown to the owner before authorizing. Never follow a
/// web view navigation, a server redirect, or another portal when transferring samples.
struct ArchiveDestination: Equatable, Codable {
    let host: String
    let port: Int?
    let sessionPath: String
    let missingPath: String
    let ingestPath: String

    private static let tailnetHostPattern = #"^[a-z0-9-]+\.[a-z0-9-]+\.ts\.net$"#
    private static let relativePathPattern = #"^(?:/[A-Za-z0-9_-]+)+$"#

    var isLegacyHostOnly: Bool {
        port == nil || sessionPath.isEmpty || missingPath.isEmpty || ingestPath.isEmpty
    }

    var origin: String? {
        guard let port, !isLegacyHostOnly else { return nil }
        return port == 443 ? "https://" + host : "https://" + host + ":" + String(port)
    }

    static func isValidRelativePath(_ value: String) -> Bool {
        !value.isEmpty && value.count <= 256 &&
            value.range(of: relativePathPattern, options: .regularExpression) != nil
    }

    init?(host: String, port: Int, sessionPath: String, missingPath: String, ingestPath: String) {
        let cleanHost = host.lowercased()
        guard (1...65535).contains(port),
              cleanHost.range(of: Self.tailnetHostPattern, options: .regularExpression) != nil,
              Self.isValidRelativePath(sessionPath),
              Self.isValidRelativePath(missingPath),
              Self.isValidRelativePath(ingestPath)
        else { return nil }
        self.host = cleanHost
        self.port = port
        self.sessionPath = sessionPath
        self.missingPath = missingPath
        self.ingestPath = ingestPath
    }

    init?(_ presentation: PortalBrowserPresentation) {
        guard let spec = presentation.healthArchive,
              !spec.groups.isEmpty,
              let url = URLComponents(string: presentation.url),
              url.scheme?.lowercased() == "https",
              url.user == nil, url.password == nil,
              let rawHost = url.host?.lowercased()
        else { return nil }
        let resolvedPort = url.port ?? 443
        self.init(
            host: rawHost,
            port: resolvedPort,
            sessionPath: spec.sessionPath,
            missingPath: spec.missingPath,
            ingestPath: spec.ingestPath
        )
    }

    private enum CodingKeys: String, CodingKey {
        case host, port, sessionPath, missingPath, ingestPath
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        let rawHost = try c.decode(String.self, forKey: .host).lowercased()
        guard !rawHost.isEmpty else {
            throw DecodingError.dataCorruptedError(forKey: .host, in: c, debugDescription: "empty host")
        }
        let decodedPort = try c.decodeIfPresent(Int.self, forKey: .port)
        let decodedSession = try c.decodeIfPresent(String.self, forKey: .sessionPath) ?? ""
        let decodedMissing = try c.decodeIfPresent(String.self, forKey: .missingPath) ?? ""
        let decodedIngest = try c.decodeIfPresent(String.self, forKey: .ingestPath) ?? ""
        if let decodedPort,
           (1...65535).contains(decodedPort),
           Self.isValidRelativePath(decodedSession),
           Self.isValidRelativePath(decodedMissing),
           Self.isValidRelativePath(decodedIngest) {
            self.host = rawHost
            self.port = decodedPort
            self.sessionPath = decodedSession
            self.missingPath = decodedMissing
            self.ingestPath = decodedIngest
        } else {
            // Legacy state stored only `host` with no port/paths; require explicit user
            // re-confirmation against the plugin-declared contract without guessing a port.
            self.host = rawHost
            self.port = nil
            self.sessionPath = ""
            self.missingPath = ""
            self.ingestPath = ""
        }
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
    private let origin: String
    private let session: URLSession
    private var ticket: String?
    private var renew = Date.distantPast
    private struct Ticket: Decodable { let ticket: String }

    init(_ destination: ArchiveDestination, portal: PortalBrowserPresentation?) throws {
        guard !destination.isLegacyHostOnly,
              let origin = destination.origin,
              destination.host.range(of: #"^[a-z0-9-]+\.[a-z0-9-]+\.ts\.net$"#, options: .regularExpression) != nil else {
            throw ArchiveIssue.changed
        }
        self.destination = destination
        self.origin = origin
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
        guard ArchiveDestination.isValidRelativePath(path),
              let url = URL(string: origin + path) else { throw ArchiveIssue.changed }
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

    func sendMissing(_ page: ArchivePage, day: Int?, calendar: HealthDayCalendar) async throws -> Int {
        guard page.count > 0 else { return 0 }
        guard page.count <= 400, day == nil || page.samples.allSatisfy({
            calendar.day($0.start, kind: page.kind) == day
        }) else { throw ArchiveIssue.changed }
        if Date() >= renew {
            let reply = try await post(destination.sessionPath)
            ticket = try JSONDecoder().decode(Ticket.self, from: reply).ticket
            renew = Date().addingTimeInterval(720)
        }
        let query = ArchiveSelection(kind: page.kind, day: day.map(calendar.label) ?? "changes",
                                     samples: page.samples.map(\.id), deleted: page.deleted)
        let answer = try await post(destination.missingPath, body: JSONEncoder().encode(query))
        let plan = try JSONDecoder().decode(ArchivePlan.self, from: answer)
        let needed = try plan.needed(page, for: query.day)
        guard needed.count > 0 else { return 0 }
        let data = try await post(destination.ingestPath, body: needed.encoded())
        guard try JSONDecoder().decode(ArchiveAck.self, from: data).confirms(needed) else {
            throw ArchiveIssue.unconfirmed
        }
        return needed.count
    }
}
