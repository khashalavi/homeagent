package dev.homeagent.core.lights

import dev.homeagent.core.voice.AssistantPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext

data class LampState(val on: Boolean, val brightnessPercent: Int, val color: Rgb, val kelvin: Int)

/** A lamp that can show the assistant's state. */
interface StatusLamp {
    /** False for cloud control, where every frame would use up part of the request quota. */
    val supportsAnimation: Boolean
    suspend fun snapshot(): LampState?
    suspend fun show(color: Rgb, brightnessPercent: Int)
    suspend fun restore(state: LampState)
}

/** Plays [PhaseAnimation] on the lamp and returns it to its earlier state when idle. */
class PhaseAnimator(
    private val lamp: () -> StatusLamp?,
    private val onError: suspend (Exception) -> Unit,
) {
    private var before: LampState? = null
    private var active: StatusLamp? = null

    suspend fun run(phases: Flow<AssistantPhase>) {
        phases.distinctUntilChanged().collectLatest { phase ->
            try {
                val frames = PhaseAnimation.frames(phase)
                if (frames.isEmpty()) restore() else play(frames)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError(e)
            }
        }
    }

    private suspend fun play(frames: List<AnimationFrame>) {
        val target = active ?: lamp()?.also {
            before = it.snapshot()
            active = it
        } ?: return
        if (frames.size == 1 || !target.supportsAnimation) {
            target.show(frames.first().color, frames.first().brightnessPercent)
            return
        }
        while (true) {
            frames.forEach {
                target.show(it.color, it.brightnessPercent)
                delay(it.holdMillis)
            }
        }
    }

    private suspend fun restore() {
        val target = active ?: return
        val state = before
        active = null
        before = null
        // A new exchange may start right now; finish handing the lamp back first.
        if (state != null) withContext(NonCancellable) { target.restore(state) }
    }
}
