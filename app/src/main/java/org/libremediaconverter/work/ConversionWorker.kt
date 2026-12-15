package org.libremediaconverter.work

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkerParameters
import androidx.work.hasKeyWithValueOfType
import androidx.work.workDataOf
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import org.libremediaconverter.convert.ConversionDependencies
import org.libremediaconverter.convert.InputQuery
import org.libremediaconverter.convert.OutputPublisher
import org.libremediaconverter.convert.StagingNames
import org.libremediaconverter.model.AudioCodec
import org.libremediaconverter.model.Container
import org.libremediaconverter.model.ContainerCapabilities
import org.libremediaconverter.model.ConversionRequest
import org.libremediaconverter.model.ConversionRouter
import org.libremediaconverter.model.Engine
import org.libremediaconverter.model.EnginePreference
import org.libremediaconverter.model.OutputFormat
import org.libremediaconverter.model.OutputSpec
import org.libremediaconverter.model.QualityTier
import org.libremediaconverter.model.Validation
import org.libremediaconverter.model.VideoCodec
import java.io.File

private data class EngineExecution(val engine: Engine, val reason: ConversionRouter.Reason)

/**
 * Runs one conversion as durable, cancellable background work.
 *
 * WorkManager rather than a bare foreground service: the queue survives process death,
 * cancellation and progress are already modelled, and `WorkInfo` gives the UI a Flow to
 * observe. That durability is what makes the six-hour foreground-service timeout
 * recoverable instead of fatal.
 *
 * Enqueued as **expedited** work, with `RUN_AS_NON_EXPEDITED_WORK_REQUEST`. This paragraph said
 * the opposite until 2026-09-06 — "deliberately *not* used… the wrong shape for a multi-minute
 * transcode" — and the quota it named does not reach a transcode the way it reads:
 *
 *  - The quota belongs to the *JobScheduler* job, and `SystemJobInfoConverter:135` in
 *    work-runtime 2.11.2 sets `JobInfo.setExpedited(true)` only when `!isRetry && !isDelayed`.
 *    A retry is therefore scheduled exactly as every job is scheduled today.
 *  - A job the system stops mid-run does not get its answer from [FailureOutcome].
 *    `WorkerWrapper.interrupt` cancels the worker's coroutine with a `WorkerStoppedException`,
 *    which its `launch` resolves as `ResetWorkerStatus` — the worker's own `Result` is discarded
 *    and the work re-enqueued with backoff, whatever it returned. So a quota stop is a retry, and
 *    the `CancellationException` arm in [doWork] is what deletes the partial on the way through.
 *
 * What it buys is narrower than "conversions start sooner", and the narrowness is the honest part:
 * `GreedyScheduler` starts unconstrained, undelayed work in-process the moment it is enqueued and
 * carries no `expedited` branch at all, so a conversion begun from the open app runs exactly when
 * it ran before — the common case does not move. The flag is for the job that has to go *through*
 * JobScheduler because no process is left to start it: one still enqueued when the app died.
 * `SystemJobScheduler.schedule` re-converts the spec every time it schedules, so such a job is
 * expedited on the way back in, and a retried one is not. `RUN_AS_NON_EXPEDITED_WORK_REQUEST`
 * rather than `DROP_WORK_REQUEST`: an invisible quota is no reason to throw a user's conversion
 * away, and `SystemJobScheduler:198` degrades it to an ordinary job instead.
 *
 * That durability is not free, and the queue surviving is not the same as the job surviving.
 * When WorkManager recovers a job after process death the app is by definition in the background,
 * where the system refuses to start a foreground service — so the recovered attempt's
 * `setForeground` throws. Handling that inside [doWork] rather than letting it escape is what
 * turns the recovery into a retry instead of a terminal failure; see [FailureOutcome].
 */
