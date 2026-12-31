import test from 'node:test'
import assert from 'node:assert/strict'
import { HUD, clockSnapshot, selectView } from '../src/homeModel.ts'
test('midnight and last minute remain inside the native safe area', () => {
  const first = clockSnapshot(new Date(2026,11,31,0,0))
  assert.equal(first.time,'00:00')
  assert.equal(first.date,'12.31')
  assert.equal(first.day,'목요일')
  assert.equal(first.elapsedWidth,0)
  const last = clockSnapshot(new Date(2026,11,31,23,59))
  assert.equal(last.time,'23:59')
  assert.ok(last.elapsedWidth > 0 && last.elapsedWidth < HUD.innerWidth)
})
test('wall clock corrections and date rollover are not accumulated ticks', () => {
  assert.equal(clockSnapshot(new Date(2026,11,31,23,59)).date,'12.31')
  assert.equal(clockSnapshot(new Date(2027,0,1,0,0)).date,'01.01')
  assert.equal(clockSnapshot(new Date(NaN)).time,'--:--')
})
test('crown toggles local display only, repeats and back do not change view', () => {
  assert.equal(selectView('overview',39,false),'quiet')
  assert.equal(selectView('quiet',37,false),'overview')
  assert.equal(selectView('quiet',13,false),'overview')
  assert.equal(selectView('overview',13,true),'overview')
  assert.equal(selectView('quiet',27,false),'quiet')
})
test('canvas and component geometry stay within safe bounds', () => {
  assert.equal(HUD.innerWidth,HUD.width-2*HUD.x)
  assert.equal(HUD.innerHeight,HUD.height-2*HUD.y)
  assert.equal(294+12+2+12+188,HUD.innerWidth)
  assert.ok(28+2+104+4+28 <= HUD.innerHeight)
})
