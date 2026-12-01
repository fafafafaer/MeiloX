package com.ljyh.mei.playback

import androidx.media3.common.Player
import com.hchen.superlyricapi.Publisher
import com.hchen.superlyricapi.SuperLyric
import com.hchen.superlyricapi.model.Line
import com.hchen.superlyricapi.model.Lyric
import com.hchen.superlyricapi.model.Word
import io.github.proify.lyricon.lyric.model.RichLyricLine
import io.github.proify.lyricon.lyric.model.Song
import timber.log.Timber

/**
 * Publishes the complete lyric timeline through SuperLyricApi 4.x ("full payload" contract).
 *
 * The 3.x contract only carried the current line, so every line gap, instrumental section and
 * track change had to be expressed as `sendStop`. SuperLyric treats a stop as "publisher gone"
 * and clears the lyric surface, which made the receiver blank between lines. The 4.x contract
 * hands over the whole timeline once; the module keeps its own playback clock from the app's
 * media session and advances lines (including gaps) without further packets.
 */
internal class SuperLyricPublisher(private val player: Player) {
    private var song: Song? = null
    private var album: String? = null
    private var displayTranslation = true
    private var displayRoma = true
    private var publishedKey: String? = null
    private var reportedFailure = false

    fun setSong(song: Song?, album: String?, translation: Boolean, roma: Boolean) {
        this.song = song
        this.album = album
        displayTranslation = translation
        displayRoma = roma
        publishedKey = null
        publish(force = true)
    }

    /** The module owns the clock in full-payload mode; only retry a publish that never landed. */
    fun syncPlayback() {
        if (publishedKey == null) publish(force = true)
    }

    fun stop() {
        song = null
        album = null
        publishedKey = null
        clearRemote()
    }

    private fun publish(force: Boolean) {
        val current = song
        if (current == null) {
            if (force) clearRemote()
            return
        }
        if (player.currentMediaItem?.mediaId != current.id) return
        val lyric = current.toSuperLyric(album, displayTranslation, displayRoma)
        if (lyric == null) {
            // Pure music or an empty/loading timeline: clear once instead of stopping per line.
            if (force) clearRemote()
            return
        }
        val key = lyric.publishKey(album, displayTranslation, displayRoma)
        if (!force && key == publishedKey) return
        callApi {
            if (!SuperLyric.isAvailable()) return@callApi
            val publisher = SuperLyric.publisher()
            var result = publisher.publish(lyric)
            if (result == Publisher.PublishResult.PAYLOAD_TOO_LARGE) {
                // Word timings are optional; drop them before giving up on the timeline.
                result = publisher.publish(lyric.withoutWords())
            }
            when (result) {
                Publisher.PublishResult.OK -> publishedKey = key
                Publisher.PublishResult.SERVICE_UNAVAILABLE -> Unit
                else -> Timber.w("SuperLyricApi publish rejected: %s", result.name)
            }
        }
    }

    private fun clearRemote() {
        callApi {
            if (SuperLyric.isAvailable()) SuperLyric.publisher().clear()
        }
    }

    private inline fun callApi(block: () -> Unit) {
        try {
            block()
        } catch (error: Exception) {
            reportFailure(error)
        } catch (error: LinkageError) {
            // Missing platform API access must not interrupt the playback service.
            reportFailure(error)
        }
    }

    private fun reportFailure(error: Throwable) {
        publishedKey = null
        if (!reportedFailure) {
            reportedFailure = true
            Timber.w(error, "SuperLyricApi publication failed")
        }
    }
}

private fun Song.toSuperLyric(album: String?, translation: Boolean, roma: Boolean): Lyric? {
    val title = name.orEmpty()
    if (title.isBlank()) return null
    val lines = lyrics.orEmpty()
        .mapNotNull { it.toSuperLyricLine(translation, roma) }
        .sortedBy { it.start }
    if (lines.isEmpty()) return null
    return Lyric(
        id.orEmpty(),
        title,
        artist.orEmpty(),
        album.orEmpty(),
        duration.coerceAtLeast(0L),
        lines,
    )
}

private fun RichLyricLine.toSuperLyricLine(translation: Boolean, roma: Boolean): Line? {
    val content = text.orEmpty()
    if (content.isBlank()) return null
    val start = begin.coerceAtLeast(0L)
    val end = end.coerceAtLeast(start + 1L)
    val wordTimings = words.orEmpty().mapNotNull { word ->
        val wordText = word.text.orEmpty()
        if (wordText.isEmpty()) return@mapNotNull null
        val wordStart = word.begin.coerceIn(start, end - 1L)
        val wordEnd = word.end.coerceIn(wordStart + 1L, end)
        Word(wordText, wordStart, wordEnd)
    }.takeIf { it.isNotEmpty() }
    val translationText = when {
        translation && !this.translation.isNullOrBlank() -> this.translation
        // SuperLyricApi 4.x has no secondary slot; keep the backing line visible as a second text.
        roma && !secondary.isNullOrBlank() -> secondary
        else -> null
    }
    val phoneticText = if (roma) this.roma?.takeIf { it.isNotBlank() } else null
    return Line(content, start, end, wordTimings, translationText, phoneticText)
}

private fun Lyric.withoutWords(): Lyric = Lyric(
    id,
    title,
    artist,
    album,
    duration,
    lines.map { Line(it.text, it.start, it.end, null, it.translation, it.phonetic) },
)

private fun Lyric.publishKey(album: String?, translation: Boolean, roma: Boolean): String =
    buildString {
        append(id).append('|').append(title).append('|').append(artist).append('|')
        append(album).append('|').append(duration).append('|').append(lines.size).append('|')
        append(lines.firstOrNull()?.start).append('|').append(lines.lastOrNull()?.end).append('|')
        append(translation).append('|').append(roma)
        lines.forEach { line ->
            append('|').append(line.start).append(':').append(line.end).append(':').append(line.text)
        }
    }
