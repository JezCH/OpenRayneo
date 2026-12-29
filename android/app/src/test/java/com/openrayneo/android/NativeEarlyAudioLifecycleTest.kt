package com.openrayneo.android
import org.junit.Assert.*
import org.junit.Test

class NativeEarlyAudioLifecycleTest {
 private class E(val hint:Boolean) {
   val sid="early-overflow"
   val protocol=if(hint)0x17 else 0x13
   val page=PageSession(1,PageMode.PROMPT,PagePhase.STARTING,PageContent("caption",""),
     nativeSubtitle=if(hint)null else NativeSubtitleStart(sid,"classic","ko-KR","","ahead"),
     nativeHint=if(hint)NativeHintStart(sid,"auto","","ahead",mode="classic") else null)
   val signals=mutableListOf<PageSignal>()
   val audio=mutableListOf<ByteArray>()
   val scheduled=mutableListOf<Runnable>()
   val writes=mutableListOf<Triple<ByteArray,()->Boolean,(Result<Unit>)->Unit>>()
   val display=GlassesDisplay({bytes,claim,done->writes.add(Triple(bytes,claim,done))},
      {task,_->scheduled.add(task)},{scheduled.remove(it)},{},{_,signal->signals.add(signal)},
      {_,packet->audio.add(packet)},{fail(it)})
   init{display.start(page)}
   fun pcm(seq:Int,n:Int,peer:String=sid){
     display.receive(ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(protocol,1,4,
     """{"sid":"$peer","seq":$seq}""",ByteArray(n){seq.toByte()})).single(),"SPP")
   }
   fun terminal(){display.receive(ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(protocol,1,3,
       """{"sid":"$sid","reason_code":1}""")).single(),"SPP")}
   fun fill(byteLimit:Boolean):Int {
     val count=if(byteLimit)8 else 16
     val bytes=if(byteLimit)4096 else 1
     for(seq in 1..count)pcm(seq,bytes)
     pcm(count,bytes)
     pcm(count+1,1,"unrelated-sid")
     assertTrue(signals.isEmpty());assertTrue(audio.isEmpty())
     return count
   }
 }
 private fun overflow(hint:Boolean,byteLimit:Boolean){
   val e=E(hint);val count=e.fill(byteLimit);val reply=e.writes.single()
   assertTrue(reply.second())
   e.pcm(count+1,1)
   assertTrue("a new over-capacity packet must fail instead of accepting a truncated prefix",e.signals.singleOrNull() is PageSignal.Failed)
   val failed=e.signals.single() as PageSignal.Failed
   assertTrue(failed.message.contains("음성 수신 한도 초과"))
   assertTrue(e.scheduled.isEmpty());assertFalse(reply.second())
   reply.third(Result.success(Unit))
   assertTrue(e.audio.isEmpty());assertEquals(1,e.signals.size)
   e.pcm(count+2,1);assertEquals(1,e.signals.size)
   // The existing coordinator must release only after the exact peer terminal, not a write acknowledgment.
   val s=GlassesState(intent=if(hint)DisplayIntent.PromptStandby else DisplayIntent.Translation,
       link=LinkState(LinkPhase.FULL),session=e.page)
   val closing=GlassesCoordinator.reduce(s,GlassesEvent.SessionSignal(e.page.id,failed))
   assertEquals(PagePhase.CLOSING,closing.state.session?.phase)
   assertTrue(closing.state.session?.failureCloseRequiresPeer==true)
   assertTrue(closing.effects.contains(GlassesEffect.ClosePage(e.page.id)))
   e.display.stop(e.page.id,requirePeerClose=true)
   val close=e.writes.last();assertTrue(close.second());close.third(Result.success(Unit))
   assertEquals(1,e.signals.size)
   e.terminal()
   val terminal=e.signals.last() as PageSignal.Closed
   assertTrue(terminal.peerConfirmed)
   val done=GlassesCoordinator.reduce(closing.state,GlassesEvent.SessionSignal(e.page.id,terminal))
   assertNull(done.state.session);assertEquals(DisplayIntent.Idle,done.state.intent)
 }
 private fun atCapacity(hint:Boolean,byteLimit:Boolean){
   val e=E(hint);val count=e.fill(byteLimit);val reply=e.writes.single()
   assertTrue(reply.second());reply.third(Result.success(Unit))
   assertEquals((1..count).toList(),e.audio.map{it.first().toInt()})
   assertTrue(e.signals.any{it is PageSignal.AudioAwaitingPeer});assertFalse(e.signals.any{it is PageSignal.Failed})
   e.pcm(count,1);assertEquals(count,e.audio.size)
 }
 @Test fun subtitleCountOverflow()=overflow(false,false)
 @Test fun subtitleBytesOverflow()=overflow(false,true)
 @Test fun hintCountOverflow()=overflow(true,false)
 @Test fun hintBytesOverflow()=overflow(true,true)
 @Test fun subtitleExactCount()=atCapacity(false,false)
 @Test fun subtitleExactBytes()=atCapacity(false,true)
 @Test fun hintExactCount()=atCapacity(true,false)
 @Test fun hintExactBytes()=atCapacity(true,true)
}
