#!/usr/bin/env node
/**
 * Builds self-contained, zero-source-code Lework Hub runtime bundles:
 *   `lework-hub-v<version>-<platform>-<arch>.tar.gz`
 *
 * Each archive runs with plain Node.js >= 22 (NO git, NO pnpm, NO tsx, NO TypeScript source):
 *   - Compiled ESM JS (`hub/dist/**`, `protocol-schema/dist/**`)
 *   - Pruned production `hub/node_modules/**` (dereferenced, zero devDependencies)
 *   - Platform-specific embedded Go `bin/lework-tsnet` binary
 *   - Zero-dependency supervisor `bin/lework-hub-launcher.mjs`
 *   - `RELEASE_MANIFEST.json` (version, tag, commit, platform, arch, builtAt)
 *
 * Usage:
 *   node scripts/package-hub-bundle.mjs --current [--out-dir dist-hub] [--version 0.9.24]
 *   node scripts/package-hub-bundle.mjs --targets darwin-arm64,darwin-x64,linux-x64,linux-arm64 --out-dir dist-hub
 */
import { execFileSync, spawnSync } from 'node:child_process'
import crypto from 'node:crypto'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const repoRoot = path.resolve(__dirname, '..')

const SUPPORTED_TARGETS = new Map([
  ['darwin-arm64', { platform: 'darwin', arch: 'arm64', goos: 'darwin', goarch: 'arm64' }],
  ['darwin-x64', { platform: 'darwin', arch: 'x64', goos: 'darwin', goarch: 'amd64' }],
  ['linux-x64', { platform: 'linux', arch: 'x64', goos: 'linux', goarch: 'amd64' }],
  ['linux-arm64', { platform: 'linux', arch: 'arm64', goos: 'linux', goarch: 'arm64' }],
])

function parseArgs(argv) {
  const opts = {
    targets: [],
    outDir: path.join(repoRoot, 'dist-hub'),
    version: '',
    commit: '',
    skipTsnet: false,
    tsnetBin: '',
    skipBuild: false,
    json: false,
  }
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i]
    if (a === '--current') {
      opts.targets.push(`${process.platform}-${process.arch}`)
    } else if (a === '--targets' && argv[i + 1]) {
      opts.targets.push(
        ...argv[++i]
          .split(',')
          .map(s => s.trim())
          .filter(Boolean),
      )
    } else if (a === '--out-dir' && argv[i + 1]) {
      opts.outDir = path.resolve(argv[++i])
    } else if (a === '--version' && argv[i + 1]) {
      opts.version = argv[++i].trim().replace(/^v/i, '')
    } else if (a === '--commit' && argv[i + 1]) {
      opts.commit = argv[++i].trim()
    } else if (a === '--tsnet-bin' && argv[i + 1]) {
      opts.tsnetBin = path.resolve(argv[++i])
    } else if (a === '--skip-tsnet') {
      opts.skipTsnet = true
    } else if (a === '--skip-build') {
      opts.skipBuild = true
    } else if (a === '--json') {
      opts.json = true
    } else if (a === '-h' || a === '--help') {
      console.log(
        'Usage: node scripts/package-hub-bundle.mjs [--current | --targets darwin-arm64,darwin-x64,linux-x64,linux-arm64] [--out-dir dist-hub] [--version X.Y.Z] [--skip-tsnet]',
      )
      process.exit(0)
    } else {
      throw new Error(`Unknown option: ${a}`)
    }
  }
  if (opts.targets.length === 0) {
    opts.targets.push(`${process.platform}-${process.arch}`)
  }
  opts.targets = [...new Set(opts.targets)]
  return opts
}

function findExecutable(name, extra = []) {
  const dirs = [
    ...extra,
    ...(process.env.PATH ?? '').split(path.delimiter),
    path.join(os.homedir(), '.local', 'bin'),
    path.join(os.homedir(), 'Library', 'pnpm', 'bin'),
    path.join(os.homedir(), 'Library', 'pnpm'),
    '/opt/homebrew/bin',
    '/usr/local/go/bin',
    '/usr/local/bin',
  ].filter(Boolean)
  for (const dir of dirs) {
    const full = fs.existsSync(dir) && fs.statSync(dir).isFile() ? dir : path.join(dir, name)
    try {
      fs.accessSync(full, fs.constants.X_OK)
      if (fs.statSync(full).isFile()) return full
    } catch {
      // ignore
    }
  }
  return null
}

function run(cmd, args, cwd = repoRoot, env = process.env) {
  const res = spawnSync(cmd, args, { cwd, env, stdio: 'inherit' })
  if (res.error) throw res.error
  if (res.status !== 0) {
    throw new Error(`Command failed (${res.status}): ${cmd} ${args.join(' ')}`)
  }
}

