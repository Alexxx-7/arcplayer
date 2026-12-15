package com.aeswox.arcplayer

import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.util.TypedValue
import android.view.TextureView
import android.view.View
import android.view.accessibility.CaptioningManager
import androidx.annotation.OptIn
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateOf
import androidx.media3.common.C
import androidx.media3.common.AudioAttributes
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.decoder.av1.Dav1dDecoderException
import androidx.media3.decoder.av1.Dav1dLibrary
import androidx.media3.decoder.av1.Libdav1dVideoRenderer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import com.aeswox.arcplayer.playback.FrameRateMatch
import com.aeswox.arcplayer.playback.TrackChoice
import com.aeswox.arcplayer.playback.TrackLabels
import com.aeswox.arcplayer.stream.ParcelFdSource
import com.aeswox.arcplayer.stream.RandomAccessFileSource
import com.aeswox.arcplayer.stream.SeekableByteSource
import com.aeswox.arcplayer.stream.SequentialMkvExtractor
import com.aeswox.arcplayer.stream.SparseAwareDataSource
import java.nio.ByteBuffer
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Strict eligibility policy for automatically falling back from ExoPlayer (Media3) to LibVLC.
 *
 * LibVLC is only ever used for a film when ExoPlayer reports that the video codec or container
 * format itself cannot be played — never for IO errors, sparse-file stalls, or network waits.
 */
internal object ExoFallbackPolicy {
    fun hasOnlyUnsupportedVideoTracks(videoTrackSupports: List<Int>): Boolean {
        if (videoTrackSupports.isEmpty()) return false
        if (videoTrackSupports.any { it == C.FORMAT_HANDLED }) return false
        return videoTrackSupports.any {
            it == C.FORMAT_UNSUPPORTED_SUBTYPE ||
                it == C.FORMAT_UNSUPPORTED_TYPE ||
                it == C.FORMAT_EXCEEDS_CAPABILITIES
        }
    }

    fun isStrictUnsupportedError(
        errorCode: Int,
        hasPaintedFirstFrame: Boolean,
        isWholeFileOnDisk: Boolean,
        isDav1dDecoderError: Boolean = false
    ): Boolean {
        if (hasPaintedFirstFrame) return false
        return when (errorCode) {
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED -> true
            PlaybackException.ERROR_CODE_DECODING_FAILED -> isDav1dDecoderError
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED -> isWholeFileOnDisk
            else -> false
        }
    }
}

internal object ExoAv1RoutingPolicy {
    /**
     * Prefer the in-process libdav1d renderer over MediaCodec for AV1 when libdav1d is loaded
     * and the device exposes no hardware-accelerated AV1 MediaCodec decoder. Devices with
     * hardware AV1 decode keep MediaCodecVideoRenderer first.
     */
    fun shouldPreferInProcessDav1d(
        dav1dAvailable: Boolean,
        av1DecoderHardwareFlags: List<Boolean>
    ): Boolean = dav1dAvailable && av1DecoderHardwareFlags.none { it }
}

/**
 * The Media3 (ExoPlayer) engine.
 *
 * Everything the app asks of a player lives in [ArcPlayerEngine]; this class supplies the Media3
 * transport: a platform-decoded picture into the same TextureView LibVLC draws into, track
 * selection through the player's own parameters, a software gain stage for the volume boost past
 * 100%, and captions drawn in a [SubtitleView] laid over the picture box — where the screen's
 * zoom, crop and vertical transforms carry it exactly as they carry the picture, which is what
 * keeps caption placement identical to LibVLC's burned-in ones. Because captions are a view here
 * rather than a blend into the surface, hardware decode never has to be given up for them.
 *
 * Subtitle sync rides two roads. External files — the ones loaded by hand and the captions a
 * Telegram channel offers — are parsed in full the moment they are offered, so the delay control
 * can shift them exactly in either direction. Embedded tracks report through
 * [Player.Listener.onCues] as they become active, so a positive delay is exact and an
 * earlier-than-broadcast delay is the one thing this engine cannot do for them; the control
 * degrades to no-op there instead of pretending.
 *
 * Two Media3 behaviours are bent to match LibVLC, because the app above judges both:
 *
 * - "Playing" here means *asked to play* — ready or still filling its buffers — not Media3's
 *   narrower "samples are reaching the speaker". A player that is buffering would otherwise read
 *   as paused to the stall watchdog and to the transport row, and a watched film would trip the
 *   stall restarts meant only for a dead one.
 * - An error on a *streamed* file whose picture had already painted is reported as
 *   [ArcPlayerEngine.endWasAHole] rather than a refusal. Media3 surfaces a hole in a partly
 *   fetched file as a container error, LibVLC surfaces it as a premature end, and both mean the
 *   same thing: this part is missing, the watchdog should keep fetching, and the screen must not
 *   say the file cannot be played.
 */
