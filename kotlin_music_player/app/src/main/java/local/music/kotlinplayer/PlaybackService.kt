// SPDX-FileCopyrightText: 2026 Himanshu_Sharma (HimanshuS073)
// SPDX-License-Identifier: GPL-3.0-or-later

package local.music.kotlinplayer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.media3.common.*
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.Future

@UnstableApi
class PlaybackService : MediaSessionService() {
    companion object {
        const val LOCAL_BIND = "local.music.kotlinplayer.BIND_PLAYBACK"
        private const val KEEP_ALIVE = "local.music.kotlinplayer.KEEP_PLAYING"
        private const val CHANNEL = "music_playback"
        private const val NOTIFICATION_ID = 1001
    }

    inner class LocalBinder : Binder() { val service get() = this@PlaybackService }
    private val binder = LocalBinder()
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var recommendations: Recommendations
    private val radio = Executors.newSingleThreadExecutor()
    private val radioCache = android.util.LruCache<Triple<String, String, String>, List<Song>>(32)
    private var radioJob = MusicSearch.Job()
    private var radioTask: Future<*>? = null
    private val manualQueue = ArrayDeque<Song>()
    private val suggestions = ArrayDeque<Song>()
    private var remainingSuggestions = emptyList<Song>()
    private var playingSuggestion = false
    private var finished = false
    private var recordedPlay = false
    private var learnCurrent = false
    var waitingForAutoplay = false
        private set
    private val autoplay = Runnable {
        waitingForAutoplay = false
        if (!closed && finished) {
            playSuggestion()
        }
    }

    val nextSong: Song? get() = manualQueue.firstOrNull(::differentFromCurrent) ?: suggestions.firstOrNull(::differentFromCurrent)

    private fun differentFromCurrent(candidate: Song): Boolean =
        song?.let { !recommendations.isSameSong(it, candidate) } ?: true
    fun suggestedSongs(): List<Song> = suggestions.filter(::differentFromCurrent).distinctBy { it.videoId }
    internal var searchRecommendations: (String, MusicSearch.Job) -> List<Song> = MusicSearch::searchSuggestions
    internal var relatedVideos: (String, MusicSearch.Job) -> List<Song> = MusicSearch::related
    internal var resolveStream: (Song, MusicSearch.Job) -> SongStream = MusicSearch::resolve
    private val resolver = Executors.newSingleThreadExecutor()
    private var task: Future<*>? = null
    private var job = MusicSearch.Job()
    private var version = 0
    private var closed = false
    private var session: MediaSession? = null
    private val samples = SampleRelay()
    private lateinit var preparationLock: StreamPreparationLock
    lateinit var player: ExoPlayer
        private set
    var song: Song? = null
        private set
    var loading = false
        private set
    var desiredPlaying = false
        private set
    var errorMessage: String? = null
        private set

