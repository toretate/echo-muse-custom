package jp.nuits.echomuse.service

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import jp.nuits.muse.audio.AndroidMic24kCapture
import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.wakeword.PreRollFrameBuffer
import jp.nuits.muse.wakeword.WakeWordBacklogException
import jp.nuits.echomuse.wake.Enrollment
import jp.nuits.echomuse.wake.FamilyWake
import jp.nuits.echomuse.wake.WakeAudio
import java.util.concurrent.atomic.AtomicLong

/** Each detector reset also invalidates any detection still waiting to start a call. */
internal class WakeCallGuard {
    private val revision = AtomicLong()
    val generation get() = revision.get()
    fun reset() { revision.incrementAndGet() }

    // Both registration and the decision to hang up run under the service's call lock.
    private var wakeCall: Long? = null

    fun register(call: Long, detection: Long?, enabled: Boolean): Boolean {
        if (detection != null && (!enabled || detection != generation)) return false
        wakeCall = if (detection != null) call else null
        return true
    }

    fun disable(activeCall: Long): Long? {
        reset()
        return wakeCall?.takeIf { it == activeCall }
    }
}

internal enum class WakeResetAction {
    NONE,
    COLD,
    WARM_WINDOW,
}

internal fun wakeDetectorResetAction(
    wasFeeding: Boolean,
    willFeed: Boolean,
    detectorGeneration: Long,
    currentGeneration: Long,
    previousRequest: WakeTest?,
    currentRequest: WakeTest?,
    wasTuning: Boolean = false,
    isTuning: Boolean = false,
): WakeResetAction = when {
    !willFeed -> WakeResetAction.NONE
    !wasFeeding -> WakeResetAction.COLD
    wasTuning && !isTuning -> WakeResetAction.COLD
    previousRequest !== currentRequest && currentRequest != null -> WakeResetAction.COLD
    detectorGeneration != currentGeneration -> WakeResetAction.WARM_WINDOW
    else -> WakeResetAction.NONE
}

internal fun stepWakeTestFrame(
    test: WakeMeasurement,
    captureEndElapsedMs: Long?,
    frameDurationMs: Long = WakeMeasurement.FRAME_MS,
    resetWindow: (Float) -> Unit,
    onPrepared: () -> Unit = {},
    feedAndMeasure: () -> Pair<Boolean, Float>,
    takePeakScore: () -> Float,
): WakeTest? {
    val threshold = test.request.threshold / 100f
    when (test.step(captureEndElapsedMs, frameDurationMs)) {
        SettleStep.SETTLING -> Unit
        SettleStep.PREPARING -> feedAndMeasure()
        SettleStep.PREPARED -> {
            feedAndMeasure()
            resetWindow(threshold)
            onPrepared()
        }
        SettleStep.READY -> {
            val (hit, peakWindowMean) = feedAndMeasure()
            if (test.append(peakWindowMean, hit)) return test.result(takePeakScore())
        }
    }
    return null
}

