package com.chaya.app.torrent

import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.swig.settings_pack
import java.io.Closeable
import java.io.File

/**
 * Somebody sharing [content] (a file, or a folder of them) as a torrent, on this computer or phone alone: the link names the
 * address, so nothing is asked of the internet. [bytesASecond] slows the sharing down; 0 is as fast as it goes.
 */
class Sharer(private val content: File, bytesASecond: Int = 0) : Closeable {
    private val session: SessionManager
    private val torrent: TorrentInfo
    val magnet: String

    init {
        torrent = TorrentInfo.bdecode(TorrentBuilder().path(content).pieceSize(16 * 1024).generate().entry().bencode())
        session = SessionManager()
        session.start(
            SessionParams(
                SettingsPack().apply {
                    listenInterfaces("127.0.0.1:0")
                    isEnableDht = false
                    isEnableLsd = false
                    webtorrentStunServer = ""
                    setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false)
                    setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false)
                    setBoolean(settings_pack.bool_types.allow_multiple_connections_per_ip.swigValue(), true)
                },
            ),
        )
        session.download(torrent, content.parentFile)
        // Asked any sooner it turns the other away, who tries again only much later
        generateSequence { Thread.sleep(20); session.find(torrent.infoHash())?.status(true)?.isSeeding }.first { it }
        // The session's own limit leaves out whoever is near
        session.find(torrent.infoHash()).setUploadLimit(bytesASecond)
        val port = session.swig().listen_port()
        magnet = "magnet:?xt=urn:btih:${torrent.infoHash().toHex()}&dn=${content.name}&x.pe=127.0.0.1:$port"
    }

    /** How many are connected to it now. */
    val peers: Int get() = session.find(torrent.infoHash())?.status()?.numPeers() ?: 0

    /** What it was given by those it shares with. */
    val given: Long get() = session.stats().totalDownload()

    override fun close() = session.stop()
}
