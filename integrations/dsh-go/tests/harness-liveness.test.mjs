// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict'
import test from 'node:test'
import { awaitTurnOrAbort, drainAgentAfterFailure } from '../lib/harness-liveness.js'

test('awaitTurnOrAbort rejects promptly when signal aborts even if whenIdle and completedTurn never settle', async () => {
  const never = new Promise(() => {})
  const agent = { whenIdle: () => never }
  const controller = new AbortController()
  const reason = new Error('request aborted')
  setTimeout(() => controller.abort(reason), 15)
  await assert.rejects(
    awaitTurnOrAbort(agent, never, controller.signal),
    err => err === reason,
  )
})

test('awaitTurnOrAbort resolves when completedTurn settles before whenIdle', async () => {
  const never = new Promise(() => {})
  const agent = { whenIdle: () => never }
  const controller = new AbortController()
  await awaitTurnOrAbort(agent, Promise.resolve('done'), controller.signal)
})

test('drainAgentAfterFailure returns within timeoutMs when agent.whenIdle hangs', async () => {
  const never = new Promise(() => {})
  const agent = { whenIdle: () => never }
  const lifetime = new AbortController()
  const start = Date.now()
  await drainAgentAfterFailure(agent, null, lifetime.signal, 30)
  assert.ok(Date.now() - start < 500)
})

test('drainAgentAfterFailure resolves immediately when agent.whenIdle settles quickly', async () => {
  const agent = { whenIdle: () => Promise.resolve() }
  const lifetime = new AbortController()
  const start = Date.now()
  await drainAgentAfterFailure(agent, null, lifetime.signal, 5_000)
  assert.ok(Date.now() - start < 500)
})

test('drainAgentAfterFailure returns immediately when lifetime aborts', async () => {
  const never = new Promise(() => {})
  const agent = { whenIdle: () => never }
  const lifetime = new AbortController()
  setTimeout(() => lifetime.abort(new Error('shutdown')), 15)
  const start = Date.now()
  await drainAgentAfterFailure(agent, null, lifetime.signal, 5_000)
  assert.ok(Date.now() - start < 500)
})
