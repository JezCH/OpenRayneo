// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Test

class RealtimeHintCompletionTest {
    @Test fun completionSeparatesStaleCancellationAndCurrentFailure() {
        val results = listOf(Result.success("answer"), Result.success(""), Result.failure<String>(RealtimeHintCancelled("cancel")),
            Result.failure<String>(IllegalStateException("provider")), Result.failure<String>(IllegalArgumentException("invalid")))
        for (result in results) {
            assertEquals(ProactiveHintPolicy.Completion.SUPERSEDED,
                ProactiveHintPolicy.completion(false, { error("stale sequence must not evaluate owner") }, result))
            assertEquals(ProactiveHintPolicy.Completion.NO_LONGER_CURRENT,
                ProactiveHintPolicy.completion(true, { false }, result))
        }
        assertEquals(ProactiveHintPolicy.Completion.CANCELLED,
            ProactiveHintPolicy.completion(true, { true }, results[2]))
        assertEquals(ProactiveHintPolicy.Completion.FAILED,
            ProactiveHintPolicy.completion(true, { true }, results[3]))
        assertEquals(ProactiveHintPolicy.Completion.FAILED,
            ProactiveHintPolicy.completion(true, { true }, results[4]))
        for (result in results.take(2)) assertEquals(ProactiveHintPolicy.Completion.SUCCEEDED,
            ProactiveHintPolicy.completion(true, { true }, result))
    }
}
