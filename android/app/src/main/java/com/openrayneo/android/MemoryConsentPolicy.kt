// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** In-memory authorization for one explicit attachment, never a durable grant.
 * The opaque digest is not a credential or a transport destination. */
internal object MemoryConsentPolicy {
    data class Target(val routeDigest: String, val label: String, val receiver: Any? = null,
                      val accountEpoch: Long = 0, val recipientEpoch: Long = 0) {
        override fun toString() = "MemoryTarget"
    }
    class Consent(val owner: Any, val target: Target, val topicId: String?, val payloadDigest: String) {
        private val consumed = java.util.concurrent.atomic.AtomicBoolean(false)
        fun consume(): Boolean = consumed.compareAndSet(false, true)
        override fun toString() = "MemoryConsent"
    }
    fun matches(consent: Consent, owner: Any, target: Target?, topicId: String?, payloadDigest: String): Boolean =
        consent.owner === owner && target != null && consent.target == target &&
            consent.target.receiver === target.receiver && consent.topicId == topicId &&
            consent.payloadDigest == payloadDigest
    // These are the only private-memory reads exposed by the direct model tool catalog.
    fun privateRead(name: String): Boolean = name == "memory_reference" || name == "about_you_read"
    fun allowsToolRecipient(name: String, selectedRecipient: Boolean): Boolean =
        !privateRead(name) || selectedRecipient

    // An attachment is authorized for the selected destination, not every saved model.
    fun allowAlternate(explicitReferences: Boolean, automaticReferences: Boolean): Boolean =
        !explicitReferences && !automaticReferences
}