@Stable
@OptIn(UnstableApi::class)
class ArcExoPlayerEngine(
    context: Context,
    initialSubtitleLiftPercent: Int = 0,
    initialSubtitleSizePercent: Int = 100
) : ArcPlayerEngine(context, initialSubtitleLiftPercent, initialSubtitleSizePercent) {

    /**
     * Software amplification past the system's ceiling. VLC's `mediaPlayer.volume` scales samples
     * past 100% itself; Media3 has no such control, so the boost is this gain stage sitting in the
     * audio pipeline, read straight from the audio thread. Encodings it does not scale pass
     * through untouched — refusing a format here would kill the audio of the whole film, which is
     * a far worse answer to one unusual bit depth than a boost that does nothing above 100%.
     */
    private class GainProcessor : BaseAudioProcessor() {
        @Volatile
        var gain: Float = 1f

        override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat = inputAudioFormat

        override fun queueInput(input: ByteBuffer) {
            // Media3 passes AudioProcessor.EMPTY_BUFFER when draining; replaceOutputBuffer(0)
            // returns that same EMPTY_BUFFER instance, making output.put(input) throw.
            if (!input.hasRemaining()) return
            val scale = gain
            val size = input.remaining()
            val output = replaceOutputBuffer(size)
            when (inputAudioFormat.encoding) {
                C.ENCODING_PCM_FLOAT -> if (scale != 1f) {
                    // The float view writes beside the byte buffer's position, so the position is
                    // moved to the end by hand before the flip below reads it.
                    val source = input.asFloatBuffer()
                    val target = output.asFloatBuffer()
                    while (source.hasRemaining()) target.put(source.get() * scale)
                    input.position(input.limit())
                    output.position(size)
                } else {
                    output.put(input)
                }

                C.ENCODING_PCM_16BIT -> if (scale != 1f) {
                    while (input.hasRemaining()) {
                        val sample = (input.short * scale).toInt()
                            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        output.putShort(sample.toShort())
                    }
                } else {
                    output.put(input)
                }

                else -> output.put(input)
            }
            output.flip()
        }
    }

    private val gainProcessor = GainProcessor()

    @OptIn(UnstableApi::class)
    private val renderersFactory = object : DefaultRenderersFactory(appContext) {
        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean
        ): AudioSink = DefaultAudioSink.Builder(context)
            .setAudioProcessors(arrayOf<AudioProcessor>(gainProcessor))
            .build()

        override fun buildVideoRenderers(
            context: Context,
            extensionRendererMode: Int,
            mediaCodecSelector: MediaCodecSelector,
            enableDecoderFallback: Boolean,
            eventHandler: Handler,
            eventListener: VideoRendererEventListener,
            allowedVideoJoiningTimeMs: Long,
            out: ArrayList<Renderer>
        ) {
            super.buildVideoRenderers(
                context,
                extensionRendererMode,
                mediaCodecSelector,
                enableDecoderFallback,
                eventHandler,
                eventListener,
                allowedVideoJoiningTimeMs,
                out
            )
            // Replace any default-constructed reflection instance with a single tuned instance.
            out.removeAll { it is Libdav1dVideoRenderer }
            val dav1dAvailable = Dav1dLibrary.isAvailable()
            if (!dav1dAvailable) return
            val av1HwFlags = runCatching {
                mediaCodecSelector.getDecoderInfos(
                    MimeTypes.VIDEO_AV1,
                    /* requiresSecureDecoder = */ false,
                    /* requiresTunnelingDecoder = */ false
                ).map { it.hardwareAccelerated }
            }.getOrDefault(emptyList())
            val preferDav1d = ExoAv1RoutingPolicy.shouldPreferInProcessDav1d(
                dav1dAvailable = true,
                av1DecoderHardwareFlags = av1HwFlags
            )
            val dav1dRenderer = Libdav1dVideoRenderer(
                allowedVideoJoiningTimeMs,
                eventHandler,
                eventListener,
                MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY,
                Libdav1dVideoRenderer.THREAD_COUNT_DECODER_DEFAULT,
                /* maxFrameDelay = */ 4,
                /* numInputBuffers = */ 8,
                /* numOutputBuffers = */ 8,
                /* useCustomAllocator = */ false
            )
            if (preferDav1d) {
                out.add(0, dav1dRenderer)
            } else {
                out.add(dav1dRenderer)
            }
            android.util.Log.i(
                "ArcPlayer",
                "exo video renderers preferDav1d=$preferDav1d hwAv1=${av1HwFlags.any { it }} count=${out.size}"
            )
        }
    }.apply {
        setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        forceEnableMediaCodecAsynchronousQueueing()
    }

    private val defaultDataSourceFactory = DefaultDataSource.Factory(appContext)
    private val sparseDataSourceFactory = DataSource.Factory {
        SparseAwareDataSource(
            delegate = defaultDataSourceFactory.createDataSource(),
            isSparseFile = { uri -> !isWholeFileOnDisk && onAwaitReadableBytes != null && uri.scheme == "file" },
            awaitReadableBytes = { _, offset ->
                val gate = onAwaitReadableBytes ?: return@SparseAwareDataSource Long.MAX_VALUE
                runBlocking { gate(offset) }
            }
        )
    }

    @Volatile
    private var currentMediaPath: String? = null

    @Volatile
    private var currentMediaUri: Uri? = null

    @Volatile
    private var usedDav1dForCurrentMedia: Boolean = false

    private fun openCurrentSeekableSource(): SeekableByteSource? {
        val path = currentMediaPath
        val uri = currentMediaUri
        return when {
            !path.isNullOrBlank() -> RandomAccessFileSource(path)
            uri != null && uri.scheme == "content" ->
                appContext.contentResolver.openFileDescriptor(uri, "r")?.let(::ParcelFdSource)
            else -> null
        }
    }

    @OptIn(UnstableApi::class)
    private val extractorsFactory = object : ExtractorsFactory {
        private fun wrapSequentialMkv(extractors: Array<Extractor>): Array<Extractor> {
            return Array(extractors.size) { idx ->
                val ext = extractors[idx]
                if (ext is MatroskaExtractor) {
                    SequentialMkvExtractor(
                        delegate = ext,
                        openSource = ::openCurrentSeekableSource,
                        isWholeFileOnDisk = { isWholeFileOnDisk },
                        readablePrefixBytes = {
                            if (isWholeFileOnDisk) Long.MAX_VALUE else onReadablePrefixBytes?.invoke() ?: 0L
                        },
                        cachedCueTable = { onCachedCueTable?.invoke() },
                    )
                } else {
                    ext
                }
            }
        }

        private fun delegate(): DefaultExtractorsFactory =
            DefaultExtractorsFactory().apply {
                if (!isWholeFileOnDisk && isSequentialOnlySource?.invoke() == true) {
                    setMatroskaExtractorFlags(MatroskaExtractor.FLAG_DISABLE_SEEK_FOR_CUES)
                }
            }

        override fun createExtractors(): Array<Extractor> =
            wrapSequentialMkv(delegate().createExtractors())

        override fun createExtractors(
            uri: Uri,
            responseHeaders: Map<String, List<String>>
        ): Array<Extractor> =
            wrapSequentialMkv(delegate().createExtractors(uri, responseHeaders))
    }

    @OptIn(UnstableApi::class)
    private val player: ExoPlayer = ExoPlayer.Builder(appContext, renderersFactory)
        .setMediaSourceFactory(DefaultMediaSourceFactory(sparseDataSourceFactory, extractorsFactory))
        // Sparse cloud files hand over a stretched file while Telegram fills it in chunks;
        // Media3's 50 s default min-buffer races past the downloaded head into 0x00 sparse bytes.
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    /* minBufferMs = */ 8_000,
                    /* maxBufferMs = */ 15_000,
                    /* bufferForPlaybackMs = */ 1_000,
                    /* bufferForPlaybackAfterRebufferMs = */ 2_000
                )
                .build()
        )
        // The app answers a viewer pause itself on backgrounding; focus handling is what pauses
        // for somebody else's audio, which is the behaviour LibVLC offers out of the box.
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            /* handleAudioFocus = */ true
        )
        .setHandleAudioBecomingNoisy(true)
        .build()
        .also {
            it.addListener(PlayerEvents())
            it.addAnalyticsListener(VideoDecoderTelemetry())
        }

    // ---- Subtitle overlay ----------------------------------------------------

    private val subtitleView = SubtitleView(appContext).apply {
        // A pinned caption look — white with a dark outline — rather than the system captions
        // style, which can arrive yellow-on-navy from the device's accessibility settings.
        setStyle(
            CaptionStyleCompat(
                Color.WHITE,
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                Color.BLACK,
                null
            )
        )
    }

    override val subtitleOverlay: View
        get() = subtitleView

    /** One external subtitle file this engine holds: parsed cues for the overlay, a config for the track sheet. */
    private class ExternalSubtitle(
        val uri: Uri,
        val mime: String,
        val label: String,
        val cues: List<CuesWithTiming>
    )

    private val externalSubs = mutableListOf<ExternalSubtitle>()

    /** Which film [externalSubs] belongs to; a step onto another part empties it. */
    private var externalSubsForVideoId: Long? = null

    /** The external track the viewer's latest caption should land on once its track group arrives. */
    private var pendingExternalLabel: String? = null

    /** Cues that have already become active on the selected text track, with the moment they belong to. */
    private val cueBuffer = ArrayDeque<Pair<Long, List<Cue>>>()

    /** The subtitle list currently on the view, kept so an unchanged redraw is skipped. */
    private var lastRenderedCues: List<Cue> = emptyList()

    init {
        applySubtitleStyleToView()
        // The heartbeat VLC gets free from its TimeChanged events: play-head reports at the cadence
        // the cloud rules expect, and the container's length once the demuxer knows it.
        engineScope.launch {
            while (true) {
                if (player.isPlaying && !hasPendingResumeSeek) {
                    val time = player.currentPosition
                    if (time >= 0L) onTimeChanged(time)
                }
                val length = player.duration
                if (length != C.TIME_UNSET && length > 0L && durationMs != length) {
                    durationMs = length
                }
                delay(500L)
            }
        }
        // Captions redraw at frame-ish rate rather than at the tick rate above: a 500 ms scheduler
        // would let a caption hang half a second past its own end, which against a fast cut reads
        // as the caption being wrong for the scene.
        engineScope.launch {
            while (true) {
                tickSubtitleOverlay()
                delay(50L)
            }
        }
    }

    // ---- Transport ------------------------------------------------------------

    /**
     * "Playing" the way LibVLC reports it: the viewer asked for this film and it has not ended or
     * been refused — including while its buffers are still filling. Media3's own `isPlaying` drops
     * to false the moment samples stop reaching the speaker, which to the watchdog and the transport
     * row is indistinguishable from a viewer pause.
     */
    override fun rawIsPlaying(): Boolean =
        player.playbackState != Player.STATE_ENDED &&
            player.playbackState != Player.STATE_IDLE &&
            player.playWhenReady

    override fun openMedia(video: VideoItem) {
        currentMediaUri = video.uri
        currentMediaPath = video.uri.takeIf { it.scheme == "file" }?.path
        cueBuffer.clear()
        lastRenderedCues = emptyList()
        subtitleView.setCues(emptyList())
        if (externalSubsForVideoId != video.id) {
            // External subtitles belong to the film they were offered for; a stall re-open of the
            // same copy keeps them, a step onto another part loses them with its caption.
            externalSubs.clear()
            pendingExternalLabel = null
            externalSubsForVideoId = video.id
        }
        // The resume point is deliberately not set here: the shared open fires it through seekTo
        // once the player reports itself moving, which for a streamed file aims the download
        // window through the same gate a viewer's own seek takes.
        if (usedDav1dForCurrentMedia) {
            usedDav1dForCurrentMedia = false
            // ANativeWindow_lock binds the TextureView Surface to NATIVE_WINDOW_API_CPU. Stopping
            // and cycling the TextureView releases ownedSurface so the BufferQueue disconnects cleanly
            // before a subsequent H.264/HEVC MediaCodec connects NATIVE_WINDOW_API_MEDIA.
            player.stop()
            videoSurface?.let { tv ->
                player.clearVideoTextureView(tv)
                player.setVideoTextureView(tv)
            }
        }
        player.setMediaItem(buildMediaItem(video))
        player.prepare()
        player.play()
    }

    private fun buildMediaItem(video: VideoItem): MediaItem {
        val builder = MediaItem.Builder().setUri(video.uri)
        if (externalSubs.isNotEmpty()) {
            builder.setSubtitleConfigurations(externalSubs.map { it.toConfiguration() })
        }
        return builder.build()
    }

    private fun ExternalSubtitle.toConfiguration(): MediaItem.SubtitleConfiguration =
        MediaItem.SubtitleConfiguration.Builder(uri)
            .setMimeType(mime)
            .setLabel(label)
            .build()

    override fun rawPlay() {
        player.play()
    }

    override fun rawPause() {
        player.pause()
    }

    override fun rawStop() {
        player.stop()
    }

    override fun rawSeekTo(targetMs: Long) {
        player.seekTo(targetMs)
    }

    override fun rawIsSeekable(): Boolean = player.isCurrentMediaItemSeekable

    override fun applyBoost(percent: Int) {
        gainProcessor.gain = percent / 100f
    }

    override fun attachTextureView(textureView: TextureView) {
        if (videoSurface === textureView) return
        videoSurface = textureView
        player.setVideoTextureView(textureView)
    }

    /**
     * No-op by design. LibVLC sizes its caption margin in pixels against the surface, so it needs
     * the window size; the overlay here is laid out by the picture box itself and measures nothing.
     */
    override fun updateSurfaceSize(width: Int, height: Int) {}

    override fun detachTextureView() {
        videoSurface?.let { player.clearVideoTextureView(it) }
        videoSurface = null
    }

    override fun releasePlayer() {
        player.release()
    }

    /** The clip's own frame rate, read off the video track the selector settled on. */
    override fun currentContentFps(): Float? {
        player.currentTracks.groups.forEach { group ->
            if (group.getType() != C.TRACK_TYPE_VIDEO) return@forEach
            repeat(group.length) { index ->
                if (!group.isTrackSelected(index)) return@repeat
                val fps = group.getTrackFormat(index).frameRate
                return FrameRateMatch.contentFps((fps * 1000f).toInt(), 1000)
            }
        }
        return null
    }

    // ---- Tracks ---------------------------------------------------------------

    private val audioRefs = mutableMapOf<Int, Pair<Tracks.Group, Int>>()
    private val textRefs = mutableMapOf<Int, Pair<Tracks.Group, Int>>()

    override fun selectAudioTrackInPlayer(trackId: Int) {
        applyAudioSelection(trackId)
        selectedAudioTrackId = trackId
    }

    override fun selectSubtitleTrackInPlayer(trackId: Int) {
        cueBuffer.clear()
        lastRenderedCues = emptyList()
        subtitleView.setCues(emptyList())
        applyTextSelection(trackId)
        selectedSubtitleTrackId = trackId
    }

    override fun attachPendingCaption(subtitleUri: Uri) {
        val video = currentVideo ?: return
        val label = subtitleUri.displayName()
        val mime = subtitleUri.subtitleMime()
        // Already riding on the media this open built — a re-open carries its tracks with it, and
        // attaching again would rebuild the item and re-fetch the container for nothing.
        val existing = externalSubs.firstOrNull { it.uri == subtitleUri }
        if (existing != null) {
            captionIsOn = true
            subtitlesActive = true
            pendingExternalLabel = existing.label
            refreshTracks()
            return
        }
        val cues = parseSubtitleFile(subtitleUri, mime)
        externalSubs.add(ExternalSubtitle(subtitleUri, mime, label, cues))
        pendingExternalLabel = label
        captionIsOn = true
        subtitlesActive = true
        android.util.Log.i(
            "ArcPlayer",
            "exo caption attached file=${video.id} cues=${cues.size} mime=$mime"
        )
        rebuildItemAt(currentPositionMs)
    }

    override fun onSubtitleStyleApplied() {
        applySubtitleStyleToView()
        tickSubtitleOverlay()
    }

    /**
     * No-op by design. LibVLC can only blend captions onto a software picture, so a subtitle change
     * there forces a decode-mode restart; the overlay here draws on top of any picture and hardware
     * decode never has to be given up.
     */
    override fun onDecodeModeMightChange() {}

    private fun rebuildItemAt(positionMs: Long) {
        val video = currentVideo ?: return
        cueBuffer.clear()
        lastRenderedCues = emptyList()
        subtitleView.setCues(emptyList())
        // Replacing the item is how a track reaches a Media3 player at all; playWhenReady survives
        // the swap, so a film that was moving keeps moving and one paused on a frame stays put.
        player.setMediaItem(buildMediaItem(video), positionMs.coerceAtLeast(0L))
        player.prepare()
    }

    private fun applySubtitleStyleToView() {
        val effectiveLiftPercent =
            (SUBTITLE_BASE_MARGIN_PERCENT + subtitleLiftPercent).coerceIn(0, SUBTITLE_LIFT_MAX_PERCENT)
        subtitleView.setBottomPaddingFraction(effectiveLiftPercent / 100f)
        subtitleView.setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, 18f * subtitleSizePercent / 100f)
    }

    /**
     * The viewer's own language, as far as a subtitle autodetect may use it.
     *
     * The system's captioning settings speak first when they are on — a viewer who turned captions
     * on system-wide has already answered this question — and the device locale answers otherwise.
     */
    private fun viewerSubtitleLanguages(): List<String> {
        val captioning = runCatching {
            appContext.getSystemService(CaptioningManager::class.java)
        }.getOrNull()
        val fromCaptioning = captioning?.takeIf { it.isEnabled }?.locale?.let { locale ->
            listOfNotNull(
                runCatching { locale.isO3Language }.getOrNull(),
                locale.language.takeIf { it.length == 2 }
            )
        }
        return fromCaptioning ?: listOfNotNull(
            Locale.getDefault().language.takeIf { it.isNotBlank() },
            runCatching { Locale.getDefault().isO3Language }.getOrNull()
        )
    }

    override fun refreshTracks() {
        val videoTrackSupports = mutableListOf<Int>()
        audioRefs.clear()
        textRefs.clear()
        val audio = mutableListOf<TrackOption>()
        val text = mutableListOf<TrackOption>()

        player.currentTracks.groups.forEach { group ->
            when (group.getType()) {
                C.TRACK_TYPE_VIDEO -> repeat(group.length) { index ->
                    videoTrackSupports.add(group.getTrackSupport(index))
                }

                C.TRACK_TYPE_AUDIO -> repeat(group.length) { index ->
                    val id = audio.size
                    audioRefs[id] = group to index
                    val format = group.getTrackFormat(index)
                    audio.add(TrackOption(id, TrackLabels.audio(id, format.label, format.language)))
                }

                C.TRACK_TYPE_TEXT -> repeat(group.length) { index ->
                    val id = text.size
                    textRefs[id] = group to index
                    val format = group.getTrackFormat(index)
                    text.add(TrackOption(id, TrackLabels.subtitle(id, format.label, format.language)))
                }
            }
        }

        if (!hasPaintedForLoadedVideo &&
            ExoFallbackPolicy.hasOnlyUnsupportedVideoTracks(videoTrackSupports)
        ) {
            android.util.Log.w(
                "ArcPlayer",
                "exo unsupported video track -> fallback to LibVLC video=${currentVideo?.id} " +
                    "supports=$videoTrackSupports"
            )
            player.stop()
            this@ArcExoPlayerEngine.isPlaying = false
            unsupportedFormatForFallback = true
            return
        }

        val selectedAudio = audioRefs.entries.firstOrNull { (_, ref) ->
            ref.first.isTrackSelected(ref.second)
        }?.key ?: -1
        val selectedText = textRefs.entries.firstOrNull { (_, ref) ->
            ref.first.isTrackSelected(ref.second)
        }?.key ?: TrackChoice.OFF

        // The caption offered mid-film should land on as soon as its track group arrives, the way a
        // LibVLC slave does; the pending label is retired once it has been turned into an id.
        pendingExternalLabel?.let { label ->
            val externalId = textRefs.entries.firstOrNull { (_, ref) ->
                ref.first.getTrackFormat(ref.second).label == label
            }?.key
            if (externalId != null) {
                preferredSubtitleTrackId = externalId
                pendingExternalLabel = null
            }
        }

        audioTracks = audio
        subtitleTracks = text

        // What the player reports is only the answer when nobody has asked a question: after a stall
        // re-open it reports the track the platform default picked over the viewer's choice.
        TrackChoice.resolve(preferredAudioTrackId, selectedAudio, audio.map { it.id })?.let { wanted ->
            applyAudioSelection(wanted)
            selectedAudioTrackId = wanted
        } ?: run {
            // Nothing selected and nothing preferred is the shape of a film whose audio the
            // selector could not sit on; the sheet says so with the same -1 LibVLC reports.
            selectedAudioTrackId = if (audio.isEmpty()) -1 else selectedAudio
        }

        val audioLanguage = audioRefs[selectedAudio]?.let { (group, index) ->
            group.getTrackFormat(index).language
        }
        val resolvedText = TrackChoice.resolve(preferredSubtitleTrackId, selectedText, text.map { it.id })
        val autodetect = if (preferredSubtitleTrackId == null && resolvedText == null) {
            TrackChoice.autodetectSubtitle(
                subtitleLanguages = text.map { textRefs[it.id]?.let { ref -> ref.first.getTrackFormat(ref.second).language } },
                audioLanguage = audioLanguage,
                preferredLanguages = viewerSubtitleLanguages()
            )
        } else {
            null
        }
        when {
            // A viewer's choice — including "Disable", which is a choice — is put back over
            // whatever the platform picked on its own.
            resolvedText != null -> {
                applyTextSelection(resolvedText)
                selectedSubtitleTrackId = resolvedText
            }

            // The fuzzy autodetect a LibVLC viewer has always had, applied the first time a film
            // opens and left to the viewer after that.
            autodetect != null -> {
                if (autodetect != selectedText) applyTextSelection(autodetect)
                selectedSubtitleTrackId = autodetect
            }

            // Media3 turns captions on when the system's captioning is on, regardless of the film;
            // with no viewer choice and no autodetect answer, the film opens bare the way it
            // always has here.
            preferredSubtitleTrackId == null && selectedText != TrackChoice.OFF -> {
                applyTextSelection(TrackChoice.OFF)
                selectedSubtitleTrackId = TrackChoice.OFF
            }

            else -> selectedSubtitleTrackId = selectedText
        }
        android.util.Log.i(
            "ArcPlayer",
            "exo tracks audio=${audio.map { it.name }} selected=${selectedAudioTrackId} " +
                "subs=${text.map { it.name }} selected=$selectedSubtitleTrackId autodetect=$autodetect"
        )
    }

    private fun applyAudioSelection(trackId: Int) {
        val ref = audioRefs[trackId] ?: return
        val parameters: TrackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .setOverrideForType(TrackSelectionOverride(ref.first.mediaTrackGroup, ref.second))
            .build()
        player.trackSelectionParameters = parameters
    }

    private fun applyTextSelection(trackId: Int) {
        val parametersBuilder = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, trackId == TrackChoice.OFF)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
        if (trackId != TrackChoice.OFF) {
            textRefs[trackId]?.let { ref ->
                parametersBuilder.setOverrideForType(
                    TrackSelectionOverride(ref.first.mediaTrackGroup, ref.second)
                )
            }
        }
        player.trackSelectionParameters = parametersBuilder.build()
    }

    // ---- Subtitle rendering ---------------------------------------------------

    override fun tickSubtitleOverlay() {
        val cues = currentOverlayCues()
        if (cues !== lastRenderedCues) {
            lastRenderedCues = cues
            subtitleView.setCues(cues)
        }
    }

    private fun currentOverlayCues(): List<Cue> {
        if (selectedSubtitleTrackId == TrackChoice.OFF) return emptyList()
        // The scrubber's position, not the player's raw one: during a held cloud seek the viewer is
        // being shown the moment they asked for, and the captions should agree with it.
        val queryUs = currentPositionMs * 1000L - subtitleDelayMs * 1000L
        val selectedRef = textRefs[selectedSubtitleTrackId]
        val selectedLabel = selectedRef?.let { (group, index) -> group.getTrackFormat(index).label }
        val selectedExternal = if (selectedLabel != null) {
            externalSubs.lastOrNull { it.label == selectedLabel }
        } else {
            null
        }
        return if (selectedExternal != null && selectedExternal.cues.isNotEmpty()) {
            cuesFromParsedTimeline(selectedExternal, queryUs)
        } else {
            // A file whose bytes refused to parse locally is still handed to the player as a track,
            // which parses it on its own and reports through the buffer — so the buffer is the
            // fallback road for exactly those.
            cuesFromActiveBuffer(queryUs)
        }
    }

    /**
     * Cues for [queryUs] out of a fully parsed file. Any moment in either direction can be asked
     * for, because the whole timeline is already in hand.
     */
    private fun cuesFromParsedTimeline(sub: ExternalSubtitle, queryUs: Long): List<Cue> {
        var active: List<Cue> = emptyList()
        sub.cues.forEach { timed ->
            if (timed.startTimeUs > queryUs) return@forEach
            val endUs = if (timed.durationUs == C.TIME_UNSET || timed.durationUs <= 0L) Long.MAX_VALUE
                else timed.endTimeUs
            if (queryUs < endUs) active = timed.cues
        }
        return active
    }

    /**
     * Cues for [queryUs] out of what the player has already reported active. A moment in the past is
     * exact; a moment in the future is not yet in hand, so a negative delay simply holds the last
     * known state rather than inventing cues that have not arrived.
     */
    private fun cuesFromActiveBuffer(queryUs: Long): List<Cue> {
        var active: List<Cue> = emptyList()
        cueBuffer.forEach { (timeUs, cues) ->
            if (timeUs <= queryUs) active = cues
        }
        return active
    }

    private fun rememberCues(group: CueGroup) {
        cueBuffer.addLast(group.presentationTimeUs to group.cues)
        while (cueBuffer.size > CUE_BUFFER_LIMIT) {
            cueBuffer.removeFirst()
        }
    }

    private fun parseSubtitleFile(uri: Uri, mime: String): List<CuesWithTiming> = runCatching {
        val bytes = appContext.contentResolver.openInputStream(uri)?.use { stream -> stream.readBytes() }
            ?: return@runCatching emptyList()
        val format = Format.Builder().setSampleMimeType(mime).build()
        val factory = DefaultSubtitleParserFactory()
        if (!factory.supportsFormat(format)) return@runCatching emptyList()
        val parsed = mutableListOf<CuesWithTiming>()
        factory.create(format).parse(bytes, 0, bytes.size, SubtitleParser.OutputOptions.allCues(), parsed::add)
        parsed.sortedBy { it.startTimeUs }
    }.onFailure {
        android.util.Log.w("ArcPlayer", "subtitle $uri could not be parsed", it)
    }.getOrDefault(emptyList())

    private fun Uri.subtitleMime(): String {
        val name = (lastPathSegment ?: "").lowercase(Locale.US)
        return when {
            name.endsWith(".ass") || name.endsWith(".ssa") -> MimeTypes.TEXT_SSA
            name.endsWith(".vtt") -> MimeTypes.TEXT_VTT
            name.endsWith(".ttml") || name.endsWith(".xml") || name.endsWith(".dfxp") -> MimeTypes.APPLICATION_TTML
            else -> MimeTypes.APPLICATION_SUBRIP
        }
    }

    private fun Uri.displayName(): String =
        lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "External subtitle"

    // ---- Player events --------------------------------------------------------

    private inner class PlayerEvents : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            // Media3's own notion drops out during buffering; the app's "playing" is the viewer's
            // intent, which is what [rawIsPlaying] answers.
            this@ArcExoPlayerEngine.isPlaying = rawIsPlaying()
            if (isPlaying) {
                // The shared hook: fires the resume seek through the cloud gate, re-attaches an
                // offered caption, and refreshes the track lists.
                handleNowPlaying()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            this@ArcExoPlayerEngine.isPlaying = rawIsPlaying()
            if (playbackState == Player.STATE_ENDED) {
                // Judged in the shared half, where the honest-ending evidence lives.
                handleEnded()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            // The VLC engine answers a refusal with the file's sibling copy and a stall with the
            // watchdog; neither can fire if the reason dies unlogged, so the code name and the
            // chain travel to logcat with everything else this app writes.
            android.util.Log.w(
                "ArcPlayer",
                "exo error code=${error.errorCodeName} painted=$hasPaintedForLoadedVideo " +
                    "wholeFile=$isWholeFileOnDisk position=$currentPositionMs duration=$durationMs " +
                    "video=${currentVideo?.id}",
                error
            )
            isPlaying = false
            val isSparseSourceError = !isWholeFileOnDisk &&
                error.errorCode in PlaybackException.ERROR_CODE_IO_UNSPECIFIED..3999
            val isDav1dError = generateSequence<Throwable>(error.cause) { it.cause }
                .any { it is Dav1dDecoderException }
            when {
                ExoFallbackPolicy.isStrictUnsupportedError(
                    errorCode = error.errorCode,
                    hasPaintedFirstFrame = hasPaintedForLoadedVideo,
                    isWholeFileOnDisk = isWholeFileOnDisk,
                    isDav1dDecoderError = isDav1dError
                ) -> {
                    android.util.Log.w(
                        "ArcPlayer",
                        "exo unsupported format error=${error.errorCodeName} -> fallback to LibVLC " +
                            "video=${currentVideo?.id}"
                    )
                    unsupportedFormatForFallback = true
                }

                // On a sparse Telegram file still arriving on disk, IO and container-parsing errors
                // before the first frame (e.g. Matroska reading 0x00 bytes past the head) mean the
                // initial bytes have not landed yet — let the watchdog pump and restart rather than
                // refusing the file or tripping the 6 s mid-roll hole speech.
                !hasPaintedForLoadedVideo && isSparseSourceError -> Unit

                // A file this player never showed a frame of is one it cannot read — the shelf
                // usually holds another copy of the same part, and that is who answers.
                !hasPaintedForLoadedVideo -> openRefused = true

                // Everywhere else, the same error on a streamed file is the hole LibVLC reads as a
                // premature end: the part is missing, not unplayable, and the watchdog is who
                // keeps asking for it. A whole file has no hole to blame, so its error is left to
                // the watchdog's stall rules.
                !isWholeFileOnDisk -> endWasAHole = true
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width <= 0 || videoSize.height <= 0) return
            // DecoderVideoRenderer reports pixelWidthHeightRatio = 1.0f even for anamorphic streams,
            // so fall back to the active track format's SAR when available.
            val par = if (videoSize.pixelWidthHeightRatio != 1f && videoSize.pixelWidthHeightRatio > 0f) {
                videoSize.pixelWidthHeightRatio
            } else {
                player.videoFormat?.pixelWidthHeightRatio?.takeIf { it > 0f } ?: 1f
            }
            val ratio = videoSize.width * par / videoSize.height.toFloat()
            if (ratio in 0.25f..4.0f) {
                videoAspectRatio = ratio
                videoVerticalCompensation = 1f
                videoLayoutKnown = true
            }
        }

        override fun onRenderedFirstFrame() {
            android.util.Log.i(
                "ArcPlayer",
                "exo first frame video=${currentVideo?.id} " +
                    "format=${player.videoFormat?.let { "${it.width}x${it.height} ${it.sampleMimeType}" }}"
            )
            markFirstFrame()
            mainHandler.post { applyContentFrameRate() }
        }

        override fun onTracksChanged(tracks: Tracks) {
            refreshTracks()
        }

        override fun onCues(cueGroup: CueGroup) {
            rememberCues(cueGroup)
            tickSubtitleOverlay()
        }
    }

    private inner class VideoDecoderTelemetry : AnalyticsListener {
        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long
        ) {
            if (decoderName.equals("libdav1d", ignoreCase = true)) {
                usedDav1dForCurrentMedia = true
            }
            android.util.Log.i(
                "ArcPlayer",
                "exo video decoder=$decoderName initMs=$initializationDurationMs video=${currentVideo?.id}"
            )
        }

        override fun onDroppedVideoFrames(
            eventTime: AnalyticsListener.EventTime,
            droppedFrames: Int,
            elapsedMs: Long
        ) {
            if (droppedFrames > 0) {
                android.util.Log.w(
                    "ArcPlayer",
                    "exo droppedVideoFrames=$droppedFrames elapsedMs=$elapsedMs video=${currentVideo?.id}"
                )
            }
        }
    }

    private companion object {
        /**
         * How much already-played caption history is kept for the delay control to reach back
         * through. At one report a second this is minutes of subtitle past — far beyond any delay
         * the control can ask for.
         */
        const val CUE_BUFFER_LIMIT = 512
    }
}
