// SPDX-License-Identifier: Apache-2.0
import { Column, Row, Stack, Text, Space, UIScene, KeyEvent, appContext, state, timers,
  type InputEvent, type UI } from 'rapp'
import { HUD, clockSnapshot, selectView, type HomeView } from './homeModel.ts'

const INK = 0x44ff66
const BLACK = 0x000000
const DIM = 0x174f22
const MID = 0x2ca544
const update = <T extends number | string>(leaf: {get():T;set(value:T):void}, value:T) => {
  if (leaf.get() !== value) leaf.set(value)
}
function rule(w:number, h:number, color:number): UI {
  return Column({}, []).style({width:w,height:h,background:color})
}

/** Native SDK scene (not an Android phone preview). The official host owns rendering.
 * All UI leaves use observed local time or an explicit unavailable label. */
export class EdithHomeScene extends UIScene {
  private view: HomeView = 'overview'
  private readonly time = state('--:--')
  private readonly date = state('날짜 미확인')
  private readonly weekday = state('시간 미확인')
  private readonly width = state<number>(1)
  private readonly barOpacity = state<number>(0)
  private readonly overview = state<number>(1)
  private readonly quiet = state<number>(0)
  private timer: unknown = null
  private closed = false
  private releaseVisibility: (() => void) | null = null

  private tick(): void {
    if (this.closed) return
    const value = clockSnapshot(new Date())
    update(this.time, value.time)
    update(this.date, value.date)
    update(this.weekday, value.day)
    update(this.width, Math.max(1, value.elapsedWidth))
    update(this.barOpacity, value.elapsedWidth === 0 ? 0 : 1)
  }

  private stopTick(): void {
    if (this.timer !== null) { timers.clearInterval(this.timer); this.timer = null }
  }
  private startTick(): void {
    if (this.closed) return
    this.tick()
    if (this.timer === null) this.timer = timers.setInterval(() => this.tick(), 1000)
  }
  private dispose(): void {
    if (this.closed) return
    this.closed = true
    this.stopTick()
    this.releaseVisibility?.()
    this.releaseVisibility = null
  }

  protected override onCreate(): void {
    super.onCreate()
    this.closed = false
    this.releaseVisibility = appContext.onSceneVisibilityChanged(change => {
      if (change.target !== 'glasses') return
      if (change.visible) this.startTick()
      else this.stopTick()
    })
    this.container.registerSceneCleanup(() => this.dispose())
    this.startTick()
  }

  protected override onInputEvent(event: InputEvent): void {
    if (!(event instanceof KeyEvent)) return super.onInputEvent(event)
    if (![13,37,39].includes(event.code)) return super.onInputEvent(event)
    if (event.repeat || this.closed) return
    this.view = selectView(this.view,event.code,event.repeat)
    update(this.overview, this.view === 'overview' ? 1 : 0)
    update(this.quiet, this.view === 'quiet' ? 1 : 0)
  }

  // Overview: visible native geometry, not Unicode pseudo-icons. Fixed 508 x 204 safe-area.
  private overviewContent(): UI {
    return Column({justify:'between'},[
      Row({align:'center',justify:'between'},[
        Row({align:'center'},[
          rule(4,20,INK), Space(10),
          Text({str:'E D I T H',maxLines:1}).style({width:172,height:24,fontSize:20,textColor:INK})
        ]).style({width:190,height:26}),
        Text({str:'HOME / 01',align:'end',maxLines:1}).style({width:154,height:24,fontSize:18,textColor:MID})
      ]).style({width:HUD.innerWidth,height:28}),
      rule(HUD.innerWidth,2,DIM),
      Row({align:'center'},[
        Column({justify:'center'},[
          Text({str:this.time,maxLines:1}).style({width:294,height:72,fontSize:60,textColor:INK}),
          Text({str:'휴대폰 현재 시각',maxLines:1}).style({width:294,height:25,fontSize:18,textColor:MID})
        ]).style({width:294,height:104}),
        Space(12),rule(2,90,DIM),Space(12),
        Column({justify:'center'},[
          Text({str:this.date,maxLines:1}).style({width:188,height:42,fontSize:30,textColor:INK}),
          Text({str:this.weekday,maxLines:1}).style({width:188,height:28,fontSize:20,textColor:INK}),
          Text({str:'오늘',maxLines:1}).style({width:188,height:24,fontSize:18,textColor:MID})
        ]).style({width:188,height:104})
      ]).style({width:HUD.innerWidth,height:104}),
      Stack({gravity:'topStart'},[
        Column({},[]).style({width:this.width,height:4,background:INK,opacity:this.barOpacity})
      ]).style({width:HUD.innerWidth,height:4,background:DIM}),
      Row({align:'center',justify:'between'},[
        Text({str:'EDITH 데이터 미연동',maxLines:1}).style({width:270,height:26,fontSize:18,textColor:MID}),
        Text({str:'누름: 간결 보기',align:'end',maxLines:1}).style({width:226,height:26,fontSize:18,textColor:INK})
      ]).style({width:HUD.innerWidth,height:28})
    ]).style({width:HUD.width,height:HUD.height,padding:{left:HUD.x,right:HUD.x,top:HUD.y,bottom:HUD.y},opacity:this.overview})
  }

  private quietContent(): UI {
    // Same live clock; reduced optical occupation. No hidden service or focus-mode mutation.
    return Column({align:'center',justify:'between'},[
      Row({align:'center',justify:'center'},[
        rule(28,2,DIM),Space(12),
        Text({str:'EDITH',align:'center',maxLines:1}).style({width:104,height:25,fontSize:18,textColor:MID}),
        Space(12),rule(28,2,DIM)
      ]).style({width:HUD.innerWidth,height:30}),
      Text({str:this.time,align:'center',gravity:'center',maxLines:1})
        .style({width:HUD.innerWidth,height:80,fontSize:56,textColor:INK}),
      Text({str:'누름: 홈 보기',align:'center',maxLines:1})
        .style({width:HUD.innerWidth,height:24,fontSize:18,textColor:MID})
    ]).style({width:HUD.width,height:HUD.height,padding:{left:HUD.x,right:HUD.x,top:HUD.y,bottom:HUD.y},opacity:this.quiet})
  }

  protected override buildContent(): UI {
    return Stack({gravity:'topStart'},[this.overviewContent(),this.quietContent()])
      .style({width:HUD.width,height:HUD.height,background:BLACK})
      .onDispose(() => this.dispose())
  }
}
