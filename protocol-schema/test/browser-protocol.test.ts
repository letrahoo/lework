import { describe, expect, it } from 'vitest'
import {
  ArtifactSource,
  BROWSER_CAPABILITY,
  BrowserCustomProviderInput,
  BrowserStateResult,
  Methods,
  Notifications,
} from '../src/index.ts'

describe('Browser capability protocol contract', () => {
  it('exposes BROWSER_CAPABILITY and browser_capture artifact source', () => {
    expect(BROWSER_CAPABILITY).toBe('browser.v1')
    expect(ArtifactSource.parse('browser_capture')).toBe('browser_capture')
  })

  it('validates browser.list, browser.select, browser.upsertCustom, browser.removeCustom and browser.updated', () => {
    const sampleState = {
      enabled: true,
      activeProviderId: 'ego',
      mcpEndpointReady: true,
      providers: [
        {
          id: 'ego',
          name: 'Ego Lite',
          kind: 'ego' as const,
          builtIn: true,
          installed: true,
          ready: true,
          version: '0.4.2',
          binaryPath: '/usr/local/bin/ego-browser',
          description: 'Independent background Chromium Task Spaces',
        },
        {
          id: 'custom_pw',
          name: 'Playwright MCP',
          kind: 'mcp_stdio' as const,
          builtIn: false,
          installed: true,
          ready: true,
          command: 'npx',
          args: ['-y', '@playwright/mcp@latest'],
          description: 'Custom Playwright MCP server',
        },
      ],
    }

    expect(BrowserStateResult.parse(sampleState).activeProviderId).toBe('ego')
    expect(Methods['browser.list'].result.parse(sampleState).providers).toHaveLength(2)
    expect(Methods['browser.select'].params.parse({ enabled: false })).toEqual({ enabled: false })
    expect(Methods['browser.select'].params.parse({ enabled: true, providerId: 'ego' })).toEqual({
      enabled: true,
      providerId: 'ego',
    })
    expect(
      BrowserCustomProviderInput.parse({
        name: 'Custom HTTP Browser',
        kind: 'mcp_http',
        url: 'http://127.0.0.1:8931/mcp',
        authToken: 'secret-token',
      }).kind,
    ).toBe('mcp_http')
    expect(Methods['browser.removeCustom'].params.parse({ providerId: 'custom_pw' })).toEqual({
      providerId: 'custom_pw',
    })
    expect(Notifications['browser.updated'].parse(sampleState).enabled).toBe(true)
  })
})
