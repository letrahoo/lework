import { execFileSync, spawn } from 'node:child_process'
import crypto from 'node:crypto'
import fs from 'node:fs'
import https from 'node:https'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import zlib from 'node:zlib'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { WebSocket } from 'ws'
import { ErrorCode, HUB_SELF_UPDATE_CAPABILITY, PROTOCOL_VERSION, type HubUpdateStatus } from '@lework/protocol'
import { loadOrCreateHubTls } from '../src/security/tls.ts'
import { HubServer } from '../src/server.ts'
import { IdleUpdateGate } from '../src/updates/idle-gate.ts'
import {
  HubUpdateManager,
  isTrustedGitHubUrl,
  parseGitHubRedirectTag,
  parseGitHubReleaseJson,
  parseSha256Sums,
  validateTarEntries,
} from '../src/updates/manager.ts'
import {
  atomicSymlink,
  detectRuntimeContext,
  EXIT_CODE_APPLY_UPDATE,
  readPersistedUpdateStatus,
  readUpdatePolicy,
  readUpdateTransaction,
  resolveRuntimeLayout,
  writeUpdateTransaction,
} from '../src/updates/runtime-paths.ts'
import { generateServiceDescriptor } from '../src/platform/index.ts'
import { resolveHubRuntimeVersion } from '../src/version.ts'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const repoRoot = path.resolve(__dirname, '../..')

function createFakeBundleArchive(opts: {
  outArchive: string
  version: string
  platform: string
  arch: string
  cliScriptBody?: string
}): { sha256: string; sizeBytes: number } {
  const stage = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-fake-bundle-'))
  try {
    const topName = `lework-hub-v${opts.version}-${opts.platform}-${opts.arch}`
    const root = path.join(stage, topName)
    fs.mkdirSync(path.join(root, 'hub', 'dist'), { recursive: true })
    fs.mkdirSync(path.join(root, 'hub', 'bin'), { recursive: true })
    fs.mkdirSync(path.join(root, 'bin'), { recursive: true })
    fs.writeFileSync(
      path.join(root, 'RELEASE_MANIFEST.json'),
      JSON.stringify({
        schemaVersion: 1,
        name: 'lework-hub',
        version: opts.version,
        tag: `v${opts.version}`,
        commit: 'abcdef1234567890abcdef1234567890abcdef12',
        platform: opts.platform,
        arch: opts.arch,
        entrypoint: 'hub/dist/cli.js',
        sourceCodeIncluded: false,
      }) + '\n',
    )
    const cliCode =
      opts.cliScriptBody ??
      `if (process.argv.includes('--version')) { console.log('v${opts.version}'); process.exit(0); }\n`
    fs.writeFileSync(path.join(root, 'hub', 'dist', 'cli.js'), cliCode, { mode: 0o755 })
    fs.writeFileSync(
      path.join(root, 'hub', 'bin', 'hub.js'),
      `#!/usr/bin/env node\nimport '../dist/cli.js'\n`,
      { mode: 0o755 },
    )
    execFileSync('tar', ['-czf', opts.outArchive, '-C', stage, topName])
    const buf = fs.readFileSync(opts.outArchive)
    const sha256 = crypto.createHash('sha256').update(buf).digest('hex')
    return { sha256, sizeBytes: buf.length }
  } finally {
    fs.rmSync(stage, { recursive: true, force: true })
  }
}

