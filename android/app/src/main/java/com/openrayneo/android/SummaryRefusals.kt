// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * A summary that one request cannot hold, whatever the free bucket has left.
 *
 * The message is the one the user already saw; the type is what lets the caller tell this apart from
 * a spent quota or a provider error without reading the text — only a change to the content (or a
 * model with a larger window) can make a retry succeed, so it is not asked for again.
 */
internal class SummaryTooLarge(message: String) : IllegalStateException(message)

/** A summary that stopped early because its own free-limit pacing ended the run ([SummaryPacing]). */
internal class SummaryPacingStop(val reason: SummaryPacing.Reason, message: String) : IllegalStateException(message)
