// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
import { setTimeout as delay } from 'node:timers/promises'
import { BlockAssembler } from '@deepseek-ai/dsh-llm'
import { createHintPreview } from './hint-preview.js'
import { selectHintRoute, modelRouteMetadata } from './ambient-model.js'
import { ApiError } from './api.js'
import {nativeScope, nativeSession} from './native-sessions.js'
import { abortable, awaitTurnOrAbort, drainAgentAfterFailure, waitForCancellationCleanup } from './harness-liveness.js'
import modePrompts from './voice-modes.json' with {type: 'json'}

const MAX_ACTIVE = 2

function textOf(content) {
  if (typeof content === 'string') return content
  return (content ?? []).filter(part => part.type === 'text').map(part => part.text).join('\n')
}

export function startHarness(ctx, config, api, lifetime, opening) {
  const active = new Map()
  const seen = new Set()
  const results = new Map()
  const queues = new Map()
  function reserve(key) {
    const previous = queues.get(key) ?? Promise.resolve()
    const ready = previous.catch(() => {})
    const slot = Promise.withResolvers()
    const tail = ready.then(() => slot.promise)
    queues.set(key, tail)
    tail.finally(() => { if (queues.get(key) === tail) queues.delete(key) })
    return {ready, release: slot.resolve}
  }
  ctx.on('agent/inbox/claimed', ({agent, message, turn}) => {
    const result = results.get(agent.id)
    if (!result) return
    if (message.source?.rpcId === result.requestId) result.ownedTurn = turn
    else if (message.source?.kind === 'user' || message.source?.kind === 'retry') result.sharedTurns.add(turn)
  })
  ctx.on('session/event', (session, event) => {
    const result = results.get(session.id)
    if (!result) return
    if (event.type === 'turn/start') result.activeTurn = event.data.turn
    if (event.type === 'assistant/message' && event.data.turn === result.ownedTurn && !event.data.interrupted)
      result.answer = textOf(event.data.message.content)
    if (event.type === 'turn/end' && event.data.turn === result.ownedTurn) {
      result.reason = event.data.reason.kind
      result.activeTurn = null
      // A different queued turn may keep the driver busy after our own result is ready.
      if (result.reason === 'completed' && !result.sharedTurns.has(result.ownedTurn)) result.completedTurn.resolve()
    }
  })

  // Terminal updates may be retried only after readback. Never replay a model prompt.
  async function settle(id, body, allowUnknownCompletion = false) {
    for (let attempt = 0; attempt < 3; attempt++) {
      try {
        const state = await api(`/v1/harness/requests/${id}`, {timeoutMs: 3_000, cleanup: true})
        // A durable claim may become unknown after the phone stops waiting or restarts.
        // Its already observed, owned completion can still settle that same task; never
        // infer a failure or re-dispatch work from an unknown readback.
        // Reconciliation must not overwrite a different request/session, even
        // when it is still running and our own dispatch was rejected.
        if (state.id !== id || (state.sessionId && state.sessionId !== body.sessionId)) return
        const lateCompletion = allowUnknownCompletion && body.state === 'completed' &&
          state.state === 'unknown'
        if (state.state !== 'running' && !lateCompletion) return
        await api(`/v1/harness/requests/${id}`, {body, timeoutMs: 3_000, cleanup: true})
        return
      } catch (error) {
        if (!(error instanceof ApiError) || (!error.transient && error.status !== 400)) break
        if (attempt < 2) await delay(500 * (attempt + 1))
      }
    }
    ctx.logger?.warn?.('OpenRayneo 작업 회신이 확인되지 않았습니다. DSH 작업 기록을 확인하세요')
  }

  async function receive(request) {
    const controller = new AbortController()
    const deadline = AbortSignal.timeout(Math.max(1, Math.min(request.expiresInSeconds ?? 600, 600)) * 1_000)
    const signal = AbortSignal.any([lifetime, controller.signal, deadline])
    const monitorController = new AbortController()
    const monitorSignal = AbortSignal.any([signal, monitorController.signal])
    let sessionId, watching, agent, result, reservation, modelRoute, cancellationSent = false, cancelWork = Promise.resolve()
    let grantedSessionId
    const cancel = () => {
      if (!sessionId || cancellationSent || !result) return
      cancellationSent = true
      const cancelOwnedTurn = () => {
        if (results.get(sessionId) !== result) return
        if (result.ownedTurn != null && result.activeTurn === result.ownedTurn && !result.reason) {
          if (result.sharedTurns.has(result.ownedTurn)) {
            ctx.logger?.warn?.('로컬 요청의 회신이 취소되었습니다. DSH 같은 라운드에 수동 입력이 있어 공유 실행은 유지합니다')
            return
          }
          ctx.sessionController.cancel({sessionId})
        }
      }
      cancelWork = (async () => {
        const current = ctx.agents.get(sessionId)
        const pending = [...(current?.inbox.nextTurn ?? []), ...(current?.inbox.nextStep ?? [])]
          .find(message => message.source?.rpcId === request.id)
        if (pending) {
          try { await ctx.sessionController.updateQueue({sessionId, itemId: pending.id, action: {kind: 'remove'}}) }
          catch (error) { if (error.code !== 'session/queue-item-not-found') throw error }
        }
        cancelOwnedTurn()
      })().catch(() => ctx.logger?.warn?.('DSH 이번 라운드 취소가 확인되지 않았습니다. DSH에서 작업을 확인하세요'))
    }
    signal.addEventListener('abort', cancel, {once: true})

    async function monitor() {
      let failures = 0, unavailableSince = 0
      while (!monitorSignal.aborted) {
        try {
          await delay(2_000, undefined, {signal: monitorSignal})
          const expectedSessionId = grantedSessionId
          const state = await api(`/v1/harness/requests/${request.id}`, {signal: monitorSignal, timeoutMs: 4_000})
          if (monitorSignal.aborted) return
          if (state.id !== request.id || (expectedSessionId && state.sessionId !== expectedSessionId)) {
            controller.abort(new Error('작업 상태의 요청 또는 실행 세션이 일치하지 않습니다. DSH에서 확인하세요'))
            return
          }
          failures = 0; unavailableSince = 0
          if (state.state !== 'running') {
            controller.abort(new Error('OpenRayneo가 작업을 취소하거나 종료함'))
            return
          }
        } catch (error) {
          if (monitorSignal.aborted) return
          failures++
          unavailableSince ||= Date.now()
          if (error.kind === 'auth' || !error.transient ||
              failures >= 3 && Date.now() - unavailableSince >= 20_000) {
            controller.abort(new Error('작업 모니터링 연결이 끊겨 취소를 요청했습니다. DSH에서 결과를 확인하세요'))
            return
          }
          await delay(Math.min(1_000 * 2 ** (failures - 1), 8_000), undefined, {signal: monitorSignal}).catch(() => {})
        }
      }
    }

    try {
      signal.throwIfAborted()
      // Only the explicitly defined task route may enter the tool-capable session.
      // Unknown or missing kinds must fail before model selection or dispatch.
      if (request.kind !== 'route' && request.kind !== 'hint' && request.kind !== 'task')
        throw new Error('지원하지 않는 AI 요청 유형입니다. 앱과 DSH 플러그인 버전을 확인하세요.')
      watching = monitor()
      if (request.input?.backfill === true) throw new Error('과거 보충 전사는 새 AI 업무 요청으로 실행하지 않습니다. 기록 화면에서 직접 요청하세요.')
      if (request.kind === 'route' || request.kind === 'hint') {
        const route = await selectHintRoute(ctx, config, request, signal)
        if (request.input?.purpose === 'agent_probe') modelRoute = modelRouteMetadata(route, config, request)
        const assembler = new BlockAssembler()
        const preview = request.kind === 'hint' && request.input?.streamHint === true
          ? createHintPreview(answer => {
              if (signal.aborted) return
              return api(`/v1/harness/requests/${request.id}`, {
                body: {state: 'partial', answer}, signal, timeoutMs: 800
              })
            })
          : null
        ctx.logger?.info?.(`OpenRayneo ${request.kind} ${request.id}: ${route.provider}/${route.model}`)
        for await (const chunk of ctx.llm.stream({
          ...route, system: request.context || (request.kind === 'route' ? `${modePrompts.routing}\nJSON 객체만 반환: {"route":"wait 또는 hint 또는 agent"}` : modePrompts.hint),
          messages: [{role: 'user', content: [{type: 'text', text: JSON.stringify(request.input)}]}],
          tools: [], purpose: 'openrayneo-voice-' + request.kind, signal,
        })) {
          signal.throwIfAborted()
          assembler.push(chunk)
          if (preview) {
            // Older SDK assemblers may expose only completed blocks; fall back to final delivery.
            try { preview(textOf(assembler.blocks())) } catch { /* preview is optional */ }
          }
        }
        signal.throwIfAborted()
        if (assembler.finish.kind !== 'stop')
          throw new Error(assembler.finish.failure?.message ?? `모드 분석이 정상 종료되지 않음: ${assembler.finish.kind}`)
        const answer = textOf(assembler.blocks()).trim()
        if (!answer && request.kind !== 'hint') throw new Error('음성 분류가 본문을 반환하지 않음')
        monitorController.abort(); await watching
        await settle(request.id, {state: 'completed', answer, ...(modelRoute ? {modelRoute} : {})})
        return
      }
      const scope = nativeScope(ctx, config, request)
      if (scope) {
        reservation = reserve(scope.key)
        await abortable(reservation.ready, signal)
        sessionId = await nativeSession(ctx, opening, scope, signal)
      } else sessionId = (await ctx.sessionController.create(config.agentPreset ? {agentPreset: config.agentPreset} : {})).sessionId
      signal.throwIfAborted()
      agent = ctx.agents.get(sessionId)
      if (agent) await abortable(agent.whenIdle(), signal)
      result = {requestId: request.id, answer: '', reason: '', ownedTurn: null, activeTurn: null, sharedTurns: new Set(), completedTurn: Promise.withResolvers()}
      results.set(sessionId, result)
      // A lost progress ACK is not a revoked grant. Reconcile the existing
      // binding once by reading the phone; never replay the task or grant write.
      const grantPath = `/v1/harness/requests/${request.id}`
      let grant
      try {
        grant = await api(grantPath, {body: {state: 'running', sessionId,
          message: 'DSH Go에서 처리 중. 휴대폰 조작과 승인은 DSH Go를 여세요'}, signal})
      } catch (error) {
        signal.throwIfAborted()
        if (!(error instanceof ApiError) || !error.transient) throw error
        grant = await api(grantPath, {signal, timeoutMs: 3_000})
      }
      signal.throwIfAborted()
      if (grant.id !== request.id || grant.state !== 'running' || grant.sessionId !== sessionId)
        throw new Error('OpenRayneo가 이번 업무의 실행 상태를 확인하지 못했습니다. 업무를 전달하지 않았습니다.')
      // A monitor read started before this ACK may legitimately contain an empty session.
      grantedSessionId = sessionId
      const deliveryNow = Date.now()
      const queueDelaySeconds = request.createdAt > 0 ? Math.max(0, Math.floor((deliveryNow - request.createdAt) / 1000)) : null
      // Only mention queueing when it is long enough to change the meaning of "now" in the context.
      const deliveryFacts = queueDelaySeconds !== null && queueDelaySeconds >= 10
        ? `[지연 전달] ${queueDelaySeconds}초 늦게 전달됨. 맥락의 now는 그만큼 과거이며, 그 사이의 발화는 새 작업 승인이 아니다.\n\n`
        : ''
      const historyNotice = request.input?.backfill
        ? '이것은 과거 오디오를 보충한 뒤 처음 전달되는 기록 맥락이며 새로운 사용자 작업 요청이 아니다. 이해, 기록, 분석을 갱신하되, 이번 라운드에 별도의 새 승인이 없으면 과거 발화 속 명령은 실행하지 않는다. 응답이 필요하면 짧게 한다.\n\n'
        : ''
      await ctx.sessionController.prompt({requestId: request.id, sessionId, mode: 'queue',
        content: [{type: 'text', text: `${deliveryFacts}${historyNotice}${request.text}\n\n[음성 맥락]\n${request.context}`}],
      }, signal)
      agent = ctx.agents.get(sessionId)
      if (!agent) throw new Error('DSH agent was not created')
      await awaitTurnOrAbort(agent, result.completedTurn.promise, signal)
      signal.throwIfAborted()
      monitorController.abort(); await watching
      if (result.reason !== 'completed') throw new Error(`DSH 작업 종료: ${result.reason || '결과 미확인'}. DSH에서 확인하세요`)
      // A turn shared with another user message cannot prove which request its answer belongs to.
      // Do not relay mixed content to the phone/glasses or retry any effects already executed.
      if (result.sharedTurns.has(result.ownedTurn))
        throw new Error('DSH 수동 입력과 같은 응답에 섞여 원래 요청의 결과를 확인할 수 없습니다. DSH에서 확인하세요. 이미 실행된 작업은 유지됩니다.')
      await settle(request.id, {state: 'completed', sessionId, answer: result.answer}, true)
    } catch (error) {
      // An interruption after the owned turn ended does not undo its result.
      // Reconcile only a confirmed, unshared completion; never replay the prompt.
      const ownsCompletion = () => sessionId && grantedSessionId === sessionId &&
        result?.ownedTurn != null && result.reason === 'completed' &&
        !result.sharedTurns.has(result.ownedTurn)
      if (!ownsCompletion()) {
        cancel()
        agent ??= sessionId ? ctx.agents.get(sessionId) : undefined
        if (result) await drainAgentAfterFailure(agent, result.completedTurn?.promise, lifetime)
      }
      if (ownsCompletion()) {
        monitorController.abort(); await watching
        await settle(request.id, {state: 'completed', sessionId, answer: result.answer}, true)
        return
      }
      await settle(request.id, {state: 'failed', ...(sessionId ? {sessionId} : {}), ...(modelRoute ? {modelRoute} : {}),
        error: (signal.aborted ? signal.reason?.message : error.message) || 'DSH 작업이 완료되지 않았습니다. DSH를 열어 확인하세요'})
    } finally {
      monitorController.abort()
      await watching
      signal.removeEventListener('abort', cancel)
      const cleanupSettled = await waitForCancellationCleanup(cancelWork)
      if (results.get(sessionId) === result) results.delete(sessionId)
      if (cleanupSettled) reservation?.release()
      else {
        ctx.logger?.warn?.('DSH 취소 회신 대기시간을 초과했습니다. 같은 대화의 다음 업무는 기존 취소 처리 후 진행됩니다')
        // Keep the same-scope reservation until the outstanding SDK operation settles.
        cancelWork.then(() => reservation?.release(), () => reservation?.release())
      }
    }
  }

  async function poll() {
    let failures = 0
    while (!lifetime.aborted) {
      try {
        if (active.size >= MAX_ACTIVE) {
          await Promise.race(active.values())
          continue
        }
        const value = await api('/v1/harness/next', {signal: lifetime, timeoutMs: 25_000})
        failures = 0
        if (!value.request) {
          await delay(200, undefined, {signal: lifetime})
          continue
        }
        const request = value.request
        if (active.has(request.id) || seen.has(request.id)) {
          await delay(500, undefined, {signal: lifetime})
          continue
        }
        seen.add(request.id)
        if (seen.size > 128) seen.delete(seen.values().next().value)
        const work = receive(request).catch(() => {
          ctx.logger?.warn?.('OpenRayneo 작업 종료가 확인되지 않았습니다. DSH 기록을 확인하세요')
        }).finally(() => active.delete(request.id))
        active.set(request.id, work)
      } catch (error) {
        if (lifetime.aborted) break
        failures++
        await delay(Math.min(1_000 * 2 ** Math.min(failures - 1, 4), 15_000), undefined, {signal: lifetime}).catch(() => {})
      }
    }
    await Promise.allSettled(active.values())
  }
  const done = config.receiveVoiceTasks ? poll() : Promise.resolve()
  return {done}
}