function resolveVersionAndCommit(opts) {
  let version = opts.version
  if (!version) {
    try {
      const out = execFileSync(process.execPath, [path.join(repoRoot, 'scripts', 'resolve-version.mjs'), '--runtime', '--json'], {
        cwd: repoRoot,
        encoding: 'utf8',
      })
      const parsed = JSON.parse(out)
      version = String(parsed.version || parsed.baseVersion || '').replace(/^v/i, '')
    } catch {
      const pkg = JSON.parse(fs.readFileSync(path.join(repoRoot, 'hub', 'package.json'), 'utf8'))
      version = String(pkg.version || '0.9.0').replace(/^v/i, '')
    }
  }
  let commit = opts.commit
  if (!commit) {
    try {
      commit = execFileSync('git', ['rev-parse', 'HEAD'], { cwd: repoRoot, encoding: 'utf8' }).trim()
    } catch {
      commit = ''
    }
  }
  return { version, commit }
}

function sha256File(filePath) {
  const hash = crypto.createHash('sha256')
  hash.update(fs.readFileSync(filePath))
  return hash.digest('hex')
}

function copyTreeDereferenced(srcDir, dstDir) {
  fs.cpSync(srcDir, dstDir, {
    recursive: true,
    dereference: true,
    preserveTimestamps: false,
  })
}

function copyPackageWithoutNestedNodeModules(srcDir, dstDir) {
  fs.cpSync(srcDir, dstDir, {
    recursive: true,
    dereference: true,
    preserveTimestamps: false,
    filter: src => path.basename(src) !== 'node_modules',
  })
}

function populateProdNodeModules(hubStageDir, protocolStageDir) {
  const hubModulesDst = path.join(hubStageDir, 'node_modules')
  fs.mkdirSync(hubModulesDst, { recursive: true })
  const binDir = path.join(hubModulesDst, '.bin')
  fs.mkdirSync(binDir, { recursive: true })

  // Walk exact production dependencies from `hub/package.json` (excluding platform-specific
  // ~350MB optional Claude CLI binaries since Hub delegates to the host's installed `claude` CLI).
  const hubPkg = JSON.parse(fs.readFileSync(path.join(repoRoot, 'hub', 'package.json'), 'utf8'))
  const visited = new Set()

  function resolveDepDir(pkgName, parentPkgRealDir) {
    const parts = pkgName.split('/')
    const parentDir = path.dirname(parentPkgRealDir)
    const parentNm = path.basename(parentDir).startsWith('@') ? path.dirname(parentDir) : parentDir
    const candidates = [
      path.join(parentPkgRealDir, 'node_modules', ...parts),
      path.join(parentNm, ...parts),
      path.join(parentDir, ...parts),
      path.join(repoRoot, 'hub', 'node_modules', ...parts),
      path.join(repoRoot, 'protocol-schema', 'node_modules', ...parts),
      path.join(repoRoot, 'node_modules', ...parts),
    ]
    for (const c of candidates) {
      if (fs.existsSync(path.join(c, 'package.json'))) {
        return fs.realpathSync(c)
      }
    }
    return null
  }

  function copyPackage(pkgName, realSrcDir) {
    if (visited.has(pkgName)) return
    if (pkgName.startsWith('@anthropic-ai/claude-agent-sdk-')) return
    visited.add(pkgName)

    const dst = path.join(hubModulesDst, ...pkgName.split('/'))
    fs.mkdirSync(path.dirname(dst), { recursive: true })
    copyPackageWithoutNestedNodeModules(realSrcDir, dst)

    const subPkg = JSON.parse(fs.readFileSync(path.join(realSrcDir, 'package.json'), 'utf8'))
    if (subPkg.bin) {
      const binEntries =
        typeof subPkg.bin === 'string'
          ? [[pkgName.split('/').pop(), subPkg.bin]]
          : Object.entries(subPkg.bin)
      for (const [binName, relTarget] of binEntries) {
        const targetAbs = path.join(dst, relTarget)
        if (fs.existsSync(targetAbs)) {
          fs.chmodSync(targetAbs, 0o755)
          const shimPath = path.join(binDir, binName)
          const relFromBin = path.relative(binDir, targetAbs)
          fs.rmSync(shimPath, { force: true })
          fs.symlinkSync(relFromBin, shimPath)
        }
      }
    }

    for (const depName of Object.keys(subPkg.dependencies ?? {})) {
      const depDir = resolveDepDir(depName, realSrcDir)
      if (!depDir) {
        throw new Error(`Missing required production dependency "${depName}" (from ${pkgName})`)
      }
      copyPackage(depName, depDir)
    }
  }

  for (const depName of Object.keys(hubPkg.dependencies ?? {})) {
    if (depName === '@lework/protocol') continue
    const depDir = resolveDepDir(depName, path.join(repoRoot, 'hub'))
    if (!depDir) {
      throw new Error(`Missing required hub production dependency "${depName}". Run pnpm install first.`)
    }
    copyPackage(depName, depDir)
  }

  // Install compiled zero-source `@lework/protocol` directly into hub/node_modules/@lework/protocol
  const protoDst = path.join(hubModulesDst, '@lework', 'protocol')
  fs.rmSync(protoDst, { recursive: true, force: true })
  fs.mkdirSync(path.dirname(protoDst), { recursive: true })
  copyTreeDereferenced(protocolStageDir, protoDst)
}

