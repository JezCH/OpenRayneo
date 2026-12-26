// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict'
import test from 'node:test'
import { awaitTurnOrAbort, drainAgentAfterFailure, requireMemoryHintSend } from '../lib/harness-liveness.js'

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

test('plain hints keep their existing path without a memory status request', async () => {
  const signal = new AbortController().signal
  await requireMemoryHintSend({id: 'r', kind: 'hint', input: {history: []}}, () => {
    assert.fail('plain hints must not add a preflight request')
  }, signal)
})

test('private hint requires the matching running request and affirmative memory fence', async () => {
  const signal = new AbortController().signal
  const request = {id: 'r', kind: 'hint', memoryFenceRequired: true, input: {history: [{answer: 'prior'}]}}
  let checked = 0
  await requireMemoryHintSend(request, async (path, options) => {
    checked++
    assert.equal(path, '/v1/harness/requests/r')
    assert.equal(options.signal, signal)
    assert.equal(options.timeoutMs, 3_000)
    return {id: 'r', state: 'running', memorySendAllowed: true, sessionId: ''}
  }, signal)
  assert.equal(checked, 1)
  for (const status of [
    {id: 'wrong', state: 'running', memorySendAllowed: true},
    {id: 'r', state: 'cancelled', memorySendAllowed: true},
    {id: 'r', state: 'running'},
    {id: 'r', state: 'running', memorySendAllowed: false},
    {id: 'r', state: 'running', memorySendAllowed: true, sessionId: 'work'},
  ]) await assert.rejects(requireMemoryHintSend(request, async () => status, signal))
})

test('private attachments from a phone lacking the fence fail before provider send', async () => {
  const signal = new AbortController().signal
  for (const input of [{references: {}}, {automaticContext: {}}])
    await assert.rejects(requireMemoryHintSend({id: 'r', kind: 'hint', input}, () => {
      assert.fail('old phone did not establish a memory fence')
    }, signal))
  await assert.rejects(requireMemoryHintSend({id: 'r', kind: 'task', memoryFenceRequired: true}, () => {
    assert.fail('private memory cannot enter durable task preflight')
  }, signal))
})

test('memory preflight does not send after abort or failed status', async () => {
  const request = {id: 'r', kind: 'hint', memoryFenceRequired: true}
  const controller = new AbortController()
  await assert.rejects(requireMemoryHintSend(request, async () => {
    controller.abort(new Error('revoked'))
    return {id: 'r', state: 'running', memorySendAllowed: true}
  }, controller.signal), /revoked/)
  await assert.rejects(requireMemoryHintSend(request, async () => {
    throw new Error('local endpoint unavailable')
  }, new AbortController().signal), /unavailable/)
})
