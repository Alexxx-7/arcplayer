package com.aeswox.arcplayer.cloud

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.system.Os
import android.util.Log
import androidx.core.content.ContextCompat
import com.aeswox.arcplayer.stream.DeliveredRun
import com.aeswox.arcplayer.stream.ReadableSpans
import com.aeswox.arcplayer.stream.StreamWindow
import com.aeswox.arcplayer.subtitle.SubtitleMatch
import com.aeswox.arcplayer.ui.components.AppIntro
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.drinkless.tdlib.TdApi
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * What the shelf channel is called. It shows up in Telegram's own chat list, so it names the app
 * rather than the contents — one person's shelf is not only movies, and a channel called "Movies"
 * says nothing about which app put it there.
 */
const val SHELF_CHANNEL_TITLE = "Arc Player Server"

/** The title every shelf made before the channel started carrying the app's name. */
const val LEGACY_SHELF_CHANNEL_TITLE = "Movies"

sealed interface TvOpenResult {
    data class Opened(val session: CloudRepository.TvReadSession) : TvOpenResult
    data object Busy : TvOpenResult
    data object Unavailable : TvOpenResult
}

/**
 * Everything the Cloud tab asks Telegram for.
 *
 * Holds the auth state machine, turns user submissions into TDLib requests, and keeps a live
 * picture of how much of each file is on disk. Playback never goes through here: the player reads
 * the file TDLib writes, and only calls [advanceWindow] as it moves through it.
 */