function buildOrCopyTsnet(targetSpec, destBinPath, opts) {
  if (opts.skipTsnet) return false
  if (opts.tsnetBin && targetSpec.platform === process.platform && targetSpec.arch === process.arch) {
    fs.copyFileSync(opts.tsnetBin, destBinPath)
    fs.chmodSync(destBinPath, 0o755)
    return true
  }
  const existingLocal = path.join(repoRoot, 'tsnet-bridge', 'bin', 'lework-tsnet')
  const goBin = findExecutable('go', [process.env.GO_BIN ?? ''])
  if (goBin) {
    const env = {
      ...process.env,
      CGO_ENABLED: '0',
      GOOS: targetSpec.goos,
      GOARCH: targetSpec.goarch,
      ...(process.env.LEWORK_GOPROXY
        ? { GOPROXY: process.env.LEWORK_GOPROXY }
        : process.env.CI === 'true'
          ? { GOPROXY: 'https://proxy.golang.org,direct' }
          : { GOPROXY: 'https://goproxy.cn,https://proxy.golang.org,direct' }),
    }
    run(
      goBin,
      ['build', '-trimpath', '-ldflags=-s -w', '-o', destBinPath, './cmd/lework-tsnet'],
      path.join(repoRoot, 'tsnet-bridge'),
      env,
    )
    fs.chmodSync(destBinPath, 0o755)
    return true
  }
  if (targetSpec.platform === process.platform && targetSpec.arch === process.arch && fs.existsSync(existingLocal)) {
    fs.copyFileSync(existingLocal, destBinPath)
    fs.chmodSync(destBinPath, 0o755)
    return true
  }
  throw new Error(`Go toolchain not found; cannot build lework-tsnet for ${targetSpec.platform}-${targetSpec.arch}`)
}

