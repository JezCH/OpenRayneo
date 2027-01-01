// SPDX-License-Identifier: Apache-2.0
import {Column,Row,Stack,Text,Space,Image,UIScene,KeyEvent,appContext,state,timers,type InputEvent,type UI,type State} from 'rapp'
import {METRICS,CORE_LABELS,RECORD_LABELS,clockSnapshot,selectView,boundedPage,unavailableFrame,type HomeView,type HomeFrame} from './homeModel.ts'
import {pairing,readHome,linkStatus} from './homeLink.ts'
const INK=0x44ff66,BLACK=0x000000,MID=0x2ca544
const update=<T extends string|number>(leaf:{get():T;set(v:T):void},value:T)=>{if(leaf.get()!==value)leaf.set(value)}
function art(name:string,w:number,h:number):UI{return Image({res:'@icons/'+name+'.svg',fit:'fit'}).style({width:w,height:h})}
class Slot {
  readonly label=state('');readonly value=state('');readonly visible=state<number>(0)
  readonly icon=state('@icons/hud_weather.svg')
  view(size:State<number>):UI {
    return Column({},[
      Row({align:'center'},[
        Image({res:this.icon,fit:'fit'}).style({width:20,height:20}),Space(6),
        Text({str:this.label,maxLines:1}).style({width:120,height:20,fontSize:18,textColor:MID})
      ]).style({width:146,height:20}),
      Text({str:this.value,maxLines:1}).style({width:148,height:24,fontSize:size,textColor:INK})
    ]).style({width:160,height:44,padding:{left:8,right:4},opacity:this.visible})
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
  private readonly metricSize=state<number>(22)
  private readonly channel=state('@icons/hud_channel_neutral.svg')
  private readonly recording=state(RECORD_LABELS.unknown as string)
  private readonly pageVisible=[state<number>(1),state<number>(0),state<number>(0)]
  private readonly pageInk=[state<number>(1),state<number>(0.45),state<number>(0.45)]
  private readonly slots=[new Slot(),new Slot(),new Slot()]
  private readonly coreLabel=state(CORE_LABELS.unknown)
  private readonly coreLight=state<number>(0.55)
  private readonly optical=state<number>(1)
  private readonly information=state<number>(0)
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
    update(this.metricSize,this.frame.style==='information'?24:22)
    update(this.channel,'@icons/hud_channel_'+this.frame.channel+'.svg')
    update(this.recording,RECORD_LABELS[this.frame.recording])
    this.pageVisible.forEach((leaf,i)=>update(leaf,i<this.frame.pages.length?1:0))
    this.pageInk.forEach((leaf,i)=>update(leaf,i===this.page?1:0.45))
    const items=this.frame.pages[this.page]
    this.slots.forEach((slot,i)=>{
      const item=items[i]
      update(slot.label,item?METRICS[item.id]:'')
      update(slot.value,item?.value??'')
      update(slot.icon,'@icons/hud_'+(item?.id??'weather')+'.svg')
      update(slot.visible,item?1:0)
    })
    update(this.pageLabel,(this.page+1)+'/'+this.frame.pages.length)
    update(this.coreLabel,CORE_LABELS[this.frame.core])
    update(this.coreLight,this.frame.core==='request'||this.frame.core==='approval'?1:this.frame.core==='configured'?0.82:0.55)
    update(this.optical,this.view==='overview'&&this.frame.style!=='information'?1:0)
    update(this.information,this.view==='overview'&&this.frame.style==='information'?1:0)
    update(this.quiet,this.view==='quiet'?1:0)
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
      Space(8),Text({str:'EDITH / 개인 단말',maxLines:1}).style({width:172,height:24,fontSize:18,textColor:BLACK}),
      Space(34),Text({str:this.header,maxLines:1,align:'end'}).style({width:286,height:24,fontSize:18,textColor:INK}),Space(8)
    ]).style({width:508,height:24})
  }
  private channelStrip():UI {
    return Stack({gravity:'topStart'},[
      Image({res:this.channel,fit:'fit'}).style({width:508,height:40}),
      Row({align:'center'},[
        Space(8),Image({res:'@icons/hud_core.svg',fit:'fit'}).style({width:48,height:32,opacity:this.coreLight}),Space(8),
        Column({},[
          Text({str:this.coreLabel,maxLines:1}).style({width:284,height:18,fontSize:18,textColor:MID}),
          Text({str:this.priority,maxLines:1}).style({width:284,height:22,fontSize:20,textColor:INK})
        ]).style({width:284,height:40}),Space(16),
        Text({str:this.recording,maxLines:1,align:'center',gravity:'center'}).style({width:136,height:40,fontSize:18,textColor:INK}),Space(8)
      ]).style({width:508,height:40})
    ]).style({width:508,height:40})
  }
  private dates():UI {
    return Column({justify:'center'},[
      Text({str:this.date,maxLines:1}).style({width:142,height:32,fontSize:28,textColor:INK}),
      Text({str:this.weekday,maxLines:1}).style({width:142,height:26,fontSize:18,textColor:MID})
    ]).style({width:142,height:64})
  }
  private mainClock(information:boolean):UI {
    return Row({align:'center'},[
      Space(12),Text({str:this.time,maxLines:1}).style({width:290,height:64,fontSize:information?52:48,textColor:INK}),
      Space(48),this.dates(),Space(16)
    ]).style({width:508,height:64})
  }
  private pageMark(i:number):UI {
    return Column({justify:'center'},[
      Column({},[]).style({width:14,height:4,background:INK,opacity:this.pageInk[i]})
    ]).style({width:20,height:20,opacity:this.pageVisible[i]})
  }
  private briefing():UI {
    return Column({},[
      Row({align:'center'},[
        Space(10),Text({str:'오늘 브리핑',maxLines:1}).style({width:190,height:20,fontSize:18,textColor:INK}),
        Space(121),this.pageMark(0),this.pageMark(1),this.pageMark(2),
        Space(13),Text({str:this.pageLabel,maxLines:1,align:'end'}).style({width:100,height:20,fontSize:18,textColor:INK}),Space(14)
      ]).style({width:508,height:20}),
      Row({},[this.slots[0].view(this.metricSize),Space(14),this.slots[1].view(this.metricSize),Space(14),this.slots[2].view(this.metricSize)]).style({width:508,height:44})
    ]).style({width:508,height:64})
  }
  private normal(information:boolean):UI {
    return Stack({gravity:'topStart'},[
      art(information?'hud_information':'hud_optical',540,220),
      Column({},[
        this.top(),Space(4),this.mainClock(information),Space(4),this.briefing(),Space(4),this.channelStrip()
      ]).style({width:540,height:220,padding:{left:16,right:16,top:8,bottom:8}})
    ]).style({width:540,height:220,opacity:information?this.information:this.optical})
  }
  private minimal():UI {
    return Stack({gravity:'topStart'},[
      art('hud_quiet',540,220),
      Column({},[
        this.top(),Space(4),
        Text({str:this.time,align:'center',gravity:'center',maxLines:1}).style({width:508,height:80,fontSize:56,textColor:INK}),
        Text({str:this.quietDate,align:'center',gravity:'center',maxLines:1}).style({width:508,height:36,fontSize:20,textColor:MID}),
        Space(20),this.channelStrip()
      ]).style({width:540,height:220,padding:{left:16,right:16,top:8,bottom:8}})
    ]).style({width:540,height:220,opacity:this.quiet})
  }
  protected override buildContent():UI {
    return Stack({gravity:'topStart'},[this.normal(false),this.normal(true),this.minimal()]).style({width:540,height:220,background:BLACK})
      .onDispose(()=>this.dispose())
  }
}
