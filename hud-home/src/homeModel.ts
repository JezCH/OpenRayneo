// SPDX-License-Identifier: Apache-2.0
// EDITH lens home presentation policy. No device or agent actions.
export const HUD = { width: 540, height: 220, x: 16, y: 8, innerWidth: 508, innerHeight: 204 } as const
export type HomeView = 'overview' | 'quiet'
export interface ClockSnapshot {
  time: string
  date: string
  day: string
  elapsedWidth: number
}
const weekdays = ['일', '월', '화', '수', '목', '금', '토']
const two = (n: number): string => String(n).padStart(2, '0')

// Host local wall clock, never inferred device time, battery, weather or AI readiness.
// The elapsed bar is a position within a nominal local civil day, not elapsed session time.
export function clockSnapshot(now: Date): ClockSnapshot {
  if (!Number.isFinite(now.getTime())) {
    return {time:'--:--', date:'날짜 미확인', day:'시간 미확인', elapsedWidth:0}
  }
  const minutes = now.getHours() * 60 + now.getMinutes()
  return {
    time: two(now.getHours()) + ':' + two(now.getMinutes()),
    date: two(now.getMonth()+1) + '.' + two(now.getDate()),
    day: weekdays[now.getDay()] + '요일',
    elapsedWidth: Math.floor(HUD.innerWidth * minutes / 1440)
  }
}
export function selectView(current: HomeView, code: number, repeat: boolean): HomeView {
  if (repeat) return current
  // Public SDK scene key events, not raw RNLink opcodes. Escape belongs to host.
  if (code === 37) return 'overview'
  if (code === 39) return 'quiet'
  if (code === 13) return current === 'overview' ? 'quiet' : 'overview'
  return current
}
