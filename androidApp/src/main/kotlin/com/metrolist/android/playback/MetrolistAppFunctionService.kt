/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Gemini App Functions (Android 16+): exposes MetroList playback as on-device tools
 * that Gemini can discover and call. The functions talk to MusicService through a
 * MediaBrowser, so all search and queue resolution stays in MusicService (the same
 * pipeline the voice search in Android Auto uses). No repository is accessed here.
 *
 * KSP generates the concrete service (MetrolistAppFunctionService) and the XML schema
 * from the entry point below; declare the generated service in AndroidManifest.xml.
 * Gemini can only call these functions once the app is registered as a Connected App
 * (Connected Apps Platform developer preview) — see FORK_CHANGES.md.
 */

package com.metrolist.android.playback

import android.content.ComponentName
import android.os.Build
import android.os.Bundle
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.appfunctions.AppFunctionDeclaration
import androidx.appfunctions.AppFunctionElementNotFoundException
import androidx.appfunctions.AppFunctionInvalidArgumentException
import androidx.appfunctions.AppFunctionSerializable
import androidx.appfunctions.AppFunctionService
import androidx.appfunctions.AppFunctionServiceEntryPoint
import androidx.media3.common.MediaMetadata
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import com.metrolist.android.R
import com.metrolist.android.constants.MediaSessionConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/** The outcome of a playback action, read back to the agent. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class GeminiActionResult(
    /** Whether the requested action was performed. */
    val ok: Boolean,
    /** A short human-readable summary of what happened. */
    val message: String,
)

/** Artists matching a search query. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class ArtistSearchResult(
    /** The query that was searched for. */
    val query: String,
    /** Matching artist names, best match first. */
    val artists: List<String>,
)

/** The currently playing track, if any. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class NowPlayingResult(
    /** Title of the current track, empty when nothing is playing. */
    val title: String,
    /** Artist of the current track, empty when unknown. */
    val artist: String,
    /** Whether playback is currently running. */
    val isPlaying: Boolean,
)

@RequiresApi(Build.VERSION_CODES.BAKLAVA)
@AppFunctionServiceEntryPoint(
    serviceName = "MetrolistAppFunctionService",
    appFunctionXmlFileName = "metrolist_app_functions",
)
abstract class BaseMetrolistAppFunctionService : AppFunctionService() {

