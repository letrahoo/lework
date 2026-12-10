import { execFile } from 'node:child_process'
import type { EngineModelSpec, EngineStatus } from '@lework/protocol'
import { augmentedPathEnv } from '../platform/index.ts'
import { parseAgyModelsCliOutput } from '../storage/host-history/engine-settings.ts'

export interface AgyAuthProbeResult {
  authStatus: NonNullable<EngineStatus['authStatus']>
  models: EngineModelSpec[]
}

const AGY_AUTH_REQUIRED_RE =
  /\b(?:please sign in|not signed in|not logged in|authentication required|login required)\b/i

/**
 * Probes AGY CLI auth state via `agy models` (non-interactive, no PII in output).
 * - Exit 0 with at least one parsed official model -> `authenticated` (+ reusable model catalog).
 * - Exit 1 with a recognized sign-in prompt -> `required`.
 * - Timeout, offline/network error, or unrecognized diagnostic -> `unknown`.
 */
export function probeAgyAuth(
  bin: string,
  options: { timeoutMs?: number } = {},
): Promise<AgyAuthProbeResult> {
  return new Promise(resolve => {
    const child = execFile(
      bin,
      ['models'],
      {
        env: augmentedPathEnv(),
        timeout: options.timeoutMs ?? 12_000,
        killSignal: 'SIGKILL',
        maxBuffer: 512 * 1024,
        encoding: 'utf8',
      },
      (error, stdout, stderr) => {
        const code = error ? error.code : 0
        if (code !== 0 && code !== 1) return resolve({ authStatus: 'unknown', models: [] })
        if (code === 0) {
          const models = parseAgyModelsCliOutput(stdout)
          if (models.length > 0) {
            return resolve({ authStatus: 'authenticated', models })
          }
          return resolve({ authStatus: 'unknown', models: [] })
        }
        const combined = `${stdout}\n${stderr}`.trim()
        if (AGY_AUTH_REQUIRED_RE.test(combined)) {
          return resolve({ authStatus: 'required', models: [] })
        }
        resolve({ authStatus: 'unknown', models: [] })
      },
    )
    child.stdin?.end()
  })
}

/** Return only a coarse status: CLI output may include an account or a masked API key. */
export function probeCliAuth(
  bin: string,
  cli: 'claude' | 'codex' | 'agy',
): Promise<NonNullable<EngineStatus['authStatus']>> {
  if (cli === 'agy') {
    return probeAgyAuth(bin).then(res => res.authStatus)
  }
  const args = cli === 'claude' ? ['auth', 'status', '--json'] : ['login', 'status']
  return new Promise(resolve => {
    const child = execFile(bin, args, {
      env: augmentedPathEnv(), timeout: 3000, killSignal: 'SIGKILL', maxBuffer: 16 * 1024,
    }, (error, stdout, stderr) => {
      const code = error ? error.code : 0
      if (code !== 0 && code !== 1) return resolve('unknown')
      if (cli === 'claude') {
        try {
          const { loggedIn } = JSON.parse(stdout)
          if (loggedIn === true && code === 0) return resolve('authenticated')
          if (loggedIn === false) return resolve('required')
        } catch { /* Older CLI or non-JSON diagnostic. */ }
      } else {
        const result = `${stdout}\n${stderr}`.trim()
        if (code === 0 && /^Logged in (using|with)\b/i.test(result)) return resolve('authenticated')
        if (code === 1 && /^Not logged in\.?$/i.test(result)) return resolve('required')
      }
      resolve('unknown')
    })
    child.stdin?.end()
  })
}
