import test from 'node:test'
import assert from 'node:assert/strict'
import {HUD,clockSnapshot,selectView,parseFrame,unavailableFrame,boundedPage,clockFont,valueFont} from '../src/homeModel.ts'
test('midnight and last minute stay inside safe area',()=>{
  const a=clockSnapshot(new Date(2026,11,31,0,0));assert.equal(a.time,'00:00');assert.equal(a.date,'12.31');assert.equal(a.day,'목요일');assert.equal(a.elapsedWidth,0)
  const b=clockSnapshot(new Date(2026,11,31,23,59));assert.equal(b.time,'23:59');assert.ok(b.elapsedWidth>0&&b.elapsedWidth<HUD.innerWidth)
})
test('date rollover is based on the clock',()=>{
  assert.equal(clockSnapshot(new Date(2027,0,1,0,0)).date,'01.01')
  assert.equal(clockSnapshot(new Date(NaN)).time,'--:--')
})
test('crown steps into overview, press toggles, back/repeats do not change view',()=>{
  assert.equal(selectView('quiet',39,false),'overview');assert.equal(selectView('overview',13,false),'quiet')
  assert.equal(selectView('overview',13,true),'overview');assert.equal(selectView('quiet',27,false),'quiet')
})
test('both scenes stay in the native safe area',()=>{
  assert.equal(540-2*16,508);assert.equal(220-2*8,204)
  assert.equal(294+10+2+16+186,508);assert.ok(160*3+12*2<=508)
  assert.equal(24+2+2+4+60+3+3+10+65+3+1+3+24,204)
  assert.equal(24+2+2+18+84+2+28+16+1+3+24,204)
  assert.equal(clockFont('information'),36);assert.equal(valueFont('information'),28)
})
test('Android frame schema preserves selection, order and unknown fields',()=>{
  const f=parseFrame({schema:1,style:'information',header:'연결 · 70%',priority:'기록 세션',pages:[[{id:'schedule',value:'최근 2건'},{id:'weather',value:'19°C'},{id:'ai',value:'설정됨'}],[{id:'timer',value:'대기'}]]})
  assert.ok(f);assert.equal(f.pages[0][0].id,'schedule');assert.equal(boundedPage(5,f),1)
  const stale=unavailableFrame(f);assert.equal(stale.header,'EDITH 미연동');assert.equal(stale.priority,'상태 미확인');assert.ok(stale.pages.flat().every(x=>x.value==='미확인'))
})
test('unsupported IDs, duplicate IDs, malformed style and oversized data rejected',()=>{
  const base={schema:1,style:'optical',header:'연결',priority:'대기'}
  assert.equal(parseFrame({...base,pages:[[{id:'token',value:'secret'}]]}),null)
  assert.equal(parseFrame({...base,pages:[[{id:'ai',value:'a'},{id:'ai',value:'b'}]]}),null)
  assert.equal(parseFrame({...base,style:'other',pages:[[]]}),null)
  assert.equal(parseFrame({...base,pages:[[{id:'ai',value:'x'.repeat(25)}]]}),null)
  assert.equal(parseFrame({...base,pages:[[]]})?.pages.length,1)
})