    /**
     * Search for artists by name, in the local library and on YouTube Music.
     *
     * @param query The artist name to search for, for example "Faccia Nuvola".
     * @return The matching artist names.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun searchArtists(query: String): ArtistSearchResult =
        withBrowser { browser ->
            val trimmed = query.trim()
            if (trimmed.isEmpty()) {
                throw AppFunctionInvalidArgumentException(str(R.string.appfunction_missing_artist))
            }
            val result = browser.getSearchResult(trimmed, 0, SEARCH_PAGE_SIZE, null).await()
            if (result.resultCode != LibraryResult.RESULT_SUCCESS) {
                throw AppFunctionElementNotFoundException(str(R.string.appfunction_artist_not_found, trimmed))
            }
            val artists =
                result.value
                    .orEmpty()
                    .filter { it.mediaMetadata.mediaType == MediaMetadata.MEDIA_TYPE_ARTIST }
                    .mapNotNull { it.mediaMetadata.title?.toString() }
                    .distinct()
            ArtistSearchResult(query = trimmed, artists = artists)
        }

    /**
     * Play an artist: start a radio / queue of that artist's songs.
     *
     * @param artist The artist name, for example "Faccia Nuvola".
     * @return Whether playback started.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun playArtist(artist: String): GeminiActionResult =
        withBrowser { browser ->
            val name = artist.trim()
            if (name.isEmpty()) {
                throw AppFunctionInvalidArgumentException(str(R.string.appfunction_missing_artist))
            }
            val args = Bundle().apply { putString(MediaSessionConstants.EXTRA_ARG_ARTIST, name) }
            val result = sendCommand(browser, MediaSessionConstants.ACTION_PLAY_ARTIST, args)
            if (result.resultCode != SessionResult.RESULT_SUCCESS) {
                throw AppFunctionElementNotFoundException(str(R.string.appfunction_artist_not_found, name))
            }
            GeminiActionResult(ok = true, message = str(R.string.appfunction_playing_artist, name))
        }

    /**
     * Play a specific song. The title and the artist are separate parameters: keep them
     * separate so songs with the same title by different artists are not confused.
     *
     * @param title The song title, for example "Verticale".
     * @param artist The artist name, for example "Faccia Nuvola". Omit it when unknown.
     * @return Whether playback started.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun playSong(
        title: String,
        artist: String? = null,
    ): GeminiActionResult =
        withBrowser { browser ->
            val songTitle = title.trim()
            if (songTitle.isEmpty()) {
                throw AppFunctionInvalidArgumentException(str(R.string.appfunction_missing_title))
            }
            val songArtist = artist?.trim().orEmpty()
            val args =
                Bundle().apply {
                    putString(MediaSessionConstants.EXTRA_ARG_TITLE, songTitle)
                    putString(MediaSessionConstants.EXTRA_ARG_ARTIST, songArtist)
                }
            val result = sendCommand(browser, MediaSessionConstants.ACTION_PLAY_SONG, args)
            if (result.resultCode != SessionResult.RESULT_SUCCESS) {
                throw AppFunctionElementNotFoundException(str(R.string.appfunction_song_not_found, songTitle))
            }
            val message =
                if (songArtist.isEmpty()) {
                    str(R.string.appfunction_playing_song_no_artist, songTitle)
                } else {
                    str(R.string.appfunction_playing_song, songTitle, songArtist)
                }
            GeminiActionResult(ok = true, message = message)
        }

    /**
     * Queue a specific song to play next, right after the current track, without
     * interrupting it. The title and the artist are separate parameters: keep them
     * separate so songs with the same title by different artists are not confused.
     *
     * @param title The song title, for example "Verticale".
     * @param artist The artist name, for example "Faccia Nuvola". Omit it when unknown.
     * @return Whether the song was queued to play next.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun queueSongNext(
        title: String,
        artist: String? = null,
    ): GeminiActionResult =
        withBrowser { browser ->
            val songTitle = title.trim()
            if (songTitle.isEmpty()) {
                throw AppFunctionInvalidArgumentException(str(R.string.appfunction_missing_title))
            }
            val songArtist = artist?.trim().orEmpty()
            val args =
                Bundle().apply {
                    putString(MediaSessionConstants.EXTRA_ARG_TITLE, songTitle)
                    putString(MediaSessionConstants.EXTRA_ARG_ARTIST, songArtist)
                }
            val result = sendCommand(browser, MediaSessionConstants.ACTION_QUEUE_SONG_NEXT, args)
            if (result.resultCode != SessionResult.RESULT_SUCCESS) {
                throw AppFunctionElementNotFoundException(str(R.string.appfunction_song_not_found, songTitle))
            }
            val message =
                if (songArtist.isEmpty()) {
                    str(R.string.appfunction_queued_next_no_artist, songTitle)
                } else {
                    str(R.string.appfunction_queued_next, songTitle, songArtist)
                }
            GeminiActionResult(ok = true, message = message)
        }

    /**
     * Pause the current playback.
     *
     * @return Whether playback was paused.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun pausePlayback(): GeminiActionResult =
        withBrowser { browser ->
            browser.pause()
            GeminiActionResult(ok = true, message = str(R.string.appfunction_paused))
        }

    /**
     * Resume the current playback.
     *
     * @return Whether playback was resumed.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun resumePlayback(): GeminiActionResult =
        withBrowser { browser ->
            browser.play()
            GeminiActionResult(ok = true, message = str(R.string.appfunction_resumed))
        }

    /**
     * Skip to the next track in the queue.
     *
     * @return Whether the player skipped forward.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun playNextTrack(): GeminiActionResult =
        withBrowser { browser ->
            browser.seekToNextMediaItem()
            GeminiActionResult(ok = true, message = str(R.string.appfunction_next_track))
        }

    /**
     * Go back to the previous track in the queue.
     *
     * @return Whether the player skipped back.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun playPreviousTrack(): GeminiActionResult =
        withBrowser { browser ->
            browser.seekToPreviousMediaItem()
            GeminiActionResult(ok = true, message = str(R.string.appfunction_previous_track))
        }

    /**
     * Report what is currently playing, if anything.
     *
     * @return The current track and whether it is playing.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun getNowPlaying(): NowPlayingResult =
        withBrowser { browser ->
            val metadata = browser.currentMediaItem?.mediaMetadata
            NowPlayingResult(
                title = metadata?.title?.toString().orEmpty(),
                artist = metadata?.artist?.toString().orEmpty(),
                isPlaying = browser.isPlaying,
            )
        }

    private suspend fun sendCommand(
        browser: MediaBrowser,
        action: String,
        args: Bundle,
    ): SessionResult {
        val result = browser.sendCustomCommand(SessionCommand(action, Bundle.EMPTY), args).await()
        Timber.tag(TAG).d("AppFunction custom command %s -> %d", action, result.resultCode)
        return result
    }

    private fun str(
        @StringRes resId: Int,
        vararg args: Any,
    ): String = applicationContext.getString(resId, *args)

    // MediaBrowser callbacks need a Looper, so the connection runs on the main thread;
    // the calls themselves are asynchronous and never block it.
    private suspend fun <T> withBrowser(block: suspend (MediaBrowser) -> T): T =
        withContext(Dispatchers.Main) {
            val future =
                MediaBrowser
                    .Builder(
                        applicationContext,
                        SessionToken(applicationContext, ComponentName(applicationContext, MusicService::class.java)),
                    ).buildAsync()
            val browser =
                try {
                    withTimeoutOrNull(BROWSER_TIMEOUT_MS) { future.await() }
                } catch (error: CancellationException) {
                    MediaBrowser.releaseFuture(future)
                    throw error
                } catch (error: Exception) {
                    MediaBrowser.releaseFuture(future)
                    throw AppFunctionElementNotFoundException(str(R.string.appfunction_service_unavailable))
                }
            if (browser == null) {
                MediaBrowser.releaseFuture(future)
                throw AppFunctionElementNotFoundException(str(R.string.appfunction_service_unavailable))
            }
            try {
                block(browser)
            } finally {
                MediaBrowser.releaseFuture(future)
            }
        }

    private companion object {
        const val TAG = "MetrolistAppFunctions"
        const val BROWSER_TIMEOUT_MS = 15_000L
        const val SEARCH_PAGE_SIZE = 50
    }
}
