package com.postureguard.ui.monitor

import android.app.Application
import android.os.Build
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.postureguard.account.AccountRepository
import com.postureguard.alert.AlertManager
import com.postureguard.calibration.CalibrationRepository
import com.postureguard.camera.FrameAnalyzer
import com.postureguard.challenge.ChallengeFrame
import com.postureguard.pose.Landmark
import com.postureguard.pose.PoseDetector
import com.postureguard.pose.PoseFrame
import com.postureguard.posture.Calibration
import com.postureguard.posture.LocalOnnxClassifier
import com.postureguard.posture.PostureConfig
import com.postureguard.posture.PostureEvent
import com.postureguard.posture.PosturePipeline
import com.postureguard.posture.PostureState
import com.postureguard.posture.FeatureExtractor
import com.postureguard.posture.Prediction
import com.postureguard.posture.SessionStats
import com.postureguard.posture.SessionSummary
import com.postureguard.remote.ClassifierMode
import com.postureguard.remote.CloudBatcher
import com.postureguard.remote.HttpPredictTransport
import com.postureguard.remote.LatencyRecord
import com.postureguard.remote.LatencyStats
import com.postureguard.remote.LatencySummary
import com.postureguard.remote.PredictResponse
import com.postureguard.remote.PredictTransport
import com.postureguard.session.BatteryReader
import com.postureguard.session.FrameRecord
import com.postureguard.session.GuidedScenario
import com.postureguard.session.SessionRecorder
import com.postureguard.settings.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Step 6: what is being recorded right now. */
data class RecordingUi(
    val guided: Boolean,
    val elapsedSeconds: Int,
    val frames: Int,
    // guided test only:
    val stepNumber: Int = 0,   // 1-based
    val stepCount: Int = 0,
    val stepKind: String = "", // "prepare" / "good" / "mild" / "strong"
    val instruction: String = "",
    val secondsLeftInStep: Int = 0,
)

data class MonitorUiState(
    val modelReady: Boolean = false,
    val error: String? = null,
    /** null until the first processed frame (or while there is no calibration). */
    val posture: PostureState? = null,
    val lastPrediction: Prediction? = null,
    val nose: Landmark? = null,
    val leftShoulder: Landmark? = null,
    val rightShoulder: Landmark? = null,
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    val testMode: Boolean = false,
    val poseFps: Double = 0.0,
    val classificationsPerSecond: Double = 0.0,
    val classifyMs: Double = 0.0,
    val recording: RecordingUi? = null,
    /** Where the last recorded session was saved (shown on screen). */
    val lastSessionMessage: String? = null,
    /** Tracked time, good share and alerts since monitoring started (monitor screen tiles). */
    val session: SessionSummary = SessionSummary(),
    /** Step 8: where the model runs (Settings). */
    val classifierMode: ClassifierMode = ClassifierMode.ON_DEVICE,
    /** Step 8: live latency of the current mode, last 100 answers (Developer panel). */
    val latency: LatencySummary? = null,
    /** Cloud mode: why the last request failed; null while the cloud answers. */
    val cloudProblem: String? = null,
    /** Cloud mode: samples dropped because the server was too slow or unreachable. */
    val cloudDroppedSamples: Long = 0,
) {
    val alertAfterMs: Long get() = if (testMode) MonitorViewModel.TEST_ALERT_MS else MonitorViewModel.ALERT_MS
}

/**
 * Step 5: live monitoring. camera -> pose (confidence 0.6) -> PosturePipeline (features - calibration ->
 * ONNX model at most 5x/s -> smoothing + timers) -> screen + 10-minute alert.
 *
 * Threads: MediaPipe results, calibration changes and button presses all go into ONE queue ([inputs]) that a
 * single background coroutine processes in order, so the pipeline is never used from two threads at once.
 */
class MonitorViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = CalibrationRepository(application)
    private val alertManager = AlertManager()

    private val _state = MutableStateFlow(MonitorUiState())
    val state: StateFlow<MonitorUiState> = _state.asStateFlow()

    /** For the rest of the app (Zenon: UI/friend feature, Nuno: cloud) - see SKILL.md contracts. */
    private val _postureState = MutableStateFlow<PostureState?>(null)
    val postureState: StateFlow<PostureState?> = _postureState.asStateFlow()
    private val _events = MutableSharedFlow<PostureEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<PostureEvent> = _events.asSharedFlow()

    /**
     * Read-only hook for the friend challenge (Zenon): every processed frame, with the features minus calibration
     * on the frames where the model ran (~5x/s). Nothing here changes the monitoring itself.
     */
    private val _challengeFrames = MutableSharedFlow<ChallengeFrame>(extraBufferCapacity = 64)
    val challengeFrames: SharedFlow<ChallengeFrame> = _challengeFrames.asSharedFlow()

    val alertVisible: StateFlow<Boolean> = alertManager.alertVisible

    /** null = still loading, then true/false. Used by MainActivity to pick the first screen. */
    val hasCalibration: StateFlow<Boolean?> = repository.calibration
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Camera frames are analysed on this background thread, never on the UI thread. */
    val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private sealed interface Input {
        data class Frame(val frame: PoseFrame) : Input
        data class NewCalibration(val calibration: Calibration?) : Input
        data class NewConfig(val config: PostureConfig) : Input
        data object Reset : Input
        data class StartRecording(val guided: Boolean) : Input
        data object StopRecording : Input
        /** Someone else signed in (or the user signed out): their posture starts from zero. */
        data object NewUser : Input
        data class NewMode(val mode: ClassifierMode, val serverUrl: String) : Input
        /** Step 8: a cloud request finished. [response] = null when it failed ([error] says why). */
        class CloudAnswer(
            val batch: CloudBatcher.Batch,
            val response: PredictResponse?,
            val roundTripMs: Double,
            val waitMs: Long,
            val error: String?,
        ) : Input
    }

    private val inputs = Channel<Input>(Channel.UNLIMITED)

    private val detector: PoseDetector? = try {
        PoseDetector(
            application,
            minConfidence = PoseDetector.MONITORING_CONFIDENCE,
            onResult = { frame -> inputs.trySend(Input.Frame(frame)) },
            onError = { e -> _state.update { it.copy(error = "Pose detection error: ${e.message}") } },
        )
    } catch (e: Exception) {
        Log.e(TAG, "Could not create the pose detector", e)
        _state.update { it.copy(error = "Could not start pose detection: ${e.message}") }
        null
    }

    val analyzer = FrameAnalyzer { frame, _ -> detector?.detectAsync(frame) }

    // Statistics, only touched by the processing coroutine
    private val frameTimes = ArrayDeque<Long>()
    private val classificationTimes = ArrayDeque<Long>()
    private var classifyMsAvg = 0.0
    private var lastLogMs = 0L
    private val sessionStats = SessionStats()

    // Step 8: on-device / cloud classification and latency, only touched by the processing coroutine
    private val settingsRepository = SettingsRepository(application)
    private var cloudMode = false
    private var serverUrl = ""
    private var transport: PredictTransport? = null
    private val batcher = CloudBatcher()
    private val latencyStats = LatencyStats()
    private var lastFrameMs = 0L

    // Step 6 recording, only touched by the processing coroutine
    private val batteryReader = BatteryReader(application)
    private var recorder: SessionRecorder? = null
    private var scenario: GuidedScenario? = null
    private var sessionStartMs: Long? = null
    private var lastBatteryMs = Long.MIN_VALUE
    private var lastFlushMs = 0L

    init {
        viewModelScope.launch { repository.calibration.collect { inputs.trySend(Input.NewCalibration(it?.calibration)) } }
        viewModelScope.launch {
            settingsRepository.settings.map { it.classifierMode to it.serverUrl }.distinctUntilChanged()
                .collect { (mode, url) -> inputs.trySend(Input.NewMode(mode, url)) }
        }
        // Test mode (30 s alert) and session recording are developer tools. Switching the tools off in Settings
        // ends them: the alert goes back to 10 minutes, and a running recording is saved (its Stop button is gone).
        viewModelScope.launch {
            settingsRepository.settings.map { it.developerTools }.distinctUntilChanged().collect { enabled ->
                if (!enabled) {
                    if (_state.value.testMode) setTestMode(false)
                    if (_state.value.recording != null) stopRecording()
                }
            }
        }
        // Account switch in the Friends screen (it lies over the monitor, which keeps running): without this, the
        // bad-posture timer, smoothing and session tiles of the previous user would carry over to the next one.
        viewModelScope.launch {
            AccountRepository(application).account.map { it?.uid }.distinctUntilChanged().drop(1)
                .collect { inputs.trySend(Input.NewUser) }
        }

        viewModelScope.launch(Dispatchers.Default) {
            val classifier = try {
                val bytes = application.assets.open(LocalOnnxClassifier.MODEL_ASSET).use { it.readBytes() }
                LocalOnnxClassifier(bytes)
            } catch (e: Exception) {
                Log.e(TAG, "Could not load the posture model", e)
                _state.update { it.copy(error = "Could not load the posture model: ${e.message}") }
                return@launch
            }
            val pipeline = PosturePipeline(classifier, configFor(testMode = false))
            _state.update { it.copy(modelReady = true) }
            try {
                for (input in inputs) {
                    when (input) {
                        is Input.Frame -> process(pipeline, input.frame)
                        is Input.NewCalibration -> {
                            pipeline.setCalibration(input.calibration)
                            batcher.reset() // answers for samples of the old calibration are worthless
                        }
                        is Input.NewConfig -> {
                            pipeline.setConfig(input.config)
                            batcher.reset()
                        }
                        Input.Reset -> {
                            stopRecording("Recording stopped.")
                            pipeline.reset()
                            batcher.reset()
                            sessionStats.reset()
                            _state.update { it.copy(session = sessionStats.current) }
                        }
                        is Input.StartRecording -> startRecording(pipeline, input.guided)
                        Input.StopRecording -> stopRecording("Recording stopped.")
                        is Input.NewMode -> applyMode(pipeline, input.mode, input.serverUrl)
                        Input.NewUser -> {
                            Log.i(TAG, "Account changed: monitoring starts from zero")
                            pipeline.reset()
                            batcher.reset()
                            sessionStats.reset()
                            alertManager.dismiss()
                            _state.update { it.copy(session = sessionStats.current) }
                        }
                        is Input.CloudAnswer -> onCloudAnswer(pipeline, input)
                    }
                }
            } finally {
                stopRecording("Recording stopped.")
                classifier.close()
            }
        }
    }

    /** Called when the monitoring screen appears: start fresh (no old timers from before a recalibration). */
    fun onScreenShown() {
        inputs.trySend(Input.Reset)
    }

    /** Test mode: alert after 30 s instead of 10 min (SKILL.md tip), so it can be tested on the phone. */
    fun setTestMode(enabled: Boolean) {
        _state.update { it.copy(testMode = enabled) }
        inputs.trySend(Input.NewConfig(configFor(enabled)))
    }

    fun dismissAlert() = alertManager.dismiss()

    /** Step 6: the ~5.5 min scripted test (ground truth from the script) - recorded to a CSV file. */
    fun startGuidedTest() {
        inputs.trySend(Input.StartRecording(guided = true))
    }

    /** Step 6: record free monitoring (e.g. 30-60 min for battery and heat). */
    fun startFreeRecording() {
        inputs.trySend(Input.StartRecording(guided = false))
    }

    fun stopRecording() {
        inputs.trySend(Input.StopRecording)
    }

    private suspend fun process(pipeline: PosturePipeline, frame: PoseFrame) {
        val result = pipeline.onFrame(frame.timestampMs, frame.landmarks)
        lastFrameMs = frame.timestampMs

        // Step 8: cloud mode -> queue the sample, send a batch when due; on-device -> log the model time
        result?.sampleToSend?.let { batcher.add(it, frame.timestampMs) }
        sendBatchIfReady(frame.timestampMs)
        if (!cloudMode) {
            result?.classifyMs?.let { ms ->
                onLatency(LatencyRecord(sessionTime(frame.timestampMs), LatencyRecord.ON_DEVICE, 1, 0.0, ms, null, 0, 0, true))
            }
        }

        addTime(frameTimes, frame.timestampMs, keep = 30)
        if (result?.prediction != null) addTime(classificationTimes, frame.timestampMs, keep = 10)
        result?.classifyMs?.let { classifyMsAvg = if (classifyMsAvg == 0.0) it else 0.9 * classifyMsAvg + 0.1 * it }

        result?.update?.events?.forEach { event ->
            Log.i(TAG, "Event: $event")
            alertManager.onEvent(event)
            sessionStats.onEvent(event)
            _events.tryEmit(event)
        }
        _postureState.value = result?.update?.state
        sessionStats.onFrame(frame.timestampMs, result?.update?.state)
        if (_challengeFrames.subscriptionCount.value > 0) {
            val visible = result?.update?.state?.personVisible == true
            // Every frame with a person in view (not only the ~5/s the model ran on): slow devices such as the
            // emulator (~3 FPS) would otherwise not reach the server's minimum of 15 samples in 5 s.
            val normalized = if (visible) {
                pipeline.calibration?.let { cal -> frame.landmarks?.let { cal.normalize(FeatureExtractor.extract(it)) } }
            } else null
            _challengeFrames.tryEmit(ChallengeFrame(frame.timestampMs, visible, normalized))
        }

        _state.update {
            it.copy(
                posture = result?.update?.state,
                lastPrediction = result?.prediction ?: it.lastPrediction,
                nose = frame.nose,
                leftShoulder = frame.leftShoulder,
                rightShoulder = frame.rightShoulder,
                imageWidth = frame.imageWidth,
                imageHeight = frame.imageHeight,
                poseFps = rate(frameTimes),
                classificationsPerSecond = rate(classificationTimes),
                classifyMs = classifyMsAvg,
                session = sessionStats.current,
                latency = latencyStats.summary(),
            )
        }
        logOncePerSecond(frame.timestampMs)
        if (result != null) record(pipeline, frame, result)
    }

    // --- Step 6: recording ------------------------------------------------------------------------

    private fun startRecording(pipeline: PosturePipeline, guided: Boolean) {
        stopRecording(null)
        val calibration = pipeline.calibration
        if (calibration == null) {
            _state.update { it.copy(lastSessionMessage = "Calibrate first.") }
            return
        }
        if (guided) { // the test starts with empty smoothing and timers
            pipeline.reset()
            batcher.reset()
        }

        val app = getApplication<Application>()
        val baseDir = app.getExternalFilesDir("sessions") ?: File(app.filesDir, "sessions")
        val name = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + if (guided) "_guided" else "_free"
        val scenarioForSession = if (guided) GuidedScenario() else null
        val meta = buildMap {
            put("type", if (guided) "guided" else "free")
            put("started", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            put("phone", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("android", "${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            put("pose_confidence", PoseDetector.MONITORING_CONFIDENCE.toString())
            put("smoothing", "20 predictions, bad if >= 14")
            put("inference_interval_ms", "200")
            put("classifier_mode", _state.value.classifierMode.name)
            if (cloudMode) {
                put("server_url", serverUrl)
                put("cloud_batch", "${batcher.batchSize} samples or ${batcher.maxWaitMs} ms")
            }
            put("sign_after_ms", "3000")
            put("alert_after_ms", _state.value.alertAfterMs.toString())
            scenarioForSession?.let { sc ->
                put("scenario", sc.steps.joinToString(" | ") { "${it.kind.csvName} ${it.durationMs / 1000}s" })
            }
            calibration.toMap().forEach { (k, v) -> put("calibration_$k", v.toString()) }
        }
        try {
            recorder = SessionRecorder(File(baseDir, name), meta)
        } catch (e: Exception) {
            Log.e(TAG, "Could not create the session files", e)
            _state.update { it.copy(lastSessionMessage = "Could not start recording: ${e.message}") }
            return
        }
        scenario = scenarioForSession
        sessionStartMs = null // set by the first frame (same clock as the frames)
        lastBatteryMs = Long.MIN_VALUE
        Log.i(TAG, "Recording to ${File(baseDir, name)}")
        _state.update { it.copy(recording = RecordingUi(guided, 0, 0), lastSessionMessage = null) }
    }

    private fun record(pipeline: PosturePipeline, frame: PoseFrame, result: PosturePipeline.Result) {
        val rec = recorder ?: return
        val start = sessionStartMs ?: frame.timestampMs.also { sessionStartMs = it }
        val t = frame.timestampMs - start

        val sc = scenario
        val position = sc?.positionAt(t)
        if (sc != null && position == null) {
            stopRecording("Guided test finished.")
            return
        }

        val state = result.update.state
        val landmarks = frame.landmarks
        val features = pipeline.calibration?.let { cal -> landmarks?.let { cal.normalize(FeatureExtractor.extract(it)) } }
        rec.writeFrame(
            FrameRecord(
                tMs = t,
                step = position?.index ?: -1,
                segment = position?.step?.kind?.csvName ?: "",
                groundTruth = position?.step?.kind?.groundTruth ?: -1,
                personVisible = state.personVisible,
                newPrediction = result.prediction?.label ?: -1,
                confidence = state.confidence,
                smoothedLabel = state.smoothedLabel,
                signShown = state.badPostureShown,
                badSeconds = state.badSeconds,
                features = features,
            )
        )
        if (lastBatteryMs == Long.MIN_VALUE || t - lastBatteryMs >= BATTERY_EVERY_MS) {
            lastBatteryMs = t
            try {
                rec.writeBattery(batteryReader.read(t))
            } catch (e: Exception) {
                Log.w(TAG, "Battery read failed", e)
            }
        }
        if (t - lastFlushMs >= 1000) {
            lastFlushMs = t
            rec.flush()
        }

        val ui = if (position != null && sc != null) {
            RecordingUi(
                guided = true,
                elapsedSeconds = (t / 1000).toInt(),
                frames = rec.frameCount,
                stepNumber = position.index + 1,
                stepCount = sc.steps.size,
                stepKind = position.step.kind.csvName,
                instruction = position.step.instruction,
                secondsLeftInStep = ((position.msLeftInStep + 999) / 1000).toInt(),
            )
        } else {
            RecordingUi(guided = false, elapsedSeconds = (t / 1000).toInt(), frames = rec.frameCount)
        }
        _state.update { it.copy(recording = ui) }
    }

    /** Closes the files. [message] = null: no message (e.g. replaced by a new recording). */
    private fun stopRecording(message: String?) {
        val rec = recorder ?: return
        recorder = null
        scenario = null
        sessionStartMs = null
        lastFlushMs = 0L
        try {
            rec.close()
        } catch (e: Exception) {
            Log.w(TAG, "Closing the session files failed", e)
        }
        Log.i(TAG, "Saved ${rec.frameCount} frames to ${rec.folder}")
        _state.update {
            it.copy(
                recording = null,
                lastSessionMessage = message?.let { m -> "$m Saved ${rec.frameCount} frames to ${rec.folder.absolutePath}" }
                    ?: it.lastSessionMessage,
            )
        }
    }

    // --- Step 8: on-device / cloud ---------------------------------------------------------------

    private fun applyMode(pipeline: PosturePipeline, mode: ClassifierMode, url: String) {
        val cloud = mode != ClassifierMode.ON_DEVICE // EDGE (optional 3-tier) = same client, the PC's address
        cloudMode = cloud
        serverUrl = url
        pipeline.deferClassification = cloud
        batcher.reset()
        latencyStats.reset()
        transport = if (cloud) HttpPredictTransport(url) else null
        Log.i(TAG, "Classifier mode: $mode" + if (cloud) " ($url)" else "")
        _state.update { it.copy(classifierMode = mode, latency = null, cloudProblem = null, cloudDroppedSamples = 0) }
    }

    /** Sends the next batch in the background. The answer comes back through [inputs] as [Input.CloudAnswer]. */
    private fun sendBatchIfReady(nowMs: Long) {
        val client = transport ?: return
        val batch = batcher.takeBatchIfReady(nowMs) ?: return
        val waitMs = nowMs - batch.oldestSampleMs
        viewModelScope.launch(Dispatchers.IO) {
            val start = System.nanoTime()
            val answer = try {
                val response = client.predictBatch(batch.samples)
                Input.CloudAnswer(batch, response, elapsedMs(start), waitMs, null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Input.CloudAnswer(batch, null, elapsedMs(start), waitMs, HttpPredictTransport.describeError(e))
            }
            inputs.trySend(answer)
        }
    }

    private fun onCloudAnswer(pipeline: PosturePipeline, answer: Input.CloudAnswer) {
        if (!batcher.onAnswer(answer.batch)) return // sent before a recalibration / mode switch: ignore
        val response = answer.response
        response?.let { pipeline.addLatePredictions(it.predictions) } // applied on the next frame
        onLatency(
            LatencyRecord(
                tMs = sessionTime(lastFrameMs),
                mode = LatencyRecord.CLOUD,
                samples = answer.batch.samples.size,
                waitMs = answer.waitMs.toDouble(),
                roundTripMs = answer.roundTripMs,
                serverMs = response?.serverMs,
                requestBytes = response?.requestBytes ?: 0,
                responseBytes = response?.responseBytes ?: 0,
                ok = response != null,
                error = answer.error,
            )
        )
        if (answer.error != null) Log.w(TAG, "Cloud request failed: ${answer.error}")
        _state.update { it.copy(cloudProblem = answer.error, cloudDroppedSamples = batcher.droppedSamples) }
    }

    /** Live statistics + latency.csv while a session is being recorded. */
    private fun onLatency(record: LatencyRecord) {
        latencyStats.add(record)
        if (sessionStartMs != null) recorder?.writeLatency(record)
    }

    private fun sessionTime(timestampMs: Long): Long = sessionStartMs?.let { timestampMs - it } ?: 0L

    private fun elapsedMs(startNanos: Long) = (System.nanoTime() - startNanos) / 1_000_000.0

    private fun addTime(times: ArrayDeque<Long>, timeMs: Long, keep: Int) {
        times.addLast(timeMs)
        while (times.size > keep) times.removeFirst()
    }

    private fun rate(times: ArrayDeque<Long>): Double =
        if (times.size < 2) 0.0 else (times.size - 1) * 1000.0 / (times.last() - times.first()).coerceAtLeast(1)

    private fun logOncePerSecond(nowMs: Long) {
        if (nowMs - lastLogMs < 1000) return
        lastLogMs = nowMs
        val s = _state.value
        val p = s.posture
        Log.i(
            TAG,
            String.format(
                Locale.US, "visible=%s smoothed=%s sign=%s bad=%.1fs last=%s fps=%.1f cls/s=%.1f model=%.2fms",
                p?.personVisible, p?.smoothedLabel, p?.badPostureShown, p?.badSeconds ?: 0f,
                s.lastPrediction, s.poseFps, s.classificationsPerSecond, s.classifyMs,
            )
        )
    }

    override fun onCleared() {
        inputs.close()
        analysisExecutor.shutdown()
        detector?.close()
    }

    companion object {
        private const val TAG = "Monitor"
        const val ALERT_MS = 10 * 60_000L // 10 min continuous bad posture (D6)
        const val TEST_ALERT_MS = 30_000L // test mode
        private const val BATTERY_EVERY_MS = 10_000L

        fun configFor(testMode: Boolean) = PostureConfig(longAlertMs = if (testMode) TEST_ALERT_MS else ALERT_MS)
    }
}