describe('Hub self-update helpers & security boundaries', () => {
  it('enforces trusted GitHub HTTPS hosts and parses release metadata + SHA256SUMS', () => {
    expect(isTrustedGitHubUrl('https://api.github.com/repos/letrahoo/lework/releases/latest')).toBe(true)
    expect(isTrustedGitHubUrl('https://github.com/letrahoo/lework/releases/download/v0.9.24/a.tar.gz')).toBe(true)
    expect(isTrustedGitHubUrl('https://objects.githubusercontent.com/abc')).toBe(true)
    expect(isTrustedGitHubUrl('https://release-assets.githubusercontent.com/abc')).toBe(true)
    expect(isTrustedGitHubUrl('http://github.com/letrahoo/lework')).toBe(false)
    expect(isTrustedGitHubUrl('https://evil.github.com.attacker.test/a.tar.gz')).toBe(false)
    expect(isTrustedGitHubUrl('https://user@github.com/letrahoo/lework')).toBe(false)

    const digest = 'a'.repeat(64)
    const sums = `# checksums\n${digest}  lework-hub-v0.9.24-darwin-arm64.tar.gz\n`
    expect(parseSha256Sums(sums, 'lework-hub-v0.9.24-darwin-arm64.tar.gz')).toBe(digest)
    expect(parseSha256Sums(sums, 'lework-hub-v0.9.24-linux-x64.tar.gz')).toBeUndefined()

    const releaseJson = JSON.stringify({
      tag_name: 'v0.9.24',
      name: 'Lework v0.9.24',
      html_url: 'https://github.com/letrahoo/lework/releases/tag/v0.9.24',
      body: '* Remote Hub upgrade',
      assets: [
        {
          name: 'lework-hub-v0.9.24-darwin-arm64.tar.gz',
          browser_download_url:
            'https://github.com/letrahoo/lework/releases/download/v0.9.24/lework-hub-v0.9.24-darwin-arm64.tar.gz',
          size: 10_000_000,
          digest: `sha256:${digest}`,
        },
        {
          name: 'SHA256SUMS.txt',
          browser_download_url:
            'https://github.com/letrahoo/lework/releases/download/v0.9.24/SHA256SUMS.txt',
        },
      ],
    })
    const parsed = parseGitHubReleaseJson(releaseJson, 'darwin', 'arm64')
    expect(parsed?.version).toBe('0.9.24')
    expect(parsed?.asset?.name).toBe('lework-hub-v0.9.24-darwin-arm64.tar.gz')
    expect(parsed?.asset?.sha256).toBe(digest)

    const redirectParsed = parseGitHubRedirectTag(
      'https://github.com/letrahoo/lework/releases/tag/v0.9.25',
      'linux',
      'x64',
    )
    expect(redirectParsed?.asset?.name).toBe('lework-hub-v0.9.25-linux-x64.tar.gz')
  })

  it('reads version directly from RELEASE_MANIFEST.json without invoking git', () => {
    const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-manifest-ver-'))
    try {
      fs.writeFileSync(
        path.join(tmp, 'RELEASE_MANIFEST.json'),
        JSON.stringify({ version: '0.9.24', tag: 'v0.9.24', commit: '1234567890abcdef' }),
      )
      let gitCalled = false
      const info = resolveHubRuntimeVersion({
        repoDir: tmp,
        env: {},
        gitRunner: () => {
          gitCalled = true
          return ''
        },
      })
      expect(gitCalled).toBe(false)
      expect(info.version).toBe('0.9.24')
      expect(info.channel).toBe('release')
      expect(info.gitSha).toBe('1234567')
      expect(info.fromManifest).toBe(true)
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true })
    }
  })

  it('rejects tar archives containing path traversal entries', async () => {
    const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-tar-sec-'))
    const buildRawTarGz = (entryName: string): Buffer => {
      const header = Buffer.alloc(512, 0)
      header.write(entryName, 0, Math.min(entryName.length, 100), 'utf8')
      header.write('0000644\0', 100, 8, 'ascii')
      header.write('0000000\0', 108, 8, 'ascii')
      header.write('0000000\0', 116, 8, 'ascii')
      header.write('00000000004\0', 124, 12, 'ascii') // 4 bytes payload ("boom")
      header.write('00000000000\0', 136, 12, 'ascii')
      header.fill(0x20, 148, 156) // checksum field spaces before computing
      header.write('0', 156, 1, 'ascii') // regular file
      header.write('ustar\0', 257, 6, 'ascii')
      header.write('00', 263, 2, 'ascii')
      let sum = 0
      for (let i = 0; i < 512; i++) sum += header[i]!
      header.write(sum.toString(8).padStart(6, '0') + '\0 ', 148, 8, 'ascii')
      const dataBlock = Buffer.alloc(512, 0)
      dataBlock.write('boom', 0, 4, 'utf8')
      const trailer = Buffer.alloc(1024, 0)
      return zlib.gzipSync(Buffer.concat([header, dataBlock, trailer]))
    }
    try {
      const traversalTar = path.join(tmp, 'traversal.tar.gz')
      fs.writeFileSync(traversalTar, buildRawTarGz('../outside.txt'))
      await expect(validateTarEntries(traversalTar)).rejects.toThrow(/非法路径/)

      const absTar = path.join(tmp, 'abs.tar.gz')
      fs.writeFileSync(absTar, buildRawTarGz('/etc/passwd'))
      await expect(validateTarEntries(absTar)).rejects.toThrow(/非法路径/)
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true })
    }
  })

  it('generates zero-source managed launchd and systemd service descriptors', () => {
    const runtimeDir = '/home/dev/.lework/runtime'
    const darwinDesc = generateServiceDescriptor({
      role: 'slave',
      repoRoot: '/ignored/source/repo',
      managedRuntimeDir: runtimeDir,
      nodeBin: '/usr/local/bin/node',
      platformOverride: 'darwin',
    })
    expect(darwinDesc.content).toContain(`${runtimeDir}/bin/lework-hub-launcher.mjs`)
    expect(darwinDesc.content).toContain(`<string>${runtimeDir}</string>`)
    expect(darwinDesc.content).not.toContain('/ignored/source/repo')

    const linuxDesc = generateServiceDescriptor({
      role: 'master',
      repoRoot: '/ignored/source/repo',
      managedRuntimeDir: runtimeDir,
      nodeBin: '/usr/bin/node',
      platformOverride: 'linux',
    })
    expect(linuxDesc.content).toContain(`WorkingDirectory=${runtimeDir}`)
    expect(linuxDesc.content).toContain(`LEWORK_RUNTIME_DIR=${runtimeDir}`)
    expect(linuxDesc.content).toContain(`${runtimeDir}/bin/lework-hub-launcher.mjs`)
    expect(linuxDesc.content).not.toContain('/ignored/source/repo')
  })
})

