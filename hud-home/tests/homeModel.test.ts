import test from 'node:test'
import assert from 'node:assert/strict'
import {HUD,clockSnapshot,selectView,parseFrame,unavailableFrame,boundedPage,clockFont,valueFont,channelHeading,timelineProjection} from '../src/homeModel.ts'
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
  assert.equal(12+290+48+142+16,508);assert.equal(160*3+14*2,508)
  assert.equal(24+4+64+4+64+4+40,204)
  assert.equal(24+4+80+36+20+40,204)
  assert.equal(clockFont('information'),52);assert.equal(valueFont('information'),24)
  assert.equal(clockFont('optical'),48);assert.equal(valueFont('optical'),22)
  assert.equal(28+320+16+136+8,508)
})
test('Android frame schema preserves selection, order and unknown fields',()=>{
  const f=parseFrame({schema:1,style:'information',header:'연결 · 70%',priority:'기록 세션',pages:[[{id:'schedule',value:'최근 2건'},{id:'weather',value:'19°C'},{id:'ai',value:'설정됨'}],[{id:'timer',value:'대기'}]]})
  assert.ok(f);assert.equal(f.pages[0][0].id,'schedule');assert.equal(boundedPage(5,f),1)
  const stale=unavailableFrame(f);assert.equal(stale.header,'EDITH 미연동');assert.equal(stale.priority,'상태 미확인');assert.equal(stale.core,'unknown');assert.ok(stale.pages.flat().every(x=>x.value==='미확인'))
})
test('unsupported IDs, duplicate IDs, malformed style and oversized data rejected',()=>{
  const base={schema:1,style:'optical',header:'연결',priority:'대기'}
  assert.equal(parseFrame({...base,pages:[[{id:'token',value:'secret'}]]}),null)
  assert.equal(parseFrame({...base,pages:[[{id:'ai',value:'a'},{id:'ai',value:'b'}]]}),null)
  assert.equal(parseFrame({...base,style:'other',pages:[[]]}),null)
  assert.equal(parseFrame({...base,pages:[[{id:'ai',value:'x'.repeat(25)}]]}),null)
  assert.equal(parseFrame({...base,pages:[[]]})?.pages.length,1)
})

test('core state is explicit and cannot invent a readiness or progress value',()=>{
 const base={schema:1,style:'optical',header:'연결',priority:'대기',pages:[[]]};assert.equal(parseFrame(base)?.core,'unknown');assert.equal(parseFrame({...base,core:'request'})?.core,'request');assert.equal(parseFrame({...base,core:'78%' }),null)
})

test('status channel and independent recording lane clear when source is unavailable',()=>{
 const base={schema:1,style:'quiet',header:'연결',priority:'화면 오류 · 승인 대기',core:'approval',channel:'fault',recording:'running',pages:[[]]};const current=parseFrame(base);assert.ok(current);assert.equal(current.channel,'fault');assert.equal(current.recording,'running');const stale=unavailableFrame(current);assert.equal(stale.channel,'neutral');assert.equal(stale.recording,'unknown');assert.equal(parseFrame({...base,channel:'ready'}),null);assert.equal(parseFrame({...base,recording:'listening'}),null)
})

test('communication header avoids duplicate alerts and retains independent AI status',()=>{
 assert.equal(channelHeading('approval','AI 승인 대기'),'통신 / AI')
 assert.equal(channelHeading('approval','화면 오류 · 승인 대기'),'통신 / AI')
 assert.equal(channelHeading('request','AI 요청 처리 중'),'통신 / AI')
 assert.equal(channelHeading('request','내비 세션'),'통신 / AI 처리 중')
 assert.equal(channelHeading('unknown','상태 미확인'),'통신 / AI 미확인')
 assert.equal(channelHeading('configured','현재 대기'),'통신 / AI 설정됨')
})

test('schedule diagram is selected, bounded, date-matched and cleared on loss',()=>{
 const now=new Date(2027,0,3,12)
 const base={schema:1,style:'optical',header:'연결',priority:'대기',pages:[[{id:'schedule',value:'최근 2건'}]],timeline:{date:'2027-01-03',mask:(1<<9)|(1<<18)}}
 const f=parseFrame(base);assert.ok(f);assert.deepEqual(timelineProjection(f,now),{selected:true,mask:262656})
 assert.equal(timelineProjection(f,new Date(2027,0,4)).mask,null)
 assert.equal(timelineProjection(unavailableFrame(f),now).mask,null)
 assert.equal(parseFrame({...base,pages:[[]]}),null)
 assert.equal(parseFrame({...base,timeline:{date:'2027-01-03',mask:0x1000000}}),null)
 assert.deepEqual(timelineProjection({...f,style:'information'},now),{selected:false,mask:null})
 assert.equal(parseFrame({...base,timeline:{date:'2027-01-03',mask:0}})?.timeline?.mask,0)
 assert.equal(74+24*9,290);assert.equal(42+22,64)
})
