// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
import { setTimeout as delay } from 'node:timers/promises'

export function abortable(promise, signal) {
  signal.throwIfAborted()
  let abort
  const cancelled = new Promise((_, reject) => {
    abort = () => reject(signal.reason)
    signal.addEventListener('abort', abort, { once: true })
  })
  return Promise.race([promise, cancelled]).finally(() => signal.removeEventListener('abort', abort))
}

export function awaitTurnOrAbort(agent, completedTurnPromise, signal) {
  const idle = agent.whenIdle()
  const settled = completedTurnPromise ? Promise.race([idle, completedTurnPromise]) : idle
  return abortable(settled, signal)
}

export async function drainAgentAfterFailure(agent, completedTurnPromise, lifetime, timeoutMs = 3_000) {
  if (!agent) return
  if (lifetime?.aborted) return
  const timerController = new AbortController()
  const timerSignal = lifetime
    ? AbortSignal.any([lifetime, timerController.signal])
    : timerController.signal
  const candidates = [agent.whenIdle()]
  if (completedTurnPromise) candidates.push(completedTurnPromise)
  candidates.push(delay(timeoutMs, undefined, { signal: timerSignal }))
  try {
    await Promise.race(candidates)
  } catch {
    // Failure recovery must never hang the active-request slot.
  } finally {
    timerController.abort()
  }
}

// Bound local cleanup waiting, not the underlying SDK operation.
export async function waitForCancellationCleanup(work, timeoutMs = 3_000) {
  const timer = new AbortController()
  try {
    return await Promise.race([
      work.then(() => true, () => true),
      delay(timeoutMs, false, { signal: timer.signal }),
    ])
  } finally {
    timer.abort()
  }
}