describe('HubUpdateManager state machine & HubServer RPC integration', () => {
  let tmpDir: string
  let runtimeDir: string
  let v1Dir: string

  beforeEach(() => {
    tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-upd-mgr-'))
    runtimeDir = path.join(tmpDir, 'runtime')
    v1Dir = path.join(runtimeDir, 'releases', 'v0.9.23')
    fs.mkdirSync(path.join(v1Dir, 'hub', 'dist'), { recursive: true })
    fs.writeFileSync(
      path.join(v1Dir, 'RELEASE_MANIFEST.json'),
      JSON.stringify({ version: '0.9.23', tag: 'v0.9.23', platform: process.platform, arch: process.arch }),
    )
    atomicSymlink(v1Dir, path.join(runtimeDir, 'current'))
  })

  afterEach(() => {
    fs.rmSync(tmpDir, { recursive: true, force: true })
  })

  it('detects source, dev_preview, unsupervised, and managed supervised runtime modes accurately', () => {
    const sourceCtx = detectRuntimeContext({
      runtimeDir: path.join(tmpDir, 'empty-runtime'),
      bundleRoot: path.join(tmpDir, 'dev-repo'),
      env: {},
    })
    expect(sourceCtx.runtimeMode).toBe('source')
    expect(sourceCtx.supported).toBe(false)

    const devCtx = detectRuntimeContext({
      bundleRoot: v1Dir,
      env: { LEWORK_ENV: 'dev' },
    })
    expect(devCtx.runtimeMode).toBe('dev_preview')
    expect(devCtx.supported).toBe(false)

    const unsupervisedCtx = detectRuntimeContext({
      runtimeDir,
      bundleRoot: v1Dir,
      env: {},
    })
    expect(unsupervisedCtx.runtimeMode).toBe('managed')
    expect(unsupervisedCtx.supported).toBe(false)

    const managedCtx = detectRuntimeContext({
      runtimeDir,
      bundleRoot: v1Dir,
      env: { LEWORK_HUB_SUPERVISED: '1', LEWORK_RUNTIME_DIR: runtimeDir },
    })
    expect(managedCtx.runtimeMode).toBe('managed')
    expect(managedCtx.supported).toBe(true)
  })

  it('downloads, verifies SHA-256, waits for idle drain when busy, then commits transaction & triggers restart', async () => {
    const archivePath = path.join(tmpDir, 'lework-hub-v0.9.24.tar.gz')
    const { sha256, sizeBytes } = createFakeBundleArchive({
      outArchive: archivePath,
      version: '0.9.24',
      platform: process.platform,
      arch: process.arch,
    })

    let busyTasks = 2
    let restartCount = 0
    const observedPhases: string[] = []
    let nowMs = 100_000
    const idleGate = new IdleUpdateGate(() => nowMs, 50)
    const managedCtx = detectRuntimeContext({
      runtimeDir,
      bundleRoot: v1Dir,
      env: { LEWORK_HUB_SUPERVISED: '1', LEWORK_RUNTIME_DIR: runtimeDir },
    })

    const manager = new HubUpdateManager({
      currentVersion: '0.9.23',
      platform: process.platform,
      arch: process.arch,
      runtimeContext: managedCtx,
      idleGate,
      getPort: () => 64450,
      getBusyTaskCount: () => busyTasks,
      onStatusChanged: st => observedPhases.push(st.phase),
      onTriggerRestart: () => {
        restartCount++
      },
      fetchLatestRelease: async () => ({
        version: '0.9.24',
        tagName: 'v0.9.24',
        title: 'Lework v0.9.24',
        htmlUrl: 'https://github.com/letrahoo/lework/releases/tag/v0.9.24',
        releaseNotes: '* New Hub upgrade',
        asset: {
          name: `lework-hub-v0.9.24-${process.platform}-${process.arch}.tar.gz`,
          downloadUrl: 'https://github.com/letrahoo/lework/releases/download/v0.9.24/fake.tar.gz',
          sizeBytes,
          sha256,
        },
      }),
      downloadAsset: async (_url, destFile, onProgress) => {
        fs.copyFileSync(archivePath, destFile)
        onProgress(sizeBytes, sizeBytes)
        return { sha256, bytesWritten: sizeBytes }
      },
      idleQuietMs: 50,
      idlePollMs: 25,
    })

    // 1. Check finds new release
    const checked = await manager.checkForUpdates({ force: true })
    expect(checked.hasUpdate).toBe(true)
    expect(checked.phase).toBe('available')
    expect(checked.latestVersion).toBe('0.9.24')

    // 2. Immediate apply while busy without force is blocked cleanly
    await expect(manager.applyUpdate({ mode: 'now' })).rejects.toThrow(/正在运行或排队/)

    // 3. Configure autoUpdateOnIdle persists to policy.json
    const configured = manager.configure({ autoUpdateOnIdle: true })
    expect(configured.autoUpdateOnIdle).toBe(true)
    expect(readUpdatePolicy(managedCtx.layout.policyFile).autoUpdateOnIdle).toBe(true)

    // 4. Apply on_idle downloads & stages immediately, then waits in waiting_idle while busy
    await manager.applyUpdate({ mode: 'on_idle' })
    await waitUntil(() => manager.getStatus().phase === 'waiting_idle', 4_000)
    expect(restartCount).toBe(0)
    expect(manager.getStatus().busyTaskCount).toBe(2)

    // 5. Once tasks finish and quiet window passes, commits transaction.json & triggers restart!
    busyTasks = 0
    nowMs += 1_000
    await waitUntil(() => manager.getStatus().phase === 'restarting', 4_000)
    expect(restartCount).toBe(1)
    expect(idleGate.fenceActive).toBe(true)
    expect(observedPhases).toContain('downloading')
    expect(observedPhases).toContain('verifying')
    expect(observedPhases).toContain('staging')
    expect(observedPhases).toContain('waiting_idle')
    expect(observedPhases).toContain('restarting')

    const tx = readUpdateTransaction(managedCtx.layout.transactionFile)
    expect(tx?.fromVersion).toBe('0.9.23')
    expect(tx?.toVersion).toBe('0.9.24')
    expect(fs.existsSync(tx!.toTarget)).toBe(true)

    // Cancel must fail once restart fence is active
    expect(() => manager.cancelUpdate()).toThrow(/无法取消/)
    manager.stop()
  })

  it('rejects tampered archives whose SHA-256 does not match', async () => {
    const archivePath = path.join(tmpDir, 'lework-hub-v0.9.24.tar.gz')
    const { sizeBytes } = createFakeBundleArchive({
      outArchive: archivePath,
      version: '0.9.24',
      platform: process.platform,
      arch: process.arch,
    })
    const managedCtx = detectRuntimeContext({
      runtimeDir,
      bundleRoot: v1Dir,
      env: { LEWORK_HUB_SUPERVISED: '1', LEWORK_RUNTIME_DIR: runtimeDir },
    })
    const manager = new HubUpdateManager({
      currentVersion: '0.9.23',
      platform: process.platform,
      arch: process.arch,
      runtimeContext: managedCtx,
      fetchLatestRelease: async () => ({
        version: '0.9.24',
        tagName: 'v0.9.24',
        title: 'Lework v0.9.24',
        htmlUrl: 'https://github.com/letrahoo/lework/releases/tag/v0.9.24',
        asset: {
          name: `lework-hub-v0.9.24-${process.platform}-${process.arch}.tar.gz`,
          downloadUrl: 'https://github.com/letrahoo/lework/releases/download/v0.9.24/fake.tar.gz',
          sizeBytes,
          sha256: 'f'.repeat(64),
        },
      }),
      downloadAsset: async (_url, destFile) => {
        fs.copyFileSync(archivePath, destFile)
        return { sha256: '0'.repeat(64), bytesWritten: sizeBytes }
      },
    })
    await manager.applyUpdate({ mode: 'now' })
    await waitUntil(() => manager.getStatus().phase === 'failed', 3_000)
    expect(manager.getStatus().error).toContain('SHA-256')
    manager.stop()
  })

  it('advertises hub.self-update.v1 and handles RPC + live hub.update.changed broadcasts over WebSocket', async () => {
    const managedCtx = detectRuntimeContext({
      runtimeDir,
      bundleRoot: v1Dir,
      env: { LEWORK_HUB_SUPERVISED: '1', LEWORK_RUNTIME_DIR: runtimeDir },
    })
    const tls = loadOrCreateHubTls({ dir: path.join(tmpDir, 'tls'), commonName: 'lework-test-upd' })
    const notifications: HubUpdateStatus[] = []
    let server!: HubServer
    const customMgr = new HubUpdateManager({
      currentVersion: '0.9.23',
      platform: process.platform,
      arch: process.arch,
      runtimeContext: managedCtx,
      onStatusChanged: st => {
        notifications.push(st)
      },
      fetchLatestRelease: async () => ({
        version: '0.9.24',
        tagName: 'v0.9.24',
        title: 'Lework v0.9.24',
        htmlUrl: 'https://github.com/letrahoo/lework/releases/tag/v0.9.24',
        asset: {
          name: `lework-hub-v0.9.24-${process.platform}-${process.arch}.tar.gz`,
          downloadUrl: 'https://github.com/letrahoo/lework/releases/download/v0.9.24/fake.tar.gz',
          sizeBytes: 1234,
          sha256: 'b'.repeat(64),
        },
      }),
    })
    server = new HubServer({
      config: {
        hubId: 'hub-upd-test',
        name: 'Test Update Hub',
        role: 'standalone',
        host: '127.0.0.1',
        port: 0,
        token: 'test-update-token-12345',
        workspaceRoots: [tmpDir],
        cpaEndpoint: 'http://127.0.0.1:1',
        tsnetEnabled: false,
      },
      adapters: [],
      tls,
      configFilePath: null,
      automationDataDir: path.join(tmpDir, 'automations'),
      updateManager: customMgr,
    })

    const { port } = await server.start()
    try {
      // /healthz returns 200 with ok & version when ready
      const health = await new Promise<{ status?: number; body: Record<string, unknown> }>((resolve, reject) => {
        https
          .get({ host: '127.0.0.1', port, path: '/healthz', rejectUnauthorized: false }, res => {
            let buf = ''
            res.on('data', c => (buf += String(c)))
            res.on('end', () => resolve({ status: res.statusCode, body: JSON.parse(buf) as Record<string, unknown> }))
          })
          .on('error', reject)
      })
      expect(health.status).toBe(200)
      expect(health.body.ok).toBe(true)

      const ws = new WebSocket(`wss://127.0.0.1:${port}/v1/ws`, { rejectUnauthorized: false })
      await new Promise<void>((resolve, reject) => {
        ws.once('open', () => resolve())
        ws.once('error', reject)
      })
      const callRpc = (id: number, method: string, params?: unknown) =>
        new Promise<Record<string, unknown>>((resolve, reject) => {
          const onMsg = (raw: WebSocket.RawData) => {
            const parsed = JSON.parse(String(raw)) as Record<string, unknown>
            if (parsed.id === id) {
              ws.off('message', onMsg)
              resolve(parsed)
            }
          }
          ws.on('message', onMsg)
          ws.send(JSON.stringify({ jsonrpc: '2.0', id, method, params }), err => {
            if (err) reject(err)
          })
        })

      const hello = await callRpc(1, 'hub.hello', {
        protocolVersion: PROTOCOL_VERSION,
        token: 'test-update-token-12345',
        client: { name: 'test', version: '0.9.23', platform: 'desktop' },
      })
      const helloResult = hello.result as { capabilities: string[] }
      expect(helloResult.capabilities).toContain(HUB_SELF_UPDATE_CAPABILITY)

      const statusRes = await callRpc(2, 'hub.update.status', {})
      const st0 = statusRes.result as HubUpdateStatus
      expect(st0.supported).toBe(true)
      expect(st0.runtimeMode).toBe('managed')

      const checkRes = await callRpc(3, 'hub.update.check', { force: true })
      const st1 = checkRes.result as HubUpdateStatus
      expect(st1.hasUpdate).toBe(true)
      expect(st1.latestVersion).toBe('0.9.24')

      // Invalid extra param must be rejected by strict schema
      const badApply = await callRpc(4, 'hub.update.apply', { mode: 'now', url: 'https://evil.test' })
      expect((badApply.error as { code: number }).code).toBe(ErrorCode.InvalidParams)

      ws.close()
    } finally {
      await server.stop()
    }
  })
})

