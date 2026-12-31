// SPDX-License-Identifier: Apache-2.0
import {Column,Row,Stack,Text,Space,UIScene,KeyEvent,appContext,state,timers,type InputEvent,type UI,type State} from 'rapp'
import {HUD,METRICS,clockSnapshot,selectView,boundedPage,clockFont,valueFont,unavailableFrame,type HomeView,type HomeFrame} from './homeModel.ts'
import {pairing,readHome,linkStatus} from './homeLink.ts'
const INK=0x44ff66,BLACK=0x000000,DIM=0x174f22,MID=0x2ca544
const update=<T extends string|number>(leaf:{get():T;set(v:T):void},value:T)=>{if(leaf.get()!==value)leaf.set(value)}
function rule(w:number,h:number,color:number):UI{return Column({},[]).style({width:w,height:h,background:color})}
class Slot {
  readonly label=state('');readonly value=state('');readonly visible=state<number>(0)
  view(size:State<number>):UI {
    // State<number> is passed by caller directly to the fontSize prop below.
    return Column({},[
      rule(160,2,DIM),Space(2),
      Text({str:this.label,maxLines:1}).style({width:160,height:25,fontSize:18,textColor:MID}),
      Text({str:this.value,maxLines:1}).style({width:160,height:36,fontSize:size,textColor:INK})
    ]).style({width:160,height:65,opacity:this.visible})
  }
}
export class EdithHomeScene extends UIScene {
  private frame:HomeFrame=unavailableFrame()
  private view:HomeView='overview'
  private page=0
  private readonly time=state('--:--')
  private readonly date=state('날짜 미확인')
  private readonly weekday=state('시간 미확인')
  private readonly quietDate=state('')
  private readonly header=state('EDITH 미연동')
  private readonly priority=state('상태 미확인')
  private readonly pageLabel=state('1/1')
  private readonly width=state<number>(1)
  private readonly barOpacity=state<number>(0)
  private readonly clockSize=state<number>(48)
  private readonly metricSize=state<number>(24)
  private readonly slots=[new Slot(),new Slot(),new Slot()]
  private readonly overview=state<number>(1)
  private readonly quiet=state<number>(0)
  private timer:unknown=null
  private closed=false
  private visible=false
  private releaseVisibility:(()=>void)|null=null
  private epoch=0
  private pairingRevision=-1
  private lastPoll=0
  private busy=false
  private render():void {
    this.page=boundedPage(this.page,this.frame)
    update(this.header,this.frame.header);update(this.priority,this.frame.priority)
    update(this.clockSize,clockFont(this.frame.style));update(this.metricSize,valueFont(this.frame.style))
    const items=this.frame.pages[this.page]
    this.slots.forEach((slot,i)=>{
      const item=items[i]
      update(slot.label,item?METRICS[item.id]:'')
      update(slot.value,item?.value??'')
      update(slot.visible,item?1:0)
    })
    update(this.pageLabel,(this.page+1)+'/'+this.frame.pages.length)
    update(this.overview,this.view==='overview'?1:0);update(this.quiet,this.view==='quiet'?1:0)
  }
  private setFrame(frame:HomeFrame):void {
    if(this.frame.style!==frame.style)this.view=frame.style==='quiet'?'quiet':'overview'
    this.frame=frame;this.render()
  }
  private tick():void {
    if(this.closed||!this.visible)return
    const v=clockSnapshot(new Date())
    update(this.time,v.time);update(this.date,v.date);update(this.weekday,v.day)
    update(this.quietDate,v.date+' '+v.day)
    update(this.width,Math.max(1,v.elapsedWidth));update(this.barOpacity,v.elapsedWidth===0?0:1)
    const current=pairing()
    if(current.revision!==this.pairingRevision){
      this.pairingRevision=current.revision;this.lastPoll=0
      this.setFrame(unavailableFrame());this.page=0;this.render()
    }
    if(!current.token||this.busy||Date.now()-this.lastPoll<3000)return
    this.lastPoll=Date.now();this.busy=true
    const epoch=this.epoch
    void readHome(current.token).then(result=>{
      if(this.closed||!this.visible||epoch!==this.epoch||current.revision!==pairing().revision)return
      this.setFrame(result??unavailableFrame(this.frame))
      linkStatus.set(result?'EDITH 설정·상태 수신됨':'EDITH 개발 연결 미확인')
    }).finally(()=>{this.busy=false})
  }
  private stopTick():void {
    this.visible=false;this.epoch++
    if(this.timer!==null){timers.clearInterval(this.timer);this.timer=null}
    this.setFrame(unavailableFrame(this.frame))
  }
  private startTick():void {
    if(this.closed)return
    this.visible=true;this.lastPoll=0;this.tick()
    if(this.timer===null)this.timer=timers.setInterval(()=>this.tick(),1000)
  }
  private dispose():void {
    if(this.closed)return
    this.closed=true;this.stopTick();this.releaseVisibility?.();this.releaseVisibility=null
  }
  protected override onCreate():void {
    super.onCreate();this.closed=false
    this.releaseVisibility=appContext.onSceneVisibilityChanged(change=>{
      if(change.target!=='glasses')return
      if(change.visible)this.startTick();else this.stopTick()
    })
    this.container.registerSceneCleanup(()=>this.dispose())
    this.render();this.startTick()
  }
  protected override onInputEvent(event:InputEvent):void {
    if(!(event instanceof KeyEvent)||![13,37,39].includes(event.code))return super.onInputEvent(event)
    if(event.repeat||this.closed)return
    const before=this.view
    this.view=selectView(this.view,event.code,event.repeat)
    if(before==='overview'&&event.code!==13)this.page=boundedPage(this.page+(event.code===39?1:-1),this.frame)
    this.render()
  }
  private top():UI {
    return Row({align:'center'},[
      Row({align:'center'},[rule(4,18,INK),Space(10),
        Text({str:'E D I T H',maxLines:1}).style({width:174,height:24,fontSize:20,textColor:INK})
      ]).style({width:262,height:24}),
      Text({str:this.header,maxLines:1}).style({width:246,height:24,fontSize:18,textColor:MID})
    ]).style({width:508,height:24})
  }
  private bottom():UI {
    return Row({align:'center'},[
      Text({str:this.priority,maxLines:1}).style({width:402,height:24,fontSize:18,textColor:INK}),
      Space(38),Text({str:this.pageLabel,maxLines:1,align:'center'}).style({width:68,height:24,fontSize:18,textColor:MID})
    ]).style({width:508,height:24})
  }
  private normal():UI {
    return Column({},[
      this.top(),Space(2),rule(508,2,DIM),Space(4),
      Row({align:'center'},[
        Text({str:this.time,maxLines:1}).style({width:294,height:60,fontSize:this.clockSize,textColor:INK}),
        Space(10),rule(2,55,DIM),Space(16),
        Column({},[
          Text({str:this.date,maxLines:1}).style({width:186,height:32,fontSize:26,textColor:INK}),
          Text({str:this.weekday,maxLines:1}).style({width:186,height:25,fontSize:18,textColor:MID})
        ]).style({width:186,height:60})
      ]).style({width:508,height:60}),Space(3),
      Stack({gravity:'topStart'},[Column({},[]).style({width:this.width,height:3,background:INK,opacity:this.barOpacity})]).style({width:508,height:3,background:DIM}),
      Space(10),
      Row({},[this.slots[0].view(this.metricSize),Space(12),this.slots[1].view(this.metricSize),Space(12),this.slots[2].view(this.metricSize)]).style({width:508,height:65}),
      Space(3),rule(508,1,DIM),Space(3),this.bottom()
    ]).style({width:540,height:220,padding:{left:16,right:16,top:8,bottom:8},opacity:this.overview})
  }
  private minimal():UI {
    return Column({},[
      this.top(),Space(2),rule(508,2,DIM),Space(18),
      Text({str:this.time,align:'center',gravity:'center',maxLines:1}).style({width:508,height:84,fontSize:56,textColor:INK}),
      Space(2),Text({str:this.quietDate,align:'center',gravity:'center',maxLines:1}).style({width:508,height:28,fontSize:20,textColor:MID}),
      Space(16),rule(508,1,DIM),Space(3),this.bottom()
    ]).style({width:540,height:220,padding:{left:16,right:16,top:8,bottom:8},opacity:this.quiet})
  }
  protected override buildContent():UI {
    return Stack({gravity:'topStart'},[this.normal(),this.minimal()]).style({width:540,height:220,background:BLACK})
      .onDispose(()=>this.dispose())
  }
}
