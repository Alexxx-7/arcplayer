package com.aeswox.arcplayer

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.TextureView
import android.view.View
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aeswox.arcplayer.playback.FrameRateMatch
import com.aeswox.arcplayer.playback.NextUp
import com.aeswox.arcplayer.playback.SeekHold
import com.aeswox.arcplayer.playback.TrackChoice
import com.aeswox.arcplayer.stream.BufferGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

// ============================================================================
// PLAYER ENGINES — the shared half of every playback engine
// ============================================================================

/** Subtitle lift is asked for as a share of the picture's height, and 40 % is already most of a line. */
internal const val SUBTITLE_LIFT_MAX_PERCENT = 40

/**
 * Safe baseline margin (~6% of picture height) so subtitles never clip against the bottom
 * of the phone in Cinema fill (2.35:1) mode or collide with the system gesture bar in Fit mode.
 */
internal const val SUBTITLE_BASE_MARGIN_PERCENT = 6
internal const val SUBTITLE_LIFT_MIN_PERCENT = -SUBTITLE_BASE_MARGIN_PERCENT

/** The band the size control is allowed to move inside, measured against the size the player uses today. */
internal const val SUBTITLE_SIZE_MIN_PERCENT = 60
internal const val SUBTITLE_SIZE_MAX_PERCENT = 200

/** One tap on either control. Small enough that a viewer can stop on the look they came for. */
internal const val SUBTITLE_LIFT_STEP_PERCENT = 4
internal const val SUBTITLE_SIZE_STEP_PERCENT = 20

/** One audio or subtitle track as the track sheets list it: a player id and a human name. */
data class TrackOption(
    val id: Int,
    val name: String
)

/**
 * The two engines behind playback. Media3 (ExoPlayer) is the default engine; LibVLC is the
 * second answer, selectable in Settings and applied from the next film that opens.
 */
enum class PlayerEngineKind(val label: String, val summary: String) {
    MEDIA3("ExoPlayer", "AndroidX Media3 engine — platform codecs with a subtitle overlay tuned to the app."),
    LIBVLC("LibVLC", "VideoLAN engine — the broadest codec support, subtitles drawn into the picture."),
}

/** Builds the engine a film will play on. Called once per player screen, on the main thread. */
fun PlayerEngineKind.createEngine(
    context: Context,
    subtitleLiftPercent: Int,
    subtitleSizePercent: Int
): ArcPlayerEngine = when (this) {
    PlayerEngineKind.LIBVLC -> ArcVlcPlayerEngine(context, subtitleLiftPercent, subtitleSizePercent)
    PlayerEngineKind.MEDIA3 -> ArcExoPlayerEngine(context, subtitleLiftPercent, subtitleSizePercent)
}

/**
 * Everything a player owes the app, with the player-specific half left to the subclasses.
 *
 * The shared half is where the whole cloud-streaming contract lives, and it is deliberately
 * player-agnostic: a seek waits for bytes through [onCloudSeek] and holds stale ticks off the
 * scrubber with [SeekHold]; a tick is believed only when it travelled at about the speed of the
 * film, which is what keeps a hole in a streamed file from reading as a finished episode; an end
 * report is judged by [NextUp.isHonestEnding] before the app files it as a finish; and the resume
 * point stays at the furthest frame that genuinely played. None of that knows which decoder is
 * underneath it, and both engines inherit it unchanged.
 *
 * A subclass supplies the transport: opening a file, play/pause/stop, seeks, the surface, the
 * track lists, and where subtitles actually render. Those are the members marked abstract below.
 */
