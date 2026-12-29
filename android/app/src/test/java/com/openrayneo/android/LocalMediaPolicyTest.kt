// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalMediaPolicyTest {
    @Test fun attachedFormsStillParse() {
        assertEquals(LocalMediaPolicy.Action.NEXT,
            LocalMediaPolicy.parse("음악 다음곡 틀어줘"))
        assertEquals(LocalMediaPolicy.Action.NEXT,
            LocalMediaPolicy.parse("음악 다음곡으로 넘겨줘"))
        assertEquals(LocalMediaPolicy.Action.NEXT,
            LocalMediaPolicy.parse("다음곡 재생해줘"))
        assertEquals(LocalMediaPolicy.Action.PREVIOUS,
            LocalMediaPolicy.parse("음악 이전곡으로 돌려줘"))
        assertEquals(LocalMediaPolicy.Action.PREVIOUS,
            LocalMediaPolicy.parse("이전곡 틀어줘"))
        assertEquals(LocalMediaPolicy.Action.PLAY,
            LocalMediaPolicy.parse("재생재개해줘"))
        assertEquals(LocalMediaPolicy.Action.PLAY,
            LocalMediaPolicy.parse("재생 계속해줘"))
        assertEquals(LocalMediaPolicy.Action.PAUSE,
            LocalMediaPolicy.parse("재생 일시정지해줘"))
    }

    @Test fun politeNextPreviousParse() {
        assertEquals(LocalMediaPolicy.Action.NEXT,
            LocalMediaPolicy.parse("음악 다음곡 틀어주세요"))
        assertEquals(LocalMediaPolicy.Action.NEXT,
            LocalMediaPolicy.parse("음악 다음곡으로 넘겨주세요"))
        assertEquals(LocalMediaPolicy.Action.NEXT,
            LocalMediaPolicy.parse("음악 다음노래 재생해주세요"))
        assertEquals(LocalMediaPolicy.Action.NEXT,
            LocalMediaPolicy.parse("다음곡 틀어주세요"))
        assertEquals(LocalMediaPolicy.Action.NEXT,
            LocalMediaPolicy.parse("다음노래 재생해주세요"))
        assertEquals(LocalMediaPolicy.Action.PREVIOUS,
            LocalMediaPolicy.parse("음악 이전곡으로 돌려주세요"))
        assertEquals(LocalMediaPolicy.Action.PREVIOUS,
            LocalMediaPolicy.parse("음악 이전노래 틀어주세요"))
        assertEquals(LocalMediaPolicy.Action.PREVIOUS,
            LocalMediaPolicy.parse("이전곡 재생해주세요"))
    }

    @Test fun politeExplicitTransportParses() {
        assertEquals(LocalMediaPolicy.Action.PLAY,
            LocalMediaPolicy.parse("재생재개해주세요"))
        assertEquals(LocalMediaPolicy.Action.PLAY,
            LocalMediaPolicy.parse("재생 계속해주세요"))
        assertEquals(LocalMediaPolicy.Action.PAUSE,
            LocalMediaPolicy.parse("음악 재생 일시정지해주세요"))
        assertEquals(LocalMediaPolicy.Action.PAUSE,
            LocalMediaPolicy.parse("재생일시정지해주세요"))
    }

    @Test fun existingPlayPauseReadPoliteUnchanged() {
        assertEquals(LocalMediaPolicy.Action.PLAY,
            LocalMediaPolicy.parse("음악 재생해주세요"))
        assertEquals(LocalMediaPolicy.Action.PLAY,
            LocalMediaPolicy.parse("음악 틀어주세요"))
        assertEquals(LocalMediaPolicy.Action.PAUSE,
            LocalMediaPolicy.parse("음악 일시정지해주세요"))
        assertEquals(LocalMediaPolicy.Action.READ,
            LocalMediaPolicy.parse("음악 현재곡 알려주세요"))
    }

    @Test fun questionAndCompoundGuardsUnchanged() {
        assertNull(LocalMediaPolicy.parse("음악 다음곡 틀어줘?"))
        assertNull(LocalMediaPolicy.parse("음악 다음곡 틀어주세요?"))
        assertNull(LocalMediaPolicy.parse("음악 다음곡 틀어줘 그리고 이전곡 틀어줘"))
        assertNull(LocalMediaPolicy.parse("다음곡 틀어줘 그리고 멈춰줘"))
        assertNull(LocalMediaPolicy.parse("음악 다음곡 틀어줘요"))
    }
}
