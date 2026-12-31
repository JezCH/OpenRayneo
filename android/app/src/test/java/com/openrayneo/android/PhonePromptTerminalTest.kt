package com.openrayneo.android
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class PhonePromptTerminalTest {
    private class Fixture(val key:String = "standby") {
        val page = PageSession(1, PageMode.PROMPT, PagePhase.STARTING, if (key == "standby") PageContent("standby","OpenRayneo","실시간 힌트 준비됨") else PageContent("blank","　","　"))
        var state = GlassesState(intent=if (key == "standby") DisplayIntent.PromptStandby else DisplayIntent.BlankPrompt, link=LinkState(LinkPhase.FULL),session=page)
        val writes=mutableListOf<Triple<ByteArray,()->Boolean,(Result<Unit>)->Unit>>()
        val tasks=mutableListOf<Runnable>()
        val signals=mutableListOf<PageSignal>()
        val effects=mutableListOf<GlassesEffect>()
        val display=GlassesDisplay({b,g,d->writes.add(Triple(b,g,d))},{t,_->tasks.add(t)},{tasks.remove(it)},{},
            {id,s->signals.add(s); val t=GlassesCoordinator.reduce(state,GlassesEvent.SessionSignal(id,s));state=t.state;effects.addAll(t.effects)},{_,_->},{fail(it)})
        init { display.start(page) }
        val sid:String get()=JSONObject(ProtocolCodec.StreamDecoder().append(writes.first().first).single().decodedMessage.json!!).getString("sid")
        fun peer(type:Int, body:String, otherSid:String=sid, protocol:Int=0x17){
            display.receive(ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(protocol,1,type,
                """{"sid":"$otherSid",$body}""")).single(),"SPP")
        }
        fun accept(){writes.first().third(Result.success(Unit));peer(2,""" "code":1 """)}
        fun ready(){accept();val t=tasks.toList();tasks.clear();t.forEach{it.run()};writes.last().third(Result.success(Unit));assertNotNull(state.session?.writtenContent);assertEquals(PagePhase.READY,state.session?.phase)}
        fun close(reason:Int=1){peer(3,""" "reason_code":$reason """)}
    }
    @Test fun matchedWrittenStandbyIsNormalAndCanExplicitlyReselect(){
        val f=Fixture();f.ready();f.close();assertNull(f.state.error);assertNull(f.state.session)
        assertEquals(DisplayOwnership.YIELDED,f.state.ownership);assertTrue(f.state.canSelectPhoneCaption(false))
        assertFalse(f.state.canSelectPhoneCaption(true));assertFalse(f.effects.any{it is GlassesEffect.StartPage})
        val selected=GlassesCoordinator.reduce(f.state,GlassesEvent.ReselectAfterNativeHint)
        assertEquals(DisplayOwnership.APP,selected.state.ownership);assertNull(selected.state.session)
        assertFalse(selected.effects.any{it is GlassesEffect.StartPage})
    }
    @Test fun beforeAcceptedRemainsError(){val f=Fixture();f.close();assertNotNull(f.state.error);assertFalse(f.state.canSelectPhoneCaption(false))}
    @Test fun acceptedButNotWrittenRemainsError(){val f=Fixture();f.accept();f.close();assertNotNull(f.state.error);assertFalse(f.state.canSelectPhoneCaption(false))}
    @Test fun nonNormalReasonRemainsError(){val f=Fixture();f.ready();f.close(3);assertNotNull(f.state.error);assertFalse(f.state.canSelectPhoneCaption(false))}
    @Test fun mismatchedSidAndProtocolCannotClose(){val f=Fixture();f.ready();val count=f.signals.size;f.peer(3,""" "reason_code":1 ""","old");f.peer(3,""" "reason_code":1 """,protocol=0x13);assertEquals(count,f.signals.size);assertNotNull(f.state.session)}
    @Test fun externalActivityRevokesReselection(){val f=Fixture();f.ready();f.close();val next=GlassesCoordinator.reduce(f.state,GlassesEvent.ExternalPage("external")).state;assertFalse(next.canSelectPhoneCaption(false))}
    @Test fun otherPromptKeyIsNotStandby(){val f=Fixture("blank");f.ready();f.close();assertNotNull(f.state.error);assertFalse(f.state.canSelectPhoneCaption(false))}
    @Test fun newerUnwrittenAnswerCannotBeClassifiedAsStandby(){val f=Fixture();f.ready();f.display.update(f.page.id,PageContent("answer","new"));f.close();assertNotNull(f.state.error);assertFalse(f.state.canSelectPhoneCaption(false))}
}