@Stable
abstract class ArcPlayerEngine protected constructor(
    context: Context,
    initialSubtitleLiftPercent: Int = 0,
    initialSubtitleSizePercent: Int = 100
) {
    protected val appContext: Context = context.applicationContext
    protected val mainHandler = Handler(Looper.getMainLooper())

    /**
     * The viewer's subtitle placement: a lift off the bottom of the picture and a size against
     * the engine's own.
     *
     * Declared up here because a LibVLC instance reads both numbers when it is built — a property
     * read before its own initialiser runs would answer zero rather than what the viewer asked.
     */
    var subtitleLiftPercent by mutableIntStateOf(
        initialSubtitleLiftPercent.coerceIn(SUBTITLE_LIFT_MIN_PERCENT, SUBTITLE_LIFT_MAX_PERCENT)
    )
        protected set
    var subtitleSizePercent by mutableIntStateOf(
        initialSubtitleSizePercent.coerceIn(SUBTITLE_SIZE_MIN_PERCENT, SUBTITLE_SIZE_MAX_PERCENT)
    )
        protected set

    /** Asked to remember the two numbers above, so the next film — and the next launch — starts with them. */
    var onSubtitleStyleChange: ((liftPercent: Int, sizePercent: Int) -> Unit)? = null

    /**
     * Told where the play head is, so a file that is still arriving can keep its download window
     * ahead of it. Null for everything on the device already.
     */
    var onStreamPosition: ((Long) -> Unit)? = null

    /**
     * Asked before a seek is handed to the player, for a file that is only partly on disk. Telegram
     * has to carry that byte range over first: the player reads a hole as the end of the media, and
     * a seek that lands in one does not come back. Asked again while it answers false, because the
     * wait is what keeps the fetch alive. Null for local files, which never wait.
     */
    var onCloudSeek: (suspend (Long) -> Boolean)? = null

    /**
     * Returns how many non-sparse bytes are readable starting at a byte offset on a cloud file,
     * waiting for TDLib to deliver them if needed. Null for local/whole files.
     */
    @Volatile
    var onAwaitReadableBytes: (suspend (Long) -> Long)? = null

    /**
     * Whether the current cloud stream is forced to download sequentially from byte 0 (e.g. a CDN
     * file where TDLib rejects random-access seeks), so containers like MKV should skip EOF cue seeks.
     */
    @Volatile
    var isSequentialOnlySource: (() -> Boolean)? = null

    /** Contiguous readable prefix bytes from offset 0 for sequential-only sources. */
    @Volatile
    var onReadablePrefixBytes: (() -> Long)? = null

    /** Cached MKV cue table resolved by the cloud repository, if already fetched. */
    @Volatile
    var onCachedCueTable: (() -> com.aeswox.arcplayer.cloud.MkvSeekIndex.CueTable?)? = null

    protected val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    protected var bufferedSeek: Job? = null

    /**
     * A cloud seek that is still waiting for its bytes, and the position it waited away from. Holds
     * the ticks the player keeps reporting off the scrubber while the fetch runs.
     */
    private var seekHold: SeekHold? = null

    /**
     * Whether a pending fetch is the reason the player is quiet, rather than the viewer. Only then
     * does the end of the wait press play again.
     */
    private var pausedForSeek = false

    /**
     * The furthest moment the player has actually shown, as opposed to one a fetch is still chasing.
     */
    private var lastPlayedPositionMs = 0L

    /**
     * Where the last report the app refused left the play head, or [BufferGuard.NEVER] when nothing is
     * standing refused.
     *
     * A refusal has to outlive the one report it was about. The head sits at the far end of a hole and
     * says the same position again a second later, and a second report measured against the first
     * travels nothing at all — which is precisely the evidence an honest ending is asking for. Carrying
     * the refused position forward is what stops a hole from buying itself a dwell, and the app aiming
     * the head somewhere is what retires it: a seek that then reports where it was sent is the player
     * answering, not the file running out.
     */
    private var rejectedLeapToMs = BufferGuard.NEVER

    /**
     * How many reports in a row have landed inside the last seconds of the file now loaded.
     *
     * The count is the travel an end report cannot show on its own, and a report outside the band
     * restarts it from nothing: the question is whether this play head crossed those last seconds, and
     * one that sat there earlier in the film and then rewound has crossed nothing.
     */
    private var nearEndTickCount = 0

    /** When the current run of reports inside the band began, or [BufferGuard.NEVER] before there is one. */
    private var nearEndFirstAtMs = BufferGuard.NEVER

    /** Where the play head stood when that run began, which is what its own length is measured from. */
    private var nearEndFirstPositionMs = 0L

    var isPlaying by mutableStateOf(false)
        protected set

    var isFirstFrameRendered by mutableStateOf(false)
        protected set

    /**
     * Whether the input itself refused the file being opened, rather than merely going quiet on it.
     *
     * Set only for a file that has never shown a picture, which is what separates the two: a copy of a
     * film that has already painted and then hits an error is a download that fell over, and the
     * watchdog's job is to re-open the same bytes. A copy that never painted at all is a file this
     * player cannot read, and the shelf usually holds another one of the same part.
     */
    var openRefused by mutableStateOf(false)
        protected set

    /**
     * Strict per-video signal that ExoPlayer rejected or cannot decode this file's video codec or
     * container format, allowing [VideoPlayerScreen] to fall back to LibVLC for this film alone.
     */
    var unsupportedFormatForFallback by mutableStateOf(false)
        protected set

    /** Whether the file currently loaded has painted once, kept across a stall re-open of the same file. */
    protected var hasPaintedForLoadedVideo = false

    var currentPositionMs by mutableLongStateOf(0L)
        protected set

    /**
     * The position worth remembering for next time.
     *
     * During a cloud seek the play head is the target a fetch is chasing rather than a moment that
     * has been watched, and a seek that ran out of budget leaves it there on purpose. Saving that as
     * the resume point reopens the film somewhere its bytes have not arrived, which is how a resume
     * ends with dark video over audio from the start, so the furthest frame that genuinely played
     * stands in for it.
     */
    val resumablePositionMs: Long
        get() = lastPlayedPositionMs

    /**
     * A cloud seek that is waiting for bytes rather than a player that has gone quiet. The HUD reads
     * this to show what the download is doing while the scrubber is being held.
     */
    var isSeekWaiting by mutableStateOf(false)
        protected set

    /**
     * When the player last reported where it was, or [BufferGuard.NEVER] before it has said anything.
     * A cloud stall is measured against this, and only a play head that moves can ask for the next
     * download window, so a gap here is both the symptom and the reason nobody notices.
     */
    var lastTickAtMs by mutableLongStateOf(BufferGuard.NEVER)
        protected set

    /**
     * When a seek left the player owing a play head, or [BufferGuard.NEVER] when nothing is owed one.
     *
     * A seek only reaches the player once its bytes are on disk, so one that then reports nothing is
     * stuck on the position rather than on the link. The watchdog times that from here because its
     * usual anchor, the previous play-head report, is missing exactly when a resume seek is the first
     * thing the player was ever asked.
     */
    var playOwedSinceMs by mutableLongStateOf(BufferGuard.NEVER)
        protected set

    /**
     * Whether the player is on its way to a position it was told to reach rather than one it watched.
     *
     * Both halves of this are the same lie about the play head: a re-open reports the moment it is
     * coming back from until the position it was asked for lands, and aiming the download window from
     * those reports cancels the fetch that position is waiting on.
     */
    val isCatchingUpToItsPosition: Boolean
        get() = playOwedSinceMs != BufferGuard.NEVER || pendingResumeSeekMs > 0L

    /** Whether [handleNowPlaying] has not yet fired the initial resume seek for this open. */
    protected val hasPendingResumeSeek: Boolean
        get() = pendingResumeSeekMs > 0L

    /**
     * Whether the player is quiet because somebody meant it to be. A viewer pause and a background
     * stop both land here; neither is a link problem and neither should raise a spinner.
     */
    var stoppedOnPurpose by mutableStateOf(false)
        protected set

    /**
     * Whether that quiet is specifically the pause button.
     *
     * [stoppedOnPurpose] cannot answer this and has to stay broad: a background stop, a drag that
     * walked away from the film and a step onto the next part are all deliberate silences the watchdog
     * must not re-open. But the download window walking forward while a film sits stopped is only ever
     * worth its bytes to someone who meant to come back, and every one of those other silences is a
     * viewer who has gone.
     */
    var pausedByViewer by mutableStateOf(false)
        protected set

    /**
     * Quiet because the bytes are not there rather than because the viewer asked. The HUD shows the
     * same wait for this as it does for a seek, and the stall watchdog presses play again once they
     * arrive. Written by the watchdog, which owns the whole stall conversation.
     */
    var isBuffering by mutableStateOf(false)

    /**
     * The player's own claim that it ran out of file, which is not the same as the file having ended.
     *
     * A hole in a cloud file reads exactly the same way, so the claim is only believed once the reports
     * behind it say the play head travelled to the end rather than arriving there in one leap — see
     * [NextUp.isHonestEnding], and [endWasAHole] for the answer when it does not. Anything that moves
     * the play head again clears this, which is why a rewind or a stall recovery needs no separate
     * bookkeeping to make a "next up" offer go away.
     */
    var isAtEnd by mutableStateOf(false)
        protected set

    /**
     * The player said it ran out of file and the play head had not travelled to the end to get there.
     *
     * Deliberately not [isAtEnd]: this part is not over, it is missing, and the difference decides
     * whether the app hands the viewer over to the next episode or keeps asking Telegram for the bytes
     * of this one. The stall watchdog is usually the one that fixes it — this is the name for the
     * moment it cannot, and the reason the screen can say so instead of staying black.
     */
    var endWasAHole by mutableStateOf(false)
        protected set

    /**
     * Whether the file being read is whole on this device rather than the part of it that has arrived.
     *
     * Only a streamed cloud copy can have a hole in it, so only one has to prove that its ending took
     * real time. A film the viewer kept, or one that was always on this phone, is what it says it is.
     */
    var isWholeFileOnDisk by mutableStateOf(false)
        protected set

    /** What the end report was standing on, as the rule that judges it wants it. */
    private fun endingFact(): NextUp.Ending = NextUp.Ending(
        painted = hasPaintedForLoadedVideo,
        nearEndTickCount = nearEndTickCount,
        dwellMs = if (nearEndFirstAtMs == BufferGuard.NEVER) 0L
            else SystemClock.elapsedRealtime() - nearEndFirstAtMs,
        travelledMs = (currentPositionMs - nearEndFirstPositionMs).coerceAtLeast(0L),
        isWholeFileOnDisk = isWholeFileOnDisk
    )

    /**
     * Put the scrubber back on the frame that is actually on screen.
     *
     * A hole reads to the player as the end of the media and the end handler walks the bar to full
     * length, which on a film that is only waiting for bytes says it finished. The stall watchdog has
     * already ruled that out by the time it calls this.
     */
    fun holdAtLastFrame() {
        currentPositionMs = lastPlayedPositionMs
    }

    var durationMs by mutableLongStateOf(1L)
        protected set

    var videoAspectRatio by mutableFloatStateOf(16f / 9f)
        protected set

    var videoVerticalCompensation by mutableFloatStateOf(1f)
        protected set

    /**
     * Whether [videoAspectRatio] is the film's own or the placeholder the layout is drawn against
     * before the engine has reported a video track.
     *
     * The placeholder is 16:9, so anything that decides orientation from the number alone would send a
     * vertical clip to landscape and back again a few hundred milliseconds later.
     */
    var videoLayoutKnown by mutableStateOf(false)
        protected set

    var softwareBoostPercent by mutableIntStateOf(100)
        protected set

    var subtitleDelayMs by mutableLongStateOf(0L)
        protected set

    var audioTracks by mutableStateOf<List<TrackOption>>(emptyList())
        protected set

    var selectedAudioTrackId by mutableIntStateOf(-1)
        protected set

    var subtitleTracks by mutableStateOf<List<TrackOption>>(emptyList())
        protected set

    var selectedSubtitleTrackId by mutableIntStateOf(-1)
        protected set

    /**
     * The track the viewer picked, held apart from what the player currently reports.
     *
     * A stall re-open builds a brand new media, which tears the elementary streams down and lets the
     * engine run its own language default again — that is how an English track chosen by hand comes
     * back Hindi after a buffering restart. These carry the choice through it, and [refreshTracks]
     * puts it back on. Nullable rather than a -1 sentinel because -1 is a real subtitle choice:
     * disable.
     */
    protected var preferredAudioTrackId: Int? = null
    protected var preferredSubtitleTrackId: Int? = null

    /**
     * Whether a subtitle is on right now. The LibVLC engine answers it by dropping into software
     * decode, because captions only blend onto a blendable picture there; the overlay engines just
     * draw on top, so for them the flag is bookkeeping.
     */
    protected var subtitlesActive = false

    /**
     * Which file the [preferredAudioTrackId] above belongs to. [loadAndPlay] serves the first open and
     * the stall re-open alike, so this is the only thing that tells "same film, bytes came back" apart
     * from "next episode" — and the engine instance outlives both.
     */
    protected var loadedVideoId: Long? = null

    /**
     * The item [loadAndPlay] was last handed, uri and all.
     *
     * Held because a subtitle style change has to reopen the same file to take effect in LibVLC, and
     * by then the screen is showing the film, not deciding which copy of it to open.
     */
    protected var currentVideo: VideoItem? = null

    /**
     * Whether the play head this engine reports belongs to [id].
     *
     * [loadAndPlay] is what makes the two agree, and the screen runs ahead of it: a cloud part is named
     * by a tap and only fetched afterwards. So until this answers true the position on this engine is
     * the last one reached in the file that was on screen before — which is how an episode's own credits
     * can be read as already passed by the second the viewer arrives on it.
     */
    fun isHolding(id: Long): Boolean = loadedVideoId == id

    /**
     * Whether the seconds this engine reports were actually spent inside [id].
     *
     * Stronger than [isHolding], and the gap between them is a handover: the next part is named, this
     * engine is aimed at the position the last one stopped on, and only then are its bytes asked for — so
     * a part that has never painted a frame can be holding the head while reporting the credits the part
     * before it reached. A verdict must not read that as its own, since a wrong one retires an episode
     * nobody watched. A resume point is trusted anyway, because the next open reads it as an aim rather
     * than a fact — but that is the weaker excuse, not a harmless one: measured on the emulator, a whole
     * handover's minutes filed under the incoming part made its next open seek past its first two minutes.
     */
    fun headBelongsTo(id: Long): Boolean = isHolding(id) && hasPaintedForLoadedVideo

    /**
     * The part this engine's play head belongs to, or null before it has been handed a file.
     *
     * [isHolding] asks whether an id owns the head; this names the owner. The end report needs the second
     * shape, because a handover moves the name ahead of the bytes: the screen is already calling the next
     * episode its own while the player is still running out on the one it was watching, and a finish filed
     * against the name rather than the owner retires an episode nobody reached the end of.
     */
    val headOwnerVideoId: Long?
        get() = loadedVideoId

    /**
     * The caption forwarded into the channel for whatever is playing, once Telegram has delivered it.
     *
     * Held here rather than passed once at the screen, because a stall re-opens the media on the
     * engine's own initiative and a subtitle that survives up to the buffer hole and then disappears
     * is exactly the sort of thing a viewer would notice.
     */
    protected var captionUri: Uri? = null

    /** Whether the caption has been put on the media now playing; a new media needs it again. */
    protected var captionIsOn = false

    /** The surface the picture is drawn into, held so the panel's own refresh rate can be matched to it. */
    protected var videoSurface: TextureView? = null

    /**
     * The view that draws subtitles on top of the picture, or null when the engine burns them into the
     * video surface itself. Engines that overlay anchor it to the screen viewport rather than the scaled
     * picture box so captions stay at the bottom of the display across crop/zoom modes and lift clear of
     * bottom player controls when shown.
     */
    open val subtitleOverlay: View? = null

    /**
     * Hand a file to this engine and start it moving.
     *
     * [wholeFileOnDisk] defaults to whatever this engine already believes, because two of the three
     * ways in are re-opens of the same file — a stall recovery and a subtitle-style restart — and a
     * re-open of a streamed copy has not made it any more whole than the open was.
     */
    fun loadAndPlay(video: VideoItem, startPositionMs: Long = 0L, wholeFileOnDisk: Boolean = isWholeFileOnDisk) {
        currentVideo = video
        isFirstFrameRendered = false
        bufferedSeek?.cancel()
        seekHold = null
        isSeekWaiting = false
        pausedForSeek = false
        stoppedOnPurpose = false
        pausedByViewer = false
        isBuffering = false
        videoLayoutKnown = false
        videoVerticalCompensation = 1f
        lastTickAtMs = BufferGuard.NEVER
        playOwedSinceMs = BufferGuard.NEVER
        currentPositionMs = startPositionMs.coerceAtLeast(0L)
        lastPlayedPositionMs = currentPositionMs
        isWholeFileOnDisk = wholeFileOnDisk
        // Both of these are a claim about the file that is only being replaced, and the band counters
        // are the evidence behind the second one: a re-open has not travelled anywhere yet.
        isAtEnd = false
        endWasAHole = false
        nearEndTickCount = 0
        nearEndFirstAtMs = BufferGuard.NEVER
        nearEndFirstPositionMs = 0L
        // A re-open aims the head itself, so the position the last open refused is no longer evidence
        // against this one: whether this open travels or leaps is decided from here.
        rejectedLeapToMs = BufferGuard.NEVER
        durationMs = video.durationMs.coerceAtLeast(1L)
        pendingResumeSeekMs = startPositionMs.coerceAtLeast(0L)
        if (video.id != loadedVideoId) {
            loadedVideoId = video.id
            preferredAudioTrackId = null
            preferredSubtitleTrackId = null
            subtitlesActive = false
            subtitleDelayMs = 0L
            captionUri = null
            // A different file is a different chance to paint, so the refusal recorded against the last
            // one — and the fact that this one has not been seen yet — start from nothing.
            hasPaintedForLoadedVideo = false
            openRefused = false
            unsupportedFormatForFallback = false
        }
        // Whatever caption was on the last media went away with it, and this one has not been given one.
        captionIsOn = false
        lastStreamTickMs = Long.MIN_VALUE
        openMedia(video)
    }

    /**
     * The transport half of [loadAndPlay]: put [video] in front of the underlying player and press
     * play. The resume point is deliberately *not* applied here — the shared [handleNowPlaying] fires
     * it through [seekTo] once the player reports itself moving, which is what aims a streamed file's
     * download window at the resume point through the same gate a viewer's own seek takes.
     */
    protected abstract fun openMedia(video: VideoItem)

    /** When the underlying player reports itself playing, before anything has been seeked. */
    protected fun handleNowPlaying() {
        if (pendingResumeSeekMs > 0L) {
            val target = pendingResumeSeekMs
            pendingResumeSeekMs = 0L
            // Stamped here rather than only in applySeek, because the head this player is
            // showing is the one it came back from, not the one it was told to reach. In
            // the moment between this event and the seek a fast resume issues, the tick
            // collector and the opening pump both read that stale head as the real one and
            // yank the window behind it. Measured: `advance read=0 -> Fetch(offset=0)`
            // lands in exactly this gap and cancels the fetch the resume is waiting on.
            playOwedSinceMs = SystemClock.elapsedRealtime()
            // Through seekTo, not straight into the player: for a cloud file the bytes
            // at the resume point are usually the part that has not arrived yet.
            seekTo(target)
        }
        // A caption rides on the media, so this is the first moment one can be attached to
        // the media this open made — and the refreshTracks below has to see it to list it.
        if (!captionIsOn) captionUri?.let { attachPendingCaption(it) }
        refreshTracks()
    }

    /**
     * The player's own claim that it ran out of file, judged before anything acts on it.
     *
     * Believed only when the play head actually got there. A streamed cloud file is stretched on disk
     * to the length the shelf promised, so its missing middle is read as the last frame of the media
     * and the head arrives at the end in the same breath it left the last real picture — and on the
     * strength of that report alone this app once walked a viewer through four episodes in under half
     * a minute, the bar slammed to the end of each. The stall watchdog is what a hole needs instead,
     * and a head parked at the length is exactly the reading that hides it from that watchdog.
     */
    protected fun handleEnded() {
        isPlaying = false
        if (NextUp.isHonestEnding(endingFact())) {
            currentPositionMs = durationMs
            isAtEnd = true
        } else {
            endWasAHole = true
        }
    }

    /** The first picture has landed. Everything that waits on one waits on this. */
    protected fun markFirstFrame() {
        isFirstFrameRendered = true
        hasPaintedForLoadedVideo = true
    }

    fun togglePlayPause() {
        if (rawIsPlaying()) {
            pausedForSeek = false
            stoppedOnPurpose = true
            pausedByViewer = true
            rawPause()
        } else {
            if (currentPositionMs >= durationMs - 200L && durationMs > 0L) {
                rawSeekTo(0L)
                currentPositionMs = 0L
                // Starting over is the one backward jump that is not a stale report, and a hold still
                // armed from the seek to the end would drop every tick the replay produces.
                seekHold = null
            }
            pausedForSeek = false
            stoppedOnPurpose = false
            pausedByViewer = false
            rawPlay()
        }
    }

    fun seekTo(targetMs: Long) {
        // A play head sent somewhere new is no longer at the end, and saying so here is what lets a
        // rewind during the next-up countdown take the card back off. The same gesture answers a hole
        // report as well: the viewer moving the head is the app being told to go look for bytes again.
        isAtEnd = false
        endWasAHole = false
        // The head is about to be somewhere the app sent it, which is the one position a refused leap
        // must not be held against: this seek's landing report is exactly the arrival being aimed for.
        rejectedLeapToMs = BufferGuard.NEVER
        // A file sent as a document has no length until the container opens, and clamping a resume
        // seek against the placeholder would drop it at the very start.
        val clamped = if (durationMs > 1L) targetMs.coerceIn(0L, durationMs) else targetMs.coerceAtLeast(0L)
        // Where the play head stood before this seek, kept so the hold can tell a stale tick from an
        // arrival. Read before the target is written, or it names the target itself.
        val fromMs = currentPositionMs
        currentPositionMs = clamped
        val gate = onCloudSeek
        if (gate == null) {
            seekHold = null
            isSeekWaiting = false
            applySeek(clamped)
            return
        }
        // The player keeps running while Telegram carries the bytes over, and every tick it reports
        // meanwhile belongs to the position the seek left. On the scrubber those ticks read as the
        // seek being ignored, so the hold drops them until one cannot be the old play head any more.
        seekHold = SeekHold(fromMs, clamped, SystemClock.elapsedRealtime())
        isSeekWaiting = true
        // Frozen for the length of the fetch, on the frame it was showing. Left running, the player
        // reads forward from the position the seek abandoned while the one download window is
        // pointed at the new one, and a hole in the file is what it reads. This is also the ANR:
        // a TextureView composites through the app's own surface, and a producer stalled on a
        // starvation queue eventually blocks the render thread with it.
        if (rawIsPlaying()) {
            rawPause()
            pausedForSeek = true
        }
        // Only the newest gesture matters. A drag reports a seek per frame, and each one left
        // waiting for its own fetch would have to finish before the finger's last position is
        // reached.
        bufferedSeek?.cancel()
        lastStreamTickMs = Long.MIN_VALUE
        bufferedSeek = engineScope.launch {
            // A budget that runs out is not a refusal. The fetch is aimed and Telegram is still
            // filling it, and the wait is the only thing that keeps asking, so ending it here left
            // the player paused over a black frame with the hold dropped and no spinner: paused
            // means no ticks, and the ticks are what normally drag the window along. Ask again
            // until the bytes say they have arrived. Only a newer gesture or leaving the player
            // ends this wait now.
            while (true) {
                val arrived = gate(clamped)
                // TDLib's replies are not cancellable, so a superseded gesture can still finish its
                // wait. It must not then move the play head: the newer gesture owns it now.
                if (!isActive) return@launch
                if (arrived) break
            }
            isSeekWaiting = false
            // Handing the target to the player does not end the hold on its own: a fast seek lands on
            // the keyframe before it, and the ticks have to say where the player really is.
            applySeek(clamped)
        }
    }

    /**
     * One play-head report from the player. A held tick is the fetch still running away from where the
     * seek started; moving nothing for it is what keeps the scrubber on the target it was sent to.
     */
    protected fun onTimeChanged(timeMs: Long) {
        // Read before anything below pays it off: the report that lands a seek is the one the debt is
        // there to excuse.
        val landingFromASeek = isCatchingUpToItsPosition
        seekHold?.let { hold ->
            val now = SystemClock.elapsedRealtime()
            // The tick that lands a seek does not retire the hold: the player still has reports from
            // the position the seek left, and the first of them to arrive after the landing is what
            // pulls the scrubber back and turns the one download window around.
            if (hold.isExpired(now)) seekHold = null
            else if (hold.isStale(timeMs, now)) return
        }
        // A play head that moves somewhere new is the answer the seek was owed, so the debt is paid
        // here and nowhere else. Left stamped, it would read as "still catching up" for the rest of
        // the film, and that keeps the download window parked wherever the resume point landed —
        // the player then runs out of file with a watchdog that refuses to move it.
        if (playOwedSinceMs != BufferGuard.NEVER && timeMs != currentPositionMs) {
            playOwedSinceMs = BufferGuard.NEVER
        }
        // The end is only a fact until the play head moves again: a rewind, a replay from the start,
        // or a stall recovery that finds bytes after a hole all report ticks well short of the
        // length, and each one is the ending not having been an ending.
        if (isAtEnd && timeMs < durationMs - NextUp.HONEST_END_TOLERANCE_MS) isAtEnd = false
        // The same relief for a hole that was read as an end: the head moving somewhere new is the
        // player being alive again, which is the one thing that claim was missing.
        if (endWasAHole && timeMs != currentPositionMs) endWasAHole = false
        // A report only earns the resume point when the head travelled to it at about the speed of the
        // film. Empty space inside a stretched cloud file is read many times faster than that, and a
        // tick from the far side of it would otherwise be filed as the moment the viewer got to — the
        // part marked finished, the bar told to sit at its end, and the watchdog handed a head at the
        // length, which is the one reading that lets a starving file say nothing at all. Measured
        // against the report before this one rather than the resume point, so a seek the viewer made
        // themselves — which writes its target first — is never mistaken for the file running out.
        val sinceTickMs = if (lastTickAtMs == BufferGuard.NEVER) 0L
            else SystemClock.elapsedRealtime() - lastTickAtMs
        val watchedThisReport = isWholeFileOnDisk ||
            !BufferGuard.hasOutrunTheFilm(
                timeMs,
                currentPositionMs,
                sinceTickMs,
                landingFromASeek,
                rejectedLeapToMs
            )
        // A refusal is only cleared by the head being seen somewhere that is not the position it refused,
        // so a hole parked at the length stays refused however long it keeps reporting it.
        rejectedLeapToMs = if (watchedThisReport) BufferGuard.NEVER else timeMs
        if (watchedThisReport) {
            lastPlayedPositionMs = timeMs
            // And the same report is the only kind that counts as crossing the last seconds: a leap
            // into the end band says where the file ran out, not that the play head travelled there.
            if (NextUp.isInsideEndBand(timeMs, durationMs)) {
                if (nearEndTickCount == 0) {
                    nearEndFirstAtMs = SystemClock.elapsedRealtime()
                    nearEndFirstPositionMs = timeMs
                }
                nearEndTickCount++
            } else {
                nearEndTickCount = 0
                nearEndFirstAtMs = BufferGuard.NEVER
            }
        }
        currentPositionMs = timeMs
        lastTickAtMs = SystemClock.elapsedRealtime()
        notifyStreamPosition(timeMs)
    }

    protected fun applySeek(targetMs: Long) {
        if (rawIsSeekable()) {
            rawSeekTo(targetMs)
        }
        // Only a seek that resumes the film is owed a play head. One the viewer made while the player
        // was stopped is a frame they meant to sit on, and re-opening it would start it playing.
        val owed = pausedForSeek
        if (owed) {
            pausedForSeek = false
            rawPlay()
        }
        // Reported before the stamp below, so this is the head the window is aimed from while the seek
        // is being served rather than a stale one left behind. Either way the wait already pointed the
        // window here; this is what keeps it pointing forward once the seek is over.
        notifyStreamPosition(targetMs, force = true)
        if (owed) playOwedSinceMs = SystemClock.elapsedRealtime()
    }

    /**
     * A seek is reported straight away; ordinary playback only gets to ask once a second, because
     * every report costs a round trip to Telegram and the window has far more slack than that.
     */
    private fun notifyStreamPosition(positionMs: Long, force: Boolean = false) {
        val listener = onStreamPosition ?: return
        // While a seek is waiting for its bytes the window belongs to that seek. The play head is
        // still crawling through the old position meanwhile, and a tick from there would drag the
        // download back and the wait would never end.
        if (!force && bufferedSeek?.isActive == true) return
        if (!force && lastStreamTickMs != Long.MIN_VALUE && abs(positionMs - lastStreamTickMs) < STREAM_TICK_MS) {
            return
        }
        lastStreamTickMs = positionMs
        listener(positionMs)
    }

    fun seekByDelta(deltaMs: Long) {
        seekTo(currentPositionMs + deltaMs)
    }

    fun setSoftwareBoost(percent: Int) {
        val clamped = percent.coerceIn(100, 200)
        softwareBoostPercent = clamped
        applyBoost(clamped)
    }

    /**
     * Where the viewer's subtitle sync lands on the underlying player. LibVLC pushes it into the
     * player itself; an overlay engine answers it by redrawing from its own timeline.
     */
    protected open fun applySubtitleDelayMs(delayMs: Long) {
        tickSubtitleOverlay()
    }

    /** Where the viewer's volume boost lands on the underlying player. */
    protected abstract fun applyBoost(percent: Int)

    fun selectAudioTrack(trackId: Int) {
        selectAudioTrackInPlayer(trackId)
        preferredAudioTrackId = selectedAudioTrackId
    }

    fun selectSubtitleTrack(trackId: Int) {
        selectSubtitleTrackInPlayer(trackId)
        preferredSubtitleTrackId = selectedSubtitleTrackId
        subtitlesActive = selectedSubtitleTrackId != -1 || captionIsOn
        onDecodeModeMightChange()
    }

    fun addExternalSubtitle(subtitleUri: Uri) {
        // Ride the caption lane so the file survives whatever a decode-mode restart costs: a subtitle
        // added straight to a running LibVLC media would be dropped with it.
        captionUri = subtitleUri
        captionIsOn = false
        attachPendingCaption(subtitleUri)
        mainHandler.postDelayed({ refreshTracks() }, 250L)
    }

    /**
     * Offer the caption the channel holds for the film on screen.
     *
     * Beside the open rather than inside it: finding one costs a Telegram round trip even when the
     * answer is that there isn't one, and every film would pay that before its first frame so that
     * the few with a forwarded subtitle could have it a moment after they start.
     */
    fun showCaption(subtitleUri: Uri) {
        captionUri = subtitleUri
        if (isPlaying && !captionIsOn) attachPendingCaption(subtitleUri)
    }

    fun adjustSubtitleDelay(deltaMs: Long) {
        val nextMs = if (deltaMs == 0L) 0L else subtitleDelayMs + deltaMs
        subtitleDelayMs = nextMs
        applySubtitleDelayMs(nextMs)
    }

    /** Push the subtitles further up from the bottom of the picture. */
    fun adjustSubtitleLift(deltaPercent: Int) {
        setSubtitleStyle(subtitleLiftPercent + deltaPercent, subtitleSizePercent)
    }

    /** Draw the subtitles bigger or smaller. */
    fun adjustSubtitleSize(deltaPercent: Int) {
        setSubtitleStyle(subtitleLiftPercent, subtitleSizePercent + deltaPercent)
    }

    fun resetSubtitleLift() {
        setSubtitleStyle(0, subtitleSizePercent)
    }

    fun resetSubtitleSize() {
        setSubtitleStyle(subtitleLiftPercent, 100)
    }

    private fun setSubtitleStyle(liftPercent: Int, sizePercent: Int) {
        val nextLift = liftPercent.coerceIn(SUBTITLE_LIFT_MIN_PERCENT, SUBTITLE_LIFT_MAX_PERCENT)
        val nextSize = sizePercent.coerceIn(SUBTITLE_SIZE_MIN_PERCENT, SUBTITLE_SIZE_MAX_PERCENT)
        if (nextLift == subtitleLiftPercent && nextSize == subtitleSizePercent) return
        subtitleLiftPercent = nextLift
        subtitleSizePercent = nextSize
        onSubtitleStyleChange?.invoke(nextLift, nextSize)
        onSubtitleStyleApplied()
    }

    /**
     * What a subtitle style change costs on this engine. LibVLC reads its caption margin and text
     * scale once, when an instance makes the subpicture thread that draws captions, so a change
     * there needs a whole new instance around the same second of the same film. Engines that draw
     * captions in a view answer the same change live.
     */
    protected abstract fun onSubtitleStyleApplied()

    /**
     * Whether a subtitle change forces the transport to look at itself again. The LibVLC engine
     * blends captions into the picture, so they only render on software decode and a change may
     * demand a restart; overlay engines draw on top of any picture and have nothing to do.
     */
    protected abstract fun onDecodeModeMightChange()

    /**
     * Redraw the subtitle overlay, if this engine keeps one. A no-op hook rather than a split
     * public/private pair: the LibVLC engine has nothing to redraw.
     */
    protected open fun tickSubtitleOverlay() {}

    /**
     * Put down the film this engine is reading, before the next one has anything to show.
     *
     * Until now the only thing that stopped a part was [loadAndPlay], which cannot run until Telegram has
     * named the next file's path — so a step onto a cold copy left the viewer still watching the one they
     * just walked away from, under the incoming episode's name, with no buffering screen over it because
     * the player still believed it had painted. Stopping here is also what makes the delayed release of
     * that film's bytes safe: [forgetCopy] lands while nothing has the file open rather than mid-read.
     *
     * [stoppedOnPurpose] is the flag that says this quiet was asked for, which is what keeps the stall
     * watchdog from re-opening the outgoing film as a stalled one and the Next-up countdown from treating
     * its end report as an ending the viewer is still in. [isPlaying] goes with it because a transport row
     * the viewer reveals during the wait reads "press to pause" over a player that has nothing running,
     * and the progress stamper only writes while it believes itself to be playing. [currentPositionMs]
     * goes with it because the scrubber is the one control that would otherwise still be standing on the
     * walked-away part's play head under the incoming episode's label; the position that film really
     * reached lives in [resumablePositionMs], which this does not touch.
     */
    fun standDown() {
        stoppedOnPurpose = true
        pausedByViewer = false
        pausedForSeek = false
        isPlaying = false
        isBuffering = false
        isSeekWaiting = false
        bufferedSeek?.cancel()
        seekHold = null
        pendingResumeSeekMs = 0L
        isFirstFrameRendered = false
        currentPositionMs = 0L
        rawStop()
    }

    fun pause() {
        if (rawIsPlaying()) {
            // A fetch landing after this must not press play again behind the viewer's back.
            pausedForSeek = false
            stoppedOnPurpose = true
            // This is the app's pause rather than the viewer's — leaving, backgrounding, a step — so it
            // buys no lookahead. Nobody has said they are coming back to these bytes.
            pausedByViewer = false
            rawPause()
        }
    }

    /**
     * Ask the panel for the clip's own refresh rate, so 24 fps content does not arrive as 2:3
     * pulldown judder on a 60 Hz one. Most clips decide to do nothing here: a panel with one mode
     * cannot answer, and a rate that is already a clean multiple needs no change.
     *
     * A TextureView can only carry the hint from API 35 up. Its Surface is private to the view and
     * a second consumer would take the buffer queue away from the engine, so on 31 to 34 the display
     * keeps its own rate.
     */
    protected fun applyContentFrameRate() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.VANILLA_ICE_CREAM) return
        val view = videoSurface ?: return
        val fps = currentContentFps() ?: return
        val modes = runCatching { view.display?.supportedRefreshRates?.toList() }.getOrNull().orEmpty()
        val current = runCatching { view.display?.mode?.refreshRate ?: 0f }.getOrNull() ?: 0f
        val target = FrameRateMatch.targetRefreshHz(fps, current, modes) ?: return
        android.util.Log.i("ArcFrameRate", "$fps fps content against $current Hz, modes $modes -> $target Hz")
        runCatching { view.setRequestedFrameRate(target) }
    }

    /** The clip's own frame rate, or null when this engine has not met a video track yet. */
    protected abstract fun currentContentFps(): Float?

    /**
     * Enumerate the audio and subtitle tracks this engine can see, put the viewer's earlier choice
     * back on, and publish the reports the track sheets read.
     */
    abstract fun refreshTracks()

    fun release() {
        bufferedSeek?.cancel()
        engineScope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        detachTextureView()
        releasePlayer()
    }

    // ---- The transport half, supplied by each engine. ----

    /** Where the underlying player claims to be running. */
    protected abstract fun rawIsPlaying(): Boolean
    protected abstract fun rawPlay()
    protected abstract fun rawPause()
    protected abstract fun rawStop()
    /** Send the play head to [targetMs] on the underlying player, skipping every shared gate. */
    protected abstract fun rawSeekTo(targetMs: Long)
    /** Whether the underlying player can seek the media it holds at all. */
    protected abstract fun rawIsSeekable(): Boolean
    /**
     * Put an offered caption onto the media now loaded. LibVLC rides a slave; an overlay engine
     * reopens the item with the file as a track. Implementations set [captionIsOn] themselves.
     */
    protected abstract fun attachPendingCaption(subtitleUri: Uri)
    /** Apply an audio track choice to the underlying player, then report the choice as [selectedAudioTrackId]. */
    protected abstract fun selectAudioTrackInPlayer(trackId: Int)
    /** Apply a subtitle track choice — [TrackChoice.OFF] disables — then report it as [selectedSubtitleTrackId]. */
    protected abstract fun selectSubtitleTrackInPlayer(trackId: Int)
    abstract fun attachTextureView(textureView: TextureView)
    abstract fun updateSurfaceSize(width: Int, height: Int)
    abstract fun detachTextureView()
    protected abstract fun releasePlayer()

    /** Pending on every engine: a resume seek waiting for the player to start moving. */
    protected var pendingResumeSeekMs = 0L
    private var lastStreamTickMs = Long.MIN_VALUE

    private companion object {
        const val STREAM_TICK_MS = 1000L
    }
}
