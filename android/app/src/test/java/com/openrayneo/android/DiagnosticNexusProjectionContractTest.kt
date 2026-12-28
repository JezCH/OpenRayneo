package com.openrayneo.android
import org.junit.Assert.*
import org.junit.Test

/** Synthetic fixed-grammar producer snapshots, not reconstructed user events.
 * Exercise the actual report projection, not just presence of arbitrary sample strings. */
class DiagnosticNexusProjectionContractTest {
 @Test fun structuralFloodPreservesReadableCurrentStateAndNativeCaptureBoundary() {
   val t=DiagnosticTimeline()
   var at=1000L
   val flood=listOf("link-lifecycle","link-ingress","link-peer","link-phase","link-presence","native-gate","hint-result","voice-delivery","recording-failure","route-provider","navigation-result","navigation-handoff","navigation-wire","navigation-reply","navigation-schema")
   repeat(40) { i -> flood.forEach { t.add(at++,it,"synthetic progress=$i") } }
   val before=linkedMapOf(
     "connection" to "link=CONNECTING disconnecting=false foreground=true readback=PENDING mic=null",
     "audio" to "phase=WAITING_PACKET firstPacket=false firstPCM=false dropped=false error=false",
     "display" to "owner=APP phase=STARTING written=false error=false",
     "caption" to "active=true caption=true partial=false final=false asrStarted=true retries=0 media=IDLE mediaSamples=0 mediaDropped=0 mediaHeard=false mediaFinal=-1",
     "recording" to "running=true stopping=false modelReady=true decoded=false activeRecord=true transcriptOnly=true error=false firstFinalMs=-1",
     "navigation" to "prepared=true calculating=false waiting=true accepted=null ready=null closing=null guidanceWrite=false hudFrame=false mapCommit=false",
     "ai" to "phoneRunning=false computerRunning=false voicePending=true hintPending=false stream=false preview=false answerPresent=false",
     "record-sync" to "failure=NONE exchangeFailed=true audioFailed=false",
     "agent-endpoint" to "failure=LISTENER_FAILED",
     "record-migration" to "previewFailed=true transferFailed=false")
   val after=linkedMapOf(
     "connection" to "link=FULL disconnecting=false foreground=true readback=VERIFIED mic=true",
     "audio" to "phase=RECEIVING firstPacket=true firstPCM=true dropped=false error=false",
     "display" to "owner=APP phase=READY written=true error=false",
     "caption" to "active=true caption=true partial=true final=true asrStarted=true retries=0 media=IDLE mediaSamples=0 mediaDropped=0 mediaHeard=false mediaFinal=-1",
     "recording" to "running=true stopping=false modelReady=true decoded=true activeRecord=true transcriptOnly=true error=false firstFinalMs=350",
     "navigation" to "prepared=true calculating=false waiting=false accepted=true ready=true closing=false guidanceWrite=true hudFrame=true mapCommit=false",
     "ai" to "phoneRunning=false computerRunning=false voicePending=false hintPending=false stream=false preview=false answerPresent=true",
     "record-sync" to "failure=NONE exchangeFailed=false audioFailed=false",
     "agent-endpoint" to "failure=NONE",
     "record-migration" to "previewFailed=false transferFailed=false")
   val scope = "serviceEpoch=1 g=1 spp=1 auth=true ready=true"
   val epoch = "0123456789abcdef0123456789abcdef"
   fun samples(values:Map<String,String>)=values.forEach { (cat,detail) ->
      t.add(at++,cat,NexusTimeline.scopedSnapshot(cat,detail,true,epoch,scope),true)
   }
   samples(before)
   val boundaries=listOf(
     "wire-0x13" to "rx=SPP type=1 mode=0 version=1 code=1",
     "display-wire" to "write 0x13 type=2 success=true",
     "display-wire" to "first matching audio packet source=SPP bytes=240",
     "display-wire" to "subtitle-close peer-terminal reason=1 source=SPP",
     "native-menu-17" to "세션 시작")
   boundaries.forEach { (cat,detail)->t.add(at++,cat,detail) }
   samples(after)
   repeat(40) { i -> flood.forEach { t.add(at++,it,"synthetic later=$i") } }
   val export=t.windowSummary()+"\n"+DiagnosticIncidentJournal().export()+t.entries().joinToString("\n")
   val view=checkNotNull(NexusTimeline.read(export))
   val lanes=NexusTimeline.Lane.entries.filter{it!=NexusTimeline.Lane.MEDIA_END}
   val retainedBoundaries=boundaries.count { (cat,detail)->t.entries().any{it.endsWith(" | $cat | $detail")} }
   println("retained=${view.retained} transitions=${view.transitions} lanes=${view.events.map{it.lane}.toSet().size} malformed=${view.malformed} ignored=${view.ignored} boundaries=$retainedBoundaries/${boundaries.size} changed=${view.events.count{it.previous!=null}}")
   assertEquals(400,view.retained)
   assertEquals(0,view.malformed)
   assertEquals(lanes.size*2,view.transitions)
   assertEquals(lanes.toSet(),view.events.map{it.lane}.toSet())
   assertEquals(lanes.size,view.events.count{it.previous!=null})
   assertEquals(boundaries.size,retainedBoundaries)
   assertTrue(t.droppedTotal()>0)
 }
}
