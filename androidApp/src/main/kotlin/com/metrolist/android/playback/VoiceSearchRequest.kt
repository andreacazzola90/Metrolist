package com.metrolist.android.playback

import android.os.Bundle
import android.provider.MediaStore
import com.metrolist.shared.model.AlbumItem
import com.metrolist.shared.model.ArtistItem
import com.metrolist.shared.model.PlaylistItem
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.YTItem
import timber.log.Timber

internal enum class VoiceSearchFocus { ANY, SONG, ARTIST, ALBUM, PLAYLIST }

/** What a voice request should do with the resolved song. */
internal enum class VoiceSearchIntent { PLAY, PLAY_NEXT, ADD_TO_QUEUE }

internal data class VoiceSearchRequest(
    val query: String,
    val focus: VoiceSearchFocus = VoiceSearchFocus.ANY,
    val artist: String = "",
    val album: String = "",
    val title: String = "",
    val playlist: String = "",
    val intent: VoiceSearchIntent = VoiceSearchIntent.PLAY,
) {
    val matchQuery: String
        get() =
            when (focus) {
                VoiceSearchFocus.SONG -> title
                VoiceSearchFocus.ARTIST -> artist
                VoiceSearchFocus.ALBUM -> album
                VoiceSearchFocus.PLAYLIST -> playlist
                VoiceSearchFocus.ANY -> ""
            }.ifBlank { query }.trim()

    val searchQuery: String
        get() =
            listOf(matchQuery, artist.takeIf { focus == VoiceSearchFocus.SONG || focus == VoiceSearchFocus.ALBUM }.orEmpty())
                .filter(String::isNotBlank)
                .distinct()
                .joinToString(" ")

    fun <T : YTItem> bestMatch(candidates: List<T>): T? =
        candidates
            .mapNotNull { candidate ->
                val artists =
                    when (candidate) {
                        is SongItem -> candidate.artists.map { it.name }
                        is AlbumItem -> candidate.artists.map { it.name }
                        else -> emptyList()
                    }
                val correctType =
                    when (focus) {
                        VoiceSearchFocus.ANY -> {
                            candidate is SongItem || candidate is ArtistItem || candidate is AlbumItem ||
                                candidate is PlaylistItem
                        }

                        VoiceSearchFocus.SONG -> {
                            candidate is SongItem
                        }

                        VoiceSearchFocus.ARTIST -> {
                            candidate is ArtistItem
                        }

                        VoiceSearchFocus.ALBUM -> {
                            candidate is AlbumItem
                        }

                        VoiceSearchFocus.PLAYLIST -> {
                            candidate is PlaylistItem
                        }
                    }
                if (!correctType) return@mapNotNull null
                if (artist.isNotBlank() && focus in listOf(VoiceSearchFocus.SONG, VoiceSearchFocus.ALBUM) &&
                    artists.none { VoiceSearchMatcher.score(artist, it) >= VoiceSearchMatcher.STRONG_MATCH_THRESHOLD }
                ) {
                    return@mapNotNull null
                }
                if (focus == VoiceSearchFocus.SONG && album.isNotBlank() && candidate is SongItem &&
                    VoiceSearchMatcher.score(album, candidate.album?.name.orEmpty()) < VoiceSearchMatcher.STRONG_MATCH_THRESHOLD
                ) {
                    return@mapNotNull null
                }
                candidate to VoiceSearchMatcher.score(matchQuery, candidate.title, artists)
            }.filter { it.second >= VoiceSearchMatcher.STRONG_MATCH_THRESHOLD }
            .maxByOrNull { it.second }
            ?.first
}

@Suppress("DEPRECATION")
internal fun voiceSearchRequest(
    query: String,
    extras: Bundle?,
): VoiceSearchRequest {
    val title = extras?.getString(MediaStore.EXTRA_MEDIA_TITLE).orEmpty().trim()
    // The assistant may deliver the whole phrase ("aggiungi X come prossima su
    // Metrolist") as the search query; parse the intent out of it. When MediaStore
    // extras already carry title/artist, they stay authoritative for matching and
    // only the intent is taken from the phrase.
    val command = parseVoiceCommand(query.ifBlank { title })
    if (command.intent != VoiceSearchIntent.PLAY) {
        Timber.tag("VoiceSearch").i("Voice intent=%s subject=%s", command.intent, command.subject)
    }
    return VoiceSearchRequest(
        query = if (title.isBlank()) command.subject else query.trim(),
        intent = command.intent,
        focus =
            when (extras?.getString(MediaStore.EXTRA_MEDIA_FOCUS)) {
                MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE -> VoiceSearchFocus.ARTIST
                MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE -> VoiceSearchFocus.ALBUM
                MediaStore.Audio.Playlists.ENTRY_CONTENT_TYPE -> VoiceSearchFocus.PLAYLIST
                MediaStore.Audio.Media.ENTRY_CONTENT_TYPE -> VoiceSearchFocus.SONG
                else -> VoiceSearchFocus.ANY
            },
        artist = extras?.getString(MediaStore.EXTRA_MEDIA_ARTIST).orEmpty().trim(),
        album = extras?.getString(MediaStore.EXTRA_MEDIA_ALBUM).orEmpty().trim(),
        title = title,
        playlist = extras?.getString(MediaStore.EXTRA_MEDIA_PLAYLIST).orEmpty().trim(),
    )
}

