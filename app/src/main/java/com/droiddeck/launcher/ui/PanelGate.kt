package com.droiddeck.launcher.ui

import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.compositionContext
import androidx.compose.ui.platform.createLifecycleAwareWindowRecomposer
import androidx.lifecycle.Lifecycle
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable

internal class PanelGate(private val inner: CoroutineDispatcher, covered: Boolean = false) : CoroutineDispatcher() {
    private val held = ArrayDeque<Pair<CoroutineContext, Runnable>>()
    private var closed = covered
    private var retired = false

    var covered: Boolean
        get() = synchronized(held) { closed }
        set(value) = synchronized(held) {
            closed = value && !retired
            if (!closed) release()
        }

    fun retire() = synchronized(held) {
        retired = true
        closed = false
        release()
    }

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        synchronized(held) {
            if (closed) held.addLast(context to block) else inner.dispatch(context, block)
        }
    }

    private fun release() {
        while (true) {
            val (context, block) = held.removeFirstOrNull() ?: return
            inner.dispatch(context, block)
        }
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
internal fun ComposeView.gateComposition(lifecycle: Lifecycle, covered: Boolean): PanelGate {
    val ui = AndroidUiDispatcher.Main
    val gate = PanelGate(ui[ContinuationInterceptor] as CoroutineDispatcher, covered)
    compositionContext = createLifecycleAwareWindowRecomposer(ui + gate, lifecycle)
    return gate
}
