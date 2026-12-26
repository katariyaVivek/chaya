package com.chaya.app.torrent

import java.io.File

/** The torrent library for this computer, which is in a JAR of the tests, taken out where Java can load it. */
object NativeLibrary {
    private val loaded by lazy {
        val name = "lib/x86_64/libtorrent4j.so"
        val file = File.createTempFile("torrent4j", ".so").apply { deleteOnExit() }
        checkNotNull(javaClass.classLoader?.getResourceAsStream(name)) { "$name is not on the class path" }
            .use { from -> file.outputStream().use(from::copyTo) }
        System.setProperty("libtorrent4j.jni.path", file.absolutePath)
    }

    fun load() = loaded
}