    override fun onCreate() {
        super.onCreate()
        recommendations = Recommendations(getSharedPreferences("recommendations", MODE_PRIVATE))
        preparationLock = StreamPreparationLock(this)
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean,
                                        enableAudioTrackPlaybackParams: Boolean): AudioSink =
                DefaultAudioSink.Builder(context).setAudioProcessors(
                    arrayOf<AudioProcessor>(TeeAudioProcessor(samples))).build()
        }
        val buffer = DefaultLoadControl.Builder()
            .setBufferDurationsMs(5000, 10000, 750, 1500).build()
        player = ExoPlayer.Builder(this, renderers).setLoadControl(buffer).setSeekBackIncrementMs(10000)
            .setSeekForwardIncrementMs(10000).build()
        player.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
        player.setHandleAudioBecomingNoisy(true)
        player.setWakeMode(C.WAKE_MODE_NETWORK)
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                val track = song ?: return
                if (isPlaying && !recordedPlay && !loading) {
                    recordedPlay = true
                    recommendations.played(track, learnCurrent)
                }
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!loading) desiredPlaying = playWhenReady
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    trackEnded()
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                val failedVersion = version
                ui.post {
                    if (failedVersion == version) trackFailed("Playback failed. Select the song again to refresh its stream.")
                }
            }
        })
        setMediaNotificationProvider(DefaultMediaNotificationProvider.Builder(this)
            .setNotificationId(NOTIFICATION_ID).setChannelId(CHANNEL).build())
        val mediaSession = MediaSession.Builder(this, player).setSessionActivity(openPlayer()).build()
        session = mediaSession
        addSession(mediaSession)
    }

    override fun onBind(intent: Intent?): IBinder? {
        val mediaBinder = super.onBind(intent)
        return if (intent?.action == LOCAL_BIND) binder else mediaBinder
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        // Keep the loading notification alive until a playable stream is ready.
        if (!loading) super.onUpdateNotification(session, startInForegroundRequired)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_NOT_STICKY
    }

    fun select(selected: Song) {
        song?.let { recommendations.feedback(it, selected, 1.0) }
        startTrack(selected)
    }

    fun enqueue(selected: Song) {
        val current = song
        if (current == null) {
            startTrack(selected)
            return
        }
        recommendations.feedback(current, selected, 1.0)
        manualQueue.addLast(selected)
        advance()
    }

    internal fun trackEnded() {
        desiredPlaying = false
        finished = true
        val endedVersion = version
        ui.post { if (version == endedVersion) advance() }
    }

    private fun advance(immediate: Boolean = false) {
        if (closed || !finished) return
        while (manualQueue.firstOrNull()?.let { !differentFromCurrent(it) } == true) manualQueue.removeFirst()
        val queued = manualQueue.removeFirstOrNull()
        if (queued != null) {
            startTrack(queued, userInitiated = false, learn = true)
        } else if (immediate) {
            playSuggestion()
        } else if (!waitingForAutoplay && suggestedSongs().isNotEmpty()) {
            waitingForAutoplay = true
            ui.postDelayed(autoplay, 5000L)
        }
    }

    private fun playSuggestion() {
        val eligible = suggestedSongs()
        val next = eligible.firstOrNull() ?: return
        remainingSuggestions = eligible.drop(1)
        startTrack(next, userInitiated = false, suggested = true)
    }

    private fun trackFailed(message: String) {
        if (closed) return
        loading = false
        preparationLock.release()
        desiredPlaying = false
        errorMessage = message
        if (playingSuggestion && !finished) {
            finished = true
            cancelDiscovery()
            suggestions.addAll(remainingSuggestions.filter(::differentFromCurrent))
            remainingSuggestions = emptyList()
            advance(immediate = true)
            if (loading) return
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    fun updateRecommendationSearch(query: String) {
        if (!recommendations.searched(query)) return
        val current = song ?: return
        if (closed || loading || finished) return
        radioJob.cancel()
        radioTask?.cancel(true)
        radioJob = MusicSearch.Job()
        discover(current, version)
    }

    private fun discover(seed: Song, request: Int) {
        val id = seed.videoId ?: return
        val requestJob = radioJob
        val searchContext = recommendations.searchQuery
        val anchor = if (learnCurrent) seed else recommendations.chosenSong ?: seed
        val anchorId = anchor.videoId ?: id
        val cacheKey = Triple(anchorId, searchContext, anchor.searchQuery)
        val language = recommendations.focusLanguage(anchor)?.takeUnless { it.endsWith("-script") || it in listOf("devanagari", "cyrillic") }.orEmpty()
        val artist = anchor.artist.replace(Regex("""(?:\s*-\s*topic|vevo)$""", RegexOption.IGNORE_CASE), "").trim()
        val queries = buildList {
            add("$artist official music video")
            add("$artist studio songs")
            add("$artist album music videos")
            add("${anchor.title} $artist official music video")
            if (anchor.searchQuery.isNotBlank()) add("${anchor.searchQuery} related music videos")
            add("music similar to ${anchor.title} $artist")
            if (language.isNotEmpty()) add("$language songs official music video")
        }.distinct()

        fun load(fetch: () -> List<Song>, onResult: (List<Song>) -> Unit) {
            radioTask = radio.submit {
                val songs = try { fetch() } catch (_: Exception) { emptyList() }
                ui.post {
                    if (!closed && request == version && !requestJob.cancelled) onResult(songs)
                }
            }
        }

        fun fill(candidates: List<Song>, queryIndex: Int) {
            val ranked = recommendations.rank(seed, candidates, anchor)
            val complete = ranked.size >= SUGGESTION_COUNT || queryIndex == queries.size
            if (ranked != suggestedSongs()) {
                suggestions.clear()
                suggestions.addAll(ranked)
                advance()
                if (request != version) return
            }
            if (complete) {
                if (candidates.isNotEmpty()) radioCache.put(cacheKey, candidates)
                return
            }
            load({ searchRecommendations(queries[queryIndex], requestJob) }) { more ->
                fill((candidates + more).distinctBy { it.videoId ?: it.url }, queryIndex + 1)
            }
        }

        val cached = radioCache.get(cacheKey)
        if (cached != null) fill(cached, 0)
        else load({ relatedVideos(anchorId, requestJob) }) { related ->
            if (searchContext.isNotBlank()) {
                load({ searchRecommendations("$searchContext $language official music video", requestJob) }) { more ->
                    fill(related + more, 0)
                }
            } else fill(related, 0)
        }
    }

    private fun cancelAutoplay() {
        ui.removeCallbacks(autoplay)
        waitingForAutoplay = false
    }

    private fun cancelDiscovery() {
        cancelAutoplay()
        radioJob.cancel()
        radioTask?.cancel(true)
        suggestions.clear()
    }

    private fun startTrack(selected: Song, userInitiated: Boolean = true, learn: Boolean = userInitiated,
                           suggested: Boolean = false) {
        if (closed) return
        val request = ++version
        finished = false
        playingSuggestion = suggested
        if (!suggested) remainingSuggestions = emptyList()
        cancelDiscovery()
        radioJob = MusicSearch.Job()
        recordedPlay = false
        learnCurrent = learn
        job.cancel()
        task?.cancel(true)
        preparationLock.release()
        job = MusicSearch.Job()
        val requestJob = job
        loading = true
        desiredPlaying = true
        errorMessage = null
        song = selected
        player.stop()
        player.clearMediaItems()
        // Promote before resolving, so switching apps during a slow request is safe.
        if (userInitiated) startForegroundService(Intent(this, PlaybackService::class.java).setAction(KEEP_ALIVE))
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Music playback", NotificationManager.IMPORTANCE_LOW))
        startForeground(NOTIFICATION_ID, Notification.Builder(this, CHANNEL)
            .setSmallIcon(local.music.kotlinplayer.R.drawable.music_icon)
            .setContentTitle(selected.title).setContentText("Loading music…")
            .setContentIntent(openPlayer()).setStyle(Notification.MediaStyle().setMediaSession(session!!.platformToken))
            .setOngoing(true).setOnlyAlertOnce(true).build())
        preparationLock.acquire()
        task = resolver.submit {
            try {
                val stream = resolveStream(selected, requestJob)
                ui.post {
                    if (!closed && request == version) {
                        val metadata = MediaMetadata.Builder().setTitle(selected.title).setArtist(selected.artist).build()
                        val item = MediaItem.Builder().setMediaId(selected.url).setUri(stream.audio)
                            .setMediaMetadata(metadata).build()
                        val http = DefaultHttpDataSource.Factory().setUserAgent("Mozilla/5.0")
                            .setConnectTimeoutMs(10000).setReadTimeoutMs(10000)
                        val factory = DefaultMediaSourceFactory(DefaultDataSource.Factory(this, http))
                        val audio = factory.createMediaSource(item)
                        val source = if (stream.video.isBlank()) audio else MergingMediaSource(audio,
                            factory.createMediaSource(MediaItem.fromUri(stream.video)))
                        player.setMediaSource(source)
                        loading = false
                        player.playWhenReady = desiredPlaying
                        player.prepare()
                        preparationLock.release()
                        discover(selected, request)
                    }
                }
            } catch (error: Exception) {
                ui.post {
                    if (!closed && request == version) {
                        trackFailed("Cannot load this song: ${error.message}")
                    }
                }
            }
        }
    }

    fun toggle() {
        if (song == null) return
        desiredPlaying = if (loading || finished) !desiredPlaying else !player.playWhenReady
        if (loading) {
            if (desiredPlaying) preparationLock.acquire() else preparationLock.release()
        }
        if (desiredPlaying && player.playbackState == Player.STATE_ENDED) {
            finished = false
            cancelAutoplay()
            player.seekTo(0)
        }
        if (!loading) player.playWhenReady = desiredPlaying
    }

    fun attachSpectrum(view: SpectrumView?) {
        samples.attach(view)
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, view == null).build()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        cancelDiscovery()
        manualQueue.clear()
        finished = false
        preparationLock.release()
        version++
        job.cancel()
        task?.cancel(true)
        loading = false
        desiredPlaying = false
        player.pause()
        player.stop()
        player.clearMediaItems()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        cancelDiscovery()
        radio.shutdownNow()
        preparationLock.release()
        closed = true
        version++
        job.cancel()
        task?.cancel(true)
        resolver.shutdownNow()
        ui.removeCallbacksAndMessages(null)
        samples.attach(null)
        session?.release()
        session = null
        player.release()
        super.onDestroy()
    }

    private fun openPlayer() = PendingIntent.getActivity(this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    // Only keep the window's audio sink attached while that window is visible.
    private class SampleRelay : TeeAudioProcessor.AudioBufferSink {
        private var sink: TeeAudioProcessor.AudioBufferSink? = null
        private var rate = 44100
        private var channels = 2
        private var encoding = C.ENCODING_PCM_16BIT
        @Synchronized fun attach(value: TeeAudioProcessor.AudioBufferSink?) {
            sink = value
            value?.flush(rate, channels, encoding)
        }
        @Synchronized override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
            rate = sampleRateHz
            channels = channelCount
            this.encoding = encoding
            sink?.flush(rate, channels, encoding)
        }
        @Synchronized override fun handleBuffer(buffer: ByteBuffer) { sink?.handleBuffer(buffer) }
    }
}