class CloudRepository(
    private val bridge: TdBridge,
    private val scope: CoroutineScope,
    hasCredentials: Boolean,
    private val manifestPath: String,
    private val subtitleManifestPath: String,
    private val ledgerPath: String,
    private val captionDirectory: String,
    private val keptMedia: KeptMedia,
    /**
     * Used for one thing: starting and stopping [DownloadService], and posting what it shows.
     *
     * The application context, never the activity's. This object is owned by the process and outlives
     * every screen, and the service it hosts has to be able to run after the last screen is gone — which
     * is the entire reason it exists.
     */
    private val appContext: Context,
) {

    private val _authState = MutableStateFlow(CloudAuthMachine.initial(hasCredentials))
    val authState: StateFlow<CloudAuthState> = _authState.asStateFlow()

    /** The reviewer shelf: no Telegram session, bundled artwork, public stream addresses. */
    private val _demoMode = MutableStateFlow(false)
    val demoMode: StateFlow<Boolean> = _demoMode.asStateFlow()

    /** True between the demo number and its code, so the code form can say what it is waiting for. */
    private val _demoPending = MutableStateFlow(false)
    val demoPending: StateFlow<Boolean> = _demoPending.asStateFlow()

    /** Reserve before enqueueing: repeated D-pad presses must not queue a second QR request. */
    private val qrRequestQueued = AtomicBoolean(false)

    /** Read-only backing for a video's [CloudVideoItem.chatTitle]; the shelf is the only chat that matters. */
    private val _chats = MutableStateFlow<List<CloudChat>>(emptyList())

    private val _videos = MutableStateFlow<Map<Long, List<CloudVideoItem>>>(emptyMap())
    val videos: StateFlow<Map<Long, List<CloudVideoItem>>> = _videos.asStateFlow()

    // Restores the reviewer shelf only after every flow it writes exists: an init block runs in
    // declaration order, and above the flows it would set null ones.
    init {
        if (demoPrefs().getBoolean(KEY_DEMO, false)) enterDemo(persist = false)
    }

    /**
     * The captions forwarded into each chat, newest first, kept apart from the shelf itself.
     *
     * They arrive on the same walk as the videos — the document filter already brings them back, and
     * the shelf simply declined them — so collecting them costs no round trip. They are held apart
     * because everything the grid does with a video would be wrong done to a caption.
     */
    private val _subtitles = MutableStateFlow<Map<Long, List<CloudSubtitleItem>>>(emptyMap())

    /** Keyed by TDLib file id, which is small and stable for the life of the client. */
    private val _progress = MutableStateFlow<Map<Int, CloudProgress>>(emptyMap())
    val progress: StateFlow<Map<Int, CloudProgress>> = _progress.asStateFlow()

    /**
     * The copies the viewer asked to keep, keyed by shelf stable id.
     *
     * This is the app's own promise, and it is the only thing that can tell a download from a leftover.
     * TDLib has no word for "somebody meant this file to stay" — `PinFile` does not exist in this
     * binding — so a finished offline film and a film abandoned in Recents answer every question the
     * storage sweep asks identically, and the sweep deletes both unless something else is keeping score.
     *
     * Keyed by stable id rather than by file id, because a file id is a claim from whichever session
     * wrote it down and TDLib hands those numbers out again.
     */
    private val _downloads = MutableStateFlow<Map<Long, DownloadEntry>>(emptyMap())
    val downloads: StateFlow<Map<Long, DownloadEntry>> = _downloads.asStateFlow()

    /**
     * How far the films still arriving have come, in the form the notification shade draws.
     *
     * Kept here rather than inside [DownloadService] because the service is not the only reader: it needs
     * this to name a notification when it is started, and the repository is the only place that knows
     * which files are being fetched and how much of each has landed. Null between downloads, which is the
     * signal the service stops on.
     */
    private val _downloadNotice = MutableStateFlow<DownloadNotices.Running?>(null)
    val downloadNotice: StateFlow<DownloadNotices.Running?> = _downloadNotice.asStateFlow()

    /**
     * Files this launch is fetching whole, so nothing else may aim their download window.
     *
     * Session-only by design: a fetch that survived a restart is not running, and treating it as though
     * it were would freeze the window planner on a file nobody is downloading.
     *
     * Only a fetch holding the queue's permit belongs here. A keep still waiting behind another film has
     * no transfer to protect, and marking it as though it did would stop the player aiming a window at
     * the episode the viewer just opened — which is what made every tap inside a season batch wait for
     * the whole of that season.
     */
    private val fullFetches = ConcurrentHashMap<Int, Unit>()

    /**
     * Files the viewer has pressed Download on since this launch, whether their fetch started or not.
     *
     * This is the button's own guard: two taps must reserve one catalog row and run one fetch, and the
     * promise cannot say that on its own, because the row is written a round trip after the press and the
     * permit may not be free for minutes. It outlives [fullFetches] by exactly that wait, and goes back
     * when the fetch ends, is cancelled, or was never started.
     */
    private val keepRequests = ConcurrentHashMap.newKeySet<Int>()

    /**
     * The keeps standing in line, the one arriving at the front.
     *
     * [keepRequests] is the same set of asks keyed by Telegram's file id, and it cannot answer this
     * question because a set has no order: a season pressed all at once is six rows that all say
     * "Downloading" while one of them moves. This is keyed by the shelf's own id, which is what every row
     * in the library is drawn against, and it is a list because the order is the whole content — the
     * episodes go earliest first so the viewer can watch along while the rest arrive.
     */
    private val _keepLine = MutableStateFlow<List<Long>>(emptyList())

    /** What each pending keep is doing: the head has the link, and the rest are behind it. */
    val keepLine: StateFlow<List<Long>> = _keepLine.asStateFlow()

    /**
     * The whole-file fetches a viewer is watching, and so are worth the level the picture is asked at
     * rather than the level a shelf is.
     *
     * A kept film being read right now is fed by the keep rather than by a window: the play head stands
     * down from moving a fetch that is already coming from byte zero, which is the right trade until the
     * two priorities split — then it would leave the film on screen waiting behind its own bulk queue.
     * So the first time the player asks for a file that is arriving whole, the ask is raised. Once per
     * fetch because the player asks every second, and given back when the fetch ends *or* when the watch
     * puts the file down — a film that is no longer on screen has no claim on the link over the next one
     * in line, and it is the second of those two that happens on every episode the viewer skips past.
     */
    private val watchedFetches = ConcurrentHashMap.newKeySet<Int>()

    @Volatile
    private var ledgerRestored = false

    /**
     * The kept films [restoreLedger] threw away for not being whole, and therefore the fetches to break
     * off.
     *
     * A dropped promise stops this app waiting for a download without stopping Telegram running it. Read
     * once, after the app has finished arriving, by [breakOffOrphanedFetches].
     */
    @Volatile
    private var orphanedFetches: List<DownloadEntry> = emptyList()

    /**
     * One read-modify-write on the ledger at a time.
     *
     * A download, its pump and a relaunch of the shelf all touch the same map, and the promise is the
     * only record of a film the viewer asked to keep: a lost update here is a copy the sweep deletes.
     */
    private val ledgerMutex = Mutex()
    private val downloadSemaphore = Semaphore(1)

    private val _thumbnails = MutableStateFlow<Map<Long, ByteArray>>(emptyMap())

    /** Small inline JPEGs keyed by [CloudVideoItem.stableId], already inside the history response. */
    val thumbnails: StateFlow<Map<Long, ByteArray>> = _thumbnails.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /**
     * The films whose seek index has already been read, keyed by TDLib file id.
     *
     * An empty table is stored for a file that turned out not to have one, so the hunt happens once
     * per file rather than on every seek.
     */
    private val cueTables = ConcurrentHashMap<Int, MkvSeekIndex.CueTable>()
    private val sequentialOnlyFiles = ConcurrentHashMap.newKeySet<Int>()
    private val sequentialWholeRequested = ConcurrentHashMap.newKeySet<Int>()

    /** Returns an already-parsed usable [MkvSeekIndex.CueTable] for [video], if cached. */
    fun cachedCueTableFor(video: CloudVideoItem): MkvSeekIndex.CueTable? =
        cueTables[video.fileId].ifUsable()

    /**
     * Whether TDLib forced this cloud file onto sequential-from-0 download (for example a CDN file
     * with `need_check_ = true` that ignores non-zero `streaming_offset` seeks).
     */
    fun isSequentialOnly(video: CloudVideoItem): Boolean =
        _progress.value[video.fileId]?.isComplete != true &&
            sequentialOnlyFiles.contains(video.fileId)

    /**
     * Refreshes contiguous downloaded prefix facts for a sequential-only CDN file, and ensures
     * TDLib upgrades any bounded opening window to an unlimited sequential download from offset 0.
     */
    suspend fun refreshSequentialPrefix(video: CloudVideoItem): Long {
        if (DemoCatalog.isDemo(video) || _progress.value[video.fileId]?.isComplete == true) {
            return video.sizeBytes.coerceAtLeast(0L)
        }
        val facts = pollFacts(video.fileId)
        if (facts != null) {
            publishProgress(video.fileId, facts)
            if (!facts.isDownloadingCompleted &&
                (sequentialWholeRequested.add(video.fileId) || !facts.isDownloadingActive)
            ) {
                cappedCall(TdApi.DownloadFile(video.fileId, PRIORITY, 0L, 0L, false))
            }
        }
        return readablePrefixBytes(video)
    }

    /** Highest contiguous byte offset readable from byte 0 without hitting a sparse hole. */
    fun readablePrefixBytes(video: CloudVideoItem): Long {
        if (DemoCatalog.isDemo(video) || _progress.value[video.fileId]?.isComplete == true) {
            return video.sizeBytes.coerceAtLeast(0L)
        }
        val fromSpans = knownSpans[video.fileId]?.readableFrom(0L) ?: 0L
        val fromDelivered = deliveredRuns[video.fileId]?.takeIf { it.from == 0L }?.to ?: 0L
        return maxOf(fromSpans, fromDelivered)
    }

    /**
     * The run of each file's bytes that has been watched landing on disk, keyed by TDLib file id.
     *
     * Telegram's report covers only the window it is filling now and blanks that report the moment a
     * new one starts, so a single reply cannot say what the file already holds. Without this memory,
     * the seam where one window finished and the next began looks like a hole, and the tick that
     * follows every forward extension cancels it and aims it back into film already on the disk.
     */
    private val deliveredRuns = ConcurrentHashMap<Int, DeliveredRun>()
    private val knownSpans = ConcurrentHashMap<Int, ReadableSpans>()

    @Volatile
    private var started = false

    /**
     * Which file the player has been handed since this launch, keyed by the id it was handed for.
     *
     * The sweep needs to know what is being watched, and by then Telegram's records are no help: ask
     * about the number a film's file was written against and the answer is a record for a
     * three-kilobyte thumbnail, because those numbers were handed out again long ago. What this app
     * does know is the path it gave the player, and that is the one thing the sweep must never take.
     */
    private val inUse = ConcurrentHashMap<Int, String>()

    /** One cloud viewer at a time; local catalog playback does not pass through this ownership. */
    private val televisionLifecycle = Mutex()
    private val televisionLock = Any()

    @Volatile
    private var televisionOpen = false

    /** Whether this launch has handed back the copies older watches left behind. */
    @Volatile
    private var strandedSwept = false

    /**
     * Whether the service that keeps fetches alive has been asked to run.
     *
     * Asked once per download rather than once per progress update: a start command redelivered every
     * packet group would rebuild the notification it is trying not to rebuild twice.
     */
    @Volatile
    private var downloadServiceWanted = false

    /** The last state actually put on screen, which is the only thing a repaint can be judged against. */
    @Volatile
    private var downloadNoticePosted: DownloadNotices.Running? = null

    /**
     * One address for the fetch-keeping service, built the first time a film starts arriving.
     *
     * Reused for the stop as well as the start: [Context.stopService] matches the service by the
     * component written on the intent, so it never needed the instance that started anything — a
     * fresh intent per call reads like a no-op to a reader, and to the linter.
     */
    private val downloadServiceIntent: Intent by lazy { Intent(appContext, DownloadService::class.java) }

    init {
        scope.launch {
            bridge.authInputs.collect { input -> onAuthInput(input) }
        }
        scope.launch {
            bridge.updates.collect { update -> onUpdate(update) }
        }
        // The shade's copy of the download state, driven from the two flows it is made of so there is no
        // third place that has to remember to say something. Every exit from a fetch changes one of them:
        // the tap, the byte that lands, the copy that publishes, the give-up, the cancel, the removal.
        scope.launch {
            combine(_downloads, _progress) { entries, facts ->
                DownloadNotices.running(entries, facts) { stableId -> titleOf(stableId) }
            }.collect { notice -> renderDownloadNotice(notice) }
        }
    }

    /**
     * Bring Telegram up if it is not up already.
     *
     * Called every time the tab gains focus, so it has to be inert after the first pass: a second
     * `setTdlibParameters` on the same client is an error rather than a no-op, and the login state
     * machine would happily ask for one if it were driven again from an authorized stage.
     *
     * Everything below runs on the repository's own thread because creating the client loads a
     * native library, which is far too slow to do from a composition.
     */
    fun begin() {
        // Its own launch: reading the promises off disk is a file read, and the shelf walk that follows
        // hands the sweep its first chance to delete a saved film. Starting it here rather than waiting
        // for the grid gives that sweep something to check against.
        scope.launch { runCatching { restoreLedger() }.onFailure { Log.w(TAG, "download ledger", it) } }
        if (_demoMode.value) return
        scope.launch {
            bridge.start()
            if (started) return@launch
            started = true
            bridge.submit(CloudAuthInput.StartRequested)
        }
    }

    /** Explicit TV opt-in; begin() and the phone flow never request QR authentication. */
    fun requestQrCodeAuthentication() {
        val state = _authState.value
        if (state.stage != CloudAuthStage.WAITING_FOR_PHONE_NUMBER || state.qrRequestInFlight) return
        if (!qrRequestQueued.compareAndSet(false, true)) return
        launchInput { CloudAuthInput.QrCodeRequested }
    }

    fun submitPhoneNumber(phoneNumber: String) = launchInput { CloudAuthInput.PhoneSubmitted(phoneNumber) }
    fun submitCode(code: String) = launchInput { CloudAuthInput.CodeSubmitted(code) }
    fun submitPassword(password: String) = launchInput { CloudAuthInput.PasswordSubmitted(password) }
    fun submitRegistration(firstName: String, lastName: String) =
        launchInput { CloudAuthInput.RegistrationSubmitted(firstName, lastName) }

    /**
     * Put the prompt back on the phone number without touching the client.
     *
     * Used after a rejection that left the state machine with no recorded retry target. Re-sending
     * `setTdlibParameters` would be rejected outright, so recovery goes through the next request the
     * user is actually allowed to make again.
     */
    fun resetToPhoneNumber() = launchInput { CloudAuthInput.PhoneNumberNeeded }

    fun retryAuthorization() = launchInput {
        if (_authState.value.parametersAccepted) CloudAuthInput.PhoneNumberNeeded
        else CloudAuthInput.StartRequested
    }

    /** Open the reviewer shelf. No TDLib client is started, so no Telegram session exists at all. */
    private fun enterDemo(persist: Boolean = true) {
        if (persist) demoPrefs().edit().putBoolean(KEY_DEMO, true).apply()
        _demoPending.value = false
        _demoMode.value = true
        _chats.value = listOf(CloudChat(DemoCatalog.CHAT_ID, DemoCatalog.CHAT_TITLE, true))
        _videos.value = mapOf(DemoCatalog.CHAT_ID to DemoCatalog.items)
        _authState.value = CloudAuthMachine.transition(_authState.value, CloudAuthInput.Authorized).state
    }

    /** Leave the reviewer shelf and begin a real Telegram session from the phone form. */
    fun exitDemo() {
        demoPrefs().edit().putBoolean(KEY_DEMO, false).apply()
        _demoMode.value = false
        _demoPending.value = false
        _videos.value = emptyMap()
        _chats.value = emptyList()
        _authState.value = CloudAuthMachine.initial(true)
        scope.launch {
            bridge.start()
            started = true
            bridge.submit(CloudAuthInput.StartRequested)
        }
    }

    private fun demoPrefs() = appContext.getSharedPreferences("arc_player_prefs", Context.MODE_PRIVATE)

    private fun launchInput(input: () -> CloudAuthInput) {
        bridge.submit(input())
    }

    private suspend fun onAuthInput(input: CloudAuthInput) {
        val previousStage = _authState.value.stage
        val transition = CloudAuthMachine.transition(_authState.value, input)
        _authState.value = transition.state
        if (input is CloudAuthInput.QrCodeRequestFinished ||
            (input is CloudAuthInput.QrCodeRequested && transition.effect == CloudAuthEffect.None)) {
            qrRequestQueued.set(false)
        }
        runEffect(transition.effect)

        if (previousStage != CloudAuthStage.AUTHORIZED && transition.state.stage == CloudAuthStage.AUTHORIZED) {
            if (_chats.value.isEmpty() && !_demoMode.value) {
                // Off the collector: a chat sweep is tens of round trips, and holding the queue during
                // it would stall any login update TDLib sends while the list is being built.
                scope.launch {
                    runCatching { refreshChats() }
                        .onFailure { Log.w(TAG, "chat refresh after auth", it) }
                }
            }
        }
    }

    private suspend fun runEffect(effect: CloudAuthEffect) {
        if (effect == CloudAuthEffect.None) return
        if (effect == CloudAuthEffect.RequestQrCodeAuthentication) {
            // Authorization updates can arrive before the reply, so keep the collector free.
            scope.launch {
                val error = try {
                    val completed = withTimeoutOrNull(30_000L) {
                        bridge.call(TdApi.RequestQrCodeAuthentication(longArrayOf()))
                        true
                    }
                    if (completed == true) null else "Couldn't reach Telegram. Check your connection and try again."
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    // Never log a QR reply or propagate an arbitrary server message containing a link.
                    val message = failure.message.orEmpty()
                    when {
                        (failure as? TdBridge.TelegramError)?.code == 429 || "FLOOD_WAIT" in message ->
                            "Telegram needs you to wait before trying again. Please try later."
                        "API_ID_INVALID" in message ->
                            "This build's Telegram app keys weren't accepted. Use a configured build."
                        "NETWORK" in message || "TIMEOUT" in message ->
                            "Couldn't reach Telegram. Check your connection and try again."
                        else -> "Couldn't request a QR code. Try again or use your phone number."
                    }
                }
                bridge.submit(CloudAuthInput.QrCodeRequestFinished(error))
            }
            return
        }
        _busy.value = true
        try {
            when (effect) {
                CloudAuthEffect.None, CloudAuthEffect.RequestQrCodeAuthentication -> Unit
                CloudAuthEffect.SendParameters -> bridge.applyParameters()
                /**
                 * `sendPhoneNumberCode` still exists in the schema but TDLib no longer treats it as
                 * an authentication request, so it is refused with 401 before it reaches the
                 * network. `setAuthenticationPhoneNumber` is the live spelling of the same call.
                 */
                is CloudAuthEffect.RequestCode -> {
                    if (effect.phoneNumber == DemoCatalog.PHONE) {
                        _demoPending.value = true
                        bridge.submit(CloudAuthInput.CodeNeeded(CodeHint(codeLength = DemoCatalog.CODE.length)))
                    } else {
                        _demoPending.value = false
                        bridge.call(
                            TdApi.SetAuthenticationPhoneNumber(effect.phoneNumber, authenticationSettings())
                        )
                    }
                }
                is CloudAuthEffect.SubmitCode -> {
                    if (_demoPending.value) {
                        if (effect.code == DemoCatalog.CODE) {
                            enterDemo()
                        } else {
                            bridge.submit(
                                CloudAuthInput.Rejected(
                                    "The demo code is ${DemoCatalog.CODE}. No message is sent to the demo number."
                                )
                            )
                        }
                    } else {
                        bridge.call(TdApi.CheckAuthenticationCode(effect.code))
                    }
                }
                is CloudAuthEffect.SubmitPassword -> bridge.call(
                    TdApi.CheckAuthenticationPassword(effect.password)
                )
                is CloudAuthEffect.SubmitRegistration -> bridge.call(
                    TdApi.RegisterUser(effect.firstName, effect.lastName, false)
                )
            }
        } catch (error: Throwable) {
            Log.w(TAG, "auth effect failed", error)
            _authState.value = CloudAuthMachine.transition(
                _authState.value,
                CloudAuthInput.Rejected(error.message ?: "Telegram rejected the request")
            ).state
        } finally {
            _busy.value = false
        }
    }

    private fun authenticationSettings(): TdApi.PhoneNumberAuthenticationSettings =
        TdApi.PhoneNumberAuthenticationSettings().apply {
            allowFlashCall = false
            allowMissedCall = false
            isCurrentPhoneNumber = false
            hasUnknownPhoneNumber = false
            allowSmsRetrieverApi = false
        }

    /**
     * Recent chats, in Telegram's own order, kept only so a video can be labelled with the chat it
     * came from.
     *
     * `getChats` now returns bare ids, so titles come from one `getChat` per id. They go out
     * concurrently: forty sequential round trips would make the tab feel broken on a phone
     * connection, and TDLib is built to interleave requests.
     */
    private suspend fun refreshChats() {
        val ids: LongArray = bridge.call(TdApi.GetChats(TdApi.ChatListMain(), CHAT_PAGE)).chatIds
            ?: LongArray(0)
        val resolved = coroutineScope {
            ids.map { chatId ->
                async {
                    runCatching { bridge.call(TdApi.GetChat(chatId)) }.getOrNull()
                }
            }.awaitAll()
        }
        _chats.value = resolved.mapNotNull { chat ->
            chat ?: return@mapNotNull null
            CloudChat(
                chatId = chat.id,
                title = chat.title.orEmpty(),
                isChannel = (chat.type as? TdApi.ChatTypeSupergroup)?.isChannel == true,
            )
        }
    }

    /**
     * Create the one chat the library is built out of.
     *
     * Telegram's own `ChatFolder` is a view over dialogs the account already has and cannot hold a
     * file, so the shelf this app can write into is a private channel: made here, joined here, nobody
     * else able to post. A channel rather than a group because a group needs a second member before
     * TDLib will make one.
     *
     * Returns the new chat's id, which the caller has to remember — nothing here stores it, the
     * repository has no preferences, and making another channel on the next launch would duplicate
     * the whole library.
     */
    suspend fun createFolder(): Long {
        val chat = bridge.call(
            TdApi.CreateNewSupergroupChat(
                /* title = */ SHELF_CHANNEL_TITLE,
                /* isForum = */ false,
                /* isChannel = */ true,
                /* description = */ "",
                /* location = */ null,
                /* messageAutoDeleteTime = */ 0,
                /* forImport = */ false
            )
        )
        // A video's card shows the title of the chat it came from, read out of the list above — and a
        // channel made a second ago was not in the list fetched before it existed.
        _chats.value = _chats.value + CloudChat(chat.id, SHELF_CHANNEL_TITLE, isChannel = true)
        return chat.id
    }

    /** The name the channel carries in Telegram's own list. Null when the chat is gone. */
    suspend fun chatTitle(chatId: Long): String? =
        runCatching { bridge.call(TdApi.GetChat(chatId)).title }.orCancelled().getOrNull()

    /**
     * Renames the shelf channel. Only ever worth calling for a channel this app made under a name it
     * no longer uses — a title the viewer chose by hand in Telegram is theirs, and this must not touch it.
     */
    suspend fun renameFolder(chatId: Long, title: String) {
        bridge.call(TdApi.SetChatTitle(chatId, title))
        _chats.value = _chats.value.map { if (it.chatId == chatId) it.copy(title = title) else it }
        Log.i(TAG, "shelf channel $chatId renamed to $title")
    }

    /** What asking the account for its shelf turned up. */
    sealed interface ShelfRead {
        /** A channel to show as the shelf. It may still hold nothing. */
        data class Ready(val chatId: Long) : ShelfRead

        /** No shelf remembered, none under either name, none reachable — there is nothing to show. */
        data object Gone : ShelfRead
    }

    /**
     * Read the shelf, moving to a channel the account really uses when the id this device remembers has
     * stopped answering.
     *
     * `getChat` keeps succeeding for a deleted channel — the number stays in the preferences and the
     * record stays in Telegram's local database — while every request for its messages is refused. So
     * only reading files proves a shelf is alive, and a live shelf that happens to be empty is asked
     * the same question: the films may be in a channel this device never made, because every install
     * used to make one of its own.
     *
     * Also renames a channel still carrying the title this app used before it had a name of its own. A
     * title changed by hand is the viewer's and is never touched.
     */
    suspend fun readShelf(storedChatId: Long): ShelfRead {
        if (_demoMode.value) return ShelfRead.Ready(DemoCatalog.CHAT_ID)
        if (storedChatId == 0L) return adoptOrKeep(null)
        restoreManifest(storedChatId)
        if (chatTitle(storedChatId) == LEGACY_SHELF_CHANNEL_TITLE) {
            runCatching { renameFolder(storedChatId, SHELF_CHANNEL_TITLE) }
                .orCancelled()
                .onFailure { Log.w(TAG, "shelf rename", it) }
        }
        val loaded = runCatching { refreshVideos(storedChatId) }.orCancelled()
        if (loaded.getOrNull().orEmpty().isNotEmpty()) return ShelfRead.Ready(storedChatId)
        if (loaded.isFailure) {
            Log.w(TAG, "shelf $storedChatId will not hand over its files", loaded.exceptionOrNull())
            return adoptOrKeep(null)
        }
        return adoptOrKeep(storedChatId)
    }

    /**
     * A channel the viewer can file films into, making one only when the account has nothing to use.
     *
     * This is what "Add from Telegram" runs before Telegram opens, so the channel named in the toast
     * exists by the time the viewer is told to forward into it. A channel that already answers is
     * reused even when it holds nothing, because a second device making a second shelf of its own is
     * how two channels end up carrying the same name and the viewer has to guess which one is real.
     */
    suspend fun ensureShelf(storedChatId: Long): Long {
        if (_demoMode.value) return DemoCatalog.CHAT_ID
        if (storedChatId != 0L && runCatching { loadVideos(storedChatId) }.orCancelled().isSuccess) {
            return storedChatId
        }
        return namedShelfChannels().firstOrNull { runCatching { loadVideos(it) }.orCancelled().isSuccess }
            ?: createFolder()
    }

    /**
     * The channel this account has that holds files, found by the name this app writes rather than by
     * the id a device wrote down for itself.
     *
     * Only a channel that answers with files counts, which is what keeps a read from trading an empty
     * shelf for another empty one and flip-flopping between the two on every revisit.
     */
    private suspend fun findShelfChannel(): Long? =
        namedShelfChannels().firstOrNull { chatId ->
            runCatching { loadVideos(chatId) }.orCancelled().getOrNull()?.isNotEmpty() == true
        }

    /**
     * Channels carrying either name this app has written, newest first.
     *
     * Compared ignoring case and surrounding spaces, because a channel made by hand in Telegram is
     * free text and "arc player server" is the same shelf to the viewer. A search answers with
     * anything *containing* the words, so the title is still checked rather than trusted.
     *
     * A channel the viewer deleted is not answered here at all — it leaves the account's chats entirely
     * — which is why the id left behind in the preferences has to be tried on its own and ruled out by
     * failing to hand over its messages.
     */
    private suspend fun namedShelfChannels(): List<Long> {
        val out = ArrayList<Long>()
        for (title in listOf(SHELF_CHANNEL_TITLE, LEGACY_SHELF_CHANNEL_TITLE)) {
            val found = runCatching { bridge.call(TdApi.SearchChats(title, SHELF_LOOKUP_LIMIT)).chatIds }
                .orCancelled().getOrNull()?.asList().orEmpty()
            for (chatId in found) {
                if (chatId in out) continue
                val chat = runCatching { bridge.call(TdApi.GetChat(chatId)) }.orCancelled().getOrNull()
                    ?: continue
                val isChannel = (chat.type as? TdApi.ChatTypeSupergroup)?.isChannel == true
                val sameName = chat.title?.trim()?.equals(title, ignoreCase = true) == true
                if (sameName && isChannel) out += chatId
            }
        }
        Log.i(TAG, "shelf candidates=$out")
        return out
    }

    private suspend fun adoptOrKeep(fallbackChatId: Long?): ShelfRead {
        findShelfChannel()?.let { return ShelfRead.Ready(it) }
        return fallbackChatId?.let { ShelfRead.Ready(it) } ?: ShelfRead.Gone
    }

    /**
     * `runCatching` around a suspending call keeps the exception a cancelled coroutine throws, and a
     * shelf that was only left mid-read is not a shelf that refused. Without this the log blames the
     * channel for the tab going away.
     */
    private fun <T> Result<T>.orCancelled(): Result<T> = also { result ->
        result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
    }

    /**
     * Take a video out of the folder again.
     *
     * Revoked rather than deleted for here only: a shelf the viewer curates has to be empty for
     * Telegram too, or the next launch finds the film waiting in the app's own chat list. The bytes
     * already downloaded stay in TDLib's directory until it clears them itself.
     */
    suspend fun removeFromFolder(video: CloudVideoItem, folderChatId: Long) {
        bridge.call(TdApi.DeleteMessages(folderChatId, longArrayOf(video.messageId), true))
        forgetChat(folderChatId)
    }

    /**
     * Everything watchable in a chat, newest first.
     *
     * Telegram has no "give me the videos in this chat" call, but `searchChatMessages` with a filter
     * and an empty query is what the official apps use for their media tabs: the server does the
     * filtering, so a channel that posts one film among fifty text messages still shows it. Walking
     * history instead can only ever see the last few hundred messages.
     *
     * Two filters rather than one, because a clip forwarded as media arrives as `messageVideo` while
     * a film sent as a file arrives as `messageDocument` — and on the chats that actually hold
     * feature-length video, the documents are nearly all of it.
     *
     * Results are cached per chat because re-requesting is the difference between a tab that feels
     * instant and one that spins on every revisit.
     *
     * [walkChat] is moved off the caller's thread rather than left to inherit it. The screen asks for
     * this from a `LaunchedEffect`, so without the switch everything in it that does not suspend —
     * turning ~800 messages into cards, the thumbnail bytes, the caption scan — ran on the main thread
     * inside the coldest window the app has. The requests themselves would just have resumed there.
     */
    suspend fun loadVideos(chatId: Long, force: Boolean = false): List<CloudVideoItem> =
        withContext(Dispatchers.Default) { walkChat(chatId, force) }

    private suspend fun walkChat(chatId: Long, force: Boolean): List<CloudVideoItem> {
        if (chatId == DemoCatalog.CHAT_ID) return DemoCatalog.items
        if (!force) _videos.value[chatId]?.let { return it }
        val messages = searchByFilter(chatId, TdApi.SearchMessagesFilterVideo()) +
            searchByFilter(chatId, TdApi.SearchMessagesFilterDocument())
        val pendingThumbnails = HashMap<Long, ByteArray>()
        val items = messages
            .mapNotNull { message -> toCloudVideo(chatId, message, pendingThumbnails) }
            .sortedByDescending { it.messageId }
        val captions = messages
            .mapNotNull { message -> toSubtitle(chatId, message) }
            .sortedByDescending { it.messageId }
        _videos.value = _videos.value + (chatId to items)
        _subtitles.value = _subtitles.value + (chatId to captions)
        scheduleStrandedSweep()
        if (pendingThumbnails.isNotEmpty()) {
            _thumbnails.value = _thumbnails.value + pendingThumbnails
        }
        // An empty shelf and a shelf that failed to read look identical on screen, so the counts and
        // the chat's own name go to the log: which channel was asked, what Telegram answered with,
        // and how much of that turned into a card.
        Log.i(
            TAG,
            "load chat=$chatId title=${_chats.value.firstOrNull { it.chatId == chatId }?.title} " +
                "messages=${messages.size} items=${items.size} captions=${captions.size}"
        )
        return items
    }

    /**
     * Re-reads a chat the viewer may have just forwarded into, keeping whatever is on screen until the
     * answer arrives.
     *
     * The shelf is written to from Telegram, not from here, so an answer from ten seconds ago is
     * already the wrong answer after a trip to the other app. Dropping the cached list before asking
     * made that re-read blank the grid for its own duration, so the fresh list is published whole at the
     * end instead — and written down on the way out, which is what lets the next launch draw its cards
     * before this walk has even started.
     */
    suspend fun refreshVideos(chatId: Long): List<CloudVideoItem> {
        if (chatId == DemoCatalog.CHAT_ID) return DemoCatalog.items
        val items = loadVideos(chatId, force = true)
        writeManifest(chatId, items)
        writeSubtitleManifest(chatId)
        return items
    }

    /**
     * The shelf as the last read left it, published so the grid has something to lay out.
     *
     * Only ever asked for a chat nothing is held for, so a revisit inside one session never re-reads
     * the file it is already looking at.
     *
     * Public because the screen asks for it as the app comes up rather than when the tab is opened: a
     * read that starts at the tap cannot finish before that tap has drawn something, and what it drew
     * was "Reading your shelf…" over cards that were already on the disk.
     */
    suspend fun restoreManifest(chatId: Long) {
        if (chatId == 0L || chatId == DemoCatalog.CHAT_ID) return
        if (!_videos.value.containsKey(chatId)) {
            val text = withContext(Dispatchers.IO) {
                runCatching { File(manifestPath).readText() }.getOrNull()
            }
            if (text != null) {
                val items = ShelfManifest.decode(text, chatId)
                if (items.isNotEmpty()) {
                    _videos.value = _videos.value + (chatId to items)
                    Log.i(TAG, "manifest chat=$chatId drew ${items.size} cards before the walk")
                }
            }
        }
        // Read on its own guard rather than riding along with the videos: a caption is only asked for
        // once a film is already open, and by then the cards have long since been drawn from disk.
        if (!_subtitles.value.containsKey(chatId)) {
            val captionText = withContext(Dispatchers.IO) {
                runCatching { File(subtitleManifestPath).readText() }.getOrNull()
            } ?: return
            val captions = SubtitleManifest.decode(captionText, chatId)
            if (captions.isNotEmpty()) {
                _subtitles.value = _subtitles.value + (chatId to captions)
                Log.i(TAG, "captions chat=$chatId recovered ${captions.size} from disk")
            }
        }
    }

    private suspend fun writeSubtitleManifest(chatId: Long) {
        val captions = _subtitles.value[chatId].orEmpty()
        val text = SubtitleManifest.encode(chatId, captions)
        withContext(Dispatchers.IO) {
            runCatching { File(subtitleManifestPath).writeText(text) }
        }.onFailure { Log.w(TAG, "captions chat=$chatId could not be written", it) }
    }

    private suspend fun writeManifest(chatId: Long, items: List<CloudVideoItem>) {
        val text = ShelfManifest.encode(chatId, items)
        withContext(Dispatchers.IO) {
            runCatching { File(manifestPath).writeText(text) }
        }.onFailure { Log.w(TAG, "manifest chat=$chatId could not be written", it) }
    }

    private suspend fun ensureAuthorizedReady(timeoutMs: Long = ROUND_TRIP_TIMEOUT_MS): Boolean {
        if (_authState.value.stage == CloudAuthStage.AUTHORIZED) return true
        bridge.start()
        val settled = withTimeoutOrNull(timeoutMs) {
            _authState.first {
                it.stage == CloudAuthStage.AUTHORIZED ||
                    it.stage == CloudAuthStage.MISSING_CREDENTIALS ||
                    it.stage == CloudAuthStage.WAITING_FOR_PHONE_NUMBER ||
                    it.stage == CloudAuthStage.WAITING_FOR_CODE ||
                    it.stage == CloudAuthStage.WAITING_FOR_PASSWORD ||
                    it.stage == CloudAuthStage.CLOSED ||
                    it.stage == CloudAuthStage.FAILED
            }
        }
        return settled?.stage == CloudAuthStage.AUTHORIZED
    }

    /**
     * The same file as the open session's Telegram describes it.
     *
     * [CloudVideoItem.fileId] is a number TDLib's current database hands out, so the one on a manifest
     * item is a claim carried over from last launch rather than a fact. Reading the message again is
     * cheap — TDLib holds the channel's history itself — and answers with the number this client is
     * listening for, which is what a tap that beat the shelf walk needs in order to open at all.
     *
     * Any failure here returns the item unchanged rather than nothing: a link too busy to answer is not
     * evidence the retired id is wrong, and the number from last launch is the only one there is.
     */
    suspend fun resolveLive(video: CloudVideoItem, force: Boolean = false): CloudVideoItem {
        if (DemoCatalog.isDemo(video) || (!force && !video.isFromManifest)) return video
        if (!ensureAuthorizedReady()) return video
        val message = tryCall(TdApi.GetMessage(video.chatId, video.messageId)) ?: run {
            // TDLib can reject GetMessage until the chat has been opened/loaded in the current session.
            tryCall(TdApi.GetChat(video.chatId))
            tryCall(TdApi.GetMessage(video.chatId, video.messageId))
        } ?: return video
        val found = HashMap<Long, ByteArray>()
        val fresh = toCloudVideo(video.chatId, message, found) ?: return video
        if (found.isNotEmpty()) _thumbnails.value = _thumbnails.value + found
        return fresh.copy(chatTitle = fresh.chatTitle.ifBlank { video.chatTitle })
    }

    /** A fresh file id for a new TV session; a stale integer must never start a different file. */
    private suspend fun resolveLiveForTelevision(video: CloudVideoItem): CloudVideoItem? {
        if (!video.isFromManifest) return video
        val message = tryCall(TdApi.GetMessage(video.chatId, video.messageId)) ?: run {
            tryCall(TdApi.GetChat(video.chatId))
            tryCall(TdApi.GetMessage(video.chatId, video.messageId))
        } ?: return null
        val found = HashMap<Long, ByteArray>()
        val fresh = toCloudVideo(video.chatId, message, found) ?: return null
        if (fresh.stableId != video.stableId) return null
        if (found.isNotEmpty()) _thumbnails.value = _thumbnails.value + found
        return fresh.copy(chatTitle = fresh.chatTitle.ifBlank { video.chatTitle })
    }

    /**
     * One filtered search, walked back through the chat until it runs dry.
     *
     * A single `searchChatMessages` answers with whatever it can assemble immediately — five
     * messages out of forty-nine is normal — and hands back `next_from_message_id` as the cursor for
     * the older ones. `totalCount` is the size of the whole result, so it is what says whether
     * stopping early actually cost anything.
     */
    private suspend fun searchByFilter(
        chatId: Long,
        filter: TdApi.SearchMessagesFilter,
    ): List<TdApi.Message> {
        val out = ArrayList<TdApi.Message>()
        var fromMessageId = NEWEST_MESSAGE_ANCHOR
        var pages = 0
        while (pages < MAX_SEARCH_PAGES) {
            pages++
            val page = bridge.call(
                TdApi.SearchChatMessages(
                    /* chatId = */ chatId,
                    /* topicId = */ null,
                    /* query = */ "",
                    /* senderId = */ null,
                    /* fromMessageId = */ fromMessageId,
                    /* offset = */ 0,
                    /* limit = */ MESSAGE_PAGE,
                    /* filter = */ filter
                )
            )
            val messages = page.messages.orEmpty().asList()
            if (messages.isEmpty()) break
            out += messages
            val next = page.nextFromMessageId
            if (next == 0L || next == fromMessageId || out.size >= page.totalCount) break
            fromMessageId = next
        }
        return out
    }

    private fun toCloudVideo(
        chatId: Long,
        message: TdApi.Message,
        thumbnails: MutableMap<Long, ByteArray>,
    ): CloudVideoItem? {
        val source = when (val content = message.content) {
            is TdApi.MessageVideo -> content.video?.let {
                CloudFileSource(
                    file = it.video,
                    fileName = it.fileName,
                    mimeType = it.mimeType,
                    durationMs = it.duration * 1000L,
                    width = it.width,
                    height = it.height,
                    minithumbnail = it.minithumbnail,
                    supportsStreaming = it.supportsStreaming,
                )
            }

            is TdApi.MessageDocument -> content.document?.takeIf { it.isWatchable() }?.let {
                // A file sent as a document carries no duration or frame size in the schema; the
                // player learns both once the container is open.
                CloudFileSource(
                    file = it.document,
                    fileName = it.fileName,
                    mimeType = it.mimeType,
                    durationMs = 0L,
                    width = 0,
                    height = 0,
                    minithumbnail = it.minithumbnail,
                    supportsStreaming = true,
                )
            }

            else -> null
        } ?: return null
        val file = source.file ?: return null
        // TDLib's own File.id is handed out per session, so the key is built from the server's unique
        // id instead. Without that, every relaunch looks like a different video and nothing cached —
        // resume position, favorites, a catalogue match — survives.
        val stableId = CloudIds.forVideo(
            chatId,
            message.id,
            file.remote?.uniqueId?.takeIf { it.isNotBlank() }
                ?: file.remote?.id?.takeIf { it.isNotBlank() }
                ?: file.id.toString()
        )
        source.minithumbnail?.data?.takeIf { it.isNotEmpty() }?.let { thumbnails[stableId] = it }
        return CloudVideoItem(
            stableId = stableId,
            chatId = chatId,
            chatTitle = _chats.value.firstOrNull { it.chatId == chatId }?.title.orEmpty(),
            messageId = message.id,
            fileId = file.id,
            title = source.fileName?.takeIf { it.isNotBlank() } ?: "Video ${message.id}",
            sizeBytes = file.size,
            durationMs = source.durationMs,
            width = source.width,
            height = source.height,
            mimeType = source.mimeType ?: "video/mp4",
            supportsStreaming = source.supportsStreaming,
            dateSec = message.date.toLong(),
        )
    }

    /** Whether a Telegram "file" is actually something the player can watch. */
    private fun TdApi.Document.isWatchable(): Boolean {
        val mime = mimeType?.lowercase()?.takeIf { it.isNotBlank() && it != "application/octet-stream" }
        if (mime != null) return mime.startsWith("video/") || mime == "application/x-matroska"
        val name = fileName?.lowercase().orEmpty()
        return VIDEO_FILE_EXTENSIONS.any { name.endsWith(it) }
    }

    /**
     * The other half of [isWatchable]: a document the shelf declines because it is words.
     *
     * The video filter and the document filter were already both being walked, so a caption costs this
     * one pass over the messages Telegram handed back and no request of its own.
     */
    private fun toSubtitle(chatId: Long, message: TdApi.Message): CloudSubtitleItem? {
        val document = (message.content as? TdApi.MessageDocument)?.document ?: return null
        val name = document.fileName?.takeIf { it.isNotBlank() } ?: return null
        if (!SubtitleMatch.isSubtitle(name)) return null
        val file = document.document ?: return null
        return CloudSubtitleItem(
            stableId = CloudIds.forVideo(
                chatId,
                message.id,
                file.remote?.uniqueId?.takeIf { it.isNotBlank() }
                    ?: file.remote?.id?.takeIf { it.isNotBlank() }
                    ?: file.id.toString()
            ),
            chatId = chatId,
            messageId = message.id,
            fileId = file.id,
            fileName = name,
            sizeBytes = file.size,
        )
    }

    /**
     * The caption for [video], written where the player can read it, or null when there is none.
     *
     * Asked for while the picture is already moving rather than before it starts: a caption that lands
     * two seconds late is still a caption, and one that holds up the first frame costs every opening
     * for the sake of the few films that have a subtitle waiting.
     *
     * The bytes are copied out of Telegram's own folder rather than read in place, because that folder
     * belongs to Telegram — it deletes from it when the storage budget is over, and a caption pulled
     * out from under a playing film is a track that vanishes mid-scene.
     */
    suspend fun captionFileFor(video: CloudVideoItem): File? {
        if (DemoCatalog.isDemo(video)) return null
        var candidates = _subtitles.value[video.chatId].orEmpty()
        if (candidates.isEmpty()) {
            // Nothing has been read for this chat yet. The captions ride on the same walk as the
            // cards, so this asks for the shelf rather than inventing a request of its own.
            runCatching { loadVideos(video.chatId) }
            candidates = _subtitles.value[video.chatId].orEmpty()
        }
        if (candidates.isEmpty()) return null
        val wanted = SubtitleMatch.pick(
            video = video.title,
            subtitles = candidates.map { it.fileName },
            language = Locale.getDefault().language
        ) ?: return null
        val match = candidates.firstOrNull { it.fileName == wanted } ?: return null
        return downloadCaption(if (match.isFromManifest) resolveLiveCaption(match) else match)
    }

    /**
     * The caption's file id as the open session knows it, when the one on hand came off disk.
     *
     * Same bargain as [resolveLive] makes for a video: TDLib hands out file ids from whichever
     * database is current, so a number carried over from last launch has to be re-asked before it can
     * be downloaded.
     */
    private suspend fun resolveLiveCaption(subtitle: CloudSubtitleItem): CloudSubtitleItem {
        val message = withTimeoutOrNull(ROUND_TRIP_TIMEOUT_MS) {
            runCatching { bridge.call(TdApi.GetMessage(subtitle.chatId, subtitle.messageId)) }.getOrNull()
        } ?: return subtitle
        return toSubtitle(subtitle.chatId, message) ?: subtitle
    }

    private suspend fun downloadCaption(subtitle: CloudSubtitleItem): File? {
        val extension = subtitle.fileName.substringAfterLast('.', "srt").lowercase()
        val target = File(captionDirectory, "${subtitle.stableId}.$extension")
        if (target.length() > 0L) return target
        val source = awaitCaption(subtitle.fileId) ?: return null
        return withContext(Dispatchers.IO) {
            runCatching {
                target.parentFile?.mkdirs()
                File(source).copyTo(target, overwrite = true)
            }.getOrNull()?.takeIf { it.length() > 0L }
        }
    }

    /**
     * Ask Telegram for the whole of a small file and say where it landed.
     *
     * `offline = true` with no range, which is the opposite of how a film is fetched: a caption has to
     * arrive entire or it parses as rubbish from the first cut, and there is nothing to stream while
     * waiting for it.
     */
    private suspend fun awaitCaption(fileId: Int): String? {
        val record = tryCall(TdApi.GetFile(fileId)) ?: return null
        if (record.local?.isDownloadingCompleted != true) {
            runCatching { bridge.call(TdApi.DownloadFile(fileId, PRIORITY, 0L, 0L, true)) }
        }
        val giveUpAt = SystemClock.elapsedRealtime() + CAPTION_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < giveUpAt) {
            val now = tryCall(TdApi.GetFile(fileId)) ?: return null
            val path = now.local?.path?.takeIf { it.isNotBlank() }
            if (now.local?.isDownloadingCompleted == true && path != null) return path
            delay(POLL_INTERVAL_MS)
        }
        Log.w(TAG, "caption file=$fileId did not land in ${CAPTION_TIMEOUT_MS}ms")
        return null
    }

    /**
     * The on-disk file to hand the player, once enough of it has actually landed to open.
     *
     * Returning as soon as TDLib names a path is not good enough: the file exists the moment the
     * download starts, but a player pointed at it with zero bytes reads it as broken. So this waits
     * for the first bytes of the window and gives up after a while rather than hanging the tab.
     */
    suspend fun localPathFor(video: CloudVideoItem): String? =
        localPathFor(video, prepareIndex = true, televisionOwned = false)

    private suspend fun localPathFor(
        video: CloudVideoItem,
        prepareIndex: Boolean,
        televisionOwned: Boolean,
    ): String? {
        if (DemoCatalog.isDemo(video)) return DemoCatalog.streamUrlFor(video)
        if (!ensureAuthorizedReady()) {
            Log.w(TAG, "open file=${video.fileId} aborted: TDLib stage=${_authState.value.stage}")
            return null
        }
        // Claimed before anything is waited for. The sweep hands back the copies no watch of this
        // session owns, and an open still waiting for its head is indistinguishable from one: the wait
        // is up to twenty seconds and the sweep walks the whole shelf inside that, deleting as it goes.
        var activeVideo = video
        synchronized(televisionLock) {
            if (televisionOpen && !televisionOwned) return null
            inUse[activeVideo.fileId] = OPENING
        }
        var handedOver = false
        try {
            suspend fun refreshActiveVideo(): Boolean {
                val refreshed = resolveLive(activeVideo, force = true)
                if (refreshed.fileId == activeVideo.fileId) return false
                synchronized(televisionLock) {
                    inUse.remove(activeVideo.fileId)
                    inUse[refreshed.fileId] = OPENING
                }
                activeVideo = refreshed
                return true
            }

            var record = tryCall(TdApi.GetFile(activeVideo.fileId))
            if (record == null && refreshActiveVideo()) {
                record = tryCall(TdApi.GetFile(activeVideo.fileId))
            }
            // Telegram's own size outlives its local record, so read it here and not after a possible drop.
            // A record that does not know the size is not a licence to hand over an empty file: the shelf
            // was told it by the message the film arrived in, and that answer does not go stale.
            val size = (record?.size ?: 0L).takeIf { it > 0L } ?: activeVideo.sizeBytes
            var file = record
            if (!headCouldBeRead(file, activeVideo.sizeBytes)) file = dropRecord(activeVideo)
            if (existingPath(file) == null) {
                if (!fetchHead(activeVideo) && refreshActiveVideo()) {
                    fetchHead(activeVideo)
                }
            }
            var path = awaitUsablePath(activeVideo.fileId, size)
            if (path == null) {
                val afterWait = tryCall(TdApi.GetFile(activeVideo.fileId))
                val shouldDrop = CloudWindowPlanner.shouldDropRecordAfterHeadTimeout(
                    isDownloadingActive = afterWait?.local?.isDownloadingActive == true,
                    isDownloadingCompleted = afterWait?.local?.isDownloadingCompleted == true,
                )
                if (!shouldDrop) {
                    Log.i(
                        TAG,
                        "head still arriving for file ${activeVideo.fileId} " +
                            "(prefix=${afterWait?.local?.downloadedPrefixSize}), extending wait"
                    )
                    path = awaitUsablePath(activeVideo.fileId, size)
                }
                if (path == null) {
                    // Nothing landed while the window was aimed at the head, which is how a record that
                    // believes a long-dead "complete" flag answers: it has nothing left to fetch. Forgetting it
                    // and aiming again is the one way back, and it is tried once rather than turned into a loop.
                    Log.w(TAG, "no head for file ${activeVideo.fileId}, asking Telegram to forget the record")
                    dropRecord(activeVideo)
                    refreshActiveVideo()
                    fetchHead(activeVideo)
                    path = awaitUsablePath(activeVideo.fileId, size)
                }
            }
            val usable = path ?: return null
            inUse[activeVideo.fileId] = usable
            handedOver = true
            Log.i(
                TAG,
                "open file=${activeVideo.fileId} handed over with ${allocatedBytes(usable)} of $size bytes on disk, " +
                    "record complete=${record?.local?.isDownloadingCompleted} active=${record?.local?.isDownloadingActive}"
            )
            // The player measures the file once, when it opens, and a half fetched file is only as long
            // as the furthest byte Telegram has written. Without this, every later part of the film sits
            // "past the end" as far as the player is concerned and a seek into it never comes back. The
            // holes stay sparse, so the disk only ever holds what has actually arrived.
            if (size > 0L) {
                runCatching { RandomAccessFile(usable, "rw").use { it.setLength(size) } }
                    .onFailure { Log.w(TAG, "could not stretch $usable to $size", it) }
            }
            if (prepareIndex) prepareIndexForOpen(activeVideo, usable)
            return usable
        } finally {
            if (!handedOver) {
                inUse.remove(activeVideo.fileId)
                // A failed open is still a watch that put the file down. The head wait above may well have
                // raised this film's keep to picture priority on its way to timing out, and nothing else
                // would ever hand that place back.
                demoteToKeepPriority(activeVideo)
            }
        }
    }

    private suspend fun fetchHead(video: CloudVideoItem): Boolean {
        // A ranged request is the one thing that can interrupt a download of the whole file, and a head
        // request for 64 MB spent beside a film that is already arriving from byte zero is a worse trade
        // than waiting for the fetch that is running.
        if (fetchingWhole(video.fileId)) {
            // The film a viewer is waiting on is now arriving by the keep's queue, so it is asked up to
            // the level the picture is worth — see [raiseToWatchPriority].
            raiseToWatchPriority(video)
            return true
        }
        return tryCall(
            TdApi.DownloadFile(video.fileId, PRIORITY, 0L, CloudWindowPlanner.DEFAULT_WINDOW_BYTES, false)
        ) != null
    }

    /**
     * Whether the head of a named file is actually on the device.
     *
     * A record that names no path has simply not started, which is not a lie. One that names a path
     * with nothing allocated behind it is: Telegram keeps calling a file complete after something else
     * has taken its bytes — the storage clear, the system purging the folder, a shell stretched by an
     * earlier open. Measured here, a 1 GB film's record claimed 674 MB had landed while the path it
     * named had never been written at all, and a player pointed at that path shows black and waits.
     *
     * A third case sits between the two and needs its own test: a file whose allocation is real but sits
     * at the far end, left there by a watch whose last fetch was the cue table. Blocks are counted
     * wherever they are in the file, so allocation on its own calls that head readable when it is a hole.
     */
    private suspend fun headCouldBeRead(record: TdApi.File?, shelfSizeBytes: Long): Boolean {
        val path = existingPath(record) ?: return true
        val known = (record?.size ?: 0L).takeIf { it > 0L } ?: shelfSizeBytes
        val needed = if (known > 0L) minOf(HEAD_READ_BYTES, known) else HEAD_READ_BYTES
        return allocatedBytes(path) >= needed && !headIsHole(path)
    }

    /**
     * Take a lying record away from Telegram and let it start the film again.
     *
     * Through `DeleteFile`, never by touching the path: this is the one case where the bytes are gone
     * but the record is still being believed, and only Telegram can stop believing it.
     */
    private suspend fun dropRecord(video: CloudVideoItem): TdApi.File? {
        // A copy the viewer asked to keep is not healed by taking it away, however much its record
        // looks like the lying kind. And the case this guard exists for is the one where the record is
        // telling the truth: a whole file that has been stretched by an open reports its full length and
        // an allocation that only looks like a hole to a rule written for sparse windows.
        if (promised(video.stableId)) {
            Log.i(TAG, "kept copy file=${video.fileId} has a stale-looking record and is left alone")
            return tryCall(TdApi.GetFile(video.fileId))
        }
        Log.w(TAG, "dropping stale record for file ${video.fileId}")
        tryCall(TdApi.CancelDownloadFile(video.fileId, false))
        tryCall(TdApi.DeleteFile(video.fileId))
        deliveredRuns.remove(video.fileId)
        knownSpans.remove(video.fileId)
        _progress.value = _progress.value - video.fileId
        return tryCall(TdApi.GetFile(video.fileId))
    }

    private suspend fun readContainerHead(path: String): ByteArray = withContext(Dispatchers.IO) {
        RandomAccessFile(path, "r").use { file ->
            ByteArray(file.length().coerceAtMost(HEAD_READ_BYTES).toInt()).also { file.readFully(it) }
        }
    }

    private suspend fun prepareMp4MetadataForOpen(
        video: CloudVideoItem,
        path: String,
        head: ByteArray,
    ): Boolean {
        var lookup = Mp4Metadata.scan(head, video.sizeBytes)
        var probes = 0
        while (lookup is Mp4Metadata.Lookup.NeedHeader && probes < MAX_MP4_BOX_PROBES) {
            probes++
            val offset = lookup.offset
            val length = minOf(MP4_BOX_HEADER_BYTES.toLong(), video.sizeBytes - offset)
            if (!awaitExactWindow(video, offset, length, "MP4 box header", includeDeliveredRun = true)) {
                return false
            }
            val header = withContext(Dispatchers.IO) {
                RandomAccessFile(path, "r").use { file ->
                    file.seek(offset)
                    ByteArray(length.toInt()).also { file.readFully(it) }
                }
            }
            lookup = Mp4Metadata.afterHeader(header, offset, video.sizeBytes)
        }
        val movie = lookup as? Mp4Metadata.Lookup.Found ?: return false
        if (!awaitExactWindow(
                video,
                movie.offset,
                movie.size,
                "MP4 metadata",
                includeDeliveredRun = true
            )
        ) {
            return false
        }
        Log.i(TAG, "MP4 metadata landed for ${video.fileId}: ${movie.offset}+${movie.size}")
        return true
    }

    private suspend fun prepareIndexForOpen(video: CloudVideoItem, path: String) {
        val head = readContainerHead(path)
        if (Mp4Metadata.scan(head, video.sizeBytes) !is Mp4Metadata.Lookup.NotMp4) {
            cueTables[video.fileId] = EMPTY_CUE_TABLE
            val prepared = withTimeoutOrNull(CUES_WINDOW_TIMEOUT_MS) {
                prepareMp4MetadataForOpen(video, path, head)
            } ?: false
            Log.i(TAG, "MP4 metadata for open file=${video.fileId} prepared=$prepared")
            aimWindowAt(video, 0L)
            return
        }
        if (cueTables.containsKey(video.fileId)) return
        val startedAt = SystemClock.elapsedRealtime()
        var tries = 0
        // One try is not a hunt. Both ends of the file have to be on disk before an index can be
        // read — the header names the cue table, the tail holds it — and either answers "not yet" a
        // moment before it answers "here". Handing the player a file whose index is still a hole is
        // what makes a film sit dark forever with no error: it cannot build a seek table, so it never
        // reports a duration, and the ticks that would drag the download window along never start.
        val table = withTimeoutOrNull(OPEN_INDEX_BUDGET_MS) {
            var found: MkvSeekIndex.CueTable? = null
            while (found == null && !cueTables.containsKey(video.fileId)) {
                tries++
                found = runCatching { cueTableFor(video, requireOpeningLanded = false) }
                    .onFailure { Log.w(TAG, "open-time index failed for ${video.fileId}", it) }
                    .getOrNull()
                if (found == null) delay(POLL_INTERVAL_MS)
            }
            found
        }
        if (table == null && !cueTables.containsKey(video.fileId)) {
            sequentialOnlyFiles.add(video.fileId)
        }
        Log.i(
            TAG,
            "index for open file=${video.fileId} found=${table != null} size=${video.sizeBytes} " +
                "tries=$tries took=${SystemClock.elapsedRealtime() - startedAt}ms"
        )
        // Whatever the hunt did to the window, playback starts at the beginning.
        aimWindowAt(video, 0L)
    }

    private suspend fun awaitUsablePath(fileId: Int, fileSizeBytes: Long): String? {
        // Deadlines are measured on the clock, not by adding up the delays: a poll is a TDLib round
        // trip and one can take seconds while Telegram is busy.
        val giveUpAt = SystemClock.elapsedRealtime() + FIRST_WINDOW_TIMEOUT_MS
        // The header is what the index hunt reads first, and a file that has only its first kilobyte
        // reads as a broken container. An unknown size still has to leave something to read: zeroes
        // identify no container, and a path handed over empty parks the player at 0 KB/s for good.
        val needBytes = if (fileSizeBytes > 0L) minOf(HEAD_READ_BYTES, fileSizeBytes) else HEAD_READ_BYTES
        while (true) {
            val path = tryCall(TdApi.GetFile(fileId))?.local?.path?.takeIf { it.isNotBlank() }
            // What the record *reports* about its bytes is not the question: a window re-aimed by a seek
            // counts some of them twice, and a record that outlived its file reports the whole film as
            // present. Allocation under the path is what a player can actually read — and even that is
            // not enough on its own, because it counts blocks wherever they sit in the file. A hunt that
            // landed the cue table leaves a file with plenty allocated and a hole where the header
            // should be, and a player handed that reads zeroes, reports no container and no duration,
            // and then nothing ever asks it to try again: measured on device as a black frame parked at
            // 0 KB/s with the download window never moving.
            if (path != null && allocatedBytes(path) >= needBytes && !headIsHole(path)) return path
            if (SystemClock.elapsedRealtime() >= giveUpAt) return null
            delay(POLL_INTERVAL_MS)
        }
    }

    /**
     * A television's own cloud window. The local catalog path never comes through here, so a complete
     * offline film remains playable while this one cloud session is busy.
     */
    suspend fun openTvReadSession(video: CloudVideoItem): TvOpenResult = televisionLifecycle.withLock {
        if (video.sizeBytes <= 0L) return@withLock TvOpenResult.Unavailable
        synchronized(televisionLock) {
            if (televisionOpen || inUse.isNotEmpty()) return@withLock TvOpenResult.Busy
        }

        val fresh = runCatching {
            // The TV service can be the process's first component. Wait for full AUTHORIZED state
            // rather than parametersAccepted so GetMessage never races login completion.
            if (ensureAuthorizedReady()) resolveLiveForTelevision(video) else null
        }.orCancelled().getOrNull() ?: return@withLock TvOpenResult.Unavailable

        synchronized(televisionLock) {
            if (televisionOpen || inUse.isNotEmpty()) return@withLock TvOpenResult.Busy
            televisionOpen = true
        }
        val path = runCatching {
            localPathFor(fresh, prepareIndex = false, televisionOwned = true)
        }.orCancelled().getOrNull()
        if (path == null) {
            releaseTelevision(fresh)
            return@withLock TvOpenResult.Unavailable
        }

        val file = runCatching { RandomAccessFile(path, "r") }.getOrNull()
        if (file == null) {
            releaseTelevision(fresh)
            return@withLock TvOpenResult.Unavailable
        }
        Log.i(TAG, "TV open title=${fresh.title} file=${fresh.fileId} size=${fresh.sizeBytes}")
        TvOpenResult.Opened(TvReadSession(fresh, file))
    }

    private suspend fun releaseTelevision(video: CloudVideoItem) {
        if (fetchingWhole(video.fileId)) {
            demoteToKeepPriority(video)
        } else {
            tryCall(TdApi.CancelDownloadFile(video.fileId, false))
            demoteToKeepPriority(video)
        }
        _progress.value = _progress.value - video.fileId
        synchronized(televisionLock) {
            inUse.remove(video.fileId)
            televisionOpen = false
        }
        Log.i(TAG, "TV closed file=${video.fileId}")
    }

    /** One persistent cloud download window, shared by every short-lived HTTP range connection. */
    inner class TvReadSession internal constructor(
        private val video: CloudVideoItem,
        private val file: RandomAccessFile,
    ) {
        val stableId: Long = video.stableId

        private val job = SupervisorJob()
        private val readMutex = Mutex()
        private val closed = AtomicBoolean(false)

        fun openHandle(): TvReadHandle = TvReadHandle(this, job)

        internal suspend fun read(offset: Long, buffer: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (offset >= video.sizeBytes) return -1
            val wanted = minOf(len.toLong(), video.sizeBytes - offset).toInt()

            return readMutex.withLock {
                val giveUpAt = SystemClock.elapsedRealtime() + TV_READ_TIMEOUT_MS
                var lastRequestAt = 0L
                while (SystemClock.elapsedRealtime() < giveUpAt) {
                    if (closed.get()) throw IOException("Telegram stream is closed")
                    val facts = runCatching { pollFacts(video.fileId) }.orCancelled().getOrNull()
                    if (facts != null) {
                        publishProgress(video.fileId, facts)
                        val run = deliveredRuns[video.fileId] ?: DeliveredRun.NONE
                        val readable = StreamWindow.readableBytes(
                            position = offset,
                            size = video.sizeBytes,
                            windowStart = facts.downloadOffset,
                            windowLength = facts.downloadedPrefixSize,
                            completed = facts.isDownloadingCompleted,
                            alreadyDelivered = run,
                            includeInFlight = false,
                        )
                        if (readable > 0L) {
                            val count = minOf(wanted.toLong(), readable).toInt()
                            file.seek(offset)
                            val read = file.read(buffer, off, count)
                            if (read > 0) return@withLock read
                            throw IOException("Telegram's local file ended inside a delivered range")
                        }

                        if (fetchingWhole(video.fileId)) {
                            raiseToWatchPriority(video)
                        } else {
                            val command = CloudWindowPlanner.plan(offset, facts, run)
                            val now = SystemClock.elapsedRealtime()
                            if (command is WindowCommand.Fetch && now - lastRequestAt >= TV_REQUEST_RETRY_MS) {
                                // TDLib does not move a live range merely because a new range was asked
                                // for. A backward seek therefore cancels first; a whole-file keep never
                                // reaches this branch and is left strictly alone.
                                if (facts.isDownloadingActive) {
                                    tryCall(TdApi.CancelDownloadFile(video.fileId, false))
                                }
                                Log.i(
                                    TAG,
                                    "TV range file=${video.fileId} wanted=$offset " +
                                        "fetch=${command.offset}+${command.limit}"
                                )
                                tryCall(
                                    TdApi.DownloadFile(
                                        video.fileId,
                                        PRIORITY,
                                        command.offset,
                                        command.limit,
                                        false,
                                    )
                                )
                                lastRequestAt = SystemClock.elapsedRealtime()
                            }
                        }
                    }
                    delay(POLL_INTERVAL_MS)
                }
                throw IOException("Timed out waiting for Telegram bytes at $offset")
            }
        }

        suspend fun close() {
            if (!closed.compareAndSet(false, true)) return
            job.cancel()
            readMutex.withLock { runCatching { file.close() } }
            televisionLifecycle.withLock { releaseTelevision(video) }
        }
    }

    /** A closable HTTP connection's view of a session; closing it never closes the other connections. */
    class TvReadHandle internal constructor(
        private val session: TvReadSession,
        parent: Job,
    ) {
        private val job = SupervisorJob(parent)

        fun readAt(offset: Long, buffer: ByteArray, off: Int, len: Int): Int {
            try {
                return runBlocking {
                    withContext(job + Dispatchers.IO) { session.read(offset, buffer, off, len) }
                }
            } catch (cancelled: CancellationException) {
                throw IOException("Telegram stream connection closed", cancelled)
            }
        }

        fun close() {
            job.cancel()
        }
    }

    /**
     * Called by the player as it reads, to keep Telegram's download window ahead of the play head.
     */
    suspend fun advanceWindow(video: CloudVideoItem, readPositionBytes: Long) {
        if (DemoCatalog.isDemo(video) || seekDepth.get() > 0) return
        aimWindowAt(video, readPositionBytes)
    }

    /**
     * How many bytes the player could read right now at and ahead of [readPositionBytes] with nothing
     * still arriving, or null when Telegram did not answer inside a round trip.
     *
     * The stall watchdog asks this on its own because the play head has stopped, and that is exactly
     * the moment the window's usual reporting route goes quiet. Only bytes actually on disk count:
     * a ranged fetch in flight reports a prefix that will cover them shortly, and a player re-opened
     * at the far end of what has landed reads zeroes and calls them the end of the film. Measured on
     * the phone as a restart taken "with 48557525 bytes ahead" three milliseconds after a poll that
     * said the window carrying those bytes was still downloading.
     */
    suspend fun settledAhead(video: CloudVideoItem, readPositionBytes: Long): Long? {
        // A public stream is whole by definition: the watchdog must never read it as a stalled fetch.
        if (DemoCatalog.isDemo(video)) return video.sizeBytes
        val facts = pollFacts(video.fileId) ?: return null
        publishProgress(video.fileId, facts)
        return StreamWindow.readableBytes(
            position = readPositionBytes,
            size = facts.fileSizeBytes,
            windowStart = facts.downloadOffset,
            windowLength = facts.downloadedPrefixSize,
            completed = facts.isDownloadingCompleted,
            alreadyDelivered = deliveredRuns[video.fileId] ?: DeliveredRun.NONE,
            includeInFlight = false
        )
    }

    /**
     * Push a paused film's window forward, up to the cap, and report the cushion it now has.
     *
     * The play head is what normally drags this window along, and a pause is precisely the moment it
     * stops reporting — which leaves a viewer who stopped to wait for a slow link waiting for a window
     * that already filled. This is asked on the watchdog's tick instead. It is deliberately not the
     * stall pump: that one presses play again when its bytes land, and a film the viewer stopped does
     * not want starting behind their back.
     */
    suspend fun pumpPausedWindow(video: CloudVideoItem, readPositionBytes: Long): PausedPump {
        // A seek owns the window it is waiting for, for the same reason the play head's ticks stand
        // down for one.
        if (seekDepth.get() > 0) return PausedPump(PausedWindow.Transferring, 0L)
        // A kept film is arriving from byte zero for the whole of itself, which is more cushion than a
        // pause could ask for. Re-aiming it would trade a finished download away for the next window.
        if (fetchingWhole(video.fileId)) return PausedPump(PausedWindow.Sufficient, 0L)
        val facts = pollFacts(video.fileId) ?: return PausedPump(PausedWindow.Transferring, 0L)
        publishProgress(video.fileId, facts)
        val run = deliveredRuns[video.fileId] ?: DeliveredRun.NONE
        val command = CloudWindowPlanner.pausedPlan(readPositionBytes, facts, run)
        val readableAhead = StreamWindow.readableBytes(
            position = readPositionBytes,
            size = facts.fileSizeBytes,
            windowStart = facts.downloadOffset,
            windowLength = facts.downloadedPrefixSize,
            completed = facts.isDownloadingCompleted,
            alreadyDelivered = run
        )
        Log.i(
            TAG,
            "paused read=$readPositionBytes window=${facts.downloadOffset}+${facts.downloadedPrefixSize} " +
                "size=${facts.fileSizeBytes} active=${facts.isDownloadingActive} run=$run " +
                "ahead=$readableAhead -> $command"
        )
        if (command is PausedWindow.Fetch) {
            cappedCall(TdApi.DownloadFile(video.fileId, PRIORITY, command.offset, command.limit, false))
        }
        return PausedPump(command, readableAhead)
    }

    private suspend fun aimWindowAt(video: CloudVideoItem, readPositionBytes: Long) {
        // While a whole-file fetch owns this id, the play head does not get to move the window. The
        // planner's job is to keep bytes arriving ahead of playback, and a fetch starting at byte zero
        // is already doing that for all of them; re-aiming it would be a seek trading a finished
        // download away for the next few megabytes. The pump publishes the progress this would have.
        if (fetchingWhole(video.fileId)) {
            raiseToWatchPriority(video)
            return
        }
        val facts = pollFacts(video.fileId) ?: return
        // Whoever moves the window has just asked Telegram about the file, so this is the poll that
        // can answer the loading line. A readout fed only by the waits goes still the moment nothing
        // is waiting, which reads as a dead link even when the window is being re-aimed fine.
        publishProgress(video.fileId, facts)
        val run = deliveredRuns[video.fileId] ?: DeliveredRun.NONE
        val command = CloudWindowPlanner.plan(
            readPositionBytes = readPositionBytes,
            facts = facts,
            alreadyDelivered = run
        )
        // The run is on this line because a wrong "nothing to do" here is a frozen picture, and the
        // only way to tell a correct one from a stale memory is to see both spans together. The three
        // record flags are here for the same reason: every way this answer can be "None" is a belief
        // about the file, and a park in front of a black player is not diagnosable without knowing
        // which belief fired.
        Log.i(
            TAG,
            "advance read=$readPositionBytes window=${facts.downloadOffset}+${facts.downloadedPrefixSize} " +
                "size=${facts.fileSizeBytes} active=${facts.isDownloadingActive} " +
                "done=${facts.isDownloadingCompleted} run=$run -> $command"
        )
        when (command) {
            is WindowCommand.None -> Unit
            is WindowCommand.Fetch -> cappedCall(
                TdApi.DownloadFile(video.fileId, PRIORITY, command.offset, command.limit, false)
            )
        }
    }

    /**
     * One TDLib round trip, given [ROUND_TRIP_TIMEOUT_MS] to answer, or null when it did not.
     *
     * Requests queue behind the transfer already running, and while a 64 megabyte window is in flight
     * a reply can wait considerably longer than the wait that asked for it is allowed to spend:
     * measured, a cue-table budget of 45 seconds that took 117, because the deadline only got looked
     * at after each round trip came back. Giving up on the answer does not undo the request, so
     * nothing is lost by skipping a late one — every caller reads the state again on its next poll.
     */
    private suspend fun <T : TdApi.Object> cappedCall(function: TdApi.Function<T>): T? =
        withTimeoutOrNull(ROUND_TRIP_TIMEOUT_MS) { bridge.call(function) }

    /**
     * [cappedCall] that also treats a refusal as no answer.
     *
     * The storage survey asks about every watched file in turn, and one stale file id — TDLib hands
     * those out again after it rebuilds its database — is a reason to skip that file, not a reason to
     * abandon the sweep or to leave the shelf's byte count at nothing.
     */
    private suspend fun <T : TdApi.Object> tryCall(function: TdApi.Function<T>): T? =
        runCatching { cappedCall(function) }.orCancelled().getOrNull()

    private suspend fun pollFacts(fileId: Int): WindowFacts? =
        cappedCall(TdApi.GetFile(fileId))?.toWindowFacts()?.also { rememberDelivered(fileId, it) }

    /**
     * Adds one reply's landed span to the remembered run for this file.
     *
     * Called from every poll so the memory is the same no matter which watcher happened to ask, and
     * so a span that arrives during a stall check also counts. An in-flight window reports an empty
     * prefix, which extends nothing — that is exactly the reply that would otherwise erase the record
     * of the window it replaced.
     */
    private fun rememberDelivered(fileId: Int, facts: WindowFacts) {
        val spanEnd = facts.downloadOffset + facts.downloadedPrefixSize
        val run = (deliveredRuns[fileId] ?: DeliveredRun.NONE)
            .extendedBy(facts.downloadOffset, spanEnd)
        deliveredRuns[fileId] = run
        knownSpans.compute(fileId) { _, existing ->
            (existing ?: ReadableSpans.EMPTY).plus(facts.downloadOffset, spanEnd)
        }
    }

    /**
     * Counts the seek work in flight.
     *
     * A file gets one download window, and the play head keeps ticking while a seek waits for its
     * bytes. Each of those ticks aims the window back at where playback is, which interrupts the
     * fetch the seek is waiting on and can starve it long enough to give up on bytes that were on
     * their way. Observed on device: the seek's fetch and the tick's fetch alternating a second
     * apart. So the ticks stand down for the duration of a seek.
     */
    private val seekDepth = AtomicInteger()

    private suspend fun <T> seeking(block: suspend () -> T): T {
        seekDepth.incrementAndGet()
        try {
            return block()
        } finally {
            seekDepth.decrementAndGet()
        }
    }

    /**
     * Where in the file the bytes for a moment of the film are.
     *
     * Uses the file's own cue table when one has been read, because a constant-bitrate guess drifts
     * by more than a download window on a long encode. Nothing is fetched here: the position ticks
     * that call it arrive many times a second, and a round trip inside one would starve playback.
     */
    fun cachedByteOffset(video: CloudVideoItem, positionMs: Long, durationMs: Long): Long =
        byteOffset(positionMs, durationMs, video.sizeBytes, cueTables[video.fileId])

    /**
     * [cachedByteOffset] for a seek, which is the one moment where fetching the index is worth it.
     */
    suspend fun awaitByteOffsetForSeek(video: CloudVideoItem, positionMs: Long, durationMs: Long): Long =
        if (DemoCatalog.isDemo(video)) {
            byteOffset(positionMs, durationMs, video.sizeBytes, null)
        } else {
            seeking { byteOffset(positionMs, durationMs, video.sizeBytes, cueTableFor(video)) }
        }

    private fun byteOffset(positionMs: Long, durationMs: Long, sizeBytes: Long, table: MkvSeekIndex.CueTable?): Long {
        val fromTable = table?.byteFor(positionMs, sizeBytes)
        if (fromTable != null) return fromTable
        // Past the last cue the table stops answering, which is the part of a film most worth seeking
        // to. The end of the file stands in as one more point, answered here rather than folded into
        // the table because the length is often still unknown when the table is first read.
        if (table != null && !table.isEmpty && durationMs > 0L && positionMs < durationMs) {
            val last = table.timesMs.size - 1
            val lastTime = table.timesMs[last]
            val lastByte = table.clusterBytes[last]
            if (positionMs >= lastTime && sizeBytes > lastByte) {
                return lastByte + (positionMs - lastTime) * (sizeBytes - lastByte) / (durationMs - lastTime)
            }
        }
        return CloudWindowPlanner.readPositionBytes(positionMs, durationMs, sizeBytes)
    }

    /**
     * The film's seek index, read off disk and remembered, or null when this file has no usable one.
     *
     * Two small reads: the header names the byte where the cue table starts, and the table itself is
     * a fraction of a megabyte at the tail of the file. Pointing the window there interrupts
     * whatever else is arriving, so this runs at most once per file and a failure is remembered too
     * — an MP4 has no cue table and would otherwise pay for the hunt on every single seek.
     */
    private suspend fun cueTableFor(
        video: CloudVideoItem,
        requireOpeningLanded: Boolean = true,
    ): MkvSeekIndex.CueTable? {
        cueTables[video.fileId]?.let { return it.ifUsable() }
        if (sequentialOnlyFiles.contains(video.fileId)) return null
        if (video.sizeBytes <= 0L) return null
        if (requireOpeningLanded && !isOpeningLanded(video)) return null
        val path = localPath(video.fileId) ?: return null
        val table = runCatching { readCueTable(video, path) }
            .onFailure { Log.w(TAG, "cue index failed for ${video.fileId}", it) }
            .getOrNull()
        if (table != null) {
            cueTables[video.fileId] = table
            return table
        }
        // An MP4 has no cue table, and looking for one is a file read every seek, so that verdict is
        // worth keeping. A header that has not landed yet is the one failure worth another try, and
        // "has not landed" has to be tested rather than inferred from the magic being absent: a hole
        // where the head should be reads as zeroes, which is no more EBML than an MP4 header is.
        // Remembering that one answer cost a film its index for the rest of the session — measured, the
        // open-time hunt gave up after a single 158 ms try of a fifteen second budget, and every seek
        // after it fell back to the constant-bitrate guess.
        if (!hasMkvMagic(path) && !headIsHole(path)) cueTables[video.fileId] = EMPTY_CUE_TABLE
        return null
    }

    /**
     * Whether the bytes at the very start of the file have arrived, which is when the index hunt is
     * safe to make.
     *
     * The cue table sits near the end of the film and Telegram gives a file one download window, so
     * hunting for it drags that window away from wherever it was. While the player is still reading
     * the head to open the container that is the wrong trade: the opening never finishes, the video
     * track stays dark, and only the audio already buffered plays on. Observed on device for the
     * resume seek of a file that had barely started downloading. The proportional byte guess answers
     * a seek that happens this early, so the hunt waits for a moment when nothing is under it.
     */
    private suspend fun isOpeningLanded(video: CloudVideoItem): Boolean {
        val facts = bridge.call(TdApi.GetFile(video.fileId)).toWindowFacts()
        return StreamWindow.readableBytes(
            position = 0L,
            size = facts.fileSizeBytes,
            windowStart = facts.downloadOffset,
            windowLength = facts.downloadedPrefixSize,
            completed = facts.isDownloadingCompleted
        ) >= minOf(CloudWindowPlanner.LOW_WATER_BYTES, facts.fileSizeBytes)
    }

    private suspend fun localPath(fileId: Int): String? = existingPath(bridge.call(TdApi.GetFile(fileId)))

    /**
     * Read the container header and the cue table off disk.
     *
     * Both the reads and the parse go on the IO dispatcher. This runs inside the seek gesture, whose
     * scope is the main thread, and the phone's own dropbox recorded what that costs: five ANRs with
     * the main thread still inside the parser.
     */
    private suspend fun readCueTable(video: CloudVideoItem, path: String): MkvSeekIndex.CueTable? {
        var layout = withContext(Dispatchers.IO) {
            RandomAccessFile(path, "r").use { file ->
                val head = ByteArray(file.length().coerceAtMost(HEAD_READ_BYTES).toInt())
                file.readFully(head)
                MkvSeekIndex.readLayout(head)
            }
        }
        // Both refusals look the same from outside — "this file has no index" — and are nothing like
        // each other: one is a header that has not landed, the other is a size that disagrees with
        // the file on disk. Without the reason the second reads as the first.
        if (layout == null) {
            Log.i(TAG, "no readable header in file ${video.fileId} yet")
            return null
        }
        if (!layout.hasDirectCues && layout.hasSecondarySeekHead) {
            val secOffset = layout.secondarySeekHeadOffset
            if (secOffset !in 0L until video.sizeBytes) {
                Log.i(TAG, "secondary seekHead $secOffset is not inside ${video.sizeBytes} for file ${video.fileId}")
                return null
            }
            val shLength = minOf(SECONDARY_SEEK_HEAD_READ_BYTES, video.sizeBytes - secOffset).toInt()
            if (!awaitExactWindow(video, secOffset, shLength.toLong(), "secondary seek head")) return null
            val shBuf = withContext(Dispatchers.IO) {
                RandomAccessFile(path, "r").use { file ->
                    file.seek(secOffset)
                    ByteArray(shLength).also { file.readFully(it) }
                }
            }
            layout = MkvSeekIndex.readCuesOffsetFromSeekHead(shBuf, layout) ?: run {
                Log.i(TAG, "no cues entry in secondary seekHead at $secOffset for file ${video.fileId}")
                return null
            }
        }
        if (layout.cuesOffset !in 0L until video.sizeBytes) {
            Log.i(TAG, "cue offset ${layout.cuesOffset} is not inside ${video.sizeBytes} for file ${video.fileId}")
            return null
        }
        val length = minOf(CUES_READ_BYTES, video.sizeBytes - layout.cuesOffset).toInt()
        if (!awaitExactWindow(video, layout.cuesOffset, length.toLong(), "cue table")) return null
        // The file was stretched to its full length when playback opened, so this read is in bounds
        // even though everything ahead of the cue table is still a hole.
        val buffer = withContext(Dispatchers.IO) {
            RandomAccessFile(path, "r").use { file ->
                file.seek(layout.cuesOffset)
                ByteArray(length).also { file.readFully(it) }
            }
        }
        val table = withContext(Dispatchers.IO) { MkvSeekIndex.readCueTable(buffer, layout) } ?: return null
        Log.i(TAG, "cue table for ${video.fileId}: ${table.timesMs.size} points, ${layout.cuesOffset}")
        return table
    }

    /** Ask Telegram for one exact container span and wait until all of it is on disk. */
    private suspend fun awaitExactWindow(
        video: CloudVideoItem,
        offset: Long,
        limit: Long,
        label: String,
        includeDeliveredRun: Boolean = false,
    ): Boolean {
        if (offset < 0L || limit <= 0L || limit > video.sizeBytes - offset) return false
        val downloading = fetchingWhole(video.fileId)
        val ask = suspend {
            if (downloading) null
            else cappedCall(TdApi.DownloadFile(video.fileId, PRIORITY, offset, limit, false))
        }
        ask()
        val giveUpAt = SystemClock.elapsedRealtime() + CUES_WINDOW_TIMEOUT_MS
        val watch = RedirectWatch(offset)
        var redirectedAt = 0L
        while (true) {
            val facts = pollFacts(video.fileId)
            if (facts != null) {
                publishProgress(video.fileId, facts)
                val delivered = if (includeDeliveredRun) {
                    deliveredRuns[video.fileId] ?: DeliveredRun.NONE
                } else {
                    DeliveredRun.NONE
                }
                if (StreamWindow.readableBytes(
                        position = offset,
                        size = facts.fileSizeBytes,
                        windowStart = facts.downloadOffset,
                        windowLength = facts.downloadedPrefixSize,
                        completed = facts.isDownloadingCompleted,
                        alreadyDelivered = delivered
                    ) >= limit
                ) {
                    return true
                }
                if (!downloading && watch.shouldRedirect(facts, giveUpAt)) {
                    if (redirectedAt == 0L) redirectedAt = SystemClock.elapsedRealtime()
                    Log.i(TAG, "redirect file=${video.fileId} wanted=$offset ($label)")
                    cappedCall(TdApi.CancelDownloadFile(video.fileId, false))
                    ask()
                }
                if (!downloading && offset > 0L && redirectedAt > 0L &&
                    SystemClock.elapsedRealtime() - redirectedAt >= 2_500L &&
                    facts.isDownloadingActive &&
                    facts.downloadOffset == 0L &&
                    facts.downloadedPrefixSize >= 256L * 1024L
                ) {
                    Log.i(TAG, "sequential-only download detected for file=${video.fileId} (wanted=$offset, tdlib stayed at 0)")
                    sequentialOnlyFiles.add(video.fileId)
                    return false
                }
            }
            if (SystemClock.elapsedRealtime() >= giveUpAt) return false
            delay(POLL_INTERVAL_MS)
        }
    }

    private fun hasMkvMagic(path: String): Boolean = runCatching {
        RandomAccessFile(path, "r").use { file ->
            if (file.length() < 4L) return@use false
            val first = ByteArray(4).also { file.readFully(it) }
            first.contentEquals(MKV_MAGIC)
        }
    }.getOrDefault(false)

    /**
     * Whether the start of the file is a hole rather than a header this app did not recognise.
     *
     * A windowed fetch leaves the file its full length with nothing written behind the bytes that
     * landed, so the two cases look identical from the magic alone and only a read tells them apart.
     * Anything unreadable counts as a hole: the verdict it would support is the one that is remembered,
     * and a wrong "this file has no index" is permanent for the session while a wrong "try again" costs
     * one more read.
     */
    private suspend fun headIsHole(path: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            RandomAccessFile(path, "r").use { file ->
                val probe = ByteArray(MKV_MAGIC.size)
                file.read(probe) < probe.size || probe.all { it == 0.toByte() }
            }
        }.getOrDefault(true)
    }

    private fun MkvSeekIndex.CueTable?.ifUsable(): MkvSeekIndex.CueTable? =
        this?.takeIf { !it.isEmpty }

    /**
     * Point the window at the bytes a seek is about to ask for, then wait until they are on disk.
     *
     * A half fetched file has holes, and the player reads it as an ordinary file, so a seek past
     * what Telegram has delivered is not a stall but the end of the movie: nothing recovers it on
     * its own. Answering false means the fetch is still not there after every budget, which the
     * player reports as a wait rather than as a move back to where the seek started.
     */
    suspend fun awaitBytesForSeek(video: CloudVideoItem, positionBytes: Long): Boolean =
        seeking { awaitSeekWindow(video, positionBytes) }

    /**
     * Returns how many non-sparse bytes are readable starting at [offset] on [video], polling TDLib
     * and re-aiming the window if the reader stepped into an un-downloaded gap.
     */
    suspend fun awaitReadableBytes(
        video: CloudVideoItem,
        offset: Long,
        timeoutMs: Long = 12_000L
    ): Long {
        if (DemoCatalog.isDemo(video)) return (video.sizeBytes - offset).coerceAtLeast(0L)
        if (offset < 0L) return 0L
        if (_progress.value[video.fileId]?.isComplete == true) {
            return (video.sizeBytes - offset).coerceAtLeast(0L)
        }
        (knownSpans[video.fileId]?.readableFrom(offset) ?: 0L).takeIf { it > 0L }?.let { return it }

        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var lastReaimAt = 0L
        while (true) {
            val facts = pollFacts(video.fileId)
            if (facts != null) {
                publishProgress(video.fileId, facts)
                if (facts.isDownloadingCompleted) {
                    return (facts.fileSizeBytes - offset).coerceAtLeast(0L)
                }
                if (facts.fileSizeBytes > 0L && offset >= facts.fileSizeBytes) {
                    return 0L
                }
                val readable = knownSpans[video.fileId]?.readableFrom(offset) ?: 0L
                if (readable > 0L) return readable

                val now = SystemClock.elapsedRealtime()
                val activeWindowLength = if (facts.isDownloadingActive) {
                    maxOf(facts.downloadedPrefixSize, CloudWindowPlanner.DEFAULT_WINDOW_BYTES)
                } else {
                    facts.downloadedPrefixSize
                }
                if (seekDepth.get() == 0 && now - lastReaimAt >= 2_000L && StreamWindow.shouldReaim(
                        position = offset,
                        windowStart = facts.downloadOffset,
                        windowLength = activeWindowLength,
                        active = facts.isDownloadingActive,
                        completed = facts.isDownloadingCompleted,
                        alreadyDelivered = deliveredRuns[video.fileId] ?: DeliveredRun.NONE
                    )
                ) {
                    lastReaimAt = now
                    if (facts.isDownloadingActive && !isSequentialOnly(video) && !fetchingWhole(video.fileId)) {
                        redirectWindow(video, offset)
                    } else {
                        advanceWindow(video, offset)
                    }
                }
            }
            if (SystemClock.elapsedRealtime() >= deadline) return 0L
            delay(POLL_INTERVAL_MS)
        }
    }

    private suspend fun awaitSeekWindow(video: CloudVideoItem, positionBytes: Long): Boolean {
        // Film that has already landed is not a download to wait for. Asking for it again would break
        // off the window that is carrying the part which has not, which is what a resume onto a half
        // cached file costs: the seek spends its budget beside a window dragged back onto bytes that
        // are already on disk, and the picture never starts.
        val delivered = deliveredRuns[video.fileId] ?: DeliveredRun.NONE
        val roomAtOpen = (video.sizeBytes - positionBytes).coerceAtLeast(0L)
        if (delivered.covers(positionBytes) &&
            delivered.to - positionBytes >= minOf(CloudWindowPlanner.LOW_WATER_BYTES, roomAtOpen)
        ) {
            Log.i(TAG, "seek served from disk file=${video.fileId} at=$positionBytes")
            return true
        }
        // A committed seek is a decision, not a nudge. Whatever was arriving for the position the
        // play head left is wanted nowhere now, and TDLib will not move a running window by itself:
        // the planner reads a live download as already covering its business and answers "nothing to
        // do". So the cancel comes first and the aim is planned from what is actually on disk.
        redirectWindow(video, positionBytes)
        var deadline = SystemClock.elapsedRealtime() + SEEK_WINDOW_TIMEOUT_MS
        var watch = RedirectWatch(positionBytes)
        var attemptsLeft = SEEK_WINDOW_ATTEMPTS
        while (true) {
            val facts = pollFacts(video.fileId)
            if (facts != null) {
                publishProgress(video.fileId, facts)
                // One byte at the target is not enough to start decoding: the player reads forward
                // from there, and the bytes past what has landed are sparse zeroes, which come out
                // on screen as a mosaic rather than as a stall.
                val roomLeft = (facts.fileSizeBytes - positionBytes).coerceAtLeast(0L)
                val neededAhead = minOf(CloudWindowPlanner.LOW_WATER_BYTES, roomLeft)
                if (StreamWindow.readableBytes(
                        position = positionBytes,
                        size = facts.fileSizeBytes,
                        windowStart = facts.downloadOffset,
                        windowLength = facts.downloadedPrefixSize,
                        completed = facts.isDownloadingCompleted,
                        alreadyDelivered = deliveredRuns[video.fileId] ?: DeliveredRun.NONE
                    ) >= neededAhead
                ) {
                    return true
                }
                if (watch.shouldRedirect(facts, deadline)) {
                    redirectWindow(video, positionBytes)
                }
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                if (attemptsLeft <= 1) return false
                attemptsLeft--
                Log.i(TAG, "seek budget expired file=${video.fileId} attemptsLeft=$attemptsLeft")
                // The bytes are on their way either way, so an expired budget is not a refused seek:
                // the fetch is broken off, aimed again from what did land, and given another budget.
                deadline = SystemClock.elapsedRealtime() + SEEK_WINDOW_TIMEOUT_MS
                watch = RedirectWatch(positionBytes)
                redirectWindow(video, positionBytes)
            }
            delay(POLL_INTERVAL_MS)
        }
    }

    /**
     * Breaks off a fetch that is landing in the wrong place and points it at the wanted bytes again.
     *
     * TDLib will not move a running window by itself, and a plain download request for a new range
     * does not interrupt one either — [CloudWindowPlanner] reads a live download as covering the whole
     * window it asked for and answers "nothing to do". So the cancel has to come first, and only then
     * can the aim be re-planned from what is actually on disk.
     */
    private suspend fun redirectWindow(video: CloudVideoItem, positionBytes: Long) {
        // The cancel is the dangerous half of this pair while a download is running: it would take back
        // the whole-file fetch, and the aim that follows would put a 64 MB window where an offline film
        // was being built. A seek into a film that is arriving anyway waits for it to arrive.
        if (fetchingWhole(video.fileId)) {
            Log.i(TAG, "seek waits for the download file=${video.fileId} wanted=$positionBytes")
            // Waiting for it is fair only if that fetch is coming at the speed the wait deserves.
            raiseToWatchPriority(video)
            return
        }
        Log.i(TAG, "redirect file=${video.fileId} wanted=$positionBytes")
        cappedCall(TdApi.CancelDownloadFile(video.fileId, false))
        aimWindowAt(video, positionBytes)
    }

    /**
     * Samples one wait for [StreamWindow.needsRedirect], and gives each restart the same grace to
     * prove itself before another one is considered.
     */
    private class RedirectWatch(private val positionBytes: Long) {
        private var baselineBytes: Long? = null
        private var baselineAtMs = 0L

        fun shouldRedirect(facts: WindowFacts, giveUpAtMs: Long): Boolean {
            val now = SystemClock.elapsedRealtime()
            val bytes = facts.downloadedSizeBytes
            val baseline = baselineBytes
            if (baseline == null) {
                baselineBytes = bytes
                baselineAtMs = now
                return false
            }
            if (!StreamWindow.needsRedirect(
                    position = positionBytes,
                    windowStart = facts.downloadOffset,
                    windowLength = facts.downloadedPrefixSize,
                    landedBytes = bytes - baseline,
                    waitedMs = now - baselineAtMs,
                    budgetLeftMs = giveUpAtMs - now
                )
            ) {
                return false
            }
            baselineBytes = bytes
            baselineAtMs = now
            return true
        }
    }

    /**
     * Stop filling a copy the player has just walked away from, and leave its bytes alone.
     *
     * The window a watch leaves behind is still on the link at picture priority, and Telegram serves the
     * transfer that asked first: measured as a step out of one episode's credits into a cold neighbour,
     * the incoming head never arrived inside either budget and the viewer was told Telegram had not
     * delivered a file that was only queued behind the film they had just left. Nothing else hands that
     * place back — the aim that follows a play head is gone with the player's ticks, and TDLib keeps
     * fetching a range it was never told to stop.
     *
     * [forgetCopy] is the wrong door here. Its deletion is deliberately late, so that libVLC is not left
     * reading bytes out from under, and for a copy the viewer kept it refuses to touch the file at all.
     * This is only the transfer: the claim goes, so the sweep and the keep queue both see this film as a
     * picture nobody is looking at, and a raised keep is asked again at the level the queue holds bulk
     * downloads at, which is the level the watch was never meant to leave it at.
     */
    suspend fun breakOffFetch(video: CloudVideoItem) {
        val fileId = video.fileId
        inUse.remove(fileId)
        if (fetchingWhole(fileId)) {
            demoteToKeepPriority(video)
            Log.i(TAG, "fetch demoted without cancelling whole-file download file=$fileId")
            return
        }
        if (!DemoCatalog.isDemo(video)) tryCall(TdApi.CancelDownloadFile(fileId, false))
        demoteToKeepPriority(video)
        _progress.value = _progress.value - fileId
        Log.i(TAG, "fetch broken off file=$fileId, the player has moved on")
    }

    /**
     * Give a film's bytes back and forget everything the app learned about them.
     *
     * Called when the player puts a film down, and when another film takes its place — an audience of
     * one does not keep two shelves of downloads. Telegram holds every original, so the next watch is a
     * re-fetch rather than a loss, and nothing here needs a cap or a plan: there is only ever the one
     * copy that was just on screen.
     *
     * The bytes have to leave through Telegram, never by touching the path. A local record that names a
     * gone file is worse than a missing download — the next open reads that record, finds the path it
     * trusts, and plays a hole. `DeleteFile` drops the record with the bytes, so it is the only door.
     * The download is broken off first because TDLib refuses to delete a file it is still writing, and
     * the two memories the file was keyed on go with it: a stale delivered-run makes the window planner
     * answer "already have it" about a file that holds nothing, and a stale cue table makes the next
     * open skip the index hunt entirely.
     */
    suspend fun forgetCopy(video: CloudVideoItem) {
        if (DemoCatalog.isDemo(video)) {
            inUse.remove(video.fileId)
            _progress.value = _progress.value - video.fileId
            return
        }
        val fileId = video.fileId
        // The second of the two doors a saved film can leave through: every watch closes by putting its
        // file down, and a copy the viewer pressed Download on is watched like any other. Only the
        // player's claim on it goes; the bytes and the running fetch stay exactly where they are — at the
        // level the queue holds them at, not the level the picture was worth.
        if (promised(video.stableId)) {
            inUse.remove(fileId)
            demoteToKeepPriority(video)
            Log.i(TAG, "kept title=${video.title} file=$fileId put down without deleting")
            return
        }
        tryCall(TdApi.CancelDownloadFile(fileId, false))
        val deleted = tryCall(TdApi.DeleteFile(fileId)) != null
        deliveredRuns.remove(fileId)
        knownSpans.remove(fileId)
        cueTables.remove(fileId)
        sequentialOnlyFiles.remove(fileId)
        sequentialWholeRequested.remove(fileId)
        inUse.remove(fileId)
        _progress.value = _progress.value - fileId
        Log.i(TAG, "forget title=${video.title} file=$fileId deleted=$deleted")
    }

    /**
     * Keep a copy of a shelf file on this device, and keep it past the end of the watch.
     *
     * The whole-file request is [TdApi.DownloadFile] with no limit, which is the same primitive
     * [awaitCaption] uses for a few kilobytes of subtitle. What makes it a download rather than a bigger
     * cache window is the promise written next to it: without that line the bytes are indistinguishable
     * from a leftover and the launch sweep hands them back, and with it nothing in the app may delete
     * them — not [forgetCopy] when the player closes, not [dropRecord] when a record looks stale, not the
     * sweep when the shelf is walked.
     *
     * Nothing here survives a restart except the promise. TDLib does resume a partial download on its
     * own, but the pump that verifies the bytes does not, so [restoreLedger] keeps only what it can
     * confirm is whole.
     */
    suspend fun download(video: CloudVideoItem) {
        if (DemoCatalog.isDemo(video)) {
            downloadDemo(video)
            return
        }
        if (!ensureAuthorizedReady()) {
            Log.w(TAG, "download refused title=${video.title}: TDLib stage=${_authState.value.stage}")
            return
        }
        val liveVideo = if (video.isFromManifest) resolveLive(video) else video
        val fileId = liveVideo.fileId
        restoreLedger()
        if (_downloads.value[liveVideo.stableId]?.isComplete == true) return
        // Held from the press rather than from the fetch, and the two are different moments: the permit
        // may be spent on another film for minutes, and a keep waiting its turn has no bytes arriving at
        // all. Only the running one gets [fullFetches], because that set is what tells the player its
        // window is spoken for — see [fetchingWhole].
        if (!keepRequests.add(fileId)) return
        // The row is asked for here, with the promise, rather than when the bytes land — so the name is
        // taken the moment the viewer asks, and a fetch interrupted halfway leaves a pending row that
        // nothing but this app can see and a launch sweep deletes, instead of a film in the gallery that
        // plays for two minutes and stops.
        val handle = keptMedia.reserve(DownloadLedger.fileNameFor(liveVideo.title))
        if (handle == null) {
            keepRequests.remove(fileId)
            Log.w(TAG, "download refused title=${liveVideo.title} file=$fileId, no folder to keep it in")
            return
        }
        updateLedger { entries ->
            entries + (liveVideo.stableId to DownloadEntry(
                stableId = liveVideo.stableId,
                chatId = liveVideo.chatId,
                messageId = liveVideo.messageId,
                fileId = fileId,
                sizeBytes = liveVideo.sizeBytes,
                path = handle,
                isComplete = false,
            ))
        }
        _keepLine.value = KeepLine.ask(_keepLine.value, liveVideo.stableId)
        scope.launch {
            downloadSemaphore.withPermit {
                // The one way a queued keep is cancelled: the press was taken back while this coroutine
                // waited for the permit, and starting the fetch now would un-cancel it.
                if (!keepRequests.contains(fileId)) return@withPermit
                fullFetches[fileId] = Unit
                breakOffRivalKeeps(fileId)
                val answered = tryCall(TdApi.DownloadFile(fileId, KEEP_PRIORITY, 0L, 0L, false))
                Log.i(
                    TAG,
                    "download start title=${liveVideo.title} file=$fileId size=${liveVideo.sizeBytes} " +
                        "answered=${answered != null} into=$handle"
                )
                runCatching { pumpDownload(liveVideo) }
                    .orCancelled()
                    .onFailure { Log.w(TAG, "download pump file=$fileId", it) }
            }
            _keepLine.value = KeepLine.release(_keepLine.value, liveVideo.stableId)
        }
    }

    /** A demo keep is an ordinary HTTP fetch into the same catalog row a Telegram keep uses. */
    private suspend fun downloadDemo(video: CloudVideoItem) {
        restoreLedger()
        if (_downloads.value[video.stableId]?.isComplete == true) return
        if (!keepRequests.add(video.fileId)) return
        val handle = keptMedia.reserve(DownloadLedger.fileNameFor(video.title))
        if (handle == null) {
            keepRequests.remove(video.fileId)
            Log.w(TAG, "demo keep refused title=${video.title}, no folder to keep it in")
            return
        }
        updateLedger { entries ->
            entries + (video.stableId to DownloadEntry(
                stableId = video.stableId,
                chatId = video.chatId,
                messageId = video.messageId,
                fileId = video.fileId,
                sizeBytes = video.sizeBytes,
                path = handle,
                isComplete = false,
            ))
        }
        _keepLine.value = KeepLine.ask(_keepLine.value, video.stableId)
        scope.launch {
            downloadSemaphore.withPermit {
                if (!keepRequests.contains(video.fileId)) return@withPermit
                val url = DemoCatalog.streamUrlFor(video)
                val temp = File(appContext.cacheDir, "demo-keep-${video.stableId}")
                val landed = if (url == null) -1L else runCatching {
                    withContext(Dispatchers.IO) { streamDemoKeep(url, temp, video) }
                }.getOrDefault(-1L)
                if (landed > 0L && keepRequests.contains(video.fileId)) {
                    val outcome = promoteDownload(video, temp.absolutePath, landed)
                    if (outcome != PublishOutcome.Held) {
                        giveUpDownload(video, "demo keep $outcome", DownloadFailure.WOULD_NOT_STORE)
                    }
                } else if (keepRequests.contains(video.fileId)) {
                    giveUpDownload(video, "demo stream stopped at $landed bytes", DownloadFailure.STOPPED_ARRIVING)
                }
                temp.delete()
            }
            _keepLine.value = KeepLine.release(_keepLine.value, video.stableId)
        }
    }

    /** Bytes first, progress beside them: the same readout a Telegram keep draws its fraction from. */
    private fun streamDemoKeep(url: String, into: File, video: CloudVideoItem): Long {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
        }
        var copied = 0L
        try {
            connection.inputStream.use { input ->
                into.outputStream().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (keepRequests.contains(video.fileId)) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        _progress.value = _progress.value + (video.fileId to CloudProgress(
                            downloadedBytes = copied,
                            totalBytes = video.sizeBytes,
                            isDownloading = true,
                            isComplete = false,
                            bytesOnDisk = copied,
                        ))
                    }
                }
            }
        } finally {
            connection.disconnect()
            _progress.value = _progress.value - video.fileId
        }
        return copied
    }

    /**
     * Break off every other promised fetch, because this one has the link now.
     *
     * The permit already means only one pump runs, and that is not enough: a whole-file promise outlives
     * the pump that was watching it. A fetch Telegram is still filling after this app gave up on it —
     * [giveUpDownload] deletes the row and says nothing to Telegram — keeps arriving at bulk priority
     * beside the film that came next, and a season whose early episodes stalled is a season arriving six
     * ways at once, which is the one thing the queue was supposed to prevent.
     *
     * Only files this app holds a promise for are touched, and a file the player has open is left alone:
     * that one is being read, and breaking it off would park a picture on a black frame to speed up a
     * shelf. Nothing here loses ground — the bytes already landed stay on disk, and the ask that resumes
     * them is the same one [KeepQueue] makes after a deliberate pause.
     */
    private suspend fun breakOffRivalKeeps(fileId: Int) {
        val rivals = keepRequests.filter { it != fileId && !inUse.containsKey(it) }
        if (rivals.isEmpty()) return
        rivals.forEach { tryCall(TdApi.CancelDownloadFile(it, false)) }
        Log.i(TAG, "keep file=$fileId took the link; broke off ${rivals.size} rival fetch${if (rivals.size == 1) "" else "es"}")
    }

    /**
     * Take the promise back, which is the only honest meaning of a cancel.
     *
     * The fetch is broken off and the line is deleted, but the bytes already landed are not touched:
     * a partial copy with nobody asking for it is exactly what the launch sweep was built to reclaim,
     * and reaching for the path by hand is the move that has hung every film this app ever broke.
     */
    suspend fun cancelDownload(video: CloudVideoItem) {
        keepRequests.remove(video.fileId)
        fullFetches.remove(video.fileId)
        _keepLine.value = KeepLine.release(_keepLine.value, video.stableId)
        if (!DemoCatalog.isDemo(video)) tryCall(TdApi.CancelDownloadFile(video.fileId, false))
        val handle = _downloads.value[video.stableId]?.path.orEmpty()
        updateLedger { it - video.stableId }
        _progress.value = _progress.value - video.fileId
        keptMedia.release(handle)
        Log.i(TAG, "download cancelled title=${video.title} file=${video.fileId}")
    }

    /**
     * Stop keeping a film that already landed, and take its bytes off the device.
     *
     * The promise goes first because [forgetCopy] refuses to touch a copy the viewer is keeping, and
     * that refusal is the reason this is a separate call: pressing "Remove download" is the one moment
     * the app is told it may give the bytes back.
     *
     * Two copies can leave, and they leave differently on purpose. Telegram's goes through [forgetCopy],
     * the single door every other exit uses, because a record left naming bytes that are gone is how a
     * later open plays a hole. Ours goes by its row, and the catalog unlinks the file with it — which is
     * also why the film disappears from the gallery at the same moment it stops being offline here,
     * rather than staying behind as a file nobody promised to keep.
     */
    suspend fun removeDownload(video: CloudVideoItem) {
        keepRequests.remove(video.fileId)
        fullFetches.remove(video.fileId)
        _keepLine.value = KeepLine.release(_keepLine.value, video.stableId)
        val handle = _downloads.value[video.stableId]?.path.orEmpty()
        updateLedger { it - video.stableId }
        keptMedia.release(handle)
        Log.i(TAG, "download removed title=${video.title} file=${video.fileId} kept=$handle")
        forgetCopy(video)
    }

    /**
     * Stop putting the film down because the bytes stopped arriving, not because a clock ran out.
     *
     * A four gigabyte file on a slow link takes an hour and is going fine the whole way; a budget
     * measured in minutes would call that a failure. So the wait is on movement: a re-ask whenever the
     * record reports the same byte count with nothing running, and a give-up once re-asking has stopped
     * changing anything.
     *
     * Two things freeze that clock on purpose rather than because the link went quiet — a watch on
     * another file, which this pump stands down for at [KeepQueue]'s say, and a disk the player is
     * reading, which [awaitQuietStorage] waits out before the copy starts. Both reset the movement
     * baseline when they let go, because a pause this app asked for is not a transfer running out of
     * patience, and giving one up is the one thing in here the viewer cannot undo by pressing again.
     */
    private suspend fun pumpDownload(video: CloudVideoItem) {
        val fileId = video.fileId
        val sizeBytes = video.sizeBytes
        try {
            var landedBytes = -1L
            var movedAt = SystemClock.elapsedRealtime()
            var asks = 1
            var stores = 0
            var stance = KeepQueue.Stance()
            while (fetchingWhole(fileId)) {
                // Step aside for the picture, and take the link back when it lets go. The rules and the
                // reason they are bounded both live in [KeepQueue]; what happens here is the two things
                // Telegram has to be told, and a stall clock that must not read a deliberate pause as a
                // transfer running out of patience.
                val watch = otherWatchedFile(fileId)
                val decision = KeepQueue.decide(watch, stance, SystemClock.elapsedRealtime(), KEEP_YIELD_BUDGET_MS)
                stance = decision.stance
                when (decision.turn) {
                    KeepQueue.Turn.STEP_ASIDE -> {
                        tryCall(TdApi.CancelDownloadFile(fileId, false))
                        Log.i(TAG, "keep stepped aside file=$fileId, the player has the link")
                        delay(KEEP_QUEUE_POLL_MS)
                        continue
                    }

                    KeepQueue.Turn.HOLD -> {
                        delay(KEEP_QUEUE_POLL_MS)
                        continue
                    }

                    KeepQueue.Turn.STEP_BACK_IN -> {
                        // A pause is not a stall. The byte count froze because this app asked for it, so
                        // the clock that counts a transfer running out of patience is set from here, and
                        // the baseline goes back to "nothing seen yet" so the first read after the resume
                        // cannot be read as no movement.
                        landedBytes = -1L
                        movedAt = SystemClock.elapsedRealtime()
                        Log.i(
                            TAG,
                            "keep resumed file=$fileId " +
                                (if (watch == null) "once the player let the link go"
                                 else "after a ${KEEP_YIELD_BUDGET_MS / 60000} minute hold beside a live watch")
                        )
                        reAskKeep(fileId)
                    }

                    KeepQueue.Turn.FILL -> Unit
                }
                val file = tryCall(TdApi.GetFile(fileId))
                if (file != null) {
                    val facts = file.toWindowFacts()
                    // The same readout the player's loading line uses, so the download button has a
                    // fraction to draw without opening a second progress channel.
                    publishProgress(fileId, facts)
                    val landed = existingPath(file)
                    // Telegram's own "I have stopped writing here" is asked for alongside the byte count
                    // because the two fail differently. Blocks measure what the filesystem committed, and
                    // on a big film they reach the promised size while the last of it is still being
                    // flushed — which is how a copy started a second too early comes out a different
                    // length than the file it was reading.
                    if (
                        landed != null && facts.isDownloadingCompleted &&
                        DownloadLedger.hasEveryByte(sizeBytes, allocatedBytes(landed))
                    ) {
                        if (!awaitQuietStorage(fileId)) return
                        val outcome = promoteDownload(video, landed, facts.fileSizeBytes)
                        if (outcome == PublishOutcome.Held) return
                        stores++
                        // A row that is gone is not a race: the viewer cancelled, or the ledger lost the
                        // line, and asking again cannot bring it back.
                        if (outcome == PublishOutcome.NoHandle || stores >= MAX_STORE_ATTEMPTS) {
                            giveUpDownload(
                                video,
                                "$outcome after $stores offer${if (stores == 1) "" else "s"} of a file that " +
                                    "arrived in full (source=${allocatedBytes(landed)} of $sizeBytes)",
                                DownloadFailure.WOULD_NOT_STORE,
                            )
                            return
                        }
                        // The promise stays written and the row stays reserved between attempts, because
                        // the alternative is what this used to be: one refused copy deleted the record of
                        // a film whose every byte was sitting on the device, and the next launch sweep
                        // handed Telegram's copy back as unclaimed.
                        Log.w(
                            TAG,
                            "download not stored file=$fileId — $outcome, offering it again in ${STORE_RETRY_MS}ms"
                        )
                        delay(STORE_RETRY_MS)
                        continue
                    }
                    if (facts.downloadedSizeBytes > landedBytes) {
                        landedBytes = facts.downloadedSizeBytes
                        movedAt = SystemClock.elapsedRealtime()
                    } else if (SystemClock.elapsedRealtime() - movedAt > FULL_DOWNLOAD_STALL_MS) {
                        if (asks >= MAX_FULL_FETCH_ASKS) {
                            giveUpDownload(
                                video,
                                "nothing arrived for ${FULL_DOWNLOAD_STALL_MS / 1000}s across " +
                                    "$MAX_FULL_FETCH_ASKS asks, landed=${facts.downloadedSizeBytes}",
                                DownloadFailure.STOPPED_ARRIVING,
                            )
                            return
                        }
                        asks++
                        movedAt = SystemClock.elapsedRealtime()
                        Log.i(TAG, "download stalled file=$fileId at=${facts.downloadedSizeBytes}, asking again")
                        reAskKeep(fileId)
                    }
                }
                delay(FULL_DOWNLOAD_POLL_MS)
            }
        } finally {
            // Whatever happened — completed, gave up, cancelled, or threw — the window is somebody
            // else's business again from this moment, and the button is free to ask once more.
            fullFetches.remove(fileId)
            watchedFetches.remove(fileId)
            keepRequests.remove(fileId)
        }
    }

    /**
     * Wait for the player to stop reading before the finished film is copied.
     *
     * [KeptMedia.publish] streams the whole file out of Telegram's directory and back into a catalog row,
     * so a two-gigabyte film is two gigabytes read and two written on the same flash the player is taking
     * its picture from — and it does it at the one moment a download always finishes beside a watch: the
     * viewer pressed Download on the episode they were already watching. Every other rule in this file
     * gives the play head the link; this one gives it the disk too.
     *
     * It waits for *every* claim rather than the one on this film, because that is the only question the
     * copy cares about. A watch on any file is reading flash at its full rate, and the file being read is
     * not the one being written.
     *
     * The wait has a budget, and the budget is generous, because the alternative to a late copy is not a
     * fast one — it is a film that arrived in full and never gets filed. It also does not touch the
     * stall or the give-up: those two count a transfer that stopped moving, and this is a transfer that
     * finished.
     *
     * Returns whether this fetch is still the pump's to promote. A viewer who pressed cancel during the
     * hold took the promise back, and finishing the copy now would file the film they just asked to be
     * rid of.
     */
    private suspend fun awaitQuietStorage(fileId: Int): Boolean {
        val deadline = SystemClock.elapsedRealtime() + COPY_HOLD_BUDGET_MS
        var said = false
        while (inUse.isNotEmpty() && fetchingWhole(fileId) &&
            SystemClock.elapsedRealtime() < deadline
        ) {
            if (!said) {
                said = true
                Log.i(
                    TAG,
                    "download file=$fileId arrived while ${inUse.size} ${if (inUse.size == 1) "watch" else "watches"} " +
                        "still read the disk, holding the copy"
                )
            }
            delay(COPY_HOLD_POLL_MS)
        }
        if (!fetchingWhole(fileId)) return false
        if (said) {
            val stillBusy = inUse.isNotEmpty()
            Log.i(
                TAG,
                "download file=$fileId copying " +
                    (if (stillBusy) "beside a live watch, after ${COPY_HOLD_BUDGET_MS / 1000}s of holding"
                     else "once the player let go")
            )
        }
        return true
    }

    /**
     * Put a whole film in the device's catalog, and only then promise it.
     *
     * The order is the entire fix, twice over. TDLib's file tree is the one TDLib holds the keys to, and
     * it uses them: a 1.85 GB copy that this pump had verified byte for byte was gone by the next launch,
     * and the ledger — which had been pointed straight at Telegram's copy of it — correctly noticed the
     * file was missing and dropped the promise. Anything meant to outlive Telegram's interest in it has
     * to sit where Telegram cannot reach. And it has to sit where the rest of the phone can, which rules
     * out this app's own corner of storage as surely as it rules out Telegram's: Android hides
     * `Android/data` from the media catalog, so a film filed there is offline and invisible at once.
     *
     * Returns which of its clauses the catalog ended up applying, so the pump can tell a film that is
     * holding from one that the copy refused and say which refusal it was.
     */
    private suspend fun promoteDownload(
        video: CloudVideoItem,
        source: String,
        telegramSizeBytes: Long
    ): PublishOutcome {
        val stableId = video.stableId
        val fileId = video.fileId
        val handle = _downloads.value[stableId]?.path.orEmpty()
        if (!DownloadLedger.isCatalogHandle(handle)) {
            Log.w(TAG, "download has no reserved row file=$fileId")
            return PublishOutcome.NoHandle
        }
        val published = keptMedia.publish(handle, source, video.sizeBytes)
        if (published != PublishOutcome.Held) return published
        updateLedger { entries ->
            val entry = entries[stableId] ?: return@updateLedger entries
            entries + (stableId to entry.copy(isComplete = true))
        }
        // Said here rather than from the service that was watching, because this is the one moment that
        // knows the film is genuinely on the device: every byte has landed, been copied, and been checked
        // against the length the shelf promised. A row posted after that is worth the sound it makes.
        // It goes before the Telegram round trip below, which can time out on a bad link and would
        // otherwise delay the news of a film that is already sitting there finished.
        DownloadNotifier.postFinished(appContext, video.title, video.sizeBytes)
        if (DemoCatalog.isDemo(video)) return PublishOutcome.Held
        // Telegram may have its space back, since the film no longer depends on it. Left alone, the
        // viewer is paying for the same film twice.
        //
        // Unless something is reading Telegram's copy right now. A watch that started before the down-
        // load finished is streaming from exactly the file this would delete, and pulling the ground out
        // from under a playing film is the failure every other rule in this file is built to avoid — so
        // the duplicate stays, and the log says so rather than the app silently holding two copies.
        if (inUse.containsKey(fileId)) {
            Log.i(TAG, "download kept file=$fileId duplicate left in Telegram's folder, a watch owns it")
        } else {
            val released = tryCall(TdApi.DeleteFile(fileId)) != null
            deliveredRuns.remove(fileId)
            knownSpans.remove(fileId)
            cueTables.remove(fileId)
            Log.i(
                TAG,
                "download kept title=${video.title} file=$fileId kept=$handle " +
                    "where=${keptMedia.pathOf(handle)} telegramSize=$telegramSizeBytes released=$released"
            )
        }
        return PublishOutcome.Held
    }

    /**
     * The fetch is not coming, or will not land, so stop promising the film and let the usual rules
     * decide its bytes.
     *
     * Dropping the entry is the whole give-up: the button goes back to idle, and a partial copy that
     * nobody asked for becomes what the launch sweep already knows how to reclaim. The row goes with it,
     * because a pending row is invisible to everything except this app and would otherwise be left here
     * forever holding a half-copied film nobody is waiting for.
     *
     * It says so out loud because a give-up that happens while the app is in a pocket is otherwise
     * invisible: the ring would simply be idle again next time the shelf was opened, and a person who
     * left a four gigabyte film downloading has no way to tell that it stopped from that.
     */
    private suspend fun giveUpDownload(video: CloudVideoItem, logLine: String, failure: DownloadFailure) {
        val stableId = video.stableId
        val handle = _downloads.value[stableId]?.path.orEmpty()
        updateLedger { it - stableId }
        _keepLine.value = KeepLine.release(_keepLine.value, stableId)
        // The fetch goes back with the promise. A give-up that only stops the watching leaves Telegram
        // filling a film this app has just declared it does not want, and the next episode in line starts
        // beside it — so the queue the viewer pressed once turns into several films sharing one link,
        // which is the thing that makes every one of them slow.
        if (!DemoCatalog.isDemo(video)) tryCall(TdApi.CancelDownloadFile(video.fileId, false))
        keptMedia.release(handle)
        DownloadNotifier.postFailed(appContext, video.title, failure.viewerLine)
        Log.w(TAG, "download given up file=${video.fileId} — $logLine")
    }

    /**
     * The two ways a fetch ends without a film, each with the sentence the viewer gets.
     *
     * Split from the log line because they are true for different reasons: one is a device that ran out
     * of room, and the other is a connection that stopped answering. Telling a person "Telegram stopped
     * sending it" when the storage folder refused the copy would send them to check their wifi.
     */
    private enum class DownloadFailure(val viewerLine: String) {
        WOULD_NOT_STORE("No room to save it, or the media folder turned it away."),
        STOPPED_ARRIVING("Telegram stopped sending it. Try again when the connection is steadier."),
    }

    /**
     * How far the films still arriving have come, and what the phone should be told about it.
     *
     * Started once per download rather than once per update: an already-running service does not need to
     * be told again that it is running, and its start command rebuilds the notification every time it is.
     * Stopping is the mirror image, and the row goes with the service so no download progress is left
     * hanging on the shade after nothing is arriving.
     */
    private fun renderDownloadNotice(next: DownloadNotices.Running?) {
        if (next == null) {
            val hadWork = _downloadNotice.value != null
            _downloadNotice.value = null
            downloadNoticePosted = null
            if (!hadWork) return
            if (downloadServiceWanted) {
                appContext.stopService(downloadServiceIntent)
                downloadServiceWanted = false
            }
            DownloadNotifier.clearRunning(appContext)
            return
        }
        _downloadNotice.value = next
        if (!downloadServiceWanted && startKeepAwake()) {
            downloadServiceWanted = true
        }
        if (!DownloadNotices.needsRepaint(downloadNoticePosted, next)) return
        downloadNoticePosted = next
        DownloadNotifier.postRunning(appContext, next)
    }

    /**
     * Ask for the service that holds the process open while bytes are arriving.
     *
     * Refused out loud rather than allowed to throw. Android answers a background start of a foreground
     * service with an exception on Android 12 and up, and the collector that decides this is a coroutine
     * on the download scope — left alone, one late start would take the fetches down with it, and the rows
     * already on screen. Leaving [downloadServiceWanted] false means the next progress tick asks again,
     * which is all that is left to do: the fetch continues either way, only the protection is missing.
     */
    private fun startKeepAwake(): Boolean =
        runCatching { ContextCompat.startForegroundService(appContext, downloadServiceIntent) }
            .onFailure { Log.w(TAG, "download service could not be started; fetch runs unprotected", it) }
            .isSuccess

    /**
     * The name a film is known by on the shelf, or a plain word when the shelf has not answered yet.
     *
     * The card a download was tapped from is always in [videos], so this is a lookup and not a guess; the
     * fallback is for the moment after a restart when a fetch is somehow running before the walk has
     * filled the grid, and an empty title is a notification with nothing to read.
     */
    private fun titleOf(stableId: Long): String {
        val named = _videos.value.values.asSequence()
            .flatMap { it.asSequence() }
            .firstOrNull { item -> item.stableId == stableId }
            ?.title
            .orEmpty()
        return named.ifBlank { "Download" }
    }

    /**
     * The handle to read this film from when the viewer kept it, or null when they did not.
     *
     * Answers from the promise alone, with no TDLib round trip, which is the point: a copy that has been
     * verified byte for byte does not need Telegram to still be able to name it before the player can
     * open it. The row check is the only re-ask, because the viewer can delete the film from the gallery
     * without telling this app, and a handle handed over after that plays a hole.
     *
     * Suspends for that one query and does it off the main thread. The only caller is the player's open,
     * which is the busiest moment this app spends on its main thread and the one already paid for once
     * with an ANR.
     */
    suspend fun downloadedHandleFor(video: CloudVideoItem): String? {
        val entry = _downloads.value[video.stableId] ?: return null
        if (!entry.isComplete || !DownloadLedger.isCatalogHandle(entry.path)) return null
        return entry.path.takeIf { keptMedia.isHeld(it) }
    }

    /** Whether the viewer asked to keep this shelf entry's copy — a reason never to delete it. */
    private fun promised(stableId: Long): Boolean = _downloads.value.containsKey(stableId)

    /**
     * Whether a whole-file fetch of this id is on the link right now, so its window is spoken for.
     *
     * Queued keeps are deliberately absent: the question this answers is the player's, and the player
     * needs to know whether bytes are actually coming at the film in front of it before it stands down
     * from fetching them itself.
     */
    private fun fetchingWhole(fileId: Int): Boolean = fullFetches.containsKey(fileId)

    /**
     * The file the player is reading, when it is not this one, or null when nothing else has the link.
     *
     * A kept film being *watched* answers null even with a stale claim beside it: the window and the
     * whole file are the same bytes, and a film on screen is never a reason to stop filling it. Any other
     * id is a picture waiting on a transfer nobody is looking at.
     */
    private fun otherWatchedFile(fileId: Int): Int? =
        if (inUse.containsKey(fileId)) null else inUse.keys.firstOrNull()

    /**
     * Ask that a whole-file fetch already running for this film be served at the watch's level.
     *
     * Asked once per fetch rather than once per request, because the player asks every second and a
     * priority is not something TDLib needs told twice. The re-ask carries no range, so it cannot move
     * the fetch or start a second one — it is the same whole-file promise, said louder.
     */
    private suspend fun raiseToWatchPriority(video: CloudVideoItem) {
        if (!watchedFetches.add(video.fileId)) return
        Log.i(TAG, "keep raised to watch priority file=${video.fileId}")
        tryCall(TdApi.DownloadFile(video.fileId, PRIORITY, 0L, 0L, false))
    }

    /**
     * Give the raise back, because the picture that earned it has moved on.
     *
     * A priority is not something TDLib forgets on its own: once a keep has been asked at the level of the
     * film on screen it holds that place until somebody says otherwise. Without this the episode the
     * viewer just stepped away from goes on arriving at 32 beside the one in front of them — and it asked
     * first, so in a queue drained in priority order it is served first, which is the opposite of what
     * [KEEP_PRIORITY] was chosen to mean.
     *
     * Only a fetch this watch actually raised is spoken for, so a bulk keep nobody opened is left exactly
     * where the queue put it. The bytes keep coming either way; only their place in the line changes.
     */
    private suspend fun demoteToKeepPriority(video: CloudVideoItem) {
        if (!watchedFetches.remove(video.fileId)) return
        Log.i(TAG, "keep lowered to bulk priority file=${video.fileId}")
        tryCall(TdApi.DownloadFile(video.fileId, KEEP_PRIORITY, 0L, 0L, false))
    }

    /**
     * Say a keep's promise again, at whatever level it is owed right now.
     *
     * Needed twice, for the two moments a transfer stops without the film being finished: the fetch that
     * stepped aside for a watch and the one Telegram let fall quiet. Both have to be asked for before
     * bytes move again, and the level depends on whether the film on screen is this one — the viewer who
     * opened the episode they are downloading moved it out of the bulk queue.
     *
     * The re-ask carries no range, so it cannot move the fetch or start a second copy of it. It is the
     * same whole-file promise, said again.
     */
    private suspend fun reAskKeep(fileId: Int) {
        val level = if (watchedFetches.contains(fileId)) PRIORITY else KEEP_PRIORITY
        tryCall(TdApi.DownloadFile(fileId, level, 0L, 0L, false))
    }

    /**
     * Read the promises back, and keep only the ones the device can still honor.
     *
     * Public because two callers have to be sure the read has happened before they act on an answer from
     * these maps: the sweep, or a saved film would be reclaimed at launch, and the player's open, or a
     * film on a plane would fall through to a network that cannot answer it. It returns at once once the
     * first read has landed, so awaiting it is free for everybody after that.
     *
     * On the IO dispatcher for the same reason the shelf manifest is: this runs while the grid is being
     * drawn, and a file read on the main thread is a frame that does not arrive.
     *
     * Anything incomplete is dropped rather than carried. A download interrupted by the app dying is not
     * running when this answers, so an entry kept here would draw a ring around nothing and protect a
     * partial copy from the sweep that exists to reclaim it.
     *
     * A line that does not name a catalog row is dropped too, and that is aimed at two specific pasts:
     * the first build of this feature wrote down wherever Telegram happened to have the file, which for a
     * whole-document fetch was Telegram's temporary directory — the one directory Telegram is entitled to
     * empty, and did — and the second wrote down a path inside this app's own corner of storage, which
     * survives but which no other app on the phone can see. Both read as a download to start again.
     */
    suspend fun restoreLedger() {
        if (ledgerRestored) return
        ledgerMutex.withLock {
            if (ledgerRestored) return
            // Whatever a copy cut short left behind is ours to reclaim. A pending row is invisible to
            // every other app and to the gallery, so this needs none of the care the shelf sweep takes
            // with Telegram's files.
            keptMedia.discardUnfinished()
            val decoded = withContext(Dispatchers.IO) {
                val text = runCatching { File(ledgerPath).readText() }.getOrNull().orEmpty()
                DownloadLedger.decode(text)
            }
            val survivors = decoded.filterValues { entry ->
                entry.isComplete &&
                    DownloadLedger.isCatalogHandle(entry.path) &&
                    keptMedia.isHeld(entry.path)
            }
            if (decoded.size > survivors.size) {
                Log.i(TAG, "ledger dropped ${decoded.size - survivors.size} unkeepable promises")
            }
            // A promise dropped for not being whole leaves a transfer behind, because TDLib resumes what
            // it was already asked to fetch and this app has just stopped saying anything about it.
            orphanedFetches = decoded.values.filter { entry -> !entry.isComplete }
            _downloads.value = survivors
            ledgerRestored = true
            if (survivors.isNotEmpty()) {
                Log.i(TAG, "ledger restored ${survivors.size} kept copies from the media catalog")
            }
        }
    }

    private suspend fun updateLedger(change: (Map<Long, DownloadEntry>) -> Map<Long, DownloadEntry>) {
        ledgerMutex.withLock {
            _downloads.value = change(_downloads.value)
            val text = DownloadLedger.encode(_downloads.value.values)
            withContext(Dispatchers.IO) { runCatching { File(ledgerPath).writeText(text) } }
                .onFailure { Log.w(TAG, "download ledger could not be written", it) }
        }
    }

    /**
     * Once this launch has a shelf list straight from Telegram, hand back the copies no watch of this
     * session owns.
     *
     * Fired from the walk and not from the manifest that renders the grid while the walk runs. The
     * manifest's ids are a cache of an older conversation with Telegram, and measured on a phone they
     * mostly no longer answer: 58 of 61 came back refused, which is a sweep that reclaims nothing while
     * reporting itself done. Storage has no deadline, so it waits for ids that are live.
     *
     * It also waits until the app has finished arriving. The walk hands this the shelf's ids and it
     * immediately asks Telegram about every one of them with `GetFile` — 61 requests on the same client
     * threads the walk is still using, behind a ledger read off the disk — and it would do all of that
     * while the home is drawing itself for the first time. Nothing here is urgent; the only price of
     * holding it back is that the bytes it reclaims wait about a second and a half longer.
     */
    private fun scheduleStrandedSweep() {
        if (strandedSwept) return
        scope.launch {
            AppIntro.awaitHomeRelease()
            // First, because the sweep reads Telegram's record and a fetch that is still running reads as
            // a download in progress. Stop the transfer and the same record becomes the leftover the
            // sweep already knows how to put down.
            runCatching { breakOffOrphanedFetches() }
                .onFailure { Log.w(TAG, "orphaned fetch break-off", it) }
            runCatching { sweepStrandedDownloads() }
                .onFailure { Log.w(TAG, "stranded download sweep", it) }
            runCatching { adoptLegacyKeeps() }
                .onFailure { Log.w(TAG, "legacy keep adoption", it) }
        }
    }

    /**
     * Break off the fetches a dropped promise left running.
     *
     * [restoreLedger] throws away a keep whose bytes never arrived in full, and that is the right verdict
     * about the row: the pump that checks a download does not survive a restart, so nothing could promise
     * the viewer a film it could not prove. TDLib is not told, though, and it goes on fetching what it was
     * already asked for. The result is a gigabyte arriving with no row, no ring, no notification and
     * nothing in this app that could still want it — spending the link on a film nobody is watching.
     *
     * Only ids whose record agrees with the length the promise carried are touched, for the reason the
     * shelf walk gives: Telegram hands file numbers out again, and a stale one usually names a poster.
     * The bytes are left for [sweepStrandedDownloads] to reclaim in the same breath.
     */
    private suspend fun breakOffOrphanedFetches() {
        val orphans = orphanedFetches
        if (orphans.isEmpty()) return
        orphanedFetches = emptyList()
        for (entry in orphans) {
            val facts = runCatching { cappedCall(TdApi.GetFile(entry.fileId)) }
                .getOrNull()?.toWindowFacts()
                ?: continue
            if (facts.fileSizeBytes != entry.sizeBytes) {
                Log.i(TAG, "orphaned fetch left alone file=${entry.fileId}, its record names another film")
                continue
            }
            val cancelled = tryCall(TdApi.CancelDownloadFile(entry.fileId, false)) != null
            _progress.value = _progress.value - entry.fileId
            Log.i(
                TAG,
                "orphaned fetch broken off file=${entry.fileId} landed=${facts.downloadedSizeBytes} " +
                    "of ${entry.sizeBytes} cancelled=$cancelled"
            )
        }
    }

    /**
     * Put down every shelf copy Telegram still reports as local and this session has not asked for.
     *
     * A watch that ends at the back arrow already released its file. The watches that end because the
     * app was swiped out of Recents do not, and on the two installs this was measured on they had left
     * 1.2 GB and 1.9 GB behind. Those bytes are reachable, but only through Telegram: the shelf's own
     * ids name them, and `DeleteFile` unlinks them *and* retires the record.
     *
     * The second half is the whole reason not to reach for the filesystem. The first version of this
     * listed the folder and deleted what the listing said was unclaimed, which reclaimed the space and
     * then hung the next open of every film it touched: the record goes on reporting the file complete,
     * so [headCouldBeRead] waves it through, [localPathFor] stretches a shell of the right length over
     * the hole, and the planner sees nothing to fetch — measured as `advance read=0 window=0+0 -> None`
     * in front of a black player sitting at 0 KB/s. Only Telegram can stop believing its own record.
     *
     * So a file this app cannot name with a live id stays, however much it costs. Each id is believed
     * only when its record's own size agrees with the shelf's, because Telegram hands numbers out again
     * and a stale one usually resolves to a thumbnail.
     */
    private suspend fun sweepStrandedDownloads() {
        if (strandedSwept) return
        // Awaited rather than assumed. The restore runs on its own launch when the tab opens and this
        // fires off the shelf walk, so without the wait a sweep that got there first would delete every
        // offline film on the device — and the promises with it, since only this pass writes back.
        restoreLedger()
        val shelf = _videos.value.values.flatten()
        if (shelf.isEmpty()) return
        strandedSwept = true
        var put = 0
        var unowned = 0
        var held = 0L
        val left = mutableMapOf<DownloadSweep.Verdict, Int>()
        val examples = mutableMapOf<DownloadSweep.Verdict, String>()
        for (item in shelf) {
            val claim = DownloadSweep.Claim(item.fileId, item.sizeBytes)
            val answer = runCatching { cappedCall(TdApi.GetFile(item.fileId)) }
            val file = answer.getOrNull()
            val facts = file?.toWindowFacts()
            val record = facts?.let {
                DownloadSweep.Record(
                    claimedSizeBytes = it.fileSizeBytes,
                    reportsLocalBytes = it.downloadedSizeBytes > 0L || it.isDownloadingCompleted,
                    isDownloading = it.isDownloadingActive,
                )
            }
            // Read live, and read again after the round trip: a film the viewer tapped while Telegram
            // was answering is no longer a leftover, and the walk takes long enough for that to happen
            // on a shelf this size.
            val verdict = DownloadSweep.verdict(
                claim,
                record,
                inUse = inUse.containsKey(item.fileId),
                kept = promised(item.stableId),
            )
            if (DownloadSweep.isReclaimable(verdict)) {
                // Both exits go the same way, and the order inside [forgetCopy] is what makes it work:
                // TDLib will not delete a file it is still writing, so an unowned transfer is broken off
                // before its bytes are asked for.
                forgetCopy(item)
                if (verdict == DownloadSweep.Verdict.UNOWNED_FETCH) unowned++ else put++
                // Telegram's own count of what it was holding, not the length of the film: a copy
                // left behind by a killed watch is one window, and summing shelf sizes reported 37 GB
                // reclaimed on a device that was carrying 134 MB.
                held += facts?.downloadedSizeBytes ?: 0L
            } else {
                left[verdict] = (left[verdict] ?: 0) + 1
                // One illustration of each kind of refusal. The tally says how many copies this
                // launch left alone and nothing about why, and "58 no answer" is two different
                // failures — an id Telegram has never heard of, and a client that was not ready to
                // be asked — with nothing but the reply to tell them apart.
                examples.putIfAbsent(
                    verdict,
                    if (answer.isFailure) {
                        "file=${item.fileId} refused: ${answer.exceptionOrNull()?.message}"
                    } else {
                        "file=${item.fileId} size=${facts?.fileSizeBytes} downloaded=${facts?.downloadedSizeBytes} " +
                            "complete=${facts?.isDownloadingCompleted} active=${facts?.isDownloadingActive} " +
                            "named=${existingPath(file) != null}"
                    }
                )
            }
        }
        val reasons = left.entries.sortedByDescending { it.value }.joinToString { (verdict, count) ->
            "$count ${verdict.name.lowercase().replace('_', ' ')} — ${examples[verdict]}"
        }
        Log.i(
            TAG,
            "sweep put down $put stranded and $unowned unowned fetches of ${shelf.size} shelf copies, " +
                "$held bytes their records claimed" +
                if (reasons.isEmpty()) "" else " (left: $reasons)"
        )
    }

    /**
     * Re-file the films an earlier build kept where nothing else on the phone could see them.
     *
     * Before the media catalog there was a version of this feature that wrote kept films into this app's
     * own corner of external storage. The bytes there are durable and whole — Android simply hides that
     * directory from the catalog, which is the one thing a kept film was supposed to stop being. And the
     * ledger line naming it is dropped by [restoreLedger] as unkeepable, a correct verdict about a handle
     * and a wrong one about the file, so the film ends up on the device, taking up its gigabyte, in no
     * list anywhere. This is the pass that turns the file back into a handle.
     *
     * It runs off the shelf walk rather than at launch because the file's name is all the old line
     * carried: the chat, the message and the file id are read back from the copy they came from, and
     * without the shelf there is nothing to read them off.
     */
    private suspend fun adoptLegacyKeeps() {
        val shelf = _videos.value.values.flatten()
        if (shelf.isEmpty()) return
        val stranded = withContext(Dispatchers.IO) {
            val folder = appContext.getExternalFilesDir(null)?.let { File(it, LEGACY_KEEP_FOLDER) }
                ?.takeIf { it.isDirectory } ?: return@withContext emptyList()
            folder.listFiles()?.filter { it.isFile }.orEmpty()
        }
        if (stranded.isEmpty()) return
        val byName = shelf.associateBy { DownloadLedger.fileNameFor(it.title) }
        for (file in stranded) {
            val item = byName[file.name] ?: continue
            if (promised(item.stableId)) continue
            if (!DownloadLedger.hasEveryByte(item.sizeBytes, file.length())) {
                Log.i(TAG, "legacy keep ${file.name} holds ${file.length()} of ${item.sizeBytes}, left where it is")
                continue
            }
            val handle = keptMedia.reserve(file.name) ?: continue
            // One offer, not the three the pump gives a download: this pass runs off a shelf walk rather
            // than a live fetch, so there is nothing to re-check against and the row would sit pending
            // until the next launch. The old file stays wherever it is either way.
            if (keptMedia.publish(handle, file.path, item.sizeBytes) != PublishOutcome.Held) {
                keptMedia.release(handle)
                continue
            }
            updateLedger { entries ->
                entries + (item.stableId to DownloadEntry(
                    stableId = item.stableId,
                    chatId = item.chatId,
                    messageId = item.messageId,
                    fileId = item.fileId,
                    sizeBytes = item.sizeBytes,
                    path = handle,
                    isComplete = true,
                ))
            }
            // Every byte has been copied, counted and published by now, so the hidden file is the
            // duplicate of the two — and a duplicate in a directory nobody can list only ever takes room.
            val removed = runCatching { file.delete() }.getOrDefault(false)
            Log.i(TAG, "legacy keep adopted title=${item.title} into=$handle oldCopyRemoved=$removed")
        }
    }

    /**
     * What one file is actually costing the device.
     *
     * The blocks the filesystem has allocated, not the length the file claims: a windowed fetch leaves
     * holes, and a film whose head and tail have both been read reports its whole length while holding a
     * fraction of it. Two of the shells measured here claimed 3 GB and had four kilobytes in them.
     */
    private fun allocatedBytes(path: String): Long = runCatching { Os.stat(path).st_blocks * 512L }
        .getOrDefault(0L)

    fun forgetChat(chatId: Long) {
        _videos.value = _videos.value - chatId
    }

    private fun existingPath(file: TdApi.File?): String? =
        file?.local?.path?.takeIf { it.isNotBlank() }

    private fun TdApi.File.toWindowFacts(): WindowFacts {
        val local = this.local
        return WindowFacts(
            fileSizeBytes = this.size,
            downloadOffset = local?.downloadOffset ?: 0L,
            downloadedPrefixSize = local?.downloadedPrefixSize ?: 0L,
            isDownloadingActive = local?.isDownloadingActive == true,
            isDownloadingCompleted = local?.isDownloadingCompleted == true,
            downloadedSizeBytes = local?.downloadedSize ?: 0L,
        )
    }

    /**
     * Hands what a wait learned about the file to whatever is watching it. The wait is already paying
     * for the round trip, and an update Telegram pushed before the seek started is not enough to tell
     * the player how far the download has come since.
     */
    private fun publishProgress(fileId: Int, facts: WindowFacts) {
        _progress.value = _progress.value + (
            fileId to CloudProgress(
                downloadedBytes = facts.downloadedPrefixSize,
                totalBytes = facts.fileSizeBytes,
                isDownloading = facts.isDownloadingActive,
                isComplete = facts.isDownloadingCompleted,
                bytesOnDisk = facts.downloadedSizeBytes,
            )
            )
    }

    private fun onUpdate(update: TdApi.Object) {
        if (update !is TdApi.UpdateFile) return
        val file = update.file ?: return
        val local = file.local
        _progress.value = _progress.value + (
            file.id to CloudProgress(
                downloadedBytes = local?.downloadedPrefixSize ?: 0L,
                totalBytes = file.size,
                isDownloading = local?.isDownloadingActive == true,
                isComplete = local?.isDownloadingCompleted == true,
                bytesOnDisk = local?.downloadedSize ?: 0L,
            )
            )
    }

    private companion object {
        const val TAG = "ArcCloud"
        const val KEY_DEMO = "demo_mode"
        const val CHAT_PAGE = 60

        /** Channels carrying the shelf's name worth checking; there is realistically one or two. */
        const val SHELF_LOOKUP_LIMIT = 10

        /** 100 is the most `searchChatMessages` will answer in one call. */
        const val MESSAGE_PAGE = 100

        /**
         * How far back one filter is chased before the tab settles. A busy channel can hold thousands
         * of clips, and paging all of them would spend the open on round trips nobody watches.
         */
        const val MAX_SEARCH_PAGES = 8

        /**
         * `searchChatMessages` reads 0 as "start at the newest message and work backwards"; the
         * response's `next_from_message_id` is the cursor for anything older.
         */
        const val NEWEST_MESSAGE_ANCHOR = 0L

        /**
         * TDLib download priorities run 1 to 32, higher meaning served first, and 32 is the level the
         * official apps use for the file currently on screen. 0 is not a priority at all; TDLib refuses
         * the request outright.
         *
         * Every request this app makes for the film a viewer is watching goes in at this level, because
         * it is the only one with a picture waiting on it: a play head that stops gets no more ticks, and
         * the window it needs is one more item in a queue that Telegram drains in priority order.
         */
        const val PRIORITY = 32

        /**
         * The level a kept film is fetched at — deliberately below the film on screen.
         *
         * "Download this season" and "watch this episode" are asked of the same link, and a whole film is
         * gigabytes of queue against the sixty-odd megabytes a watch window needs next. At one priority
         * the two are served in the order they were asked, which is how a season quietly being kept can
         * park a player on a black frame: the bytes the picture needs are behind a copy nobody is looking
         * at yet. Below, the bulk waits for the film and still arrives the moment the link is idle.
         *
         * Not zero, which is not a priority but an apology, and not one, because a keep still wants its
         * place against the captions, thumbnails and shelf reads the app asks for on its own behalf.
         */
        const val KEEP_PRIORITY = 8

        /**
         * How often the download pump asks Telegram how far the whole-file fetch has come.
         *
         * Slower than a play-head poll because nothing is waiting on it to draw: the ring reads the
         * same published progress either way, and every one of these polls is a TDLib round trip that
         * queues behind the transfer it is asking about.
         */
        const val FULL_DOWNLOAD_POLL_MS = 1_000L

        /**
         * How often a paused keep re-reads the player's claim.
         *
         * A keep waits out a whole film, so nothing is gained by asking twice a second for the answer to
         * "is anybody watching now" — and every one of those asks is a map read inside a loop that is
         * deliberately not touching Telegram while the picture is taking the link.
         */
        const val KEEP_QUEUE_POLL_MS = 3_000L

        /**
         * How long one watch may hold a keep off the link.
         *
         * Thirty minutes covers an episode and most films, which is the point of standing down at all —
         * but it has to end, because the claim this waits on is the player's own and a watch that closed
         * when the Activity was recreated under it never gave that claim back. An endless hold would
         * trade slow downloads for no downloads; see [KeepQueue].
         */
        const val KEEP_YIELD_BUDGET_MS = 30L * 60L * 1000L

        /** How long a whole-file fetch may report the same byte count before this app asks again. */
        const val FULL_DOWNLOAD_STALL_MS = 180_000L

        /**
         * How many times a stalled fetch is re-asked before the promise is taken back.
         *
         * A download that has stopped moving is usually a link that went away rather than a file that
         * cannot be fetched, so the retries are few and far between: three asks spread over nine minutes
         * covers a tunnel and then stops pretending.
         */
        const val MAX_FULL_FETCH_ASKS = 3

        /**
         * How many times a film that arrived in full is offered to the catalog before it is called a
         * failure.
         *
         * More than one because the moment of completion is exactly when the copy is most likely to be
         * wrong: the last blocks are still being committed, and a copy that reads a file Telegram has not
         * finished closing comes out a different length than the one it started from. One offer and its
         * failure used to delete the record of a download whose every byte was on the device, and the next
         * launch sweep then handed Telegram's copy back — so a finished 2.87 GB film was thrown away
         * because of a beat that went wrong, and re-pressing the button a minute later took two seconds.
         */
        const val MAX_STORE_ATTEMPTS = 3

        /** How long between two offers, which is roughly how long a commit the kernel is behind takes. */
        const val STORE_RETRY_MS = 5_000L

        /**
         * How long a finished film may wait for the player to let go of the storage before it is copied
         * anyway.
         *
         * The copy is four gigabytes read and four written on the same flash the player is streaming from,
         * and it lands at the worst possible moment: the second the last byte of a download arrives, which
         * is often while the viewer is still watching the episode that triggered it. Measured by feel, that
         * is the buffering. Ten minutes covers an episode and then gives up, because a download that never
         * gets filed is a worse answer than one filed a bit slowly.
         */
        const val COPY_HOLD_BUDGET_MS = 10L * 60L * 1000L

        /** How often the hold re-reads the player's claim. Coarse on purpose: this waits in minutes. */
        const val COPY_HOLD_POLL_MS = 2_000L

        /**
         * The folder the build before the media catalog filed kept films in, under this app's own corner
         * of external storage. Nothing can list what is in there but this app, which is why [KeptMedia]
         * replaced it.
         */
        const val LEGACY_KEEP_FOLDER = "Arc Player"

        const val POLL_INTERVAL_MS = 150L
        const val TV_READ_TIMEOUT_MS = 60_000L
        const val TV_REQUEST_RETRY_MS = 1_000L

        /** How long to wait for the first bytes of a window before telling the user to come back. */
        const val FIRST_WINDOW_TIMEOUT_MS = 20_000L

        /**
         * How long opening waits for the seek index. It is a fraction of a megabyte and the player is
         * not reading yet, so on a working link this is most of a second; the budget is what it is
         * allowed to become instead, because a film that opens a minute late and seeks is worse than
         * one that opens now and cannot.
         */
        const val OPEN_INDEX_BUDGET_MS = 15_000L

        /**
         * How long a seek waits for Telegram to carry the play head's new byte range. Longer than
         * the opening window: a seek can land hundreds of megabytes into a film, which cancels the
         * window that was downloading and makes the CDN start again from a cold offset. Measured on
         * a 2.9 GB film, a jump of half a gigabyte needed more than 30 seconds to have six megabytes
         * on disk, so a budget that size only ever produced refused seeks while the bytes carried on
         * arriving just after the wait gave up. Giving up is still better than hanging: the play head
         * stays where it was and keeps playing.
         */
        const val SEEK_WINDOW_TIMEOUT_MS = 60_000L

        /**
         * How many budgets one seek gets before it is reported as undelivered. A slow link that is
         * carrying bytes is not a failure, and the viewer would rather wait than be told the part is
         * unavailable; three attempts is three minutes, past which the fetch is dead rather than
         * slow and the play head stays paused at the target with the wait still on screen.
         */
        const val SEEK_WINDOW_ATTEMPTS = 3

        /**
         * How long a TDLib reply is allowed to take inside a wait. Long enough for a round trip on
         * an idle client by a wide margin, short enough that one queued behind a 64 megabyte
         * transfer cannot stretch a budget the way a measured 117 seconds against 45 did.
         */
        const val ROUND_TRIP_TIMEOUT_MS = 8_000L

        /**
         * How long a caption is allowed to take arriving. A subtitle is tens of kilobytes, so on a
         * working link this is one round trip; the budget exists for the link that is not working,
         * where waiting any longer than the film has already taken to open says the caption was not
         * coming and the picture should simply be left alone.
         */
        const val CAPTION_TIMEOUT_MS = 20_000L

        /**
         * How long the cue table waits. The table itself is small, but it sits near the end of the
         * file, so reading it cancels the window that was downloading the opening megabytes and
         * Telegram's CDN has to seek again; on a 2.9 GB film that first transfer measured about 40
         * seconds. Giving up early would drop every later seek back onto the constant-bitrate guess,
         * which is the thing this index exists to replace, so the wait is allowed to be long. It is
         * a once per file cost and the player shows "Fetching that part from Telegram…" while it
         * runs; later seeks use the cached table and commit in a second and a half.
         */
        const val CUES_WINDOW_TIMEOUT_MS = 45_000L

        /** Enough of a Matroska header to read the seek head and the timecode scale out of. */
        const val HEAD_READ_BYTES = 64L * 1024

        /** Secondary SeekHead at EOF (e.g., mkvmerge chained SeekHead) is a few hundred bytes. */
        const val SECONDARY_SEEK_HEAD_READ_BYTES = 64L * 1024

        const val MP4_BOX_HEADER_BYTES = 16
        const val MAX_MP4_BOX_PROBES = 8

        /**
         * How much of the cue table to fetch. A two and a half hour film's is a hundred kilobytes,
         * and this leaves room for one cue point per frame of a much longer one.
         */
        const val CUES_READ_BYTES = 1L * 1024 * 1024

        /** EBML's signature, the only thing that says a file is worth sending to the Matroska reader. */
        val MKV_MAGIC = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())

        /** Stored for a file that has no cue table, so the hunt is not repeated on every seek. */
        val EMPTY_CUE_TABLE = MkvSeekIndex.CueTable(LongArray(0), LongArray(0))

        /**
         * Stands in the in-use map for a file whose open has not been handed a path yet.
         *
         * Only the keys of that map are ever read — the sweep asks "is this film being watched", never
         * "where is it" — so an open in progress can claim its file before it knows the name Telegram
         * will give it.
         */
        const val OPENING = ""

        /** Used only when Telegram labels a file `application/octet-stream`, which plenty of them are. */
        val VIDEO_FILE_EXTENSIONS = listOf(
            ".mkv", ".mp4", ".mov", ".m4v", ".webm", ".avi", ".ts", ".wmv", ".flv", ".3gp"
        )
    }
}

/** The parts of `messageVideo` and `messageDocument` that a [CloudVideoItem] is built from. */
private class CloudFileSource(
    val file: TdApi.File?,
    val fileName: String?,
    val mimeType: String?,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val minithumbnail: TdApi.Minithumbnail?,
    val supportsStreaming: Boolean,
)
