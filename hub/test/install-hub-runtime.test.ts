import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const repoRoot = path.resolve(__dirname, '../..')
const installerScript = path.join(repoRoot, 'scripts', 'install-hub-runtime.sh')

function createMockHubBundle(stagingBase: string, version: string): string {
  const cleanVer = version.replace(/^v/i, '')
  const bundleName = `lework-hub-v${cleanVer}-mock`
  const bundleDir = path.join(stagingBase, bundleName)
  fs.mkdirSync(path.join(bundleDir, 'bin'), { recursive: true })
  fs.mkdirSync(path.join(bundleDir, 'hub', 'bin'), { recursive: true })
  fs.mkdirSync(path.join(bundleDir, 'hub', 'dist'), { recursive: true })

  fs.writeFileSync(
    path.join(bundleDir, 'RELEASE_MANIFEST.json'),
    JSON.stringify(
      {
        schemaVersion: 1,
        name: 'lework-hub',
        version: cleanVer,
        tag: `v${cleanVer}`,
        entrypoint: 'hub/dist/cli.js',
        launcher: 'bin/lework-hub-launcher.mjs',
      },
      null,
      2,
    ) + '\n',
  )
  fs.writeFileSync(path.join(bundleDir, 'hub', 'dist', 'cli.js'), `console.log("cli v${cleanVer}")\n`)
  fs.writeFileSync(
    path.join(bundleDir, 'hub', 'bin', 'hub.js'),
    `#!/usr/bin/env node\nif (process.argv.includes('--version')) { console.log('v${cleanVer}'); process.exit(0); }\n`,
    { mode: 0o755 },
  )
  fs.writeFileSync(
    path.join(bundleDir, 'bin', 'lework-hub-launcher.mjs'),
    `#!/usr/bin/env node\n// launcher v${cleanVer}\n`,
    { mode: 0o755 },
  )

  const archivePath = path.join(stagingBase, `${bundleName}.tar.gz`)
  execFileSync('tar', ['-czf', archivePath, '-C', stagingBase, bundleName])
  return archivePath
}

describe('scripts/install-hub-runtime.sh', () => {
  let tmpRoot = ''
  let fakeHome = ''
  let runtimeDir = ''

  beforeEach(() => {
    tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-install-runtime-'))
    fakeHome = path.join(tmpRoot, 'home')
    runtimeDir = path.join(fakeHome, '.lework', 'runtime')
    fs.mkdirSync(fakeHome, { recursive: true })
  })

  afterEach(() => {
    if (tmpRoot) {
      fs.rmSync(tmpRoot, { recursive: true, force: true })
    }
  })

  function runInstaller(bundlePath: string): string {
    return execFileSync(
      'bash',
      [installerScript, '--bundle', bundlePath, '--runtime-dir', runtimeDir, '--no-service'],
      {
        cwd: repoRoot,
        encoding: 'utf8',
        env: {
          ...process.env,
          HOME: fakeHome,
          LEWORK_HOME: path.join(fakeHome, '.lework'),
        },
      },
    )
  }

  it('atomically replaces existing directory symlinks for current and previous across upgrades', () => {
    const bundle1 = createMockHubBundle(tmpRoot, '0.14.8')
    const bundle2 = createMockHubBundle(tmpRoot, '0.14.9')
    const bundle3 = createMockHubBundle(tmpRoot, '0.14.10')

    // 1. Fresh install -> v0.14.8
    runInstaller(bundle1)
    expect(fs.realpathSync(path.join(runtimeDir, 'current'))).toBe(
      fs.realpathSync(path.join(runtimeDir, 'releases', 'v0.14.8')),
    )
    expect(fs.existsSync(path.join(runtimeDir, 'previous'))).toBe(false)

    // 2. First upgrade -> v0.14.9 (replaces existing directory symlink `current`)
    runInstaller(bundle2)
    expect(fs.realpathSync(path.join(runtimeDir, 'current'))).toBe(
      fs.realpathSync(path.join(runtimeDir, 'releases', 'v0.14.9')),
    )
    expect(fs.realpathSync(path.join(runtimeDir, 'previous'))).toBe(
      fs.realpathSync(path.join(runtimeDir, 'releases', 'v0.14.8')),
    )
    expect(fs.existsSync(path.join(runtimeDir, 'releases', 'v0.14.8', 'current.tmp'))).toBe(false)

    // 3. Second upgrade -> v0.14.10 (replaces both existing directory symlinks `current` and `previous`)
    runInstaller(bundle3)
    expect(fs.realpathSync(path.join(runtimeDir, 'current'))).toBe(
      fs.realpathSync(path.join(runtimeDir, 'releases', 'v0.14.10')),
    )
    expect(fs.realpathSync(path.join(runtimeDir, 'previous'))).toBe(
      fs.realpathSync(path.join(runtimeDir, 'releases', 'v0.14.9')),
    )
    expect(fs.existsSync(path.join(runtimeDir, 'releases', 'v0.14.9', 'current.tmp'))).toBe(false)
    expect(fs.existsSync(path.join(runtimeDir, 'releases', 'v0.14.8', 'previous.tmp'))).toBe(false)

    // CLI links resolve to the newly activated version
    const leworkBin = path.join(fakeHome, '.local', 'bin', 'lework')
    const hubBin = path.join(fakeHome, '.local', 'bin', 'hub')
    expect(fs.lstatSync(leworkBin).isSymbolicLink()).toBe(true)
    expect(fs.lstatSync(hubBin).isSymbolicLink()).toBe(true)
    const verOut = execFileSync(process.execPath, [leworkBin, '--version'], { encoding: 'utf8' }).trim()
    expect(verOut).toBe('v0.14.10')
  })

  it('cleanly replaces a dangling current symlink without failing', () => {
    fs.mkdirSync(runtimeDir, { recursive: true })
    fs.symlinkSync(path.join(runtimeDir, 'releases', 'v0.0.0-missing'), path.join(runtimeDir, 'current'))

    const bundle = createMockHubBundle(tmpRoot, '0.14.10')
    runInstaller(bundle)

    expect(fs.realpathSync(path.join(runtimeDir, 'current'))).toBe(
      fs.realpathSync(path.join(runtimeDir, 'releases', 'v0.14.10')),
    )
    expect(fs.existsSync(path.join(runtimeDir, 'previous'))).toBe(false)
  })
})