describe('Managed Hub supervisor (lework-hub-launcher.mjs) atomic switch & automatic rollback', () => {
  it('switches atomically to healthy v2 on exit 75, then auto-rolls back crashing v3 to v2', async () => {
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-supervisor-e2e-'))
    const runtimeDir = path.join(tmpDir, 'runtime')
    const layout = resolveRuntimeLayout(runtimeDir)
    const tls = loadOrCreateHubTls({ dir: path.join(tmpDir, 'tls'), commonName: 'lework-supervisor-test' })

    // Reserve an ephemeral free port by binding and closing a temp server
    const port = await new Promise<number>((resolve, reject) => {
      const srv = https.createServer({ key: tls.key, cert: tls.cert })
      srv.listen(0, '127.0.0.1', () => {
        const addr = srv.address()
        const p = typeof addr === 'object' && addr ? addr.port : 0
        srv.close(() => resolve(p))
      })
      srv.on('error', reject)
    })

    const keyPath = path.join(tmpDir, 'key.pem')
    const certPath = path.join(tmpDir, 'cert.pem')
    fs.writeFileSync(keyPath, tls.key)
    fs.writeFileSync(certPath, tls.cert)

    const makeMockHubRelease = (version: string, mode: 'healthy' | 'crash') => {
      const relDir = path.join(layout.releasesDir, `v${version}`)
      fs.mkdirSync(path.join(relDir, 'hub', 'dist'), { recursive: true })
      fs.writeFileSync(path.join(relDir, 'RELEASE_MANIFEST.json'), JSON.stringify({ version, tag: `v${version}` }))
      const script =
        mode === 'crash'
          ? `console.error('simulated v${version} boot crash'); process.exit(2);\n`
          : `
import fs from 'node:fs'
import https from 'node:https'
const port = Number(process.env.TEST_PORT)
const server = https.createServer(
  { key: fs.readFileSync(${JSON.stringify(keyPath)}), cert: fs.readFileSync(${JSON.stringify(certPath)}) },
  (req, res) => {
    if (req.url === '/healthz') {
      res.writeHead(200, { 'content-type': 'application/json' })
      res.end(JSON.stringify({ ok: true, version: ${JSON.stringify(version)}, hub: { version: ${JSON.stringify(version)} } }))
      return
    }
    if (req.url === '/trigger-upgrade') {
      res.writeHead(200)
      res.end('ok')
      server.close(() => process.exit(${EXIT_CODE_APPLY_UPDATE}))
      return
    }
    res.writeHead(404)
    res.end()
  },
)
server.listen(port, '127.0.0.1')
process.on('SIGTERM', () => server.close(() => process.exit(0)))
`
      fs.writeFileSync(path.join(relDir, 'hub', 'dist', 'cli.js'), script)
      return relDir
    }

    const v1 = makeMockHubRelease('0.9.23', 'healthy')
    const v2 = makeMockHubRelease('0.9.24', 'healthy')
    const v3Bad = makeMockHubRelease('0.9.25', 'crash')

    atomicSymlink(v1, layout.currentLink)
    fs.mkdirSync(layout.binDir, { recursive: true })
    fs.copyFileSync(path.join(repoRoot, 'hub', 'bin', 'lework-hub-launcher.mjs'), layout.launcherScript)

    const supervisor = spawn(process.execPath, [layout.launcherScript, 'serve', '--port', String(port)], {
      env: {
        ...process.env,
        LEWORK_HOME: tmpDir,
        LEWORK_RUNTIME_DIR: runtimeDir,
        LEWORK_SKIP_CLI_LINK: '1',
        LEWORK_HUB_HEALTH_TIMEOUT_MS: '5000',
        LEWORK_HUB_HEALTH_POLL_MS: '80',
        TEST_PORT: String(port),
      },
      stdio: 'ignore',
    })

    const getHealth = () =>
      new Promise<{ status: number; version?: string }>(resolve => {
        const req = https.get({ host: '127.0.0.1', port, path: '/healthz', rejectUnauthorized: false, agent: false }, res => {
          let buf = ''
          res.on('data', c => (buf += String(c)))
          res.on('end', () => {
            try {
              const p = JSON.parse(buf) as { version?: string }
              resolve({ status: res.statusCode ?? 0, version: p.version })
            } catch {
              resolve({ status: res.statusCode ?? 0 })
            }
          })
        })
        req.on('error', () => resolve({ status: 0 }))
      })

    const triggerUpgrade = () =>
      new Promise<void>((resolve, reject) => {
        const req = https.get(
          { host: '127.0.0.1', port, path: '/trigger-upgrade', rejectUnauthorized: false, agent: false },
          res => {
            res.resume()
            res.on('end', () => resolve())
          },
        )
        req.on('error', reject)
      })

    try {
      // 1. Wait for v0.9.23 to boot healthy
      await waitUntil(async () => (await getHealth()).version === '0.9.23', 5_000)

      // 2. Write transaction for v0.9.23 -> v0.9.24 and trigger exit 75
      writeUpdateTransaction(layout.transactionFile, {
        id: 'tx-1',
        fromTarget: v1,
        toTarget: v2,
        fromVersion: '0.9.23',
        toVersion: '0.9.24',
        port,
        startedAt: Date.now(),
      })
      await triggerUpgrade()

      // Verify supervisor flipped current -> v2, verified healthz, cleared tx, wrote up_to_date!
      await waitUntil(async () => (await getHealth()).version === '0.9.24', 6_000)
      await waitUntil(() => !fs.existsSync(layout.transactionFile), 3_000)
      expect(fs.realpathSync(layout.currentLink)).toBe(fs.realpathSync(v2))
      expect(fs.realpathSync(layout.previousLink)).toBe(fs.realpathSync(v1))
      const stAfterGood = readPersistedUpdateStatus(layout.statusFile)
      expect(stAfterGood?.phase).toBe('up_to_date')
      expect(stAfterGood?.previousVersion).toBe('0.9.23')

      // 3. Write transaction for v0.9.24 -> crashing v0.9.25 and trigger exit 75
      writeUpdateTransaction(layout.transactionFile, {
        id: 'tx-2',
        fromTarget: v2,
        toTarget: v3Bad,
        fromVersion: '0.9.24',
        toVersion: '0.9.25',
        port,
        startedAt: Date.now(),
      })
      await triggerUpgrade()

      // Verify supervisor automatically rolled back to v0.9.24 and recorded phase='rolled_back'!
      await waitUntil(
        () => readPersistedUpdateStatus(layout.statusFile)?.phase === 'rolled_back',
        6_000,
      )
      await waitUntil(async () => (await getHealth()).version === '0.9.24', 6_000)
      expect(fs.realpathSync(layout.currentLink)).toBe(fs.realpathSync(v2))
      expect(fs.existsSync(layout.transactionFile)).toBe(false)
    } finally {
      supervisor.kill('SIGTERM')
      await new Promise<void>(resolve => {
        supervisor.once('exit', () => resolve())
        setTimeout(() => {
          supervisor.kill('SIGKILL')
          resolve()
        }, 3_000)
      })
      fs.rmSync(tmpDir, { recursive: true, force: true })
    }
  })
})

async function waitUntil(pred: () => boolean | Promise<boolean>, timeoutMs: number): Promise<void> {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    if (await pred()) return
    await new Promise(r => setTimeout(r, 40))
  }
  throw new Error(`Timed out after ${timeoutMs}ms waiting for condition`)
}
