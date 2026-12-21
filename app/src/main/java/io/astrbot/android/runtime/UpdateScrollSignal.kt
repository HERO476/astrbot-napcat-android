package io.astrbot.android.runtime

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * One-shot auto-scroll gate for update progress:
 * - every explicit update initiation gets a new monotonically increasing token;
 * - a token can be consumed at most once, regardless of phase recompositions;
 * - a user touch/scroll while the token is still pending cancels that token so the page never yanks back.
 */
internal class UpdateAutoScrollGate {
    private var nextToken = 0L
    private var pendingToken = 0L
    private var handledToken = 0L
    private var userInterruptedToken = 0L

    @Synchronized
    fun request(): Long {
        nextToken += 1L
        pendingToken = nextToken
        return pendingToken
    }

    @Synchronized
    fun onUserScroll() {
        if (pendingToken > handledToken) userInterruptedToken = pendingToken
    }

    @Synchronized
    fun consume(token: Long): Boolean {
        if (token <= 0L || token > pendingToken || token <= handledToken) return false
        if (token != pendingToken) {
            // A newer initiation superseded this token.
            handledToken = maxOf(handledToken, token)
            return false
        }
        handledToken = token
        pendingToken = 0L
        return userInterruptedToken != token
    }

    @Synchronized
    fun isPending(): Boolean = pendingToken > handledToken
}

internal object UpdateScrollSignal {
    private val gate = UpdateAutoScrollGate()
    private val _requests = MutableStateFlow(0L)
    val requests: StateFlow<Long> = _requests.asStateFlow()

    /** Called by CompanionApkUpdater.requestUpdate for every active update initiation/retry. */
    fun notifyUpdateInitiated() {
        _requests.value = gate.request()
    }

    /** User touched/dragged the update page; cancel an un-consumed auto-scroll request. */
    fun markUserScrolled() {
        gate.onUserScroll()
    }

    /** Returns true exactly once per pending token unless the user interrupted it first. */
    fun consumeAutoScroll(token: Long): Boolean = gate.consume(token)
}
