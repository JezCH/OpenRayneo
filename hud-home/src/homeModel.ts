// SPDX-License-Identifier: Apache-2.0
export const HUD = { width: 540, height: 220, x: 16, y: 8, innerWidth: 508, innerHeight: 204 } as const
export type HomeView = 'overview' | 'quiet'
export type HomeStyle = 'optical' | 'information' | 'quiet'
export const METRICS = {
  weather:'날씨', tasks:'할 일', schedule:'일정', ai:'AI', work:'작업',
  navigation:'내비', captions:'자막', notifications:'알림 접근', timer:'시간 도구'
} as const
export type MetricId = keyof typeof METRICS
export type Metric = {id:MetricId;value:string}
export type CoreState = 'unknown'|'off'|'configured'|'request'|'approval'
export const CORE_LABELS:Record<CoreState,string>={unknown:'AI 미확인',off:'AI 미설정',configured:'AI 설정됨',request:'AI 처리 중',approval:'AI 승인 대기'}
/** Channel heading is source identification, not a duplicate alert or inferred readiness. */
export function channelHeading(core:CoreState,priority:string):string {
  if(core==='approval'&&priority.includes('승인 대기')||core==='request'&&priority==='AI 요청 처리 중')return '통신 / AI'
  return '통신 / '+CORE_LABELS[core]
}
export const CHANNELS=['neutral','active','review','fault'] as const
export type Channel=typeof CHANNELS[number]
export const RECORD_LABELS={unknown:'기록 미확인',idle:'기록 대기',running:'기록 세션',stopping:'기록 종료 중',recovering:'기록 복구 대기'} as const
export type Recording=keyof typeof RECORD_LABELS
export type Timeline={date:string;mask:number}
export type HomeFrame = {schema:1;style:HomeStyle;header:string;priority:string;pages:Metric[][];core:CoreState;channel:Channel;recording:Recording;timeline:Timeline|null}
export interface ClockSnapshot {time:string;date:string;day:string;elapsedWidth:number}
const weekdays = ['일','월','화','수','목','금','토']
const two = (n:number):string => String(n).padStart(2,'0')
export function clockSnapshot(now:Date):ClockSnapshot {
  if (!Number.isFinite(now.getTime())) return {time:'--:--',date:'날짜 미확인',day:'시간 미확인',elapsedWidth:0}
  return {time:two(now.getHours())+':'+two(now.getMinutes()),date:two(now.getMonth()+1)+'.'+two(now.getDate()),
    day:weekdays[now.getDay()]+'요일',elapsedWidth:Math.floor(HUD.innerWidth*(now.getHours()*60+now.getMinutes())/1440)}
}
export function selectView(current:HomeView,code:number,repeat:boolean):HomeView {
  if(repeat)return current
  if(code===13)return current==='overview'?'quiet':'overview'
  if(code===37||code===39)return 'overview'
  return current
}
export const clockFont = (style:HomeStyle):number => style==='information'?52:48
export const valueFont = (style:HomeStyle):number => style==='information'?24:22
export const boundedPage = (page:number,frame:HomeFrame):number => Math.max(0,Math.min(page,frame.pages.length-1))
const clean = (x:unknown,n:number): x is string => typeof x==='string' && x.length<=n && !/[\u0000-\u001f\u007f]/.test(x)
export function parseFrame(raw:unknown):HomeFrame|null {
  if(!raw||typeof raw!=='object')return null
  const v=raw as Record<string,unknown>
  if(v.schema!==1||!['optical','information','quiet'].includes(String(v.style))||!clean(v.header,32)||!clean(v.priority,48)||
    !Array.isArray(v.pages)||v.pages.length<1||v.pages.length>3)return null
  const seen=new Set<string>()
  const pages:Metric[][]=[]
  for(const list of v.pages) {
    if(!Array.isArray(list)||list.length>3)return null
    const page:Metric[]=[]
    for(const item of list) {
      if(!item||typeof item!=='object'||typeof item.id!=='string'||
        !Object.prototype.hasOwnProperty.call(METRICS,item.id)||seen.has(item.id)||!clean(item.value,24))return null
      seen.add(item.id)
      page.push({id:item.id as MetricId,value:item.value})
    }
    pages.push(page)
  }
  if(pages.length>1&&pages.slice(0,-1).some(p=>p.length!==3)||pages.length>1&&pages[pages.length-1].length===0)return null
  const core=v.core===undefined?'unknown':v.core
  if(typeof core!=='string'||!Object.prototype.hasOwnProperty.call(CORE_LABELS,core))return null
  const channel=v.channel===undefined?'neutral':v.channel
  const recording=v.recording===undefined?'unknown':v.recording
  if(typeof channel!=='string'||!CHANNELS.includes(channel as Channel)||typeof recording!=='string'||!Object.prototype.hasOwnProperty.call(RECORD_LABELS,recording))return null
  let timeline:Timeline|null=null
  if(v.timeline!==undefined&&v.timeline!==null){
    if(!seen.has('schedule')||typeof v.timeline!=='object')return null
    const t=v.timeline as Record<string,unknown>
    if(typeof t.date!=='string'||!/^\d{4}-\d{2}-\d{2}$/.test(t.date)||typeof t.mask!=='number'||!Number.isInteger(t.mask)||t.mask<0||t.mask>0xffffff)return null
    timeline={date:t.date,mask:t.mask}
  }
  return {schema:1,style:v.style as HomeStyle,header:v.header,priority:v.priority,pages,core:core as CoreState,channel:channel as Channel,recording:recording as Recording,timeline}
}
export function unavailableFrame(previous?:HomeFrame):HomeFrame {
  return {schema:1,style:previous?.style??'optical',header:'EDITH 미연동',priority:'상태 미확인',core:'unknown',channel:'neutral',recording:'unknown',timeline:null,
    pages:previous?.pages.map(p=>p.map(m=>({id:m.id,value:'미확인'})))??[[{id:'weather',value:'미확인'},{id:'tasks',value:'미확인'},{id:'schedule',value:'미확인'}]]}
}

export function timelineProjection(frame:HomeFrame,now:Date):{selected:boolean;mask:number|null}{
  const selected=frame.style!=='information'&&frame.pages.some(p=>p.some(m=>m.id==='schedule'))
  const date=Number.isFinite(now.getTime())?String(now.getFullYear()).padStart(4,'0')+'-'+two(now.getMonth()+1)+'-'+two(now.getDate()):''
  return {selected,mask:selected&&frame.timeline?.date===date?frame.timeline.mask:null}
}
