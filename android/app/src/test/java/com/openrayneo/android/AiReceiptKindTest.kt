// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import com.openrayneo.android.TaskReceiptBook.Screen
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Which receipt rows can be trimmed at all.
 *
 * Only a row nothing can still need from the user is history. Every other word — still running,
 * waiting for input, approval outstanding, outcome unknown, effect unverified, delivery failed —
 * has to stay above the window, because the window would be the only thing in the app that could
 * remove the one line telling the user to go and check.
 */
class AiReceiptKindTest {
    private val attention = AiWorkQueuePolicy.Kind.ATTENTION
    private val history = AiWorkQueuePolicy.Kind.HISTORY

    @Test fun unresolvedToolScreensAreAttention() {
        for (word in listOf(Screen.SUBMITTED, Screen.WORKING, Screen.NEEDS_INPUT, Screen.APPROVAL_REQUIRED)) {
            assertEquals(word.name, attention, AiReceiptKind.toolRow(word, "add_calendar", needsAttention = false))
            assertEquals(word.name, true, AiReceiptKind.unresolved(word))
        }
    }

    @Test fun anUnknownOutcomeIsAttention() {
        assertEquals(attention, AiReceiptKind.toolRow(Screen.OUTCOME_UNKNOWN, "add_calendar", needsAttention = false))
    }

    @Test fun unverifiedOrUndeliveredIsAttention() {
        assertEquals(attention, AiReceiptKind.toolRow(Screen.COMPLETED, "add_calendar", needsAttention = true))
        assertEquals(attention, AiReceiptKind.toolRow(Screen.CONFIRMED_EFFECT, "add_calendar", needsAttention = true))
    }

    @Test fun aSettledToolRowIsHistory() {
        assertEquals(history, AiReceiptKind.toolRow(Screen.COMPLETED, "add_calendar", needsAttention = false))
        assertEquals(history, AiReceiptKind.toolRow(Screen.CONFIRMED_EFFECT, "add_calendar", needsAttention = false))
        assertEquals(history, AiReceiptKind.toolRow(Screen.FAILED, "add_calendar", needsAttention = false))
        assertEquals(history, AiReceiptKind.toolRow(Screen.CANCELED, "add_calendar", needsAttention = false))
    }

    @Test fun aCompletedStartCallIsHistoryEvenWhenItStillNeedsAttention() {
        // A start receipt cannot prove the navigation session; keeping it above the window forever
        // was the older behaviour this rule replaced.
        assertEquals(history, AiReceiptKind.toolRow(Screen.COMPLETED, "native_navigation_start", needsAttention = true))
    }

    @Test fun relayTasksWithoutAnAnswerAreAttention() {
        for (execution in listOf(TaskReceiptBook.Execution.QUEUED, TaskReceiptBook.Execution.LEASED,
            TaskReceiptBook.Execution.RUNNING, TaskReceiptBook.Execution.WAITING_APPROVAL,
            TaskReceiptBook.Execution.OUTCOME_UNKNOWN)) {
            assertEquals(execution.name, attention, AiReceiptKind.relayRow(execution))
        }
    }

    @Test fun answeredRelayTasksAreHistory() {
        for (execution in listOf(TaskReceiptBook.Execution.COMPLETED, TaskReceiptBook.Execution.FAILED,
            TaskReceiptBook.Execution.CANCELLED)) {
            assertEquals(execution.name, history, AiReceiptKind.relayRow(execution))
        }
    }
}