function main() {
  const opts = parseArgs(process.argv.slice(2))
  const { version, commit } = resolveVersionAndCommit(opts)
  const tag = `v${version}`

  for (const t of opts.targets) {
    if (!SUPPORTED_TARGETS.has(t)) {
      throw new Error(`Unsupported target "${t}". Supported: ${[...SUPPORTED_TARGETS.keys()].join(', ')}`)
    }
  }

  if (!opts.skipBuild) {
    const tscBin =
      [
        path.join(repoRoot, 'hub', 'node_modules', '.bin', 'tsc'),
        path.join(repoRoot, 'protocol-schema', 'node_modules', '.bin', 'tsc'),
        path.join(repoRoot, 'node_modules', '.bin', 'tsc'),
      ].find(p => fs.existsSync(p)) ?? findExecutable('tsc')
    if (!tscBin) {
      throw new Error('TypeScript compiler (tsc) not found. Run pnpm install first.')
    }
    fs.rmSync(path.join(repoRoot, 'protocol-schema', 'dist'), { recursive: true, force: true })
    fs.rmSync(path.join(repoRoot, 'hub', 'dist'), { recursive: true, force: true })
    if (!opts.json) console.log('==> Compiling @lework/protocol and @lework/hub to zero-source ESM JS...')
    run(tscBin, ['-p', path.join(repoRoot, 'protocol-schema', 'tsconfig.build.json')])
    run(tscBin, ['-p', path.join(repoRoot, 'hub', 'tsconfig.build.json')])
  }

  fs.mkdirSync(opts.outDir, { recursive: true })
  const artifacts = []

  for (const targetKey of opts.targets) {
    const spec = SUPPORTED_TARGETS.get(targetKey)
    const bundleName = `lework-hub-${tag}-${spec.platform}-${spec.arch}`
    const stageRoot = fs.mkdtempSync(path.join(os.tmpdir(), `lework-stage-${targetKey}-`))
    const bundleDir = path.join(stageRoot, bundleName)

    try {
      const binDir = path.join(bundleDir, 'bin')
      const hubDir = path.join(bundleDir, 'hub')
      const protoDir = path.join(bundleDir, 'protocol-schema')
      fs.mkdirSync(binDir, { recursive: true })
      fs.mkdirSync(path.join(hubDir, 'bin'), { recursive: true })
      fs.mkdirSync(protoDir, { recursive: true })

      // 1. Copy compiled protocol-schema (pure JS, no src/*.ts)
      const protoPkg = JSON.parse(fs.readFileSync(path.join(repoRoot, 'protocol-schema', 'package.json'), 'utf8'))
      const runtimeProtoPkg = {
        name: protoPkg.name,
        version,
        license: protoPkg.license,
        private: true,
        type: 'module',
        main: './dist/index.js',
        exports: { '.': './dist/index.js' },
        dependencies: protoPkg.dependencies,
      }
      fs.writeFileSync(path.join(protoDir, 'package.json'), JSON.stringify(runtimeProtoPkg, null, 2) + '\n')
      copyTreeDereferenced(path.join(repoRoot, 'protocol-schema', 'dist'), path.join(protoDir, 'dist'))

      // 2. Copy compiled hub (pure JS, no src/*.ts)
      const hubPkg = JSON.parse(fs.readFileSync(path.join(repoRoot, 'hub', 'package.json'), 'utf8'))
      const runtimeHubPkg = {
        name: hubPkg.name,
        version,
        license: hubPkg.license,
        private: true,
        type: 'module',
        bin: hubPkg.bin,
        dependencies: hubPkg.dependencies,
      }
      fs.writeFileSync(path.join(hubDir, 'package.json'), JSON.stringify(runtimeHubPkg, null, 2) + '\n')
      copyTreeDereferenced(path.join(repoRoot, 'hub', 'dist'), path.join(hubDir, 'dist'))
      for (const binFile of ['hub.js', 'hubd.js']) {
        const src = path.join(repoRoot, 'hub', 'bin', binFile)
        const dst = path.join(hubDir, 'bin', binFile)
        fs.copyFileSync(src, dst)
        fs.chmodSync(dst, 0o755)
      }

      // 3. Copy supervisor launcher
      const launcherDst = path.join(binDir, 'lework-hub-launcher.mjs')
      fs.copyFileSync(path.join(repoRoot, 'hub', 'bin', 'lework-hub-launcher.mjs'), launcherDst)
      fs.chmodSync(launcherDst, 0o755)

      // 4. Populate production-only dereferenced node_modules
      populateProdNodeModules(hubDir, protoDir)

      // 5. Build/copy platform-specific lework-tsnet Go binary
      const tsnetBundled = buildOrCopyTsnet(spec, path.join(binDir, 'lework-tsnet'), opts)

      // 6. Write RELEASE_MANIFEST.json
      const manifest = {
        schemaVersion: 1,
        name: 'lework-hub',
        version,
        tag,
        commit: commit || undefined,
        platform: spec.platform,
        arch: spec.arch,
        entrypoint: 'hub/dist/cli.js',
        launcher: 'bin/lework-hub-launcher.mjs',
        tsnetBundled,
        sourceCodeIncluded: false,
        builtAt: new Date().toISOString(),
      }
      fs.writeFileSync(path.join(bundleDir, 'RELEASE_MANIFEST.json'), JSON.stringify(manifest, null, 2) + '\n')

      // 7. Pre-pack zero-source smoke check when target matches host OS/arch
      if (spec.platform === process.platform && spec.arch === process.arch) {
        const smoke = spawnSync(process.execPath, [path.join(hubDir, 'bin', 'hub.js'), '--version'], {
          cwd: bundleDir,
          encoding: 'utf8',
          env: {
            ...process.env,
            LEWORK_HOME: path.join(stageRoot, 'smoke-home'),
          },
        })
        if (smoke.status !== 0) {
          throw new Error(`Bundle smoke check failed:\n${smoke.stderr || smoke.stdout}`)
        }
        if (!opts.json) console.log(`    [smoke ok] ${targetKey}: ${(smoke.stdout || '').trim()}`)
      }

      // 8. Archive tarball
      const archiveName = `${bundleName}.tar.gz`
      const archivePath = path.join(opts.outDir, archiveName)
      run('tar', ['-czf', archivePath, '-C', stageRoot, bundleName], repoRoot)
      const sha256 = sha256File(archivePath)
      const sizeBytes = fs.statSync(archivePath).size
      fs.writeFileSync(`${archivePath}.sha256`, `${sha256}  ${archiveName}\n`)

      artifacts.push({
        target: targetKey,
        archiveName,
        archivePath,
        sha256,
        sizeBytes,
        version,
        tag,
        tsnetBundled,
      })
      if (!opts.json) {
        const mb = (sizeBytes / (1024 * 1024)).toFixed(1)
        console.log(`==> Packaged ${archiveName} (${mb} MB, sha256=${sha256.slice(0, 12)}…)`)
      }
    } finally {
      fs.rmSync(stageRoot, { recursive: true, force: true })
    }
  }

  if (opts.json) {
    console.log(JSON.stringify({ version, tag, commit, artifacts }, null, 2))
  }
}

main()
