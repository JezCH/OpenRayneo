// SPDX-License-Identifier: Apache-2.0
import {Column,Row,Stack,Text,Space,Image,UIScene,KeyEvent,appContext,state,timers,type InputEvent,type UI,type State} from 'rapp'
import {METRICS,RECORD_LABELS,channelHeading,timelineProjection,clockSnapshot,selectView,boundedPage,clockFont,valueFont,unavailableFrame,type HomeView,type HomeFrame} from './homeModel.ts'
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
  private readonly channelTitle=state('통신 / AI 미확인')
  private readonly timelineOn=state<number>(0)
  private readonly timelineOff=state<number>(1)
  private readonly timelineKnown=state<number>(0)
  private readonly timelineUnknown=state<number>(1)
  private readonly hourBars=Array.from({length:24},()=>state<number>(0))
  private renderTimeline(now:Date):void {
    const p=timelineProjection(this.frame,now)
    update(this.timelineOn,p.selected?1:0);update(this.timelineOff,p.selected?0:1)
    update(this.timelineKnown,p.mask===null?0:1);update(this.timelineUnknown,p.mask===null?1:0)
    this.hourBars.forEach((bar,i)=>update(bar,p.mask!==null&&(p.mask&(1<<i))!==0?1:0))
  }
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
    this.renderTimeline(new Date())
    update(this.header,this.frame.header);update(this.priority,this.frame.priority)
    update(this.metricSize,valueFont(this.frame.style))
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
    update(this.channelTitle,channelHeading(this.frame.core,this.frame.priority))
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
    const now=new Date()
    const v=clockSnapshot(now)
    this.renderTimeline(now)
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
        Space(28),
        Column({},[
          Text({str:this.channelTitle,maxLines:1}).style({width:320,height:18,fontSize:16,textColor:MID}),
          Text({str:this.priority,maxLines:1}).style({width:320,height:22,fontSize:22,textColor:INK})
        ]).style({width:320,height:40}),Space(16),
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
  private hourCell(i:number):UI {
    return Column({},[
      Space(3),Stack({gravity:'topStart'},[
        Column({},[Space(7),Column({},[]).style({width:7,height:6,background:0x174f22})]).style({width:7,height:13}),
        Column({},[]).style({width:7,height:13,background:INK,opacity:this.hourBars[i]})
      ]).style({width:7,height:13}),
      Space(2),Column({},[]).style({width:7,height:2,background:MID,opacity:i%6===0?1:0})
    ]).style({width:9,height:22})
  }
  private timeline():UI {
    return Stack({gravity:'topStart'},[
      Row({align:'center'},[
        Text({str:'일정 24h',maxLines:1}).style({width:74,height:22,fontSize:14,textColor:INK}),
        Row({},[this.hourCell(0),this.hourCell(1),this.hourCell(2),this.hourCell(3),this.hourCell(4),this.hourCell(5),this.hourCell(6),this.hourCell(7),this.hourCell(8),this.hourCell(9),this.hourCell(10),this.hourCell(11),this.hourCell(12),this.hourCell(13),this.hourCell(14),this.hourCell(15),this.hourCell(16),this.hourCell(17),this.hourCell(18),this.hourCell(19),this.hourCell(20),this.hourCell(21),this.hourCell(22),this.hourCell(23)]).style({width:216,height:22})
      ]).style({width:290,height:22,opacity:this.timelineKnown}),
      Text({str:'일정 도식 미확인',maxLines:1}).style({width:290,height:22,fontSize:16,textColor:MID,opacity:this.timelineUnknown})
    ]).style({width:290,height:22})
  }
  private opticalClock():UI {
    return Stack({gravity:'topStart'},[
      Text({str:this.time,maxLines:1}).style({width:290,height:64,fontSize:clockFont('optical'),textColor:INK,opacity:this.timelineOff}),
      Column({},[
        Text({str:this.time,maxLines:1}).style({width:290,height:42,fontSize:40,textColor:INK}),this.timeline()
      ]).style({width:290,height:64,opacity:this.timelineOn})
    ]).style({width:290,height:64})
  }
  private mainClock(information:boolean):UI {
    return Row({align:'center'},[
      Space(12),information?Text({str:this.time,maxLines:1}).style({width:290,height:64,fontSize:clockFont('information'),textColor:INK}):this.opticalClock(),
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
