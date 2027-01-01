import { spawnSync } from 'node:child_process'
import { cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, symlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { expect, test } from 'vitest'

const source = fileURLToPath(new URL('../', import.meta.url))

test('gen --check reports all missing or stale outputs without repairing the working tree', () => {
  const root = mkdtempSync(path.join(tmpdir(), 'lework-codegen-'))
  try {
    const pkg = path.join(root, 'protocol-schema')
    mkdirSync(pkg)
    for (const name of ['package.json', 'scripts', 'src']) {
      cpSync(path.join(source, name), path.join(pkg, name), { recursive: true })
    }
    symlinkSync(path.join(source, 'node_modules'), path.join(pkg, 'node_modules'), 'junction')
    const run = (...args: string[]) => spawnSync(process.execPath, ['--import', 'tsx', 'scripts/gen-json-schema.ts', ...args], {
      cwd: pkg, encoding: 'utf8', timeout: 15_000,
    })
    const outputs = [
      path.join(pkg, 'schema/protocol.schema.json'),
      path.join(pkg, 'fixtures/events.json'),
      path.join(root, 'app/shared/src/commonMain/kotlin/dev/lework/protocol/ProtocolModels.kt'),
    ]

    const missing = run('--check')
    expect(missing.status, missing.stderr).toBe(1)
    for (const file of outputs) {
      expect(missing.stderr).toContain(path.basename(file))
      expect(existsSync(path.dirname(file))).toBe(false)
    }

    const generated = run()
    expect(generated.status, generated.stderr).toBe(0)
    const clean = run('--check')
    expect(clean.status, clean.stderr).toBe(0)

    for (const file of outputs) writeFileSync(file, 'uncommitted change\n')
    const stale = run('--check')
    expect(stale.status, stale.stderr).toBe(1)
    for (const file of outputs) {
      expect(stale.stderr).toContain(path.basename(file))
      expect(readFileSync(file, 'utf8')).toBe('uncommitted change\n')
    }
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
}, 60_000)