@UnstableApi
class ConversionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private val notifications = ConversionNotifications(applicationContext)

    // Resolved through ConversionDependencies so tests can force the failure paths.
    private val publisher = ConversionDependencies.publisher(applicationContext)

    override suspend fun doWork(): Result {
        val inputUri = inputData.getString(KEY_INPUT_URI)?.let(Uri::parse)
            ?: return Result.failure(workDataOf(KEY_ERROR to "No input file."))
        val displayName = displayName()
        // Absent, not zero, when nobody could say -- see InputQuery. `getLong(key, 0L)` is what
        // made those two the same number, and `hasSpaceFor(0)` is only "is there 128 MB free".
        val declaredSize = inputData
            .takeIf { it.hasKeyWithValueOfType<Long>(KEY_SIZE_BYTES) }
            ?.getLong(KEY_SIZE_BYTES, 0L)
        val spec = readSpec()
        // Looked up rather than `valueOf`, for the reason [readSpec] gives twelve lines below and
        // for one more: these three reads sit ABOVE the try. A name this build does not define --
        // which is what a downgrade with work still queued produces, the same previous-version case
        // JobTags is written for -- threw IllegalArgumentException straight past the catch, taking
        // the retry, the error message and the staged file's delete with it. That is the escape
        // shape setForeground was moved inside the try to end.
        val quality = inputData.getString(KEY_QUALITY)
            ?.let { name -> QualityTier.entries.firstOrNull { it.name == name } }
            ?: QualityTier.FAST
        val preference = inputData.getString(KEY_ENGINE_PREFERENCE)
            ?.let { name -> EnginePreference.entries.firstOrNull { it.name == name } }
            ?: EnginePreference.AUTO

        if (!hasRoomFor(declaredSize, inputUri)) {
            return Result.failure(workDataOf(KEY_ERROR to "Not enough free space to convert."))
        }

        // Named before anything below can throw, so every exit has the handle to clean up with.
        // This only builds a path -- nothing is written until an engine opens it -- so naming it
        // early costs nothing, and it is what lets the catch collect a partial an earlier attempt
        // left behind under the same name.
        //
        // Keyed on this job's id rather than on the input's display name: two conversions of files
        // that happen to share a name are two jobs, and used to be one file. See StagingNames.
        val staged = publisher.createStagingFile(StagingNames.forJob(id, spec.extension))

        return try {
            // Inside the try, and that placement is the whole point. setForeground() throws
            // ForegroundServiceStartNotAllowedException when the system refuses a background
            // foreground-service start -- which is exactly what a WorkManager restart after
            // process death is. With it above the try that throw escaped doWork() entirely: no
            // retry, no error in the output Data, and no staged.delete(). MediaProbe.probe below
            // was outside for the same reason and had the same problem.
            //
            // Posted through getForegroundInfo() rather than built here a second time -- see that
            // override for what the duplicate cost.
            setForeground(getForegroundInfo())

            // Through the seam rather than MediaProbe directly. The seam already existed for the
            // ViewModel and the worker was the last caller bypassing it, which is why nothing on
            // the JVM could reach a line below this one: FFprobe's loader throws a bare
            // java.lang.Error with no native library present. The app and the instrumented tests
            // get the real probe, exactly as before.
            val probe = ConversionDependencies.probe(applicationContext, inputUri)
            val devices = ConversionDependencies.deviceCodecs()
            val request = ConversionRequest(
                spec = spec,
                quality = quality,
                enginePreference = preference,
                probe = probe,
                hardwareEncodeAvailable = devices.canEncode(spec.videoCodec),
            )
            // The picker refuses an impossible combination before Convert is tappable, but a job
            // can also arrive from a queued request made before the settings changed, or from a
            // direct ConversionWorker.request(...) call. Checking here means an invalid spec fails
            // with the reason rather than being silently coerced into something else.
            val validation = ContainerCapabilities.validate(spec, probe)
            if (validation is Validation.Invalid) {
                Log.w(TAG, "Refusing $spec for $displayName: ${validation.message}")
                return Result.failure(workDataOf(KEY_ERROR to validation.message))
            }

            val decision = ConversionRouter.route(request, devices)
            Log.i(TAG, "Routing $displayName -> $spec via ${decision.engine} (${decision.reason})")

            val execution = executeConversion(decision, request, inputUri, staged, displayName)
            Result.success(
                workDataOf(
                    KEY_OUTPUT_PATH to staged.absolutePath,
                    KEY_ENGINE_USED to execution.engine.name,
                    KEY_ROUTE_REASON to execution.reason.explanation,
                    // Reported rather than left to be recomputed. The spec arrives here as input
                    // Data, and WorkInfo never hands input Data back -- so this is the only moment
                    // at which anything knows both the input's name and the spec that ran. A
                    // ViewModel deriving it later has only its own picker, which is not the same
                    // thing and is not the same thing in two different ways: a reattached job's
                    // spec was never in those settings, and a live picker can move mid-job.
                    KEY_SUGGESTED_NAME to outputNameFor(displayName, spec),
                    KEY_MIME_TYPE to spec.mimeType,
                ),
            )
        } catch (e: CancellationException) {
            // Cancellation is not a result, and answering it with one breaks structured
            // concurrency: this coroutine would report completion inside a scope that has already
            // been cancelled. Invisible today only because WorkManager marks the work CANCELLED
            // itself and ignores whatever the worker returned.
            //
            // The delete still has to happen, and has to happen here. A cancelled attempt leaves a
            // partial in staging, the next attempt starts from the top rather than resuming it,
            // and this is the only code holding the handle.
            staged.delete()
            throw e
        } catch (e: Throwable) {
            staged.delete()
            outcomeFor(e)
        }
    }

    private suspend fun executeConversion(
        decision: ConversionRouter.Decision,
        request: ConversionRequest,
        inputUri: Uri,
        staged: File,
        displayName: String,
    ): EngineExecution {
        val engineUsed = when (decision.engine) {
            Engine.MEDIA3 -> runMedia3OrFallBack(request, inputUri, staged, displayName)
            Engine.FFMPEG -> {
                runFFmpeg(request, inputUri, staged, displayName)
                Engine.FFMPEG
            }
        }
        val reason = if (decision.engine == Engine.MEDIA3 && engineUsed == Engine.FFMPEG) {
            ConversionRouter.Reason.MEDIA3_FAILED
        } else {
            decision.reason
        }
        return EngineExecution(engineUsed, reason)
    }

    /**
     * Whether staging can take this job, asking the input itself when nothing else has.
     *
     * [declared] is what the picker found, carried in this job's `Data`. It is absent for work
     * enqueued before the size became optional, for a [request] built by hand, and for a file
     * whose provider would not answer — so the fallback opens the input and asks the descriptor,
     * which is one syscall on a file the conversion is about to open anyway. It runs only when
     * [declared] is null, so an ordinary job pays nothing for it.
     *
     * When even that cannot answer, the *question* changes rather than a number being invented:
     * [OutputPublisher.hasSpaceForUnknownSize] is the documented "all that is left to check is
     * the headroom", and it is not a refusal. Failing every job whose provider is quiet would be
     * a worse defect than the vacuous check it replaces.
     */
    private fun hasRoomFor(declared: Long?, inputUri: Uri): Boolean {
        val bytes = declared ?: InputQuery.sizeOf(applicationContext, inputUri)
        if (bytes == null) {
            Log.i(TAG, "Nothing could size $inputUri; checking headroom only.")
            return publisher.hasSpaceForUnknownSize()
        }
        return publisher.hasSpaceFor(bytes)
    }

    /**
     * The dynamic half of the routing rules.
     *
     * The static predicates catch what is knowably unsupported, but hardware encoders
     * are vendor-declared and, per the platform's own documentation, "cannot be tested
     * for correctness". A device that claims HEVC support and then fails mid-export is
     * a real and common failure. Rather than surface that to the user as a failed
     * conversion, retry the same job in software — slower, but it produces the file.
     */
    private suspend fun runMedia3OrFallBack(
        request: ConversionRequest,
        inputUri: Uri,
        staged: File,
        displayName: String,
    ): Engine {
        val engine = ConversionDependencies.hardware(applicationContext)
        try {
            engine.transcode(inputUri, staged, request) { percent ->
                publishProgress(displayName, percent)
            }
            return Engine.MEDIA3
        } catch (e: Throwable) {
            if (isCancellation(e)) throw e
            Log.w(TAG, "Hardware conversion failed; retrying in software.", e)
        } finally {
            engine.close()
        }

        staged.delete()
        runFFmpeg(request, inputUri, staged, displayName)
        return Engine.FFMPEG
    }

    private suspend fun runFFmpeg(request: ConversionRequest, inputUri: Uri, staged: File, displayName: String) {
        // FFmpeg needs a path. ffkitsaf bridges a content:// URI for reading; the read
        // side is seekable for local providers, which is all the demuxer needs. Output
        // still goes to a real cache path — see OutputPublisher.
        val inputPath = if (inputUri.scheme == "content") {
            FFmpegKitConfig.getSafParameterForRead(applicationContext, inputUri)
        } else {
            inputUri.path
        } ?: error("Could not open the input file.")

        ConversionDependencies.software()
            .run(request, inputPath, staged, request.probe.durationMs) { percent ->
                publishProgress(displayName, percent)
            }
    }

    private var lastNotified = 0L

    /**
     * Reports how far along the conversion is, through WorkManager rather than around it.
     *
     * This used to call `NotificationManager.notify(NOTIFICATION_ID, …)` directly — on the very id
     * WorkManager owns through [setForeground], with a notification built `setOngoing(true)`. Two
     * owners of one id is a race, and on a Pixel 10 Pro XL it was lost on attempt 3 of 12 while
     * cancelling a `BEST`-tier job: WorkManager tore the notification down at +300 ms and a tick
     * still in flight put it back at +700 ms, where it stayed for ten minutes with no app process
     * left to cancel it. The orphan's record carried `flags=ONGOING_EVENT|ONLY_ALERT_ONCE` and no
     * `FOREGROUND_SERVICE` — which is what identifies the poster, since WorkManager's own goes out
     * with that flag.
     *
     * Two things stop that, and they are independent on purpose:
     *
     *  - **Nothing is published once the worker is stopped.** A tick arriving after the stop has
     *    nobody left to report to, and posting one is exactly the resurrection above.
     *  - **What is published goes through [setForegroundAsync].** The foreground notification is
     *    WorkManager's to post and to withdraw; sharing the id with it was the defect, not merely
     *    the mechanism of it. `setForegroundAsync` also refuses on its own for work that has
     *    already finished, which closes the window `isStopped` can only narrow.
     *
     * The `~1/sec` throttle is unchanged in effect and unchanged in reason: FFmpeg's statistics
     * callback and Media3's progress polling both fire several times a second, and pushing every
     * one of them janks the system UI. Routing them through WorkManager does not make them cheap.
     *
     * The future is deliberately not awaited — this is called from an engine callback, which is
     * not a coroutine — and both of its failure modes are benign, so a refusal is logged rather
     * than propagated. The initial [setForeground] in [doWork] is a different matter entirely and
     * stays a suspending call inside the `try`: a denial *there* is what [FailureOutcome] turns
     * into a retry rather than a terminal failure.
     */
    private fun publishProgress(displayName: String, percent: Int) {
        if (isStopped) return
        setProgressAsync(workDataOf(KEY_PROGRESS to percent))
        val now = System.currentTimeMillis()
        if (now - lastNotified < NOTIFICATION_INTERVAL_MS) return
        lastNotified = now
        val posted = setForegroundAsync(foregroundInfo(displayName, percent, indeterminate = false))
        posted.addListener({ logIfRefused(posted) }, Runnable::run)
    }

    /**
     * Notes a progress update WorkManager would not take, without making it the job's problem.
     *
     * The one that actually happens is a job finishing between [publishProgress]'s `isStopped`
     * check and the update reaching the task thread: `WorkForegroundUpdater` refuses to post for
     * work whose state is already terminal, which is the behaviour being relied on rather than
     * worked around. Logged so it is greppable instead of vanishing into an unobserved future.
     */
    private fun logIfRefused(posted: ListenableFuture<Void>) {
        runCatching { posted.get() }
            .onFailure { Log.d(TAG, "Progress update refused; the job is already finishing.", it) }
    }

    private fun isCancellation(e: Throwable): Boolean = e is CancellationException || isStopped

    /**
     * Turns whatever ended the attempt into a `Result`. [FailureOutcome] owns the rules.
     *
     * Three answers, because there are three genuinely different situations: the work is still
     * valid and should run later, the system will not let it run and the user has to be told how
     * to unblock it, or the conversion itself failed and the reason belongs on screen.
     */
    private fun outcomeFor(cause: Throwable): Result =
        when (FailureOutcome.forFailure(stopReason, cause, runAttemptCount)) {
            FailureOutcome.RETRY -> {
                Log.w(TAG, "Conversion interrupted; will retry.", cause)
                Result.retry()
            }
            FailureOutcome.FOREGROUND_DENIED -> {
                Log.e(TAG, "Foreground start refused $runAttemptCount times; giving up.", cause)
                Result.failure(workDataOf(KEY_ERROR to FailureOutcome.FOREGROUND_DENIED_MESSAGE))
            }
            FailureOutcome.FAIL -> {
                Log.e(TAG, "Conversion failed.", cause)
                Result.failure(workDataOf(KEY_ERROR to (cause.message ?: GENERIC_FAILURE_MESSAGE)))
            }
        }

    /**
     * Reads the output spec out of the worker's input Data.
     *
     * Carried as three separate strings rather than one preset name: the picker can now produce
     * combinations no preset covers, so there is no enum entry to name. Unknown or missing values
     * fall back to the default preset rather than throwing — a worker that crashes on malformed
     * input reports "conversion failed" with no useful message.
     */
    private fun readSpec(): OutputSpec {
        val fallback = OutputFormat.MP4_H265.spec
        val container = inputData.getString(KEY_CONTAINER)
            ?.let { name -> Container.entries.firstOrNull { it.name == name } }
            ?: return fallback
        val video = inputData.getString(KEY_VIDEO_CODEC)
            ?.let { name -> VideoCodec.entries.firstOrNull { it.name == name } }
            ?: return fallback
        val audio = inputData.getString(KEY_AUDIO_CODEC)
            ?.let { name -> AudioCodec.entries.firstOrNull { it.name == name } }
            ?: return fallback
        return OutputSpec(container, video, audio)
    }

    /**
     * What this job's input is called, or [InputQuery.FALLBACK_DISPLAY_NAME] when nothing named it.
     *
     * One read rather than the two copies of `?: "input"` that [doWork] and [getForegroundInfo]
     * each carried, and against `InputQuery`'s constant rather than a third literal of the same
     * string: it is the same fallback the picker uses, and it reaches the save dialog as
     * `input_converted.mp4`.
     */
    private fun displayName(): String = inputData.getString(KEY_DISPLAY_NAME) ?: InputQuery.FALLBACK_DISPLAY_NAME

    /**
     * The notification a starting conversion posts, and now the only definition of it.
     *
     * This is WorkManager's hook for expedited work, and **it will not be called on any device
     * this app supports.** `WorkForeground.kt:38` in work-runtime 2.11.2 opens with
     * `if (!spec.expedited || Build.VERSION.SDK_INT >= 31) return`, that function is the library's
     * only caller of `getForegroundInfoAsync()`, and `minSdk` is 33. So #252's premise — that
     * enqueueing expedited work would make these lines live — is false, and `setExpedited` alone
     * would have left them exactly as cold as the first instrumented coverage read found them.
     *
     * What makes them live is [doWork] posting *this* instead of building its own copy. The two
     * were identical — same title, `percent = 0`, `indeterminate = true` — so one was a duplicate
     * that could drift, and the one nothing executed is the one that would have drifted silently.
     */
    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(
        displayName(),
        percent = 0,
        indeterminate = true,
    )

    private fun foregroundInfo(title: String, percent: Int, indeterminate: Boolean) = ForegroundInfo(
        NOTIFICATION_ID,
        notifications.build(id, title, percent, indeterminate),
        ConversionForegroundType.current(),
    )

    companion object {
        /**
         * The last resort when a conversion fails and the exception says nothing.
         *
         * Shared with `ConversionViewModel`, whose `FAILED` arm falls back to the same sentence when
         * the output `Data` carries no error — a worker killed before it could write one, which a
         * refused foreground start after a process restart produces. The two are a chain rather than
         * a coincidence: this is what goes *into* `KEY_ERROR`, and that is what is said when
         * `KEY_ERROR` never arrived. The user cannot tell those apart and should not have to.
         *
         * See [ConcatWorker.GENERIC_FAILURE_MESSAGE] for the join-side twin, and the note there
         * about why the neighbouring `Log.e` keeps its own literal.
         */
        const val GENERIC_FAILURE_MESSAGE: String = "Conversion failed."

        const val KEY_INPUT_URI = "input_uri"
        const val KEY_DISPLAY_NAME = "display_name"
        const val KEY_SIZE_BYTES = "size_bytes"
        const val KEY_CONTAINER = "container"
        const val KEY_VIDEO_CODEC = "video_codec"
        const val KEY_AUDIO_CODEC = "audio_codec"
        const val KEY_QUALITY = "quality"
        const val KEY_ENGINE_PREFERENCE = "engine_preference"
        const val KEY_PROGRESS = "progress"
        const val KEY_OUTPUT_PATH = "output_path"
        const val KEY_ENGINE_USED = "engine_used"
        const val KEY_ROUTE_REASON = "route_reason"

        /** The name to offer in the save dialog, and the type to open it with. */
        const val KEY_SUGGESTED_NAME = "suggested_name"
        const val KEY_MIME_TYPE = "mime_type"
        const val KEY_ERROR = "error"

        private const val NOTIFICATION_ID = 1001
        private const val NOTIFICATION_INTERVAL_MS = 1_000L
        private const val TAG = "ConversionWorker"

        /**
         * The name to suggest in the save dialog.
         *
         * The extension comes from the container and whether a video track survives, so Matroska
         * yields `.mkv` or `.mka` and MP4 yields `.mp4` or `.m4a` without a preset having to
         * enumerate both.
         *
         * No longer the staged name as well. Staging is keyed on the job id -- see [StagingNames]
         * -- so this is only ever the string offered to the user, which is also what makes it safe
         * for it to carry a display name the app does not control.
         */
        fun outputNameFor(inputName: String, spec: OutputSpec): String = inputName.substringBeforeLast('.', inputName) +
            "_converted.${spec.extension}"

        /**
         * The name and size are tagged as well as passed as input `Data`, and that is not
         * redundant. `WorkInfo` hands back a job's tags and its output but never the `Data` it
         * was enqueued with, so after a restart the tags are the only way for the UI to say
         * *which file* a job it did not start is working on. See [JobTags].
         */
        fun request(
            inputUri: Uri,
            displayName: String,
            sizeBytes: Long?,
            spec: OutputSpec = OutputFormat.MP4_H265.spec,
            quality: QualityTier = QualityTier.FAST,
            enginePreference: EnginePreference = EnginePreference.AUTO,
        ) = OneTimeWorkRequestBuilder<ConversionWorker>()
            // Expedited, so the jobs that do go through JobScheduler are treated as the
            // user-initiated work they are -- see the class KDoc for what that is and is not worth.
            // Safe to set here and only because of what this builder does not do: `build()` refuses
            // an expedited request carrying an initial delay or any constraint but network and
            // storage, and none of the three is set below.
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .addTag(JobTags.displayName(displayName))
            // Neither the tag nor the Data entry is written for a size nobody knows. A `Data` has
            // no null, so the absence of the key *is* the unknown — and a tag reading
            // `size-bytes:0` would come back through Reattachment as a confident claim that the
            // user's file is empty.
            .apply { sizeBytes?.let { addTag(JobTags.sizeBytes(it)) } }
            .setInputData(
                Data.Builder()
                    .putString(KEY_INPUT_URI, inputUri.toString())
                    .putString(KEY_DISPLAY_NAME, displayName)
                    .apply { sizeBytes?.let { putLong(KEY_SIZE_BYTES, it) } }
                    .putString(KEY_CONTAINER, spec.container.name)
                    .putString(KEY_VIDEO_CODEC, spec.videoCodec.name)
                    .putString(KEY_AUDIO_CODEC, spec.audioCodec.name)
                    .putString(KEY_QUALITY, quality.name)
                    .putString(KEY_ENGINE_PREFERENCE, enginePreference.name)
                    .build(),
            )
            .build()
    }
}
