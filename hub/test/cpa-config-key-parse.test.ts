import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { createProviderAdapters, parseCpaApiKeyFromConfig } from '../src/registry/provider-adapters.ts'

describe('parseCpaApiKeyFromConfig & CPA config discovery', () => {
  const prevCpaConfig = process.env.LEWORK_CPA_CONFIG
  const prevCpaKey = process.env.LEWORK_CPA_KEY
  let tmpDir: string | null = null

  afterEach(() => {
    if (prevCpaConfig === undefined) delete process.env.LEWORK_CPA_CONFIG
    else process.env.LEWORK_CPA_CONFIG = prevCpaConfig
    if (prevCpaKey === undefined) delete process.env.LEWORK_CPA_KEY
    else process.env.LEWORK_CPA_KEY = prevCpaKey
    if (tmpDir) {
      fs.rmSync(tmpDir, { recursive: true, force: true })
      tmpDir = null
    }
  })

  it('extracts API key from block YAML, flow YAML, JSON, and JSON-like YAML configs', () => {
    expect(
      parseCpaApiKeyFromConfig(`
host: 127.0.0.1
api-keys:
  - "block-yaml-key-1"
  - "block-yaml-key-2"
`),
    ).toBe('block-yaml-key-1')

    expect(
      parseCpaApiKeyFromConfig('{"config-version":2,"api-keys":["json-array-key-1","json-array-key-2"]}'),
    ).toBe('json-array-key-1')

    expect(
      parseCpaApiKeyFromConfig('{"config-version":2,"api-keys":["json-like-key-1"],port:8317}'),
    ).toBe('json-like-key-1')

    expect(parseCpaApiKeyFromConfig("api-keys: ['flow-yaml-key-1']\n")).toBe('flow-yaml-key-1')
    expect(parseCpaApiKeyFromConfig('api-keys: []\n')).toBeUndefined()
  })

  it('resolves CPA key via LEWORK_CPA_CONFIG when config uses inline JSON array', () => {
    tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-cpa-key-'))
    const cfgPath = path.join(tmpDir, 'config.yaml')
    fs.writeFileSync(cfgPath, '{"api-keys":["inline-cpa-secret"],port:8317}\n', 'utf8')
    delete process.env.LEWORK_CPA_KEY
    process.env.LEWORK_CPA_CONFIG = cfgPath

    const adapters = createProviderAdapters()
    const resolved = adapters.cpa.resolveApiKey({
      id: 'cpa_local',
      name: 'CPA',
      adapter: 'cpa',
      baseUrl: 'http://127.0.0.1:8317',
      wireApis: ['openai-chat'],
      enabledEngines: ['pi'],
      enabled: true,
    })
    expect(resolved).toBe('inline-cpa-secret')
  })
})
