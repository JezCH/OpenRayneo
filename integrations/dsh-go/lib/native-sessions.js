// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
import {z} from 'zod'

// Plugin-owned metadata only: no tokens, transcripts, or model credentials.
export const nativeSessionDomain = {
  name: 'openrayneo_native_sessions', version: 1,
  tables: {bindings: {valueSchema: z.object({sessionId: z.string(), phoneId: z.string(), conversationKey: z.string(), preset: z.string()})}},
}

export function nativeScope(ctx, config, request) {
  const input = request.input
  if (request.kind !== 'task' || input?.source !== 'NATIVE' || input.backfill || !input.phoneId || !input.conversationKey) return
  const preset = config.agentPreset || ctx.get('agentPresets')?.defaultId || ''
  return {key: JSON.stringify([input.phoneId, input.conversationKey, preset]), phoneId: input.phoneId, conversationKey: input.conversationKey, preset}
}

export async function nativeSession(ctx, opening, scope, signal) {
  const bindings = (await opening).table('bindings')
  signal.throwIfAborted()
  const current = bindings.get(scope.key)
  if (current) {
    // The persisted row must identify the same phone, channel and Agent preset.
    // Never adopt or replace another channel's history on a mismatched row.
    if (!current.sessionId || current.phoneId !== scope.phoneId ||
        current.conversationKey !== scope.conversationKey || current.preset !== scope.preset)
      throw new Error('저장된 DSH 대화 연결 정보가 현재 대화와 일치하지 않습니다. DSH에서 확인하세요.')
    const boundSessionId = current.sessionId
    try {
      // Cold-safe read. A temporary error never causes creation or prompt replay.
      await ctx.sessionController.state({sessionId: boundSessionId}, signal)
      signal.throwIfAborted()
      return boundSessionId
    } catch (error) {
      if (signal.aborted || error.code !== 'session/not-found') throw error
    }
  }
  signal.throwIfAborted()
  const created = await ctx.sessionController.create(scope.preset ? {agentPreset: scope.preset} : {})
  if (!created.sessionId) throw new Error('DSH에서 새 대화의 식별자를 반환하지 않았습니다.')
  await bindings.put(scope.key, {sessionId: created.sessionId, phoneId: scope.phoneId, conversationKey: scope.conversationKey, preset: scope.preset})
  signal.throwIfAborted()
  return created.sessionId
}
