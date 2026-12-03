// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.util.concurrent.CompletableFuture

/** Within the app process, a new recorder must not recover a file while
 * its previous controller is still finalizing it. Never wait on the UI thread. */
internal class RecordControllerOrder {
    private var tail = CompletableFuture.completedFuture(Unit)

    @Synchronized fun acquire(): Lease {
        val previous = tail
        val done = CompletableFuture<Unit>()
        tail = done
        return Lease(previous, done)
    }

    class Lease internal constructor(
        private val previous: CompletableFuture<Unit>,
        private val done: CompletableFuture<Unit>
    ) {
        fun whenReady(action: () -> Unit) { previous.thenRun { action() } }
        // A controller closed before initialization must not let a third
        // controller overtake the first one that is still draining.
        fun release() { previous.thenRun { done.complete(Unit) } }
    }
}
