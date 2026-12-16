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

export function createScopeReservations() {
  const queues = new Map()
  return function reserve(key) {
    let queue = queues.get(key)
    if (queue?.blocked.signal.aborted) throw queue.blocked.signal.reason
    if (!queue) {
      queue = {tail: Promise.resolve(), blocked: new AbortController()}
      queues.set(key, queue)
    }
    const ready = queue.tail
    const slot = Promise.withResolvers()
    const tail = ready.then(() => slot.promise)
    queue.tail = tail
    tail.finally(() => { if (queue.tail === tail) queues.delete(key) })
    return {
      wait: signal => abortable(ready, AbortSignal.any([signal, queue.blocked.signal])),
      release: slot.resolve,
      quarantine: () => queue.blocked.abort(new Error('같은 대화의 이전 업무 취소가 아직 확인되지 않았습니다. DSH에서 확인하세요')),
    }
  }
}
