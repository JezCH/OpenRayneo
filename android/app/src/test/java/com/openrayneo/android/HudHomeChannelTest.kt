// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android
import org.junit.Assert.*
import org.junit.Test
class HudHomeChannelTest {
    @Test fun channelHeadingAvoidsDuplicateAlertButPreservesIndependentAiState() {
        assertEquals("통신 / AI",hudHomeChannelHeading(HudHomeCore.APPROVAL,"AI 승인 대기"))
        assertEquals("통신 / AI",hudHomeChannelHeading(HudHomeCore.APPROVAL,"화면 오류 · 승인 대기"))
        assertEquals("통신 / AI",hudHomeChannelHeading(HudHomeCore.REQUEST,"AI 요청 처리 중"))
        assertEquals("통신 / AI 처리 중",hudHomeChannelHeading(HudHomeCore.REQUEST,"내비 세션"))
        assertEquals("통신 / AI 미확인",hudHomeChannelHeading(HudHomeCore.UNKNOWN,"상태 미확인"))
    }
    @Test fun faultAndApprovalRemainVisibleDuringRecordingAndNavigation() {
        val s=hudHomeChannel(true,true,true,true,true,true,true,HudHomeRecording.RUNNING)
        assertEquals(HudHomeChannel.FAULT,s.tone)
        assertEquals("화면 오류 · 승인 대기",s.message)
    }
    @Test fun approvalOutranksOrdinarySessions() {
        assertEquals(HudHomeChannel.REVIEW,hudHomeChannel(true,false,true,true,true,true,true,HudHomeRecording.RUNNING).tone)
    }
    @Test fun unconnectedDoesNotClaimReadyAndRecoveryIsSeparate() {
        assertEquals(HudHomeChannel.NEUTRAL,hudHomeChannel(false,false,false,false,true,true,true,HudHomeRecording.IDLE).tone)
        assertEquals(HudHomeChannel.REVIEW,hudHomeChannel(true,false,false,false,false,false,false,HudHomeRecording.RECOVERING).tone)
    }
    @Test fun unknownSnapshotClearsIndependentStatus() {
        val f=HudHomeFrame(HudHomeProfile(),HudHomeFacts.unavailable()).json()
        assertEquals("neutral",f.getString("channel"))
        assertEquals("unknown",f.getString("recording"))
    }
}
