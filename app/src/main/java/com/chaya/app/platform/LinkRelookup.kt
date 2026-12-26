package com.chaya.app.platform

import com.chaya.app.download.FreshTrack
import com.chaya.app.download.FreshTracks
import com.chaya.app.download.LookupSource
import com.chaya.app.download.Mp4Merger
import com.chaya.app.download.Relookup
import com.chaya.app.download.TrackIdentity
import kotlinx.coroutines.CancellationException

/** What tells this format from another when its link is looked up again; see [TrackIdentity]. */
fun PlatformFormat.identity(): TrackIdentity =
    TrackIdentity(formatId = formatId, exactSize = exactSize, version = TrackIdentity.versionOf(url))

/** The [Relookup] that asks the engine about a download's link again, with the sign-in only if the first lookup used it. */
class LinkRelookup(
    private val finder: LinkFinder,
    private val signIn: SignIn = SignIn.None,
    private val matcher: (String) -> PlatformMatch? = PlatformMatcher::match,
    private val canJoin: (PlatformFormat) -> Boolean = { Mp4Merger.canJoinPicture(it.videoCodec) },
) : Relookup {

    override suspend fun find(source: LookupSource, wantSound: Boolean): FreshTracks? =
        lookUp(source)?.let { pick(it, source, wantSound) }

    override suspend fun findStream(source: LookupSource): FreshTracks? =
        lookUp(source)?.let { pick(it, source, wantSound = false, wantStream = true) }

    private suspend fun lookUp(source: LookupSource): PlatformMedia? {
        val cookies = if (source.usedSignIn) matcher(source.url)?.let { signIn.cookieFile(it.platform) } else null
        return try {
            // Found in the page itself, it is there again
            finder.findOnPage(source.url, cookies)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } finally {
            cookies?.delete()
        }
    }

    /**
     * The same format by its id; the same choice by its label only when the first lookup had no ids to go by. A plain
     * file is only ever replaced by a plain file, and a stream ([wantStream]) by a stream: what fetches the one can't
     * read the other.
     */
    internal fun pick(
        media: PlatformMedia,
        source: LookupSource,
        wantSound: Boolean,
        wantStream: Boolean = false,
    ): FreshTracks? {
        val audioOnly = !wantSound && source.choice == AUDIO_ONLY_CHOICE
        val pictureId = source.picture.formatId
        val soundId = source.sound?.formatId
        if (pictureId != null && (!wantSound || soundId != null)) {
            val picture = media.formats.firstOrNull {
                it.formatId == pictureId && it.isDirectFile != wantStream && it.isAudioOnly == audioOnly
            } ?: return null
            val sound = if (wantSound) {
                media.formats.firstOrNull {
                    it.formatId == soundId && it.isDirectFile && it.isAudioOnly
                } ?: return null
            } else {
                null
            }
            return FreshTracks(picture.toFresh(), sound?.toFresh())
        }
        val label = source.choice ?: return null
        if (label.startsWith(ITEM_PREFIX)) {
            val item = label.removePrefix(ITEM_PREFIX).toIntOrNull()?.let { media.items.getOrNull(it) } ?: return null
            val identity = TrackIdentity(version = TrackIdentity.versionOf(item.url))
            return FreshTracks(FreshTrack(item.url, item.headers, identity), null)
        }
        val choices = FormatSelector.choices(media, canJoin)
        // The label as it was; failing that (a download kept from before ids, with no frame rate in its label) the
        // same picture size.
        val choice = choices.firstOrNull { it.label == label }
            ?: choices.firstOrNull { !it.isAudioOnly && it.quality?.let { q -> "${q}p" } == label }
            ?: return null
        val sound = choice.audioToMerge
        if ((sound != null) != wantSound) return null
        if (choice.file.isDirectFile == wantStream || choice.file.isAudioOnly != audioOnly) return null
        if (sound != null && (!sound.isDirectFile || !sound.isAudioOnly)) return null
        return FreshTracks(choice.file.toFresh(), sound?.toFresh())
    }

    private fun PlatformFormat.toFresh() = FreshTrack(url, headers, identity())

    companion object {
        /** The [LookupSource.choice] of the item at [index] (from 0) of a post. */
        fun itemChoice(index: Int) = "$ITEM_PREFIX$index"
        private const val ITEM_PREFIX = "item:"
        private const val AUDIO_ONLY_CHOICE = "Audio only"
    }
}