internal class AudioCaptureLoop(
    private val scope: CoroutineScope,
    private val _state: MutableStateFlow<EchoMuseUiState>,
    private val preRollBuffer: PreRollFrameBuffer,
    private val wakeCalls: WakeCallGuard,
    private val familyWake: () -> FamilyWake,
    private val isCallActive: () -> Boolean,
    private val canListen: () -> Boolean,
    private val muteCallInput: (captureStartElapsedMs: Long, nowElapsedMs: Long) -> Boolean = { _, _ -> false },
    private val onWake: (Long) -> Unit,
    private val onOverflow: () -> Unit,
) {
    private var audioLoopJob: Job? = null
    @Volatile
    private var activeRecord: AndroidMic24kCapture? = null
    val inputLatencyMs: Long
        get() = activeRecord?.inputLatencyMs ?: 0L

    fun ensureAudioLoop() {
        if (audioLoopJob?.isActive == true) return
        audioLoopJob = scope.launch {
            var loggedCaptureRate: Int? = null
            while (isActive) {
                if (!_state.value.hasMicPermission) {
                    _state.update { it.copy(wakeListeningActive = false) }
                    delay(2000L)
                    continue
                }
                var record: AndroidMic24kCapture? = null
                val family = familyWake()
                var detector: WakeAudio? = null
                try {
                    detector = WakeAudio(family)
                    record = AndroidMic24kCapture()
                    activeRecord = record

                    var silentSamples = 0
                    val muteSamples = RealtimeVoiceCall.SAMPLE_RATE * 600 / 1000
                    var detectorGeneration = -1L
                    var measurement: WakeMeasurement? = null
                    var wasFeedingDetector = false
                    var wasTuning = false
                    var enrollment: Enrollment? = null

                    while (isActive && _state.value.hasMicPermission) {
                        val generation = wakeCalls.generation
                        val captured = record.nextCapturedFrame()
                        val nowElapsed = SystemClock.elapsedRealtime()
                        if (loggedCaptureRate != captured.nativeSampleRate) {
                            Log.i("EchoMuse", "Microphone capture rate: ${captured.nativeSampleRate}Hz")
                            loggedCaptureRate = captured.nativeSampleRate
                        }
                        val pcmBytes = captured.pcm24k
                        val frameDurationMs = (pcmBytes.size.toLong() * 1000L / (RealtimeVoiceCall.SAMPLE_RATE * 2L))
                            .coerceAtLeast(1L)
                        val captureEndElapsed = captured.captureEndElapsedMs
                        val captureStartElapsed = (captureEndElapsed ?: nowElapsed) - frameDurationMs
                        silentSamples = if (pcmBytes.all { it == 0.toByte() }) {
                            (silentSamples + pcmBytes.size / 2).coerceAtMost(muteSamples)
                        } else 0
                        val hwMuted = silentSamples >= muteSamples
                        // Backlog of unknown age is excluded for as long as it can still hold the sound.
                        val soundSuppressed = muteCallInput(
                            captured.earliestStartElapsedMs ?: captureStartElapsed,
                            nowElapsed,
                        )

                        val callActive = isCallActive()
                        if (callActive) {
                            val callFrame = if (soundSuppressed) ByteArray(pcmBytes.size) else pcmBytes
                            val callScale = if (soundSuppressed) 1.0 else captured.autoGainScale
                            try {
                                preRollBuffer.pushFrame(callFrame, captureStartElapsed, callScale)
                            } catch (_: WakeWordBacklogException) {
                                onOverflow()
                                continue
                            }
                        }

                        val curState = _state.value
                        if (generation != wakeCalls.generation) continue
                        val activeRequest = curState.wakeTest?.takeIf { it.running }
                        val unavailable = hwMuted || callActive || soundSuppressed || curState.wakeDataError
                        val recording = family.recording.get()?.takeIf { curState.wakeTuning && !it.result.isCompleted }
                        if (unavailable) {
                            recording?.result?.completeExceptionally(IllegalStateException("Microphone unavailable"))
                        }
                        if (activeRequest != null && unavailable) {
                            measurement = null
                            wasFeedingDetector = false
                            _state.update { it.finishWakeTest(activeRequest, activeRequest.copy(running = false, failed = true)) }
                        }
                        val request = activeRequest?.takeUnless { unavailable }
                        // Ignore the tap that started recording, including queued microphone frames.
                        val sample = recording?.takeIf {
                            !unavailable && request == null && (enrollment === it ||
                                (captureEndElapsed != null &&
                                    captureStartElapsed >= it.startedAtElapsedMs + WakeMeasurement.TAP_SETTLE_MS))
                        }
                        val inCooldown = nowElapsed < curState.postHangupGuardUntilElapsedMs
                        val canMonitorAudio = !unavailable && canListen() &&
                            !inCooldown &&
                            curState.wakeWordEnabled &&
                            curState.suspendedVmId == null &&
                            curState.isPaired &&
                            curState.effectiveStage == ScreenStage.STANDBY
                        val shouldDetect = !curState.wakeTuning && canMonitorAudio
                        val willFeed = shouldDetect || request != null || sample != null
                        when (
                            wakeDetectorResetAction(
                                wasFeeding = wasFeedingDetector && enrollment === sample,
                                willFeed = willFeed,
                                detectorGeneration = detectorGeneration,
                                currentGeneration = generation,
                                previousRequest = measurement?.request,
                                currentRequest = request,
                                wasTuning = wasTuning,
                                isTuning = curState.wakeTuning,
                            )
                        ) {
                            WakeResetAction.COLD -> {
                                val model = when (request?.kind) {
                                    null -> family.store.library.active?.model
                                    WakeTest.Kind.STANDARD -> null
                                    else -> family.trial ?: error("Missing wake model for trial")
                                }
                                detector.select(model, (request?.threshold ?: curState.wakeThreshold) / 100f, sample != null)
                                detectorGeneration = generation
                                measurement = request?.let { WakeMeasurement(it) }
                            }
                            WakeResetAction.WARM_WINDOW -> {
                                detector.resetWindow((request?.threshold ?: curState.wakeThreshold) / 100f)
                                detectorGeneration = generation
                                measurement = request?.let { WakeMeasurement(it) }
                            }
                            WakeResetAction.NONE -> {
                                if (!willFeed) measurement = null
                            }
                        }
                        detector.setSuppressed(soundSuppressed)
                        enrollment = sample
                        wasFeedingDetector = willFeed
                        wasTuning = curState.wakeTuning

                        var woke = false
                        if (sample != null) {
                            detector.enroll(pcmBytes, sample)
                        } else if (willFeed) {
                            val test = measurement
                            if (test != null) {
                                val completed = stepWakeTestFrame(
                                    test = test,
                                    captureEndElapsedMs = captureEndElapsed,
                                    frameDurationMs = frameDurationMs,
                                    resetWindow = detector::resetWindow,
                                    onPrepared = { _state.update { it.markWakeTestReady(test.request) } },
                                    feedAndMeasure = {
                                        val hit = detector.detect(pcmBytes) {
                                            it.feedPcm(captured.nativePcm, sampleRateHz = captured.nativeSampleRate)
                                        }
                                        hit to detector.takePeakWindowMean()
                                    },
                                    takePeakScore = detector::takePeakScore,
                                )
                                if (completed != null) {
                                    _state.update { it.finishWakeTest(test.request, completed) }
                                }
                            } else {
                                woke = detector.detect(pcmBytes) {
                                    it.feedPcm(captured.nativePcm, sampleRateHz = captured.nativeSampleRate)
                                }
                            }
                        }

                        val cur = _state.value
                        val soundEffectInCall = callActive && soundSuppressed
                        if (woke ||
                            cur.wakeListeningActive != shouldDetect ||
                            cur.hardwareMicMuted != hwMuted ||
                            cur.soundEffectActive != soundEffectInCall
                        ) {
                            val score = if (woke) detector.takePeakScore() else 0f
                            _state.update { s ->
                                s.copy(
                                    wakeListeningActive = shouldDetect,
                                    hardwareMicMuted = hwMuted,
                                    soundEffectActive = soundEffectInCall,
                                    lastWakeScore = if (score > 0f) score else s.lastWakeScore,
                                )
                            }
                        }

                        if (woke && !isCallActive()) {
                            detectorGeneration = -1L
                            onWake(generation)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    family.recording.get()?.result?.completeExceptionally(e)
                    Log.w("EchoMuse", "Audio capture loop restarting after error: ${e.message}")
                    _state.update { state ->
                        val test = state.wakeTest
                        state.copy(
                            wakeListeningActive = false,
                            wakeTestSettling = false,
                            wakeTest = if (test?.running == true) test.copy(running = false, failed = true) else test,
                        )
                    }
                    delay(1500L)
                } finally {
                    if (activeRecord === record) {
                        activeRecord = null
                    }
                    try {
                        record?.close()
                    } catch (_: Exception) {
                    }
                    try {
                        detector?.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }
}
