import test from 'node:test'
import assert from 'node:assert/strict'
import {readFileSync} from 'node:fs'
const ids=["hud_optical","hud_information","hud_quiet","hud_slot","hud_weather","hud_tasks","hud_schedule","hud_ai","hud_work","hud_navigation","hud_captions","hud_notifications","hud_timer","hud_channel_neutral","hud_channel_active","hud_channel_review","hud_channel_fault"]
test('Android and RAPP use identical optical path geometry and stroke/fill colors',()=>{
 for(const id of ids){
  const svg=readFileSync(new URL('../res/icons/'+id+'.svg',import.meta.url),'utf8')
  const xml=readFileSync(new URL('../../android/app/src/main/res/drawable/'+id+'.xml',import.meta.url),'utf8')
  const a=[...svg.matchAll(/<path d="([^"]+)" fill="([^"]+)" stroke="([^"]+)" stroke-width="([^"]+)"/g)].map(m=>[m[1],m[2]==='none'?'#00000000':m[2],m[3]==='none'?'#00000000':m[3],m[4]])
  const b=[...xml.matchAll(/<path android:pathData="([^"]+)" android:fillColor="([^"]+)" android:strokeColor="([^"]+)" android:strokeWidth="([^"]+)"/g)].map(m=>m.slice(1))
  assert.ok(a.length>0,id);assert.deepEqual(a,b,id)
 }
})

test('main HUD does not load a decorative core image on either surface',()=>{
 const native=readFileSync(new URL('../src/HomeScene.ts',import.meta.url),'utf8')
 const phone=readFileSync(new URL('../../android/app/src/main/java/com/openrayneo/android/HudHomeEditor.kt',import.meta.url),'utf8')
 assert.doesNotMatch(native,/hud_core|coreLight/);assert.doesNotMatch(phone,/R\.drawable\.hud_core|core\.brightness/)
})
