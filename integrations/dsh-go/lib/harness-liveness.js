// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
import { setTimeout as delay } from 'node:timers/promises'
import { addAbortListener } from 'node:events'

export function abortable(promise, signal) {
  signal.throwIfAborted()
  let subscription
  const cancelled = new Promise((_, reject) => {
    subscription = addAbortListener(signal, () => reject(signal.reason))
  })
  return Promise.race([promise, cancelled]).finally(() => subscription[Symbol.dispose]())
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

/** The phone has already disclosed the payload to the authenticated local
 * plugin. Recheck immediately before forwarding it to the selected provider.
 * This is cooperative liveness/consent, not provider-account authentication. */
export async function requireMemoryHintSend(request, api, signal) {
  const privateInput = request.input?.references != null || request.input?.automaticContext != null
  if (request.memoryFenceRequired !== true && !privateInput) return
  if (request.kind !== 'hint' || request.memoryFenceRequired !== true)
    throw new Error('기억 전송 검증을 지원하는 OpenRayneo 앱을 확인하세요')
  signal.throwIfAborted()
  const state = await api(`/v1/harness/requests/${request.id}`, {signal, timeoutMs: 3_000})
  signal.throwIfAborted()
  if (state.id !== request.id || state.state !== 'running' || state.memorySendAllowed !== true || state.sessionId)
    throw new Error('기억 참조 범위 또는 요청 상태가 변경되어 모델에 전달하지 않았습니다')
}