internal data class VoiceCommand(
    val intent: VoiceSearchIntent,
    val subject: String,
)

private val APP_SUFFIX_REGEX = Regex("""(?i)\s+(?:su|in|con|tramite|on)\s+(?:metrolist|metro\s+list)\s*$""")
private val APP_PREFIX_REGEX = Regex("""(?i)^(?:su|in|on)\s+(?:metrolist|metro\s+list)[\s,:-]+""")

// Ordered: queue-next first, then add-to-queue, then plain play verbs. Patterns are
// anchored and require an explicit command phrase, so a bare title search (even one
// containing words like "prossima" or "coda") keeps the old play behavior.
private val PLAY_NEXT_PATTERNS =
    listOf(
        // "aggiungi/metti X in coda come prossima", "add X to the queue next"
        Regex("""(?i)^(?:aggiungi|metti|inserisci|add|put)\s+(.+?)\s+(?:in|alla|nella|to\s+the)\s+(?:coda|queue)\s+(?:come\s+)?(?:prossim[oa]|next)$"""),
        // "aggiungi/metti X come prossima", "queue X next", "play X next"
        Regex("""(?i)^(?:aggiungi|metti|inserisci|accoda|add|put|queue|play)\s+(.+?)\s+(?:come\s+)?(?:prossim[oa]|successiv[oa]|next)$"""),
        // "aggiungi come prossima X", "play next X"
        Regex("""(?i)^(?:aggiungi|metti|inserisci|play|queue)\s+(?:come\s+)?(?:prossim[oa]|successiv[oa]|next)\s+(.+)$"""),
        // "dopo questa metti X", "dopo questa X"
        Regex("""(?i)^dopo\s+(?:questa|questo|il\s+brano\s+corrente)\s+(?:metti|aggiungi|riproduci|suona|play\s+)?(.+)$"""),
        // "riproduci dopo X", "suona dopo X"
        Regex("""(?i)^(?:riproduci|suona)\s+dopo\s+(.+)$"""),
        // "riproduci X dopo (questa)", "metti X dopo"
        Regex("""(?i)^(?:riproduci|suona|metti|play)\s+(.+?)\s+dopo(?:\s+(?:questa|questo))?$"""),
    )

private val ADD_TO_QUEUE_PATTERNS =
    listOf(
        // "aggiungi/metti X in/alla/nella coda", "add X to the queue"
        Regex("""(?i)^(?:aggiungi|metti|inserisci|accoda|add|put|queue)\s+(.+?)\s+(?:in|alla|nella|a|to\s+the|to)\s+(?:coda|queue)$"""),
        // "aggiungi in coda X", "add to queue X"
        Regex("""(?i)^(?:aggiungi|metti|inserisci|add)\s+(?:in|alla|nella|to\s+the|to)\s+(?:coda|queue)\s+(.+)$"""),
        // "accoda X"
        Regex("""(?i)^accoda\s+(.+)$"""),
    )

private val PLAY_PATTERNS =
    listOf(
        // "riproduci/suona/ascolta/metti/play X", "fai partire X"
        Regex("""(?i)^(?:riproduci|suona|ascolta|metti|avvia|play|fai\s+partire)\s+(.+)$"""),
    )

/**
 * Splits a delivered voice phrase into intent + subject ("Verticale di faccianuvola").
 * Anything that is not an explicit command phrase is a plain play search, unchanged.
 */
internal fun parseVoiceCommand(rawQuery: String): VoiceCommand {
    var phrase = rawQuery.trim().trimEnd('.', '!', '?', ',').trim()
    phrase = APP_PREFIX_REGEX.replace(phrase, "").trim()
    phrase = APP_SUFFIX_REGEX.replace(phrase, "").trim().trimEnd('.', '!', '?', ',').trim()
    if (phrase.isBlank()) return VoiceCommand(VoiceSearchIntent.PLAY, phrase)

    for (pattern in PLAY_NEXT_PATTERNS) {
        pattern.matchEntire(phrase)?.let { match ->
            val subject = match.groupValues[1].trim()
            if (subject.isNotBlank()) return VoiceCommand(VoiceSearchIntent.PLAY_NEXT, subject)
        }
    }
    for (pattern in ADD_TO_QUEUE_PATTERNS) {
        pattern.matchEntire(phrase)?.let { match ->
            val subject = match.groupValues[1].trim()
            if (subject.isNotBlank()) return VoiceCommand(VoiceSearchIntent.ADD_TO_QUEUE, subject)
        }
    }
    for (pattern in PLAY_PATTERNS) {
        pattern.matchEntire(phrase)?.let { match ->
            val subject = match.groupValues[1].trim()
            if (subject.isNotBlank()) return VoiceCommand(VoiceSearchIntent.PLAY, subject)
        }
    }
    return VoiceCommand(VoiceSearchIntent.PLAY, phrase)
}

internal fun isVoiceSearchController(
    packageName: String,
    verified: Boolean,
    assistantPackages: Set<String>,
): Boolean = verified && packageName in assistantPackages
