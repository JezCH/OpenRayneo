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

    @Test fun politeContinueReplayAndReadInfoParse() {
        // Exact polite counterparts of existing entries: the PLAY set already
        // accepts 재생해주세요/계속틀어주세요 and the READ queries already accept
        // 현재곡알려주세요, so the same utterances must not fail only for ending.
        assertEquals(LocalMediaPolicy.Action.PLAY,
            LocalMediaPolicy.parse("음악 계속재생해줘"))
        assertEquals(LocalMediaPolicy.Action.PLAY,
            LocalMediaPolicy.parse("음악 계속재생해주세요"))
        assertEquals(LocalMediaPolicy.Action.PLAY,
            LocalMediaPolicy.parse("음악 다시재생해줘"))
        assertEquals(LocalMediaPolicy.Action.PLAY,
            LocalMediaPolicy.parse("음악 다시재생해주세요"))
        // Conversational aliases require the music/media subject; the bare
        // forms stay rejected exactly as their 해줘 counterparts do.
        assertNull(LocalMediaPolicy.parse("계속재생해줘"))
        assertNull(LocalMediaPolicy.parse("계속재생해주세요"))
        assertEquals(LocalMediaPolicy.Action.READ,
            LocalMediaPolicy.parse("음악 재생정보알려주세요"))
        assertEquals(LocalMediaPolicy.Action.READ,
            LocalMediaPolicy.parse("음악 재생상태알려주세요"))
    }

    @Test fun politeNowSongReadParses() {
        // Exact polite counterpart of 지금곡알려줘: the sibling READ queries
        // (현재곡알려주세요, 재생정보알려주세요) already accept the polite ending.
        // READ requires the music/media subject, so subject-less forms stay null.
        assertEquals(LocalMediaPolicy.Action.READ,
            LocalMediaPolicy.parse("음악 지금곡알려줘"))
        assertEquals(LocalMediaPolicy.Action.READ,
            LocalMediaPolicy.parse("음악 지금곡알려주세요"))
        assertNull(LocalMediaPolicy.parse("지금곡알려줘"))
        assertNull(LocalMediaPolicy.parse("지금곡알려주세요"))
    }

    @Test fun politeNowListeningQuestionParses() {
        // Exact polite counterparts of the existing informal READ queries
        // 지금뭐듣고있어/지금무슨곡이야: sibling READ queries already pair
        // 알려줘/알려주세요, but the plain question endings had no polite form
        // (parse returned null on main). READ requires the music/media
        // subject, so subject-less forms stay null exactly as informal do.
        assertEquals(LocalMediaPolicy.Action.READ,
            LocalMediaPolicy.parse("음악 지금 뭐 듣고 있어"))
        assertEquals(LocalMediaPolicy.Action.READ,
            LocalMediaPolicy.parse("음악 지금 뭐 듣고 있어요"))
        assertEquals(LocalMediaPolicy.Action.READ,
            LocalMediaPolicy.parse("음악 지금 뭐 듣고 있어요?"))
        assertEquals(LocalMediaPolicy.Action.READ,
            LocalMediaPolicy.parse("음악 지금 무슨 곡이야"))
        assertEquals(LocalMediaPolicy.Action.READ,
            LocalMediaPolicy.parse("음악 지금 무슨 곡이에요"))
        assertNull(LocalMediaPolicy.parse("지금 뭐 듣고 있어"))
        assertNull(LocalMediaPolicy.parse("지금 뭐 듣고 있어요"))
        assertNull(LocalMediaPolicy.parse("지금 무슨 곡이에요"))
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
