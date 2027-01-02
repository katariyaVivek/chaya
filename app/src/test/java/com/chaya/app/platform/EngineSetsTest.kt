package com.chaya.app.platform

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/** Which copy of the engine is used at a start, and when a copy from PyPI stops being trusted. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EngineSetsTest {

    private lateinit var dir: File
    private val bundled = mapOf("yt-dlp" to "2026.8.19", "yt-dlp-ejs" to "0.8.0", "gallery-dl" to "1.32.16")

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("engine-sets").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun sets() = EngineSets(dir, bundled)

    /**
     * Python as EngineSets sees it: which files are on sys.path, and a self-test that reports the versions in the
     * names of those files (`yt-dlp-2026.9.1.zip`), or the app's own where none is used.
     */
    private class FakePython(val bundled: Map<String, String>) : EngineRuntime {
        val calls = mutableListOf<String>()
        var inUse: List<File> = emptyList()
        var broken: (List<File>) -> Boolean = { false }
        var duringCheck: () -> Unit = {}

        override fun use(files: List<File>) {
            calls += "use " + files.joinToString(",") { it.name }
            inUse = files
        }

        override fun drop() {
            calls += "drop"
            inUse = emptyList()
        }

        override fun status(): String {
            calls += "status"
            duringCheck()
            if (broken(inUse)) throw RuntimeException("ImportError: broken on purpose\nmore lines")
            val versions = bundled.toMutableMap()
            inUse.forEach { versions[it.name.substringBeforeLast('-')] = it.name.substringAfterLast('-').removeSuffix(".zip") }
            return JSONObject().apply {
                ENGINE_PACKAGES.forEach { put(it.module, versions[it.name]) }
                put("provider_registered", true)
                put("post_links_known", true)
            }.toString()
        }
    }

    /** A set fetched from PyPI: its compiled packages written into the engine folder. */
    private fun fetched(sets: EngineSets, addedAt: Long, vararg versions: Pair<String, String>): EngineSets.EngineSet {
        val files = versions.associate { (name, version) -> name to "$name-$version.zip" }
        files.values.forEach { File(dir, it).writeText("compiled") }
        val set = EngineSets.EngineSet(bundled + versions, files, addedAt, EngineSets.Status.NEW)
        sets.add(set)
        return set
    }

    @Test
    fun `with nothing fetched, the copy in the app is used`() {
        val python = FakePython(bundled)

        assertNull(sets().activate(python))
        assertEquals(emptyList<String>(), python.calls)
    }

    @Test
    fun `a new set is checked at the first start and trusted once its versions are reported`() {
        val sets = sets()
        val set = fetched(sets, 1, "yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1")
        val python = FakePython(bundled)

        val active = sets.activate(python)!!

        assertEquals(set.id, active.id)
        assertEquals(EngineSets.Status.TRUSTED, active.status)
        assertEquals(listOf("use yt-dlp-2026.9.1.zip,yt-dlp-ejs-0.8.1.zip", "status"), python.calls)
        // The next start uses it without checking again.
        val next = FakePython(bundled)
        assertEquals(set.id, sets().activate(next)!!.id)
        assertEquals(listOf("use yt-dlp-2026.9.1.zip,yt-dlp-ejs-0.8.1.zip"), next.calls)
    }

    @Test
    fun `a new set that fails its check is dropped, skipped, and the last good set is used`() {
        fetched(sets(), 1, "yt-dlp" to "2026.9.1").also { sets().activate(FakePython(bundled)) }
        val sets = sets()
        val bad = fetched(sets, 2, "yt-dlp" to "2026.9.20")
        val python = FakePython(bundled).apply { broken = { files -> files.any { "2026.9.20" in it.name } } }

        val active = sets.activate(python)!!

        assertEquals("2026.9.1", active.versions["yt-dlp"])
        assertEquals(listOf("use yt-dlp-2026.9.20.zip", "status", "drop", "use yt-dlp-2026.9.1.zip"), python.calls)
        assertTrue(sets.isSkipped(bad.versions))
        assertFalse(File(dir, "yt-dlp-2026.9.20.zip").exists())
        assertTrue(sets.status.value.note!!.contains("failed its check"))
        assertTrue(sets.status.value.note!!.contains("broken on purpose"))
    }

    @Test
    fun `a set that reports other versions than its own is not trusted`() {
        val sets = sets()
        fetched(sets, 1, "gallery-dl" to "1.33.0")
        val python = object : EngineRuntime {
            override fun use(files: List<File>) {}
            override fun drop() {}
            // The files were not what got imported: the app's copy answered.
            override fun status() = FakePython(bundled).status()
        }

        assertNull(sets.activate(python))
        assertTrue(sets.status.value.note!!.contains("gallery-dl reported 1.32.16 instead of 1.33.0"))
    }

    @Test
    fun `a set whose check never finished, because the app died, is not used again`() {
        val sets = sets()
        val set = fetched(sets, 1, "yt-dlp" to "2026.9.1")
        val state = File(dir, "state.json")
        var onDiskDuringCheck = ""
        val python = FakePython(bundled).apply { duringCheck = { onDiskDuringCheck = state.readText() } }
        sets.activate(python)
        // The app dies during the check: the next start finds what was on disk then.
        state.writeText(onDiskDuringCheck)

        val next = FakePython(bundled)
        val restarted = sets()

        assertNull(restarted.activate(next))
        assertTrue(restarted.isSkipped(set.versions))
        assertEquals(emptyList<String>(), next.calls)
    }

    @Test
    fun `two engine failures in a row skip a set from the next start, and a success in between resets the count`() {
        fetched(sets(), 1, "yt-dlp" to "2026.9.1").also { sets().activate(FakePython(bundled)) }
        fetched(sets(), 2, "yt-dlp" to "2026.9.20").also { sets().activate(FakePython(bundled)) }

        val sets = sets()
        assertEquals("2026.9.20", sets.activate(FakePython(bundled))!!.versions["yt-dlp"])
        sets.runFinished(engineFailed = true)
        sets.runFinished(engineFailed = false)
        sets.runFinished(engineFailed = true)
        assertEquals("2026.9.20", sets().activate(FakePython(bundled))!!.versions["yt-dlp"])

        val again = sets()
        again.activate(FakePython(bundled))
        again.runFinished(engineFailed = true)
        again.runFinished(engineFailed = true)
        // Still in use until the app starts again: modules cannot be swapped under a running engine.
        assertTrue(File(dir, "yt-dlp-2026.9.20.zip").exists())

        val next = sets()
        assertEquals("2026.9.1", next.activate(FakePython(bundled))!!.versions["yt-dlp"])
        assertFalse(File(dir, "yt-dlp-2026.9.20.zip").exists())
    }

    @Test
    fun `failures of the app's own copy are not counted against anything`() {
        val sets = sets()
        sets.activate(FakePython(bundled))
        repeat(3) { sets.runFinished(engineFailed = true) }

        assertEquals(null, sets.status.value.note)
    }

    @Test
    fun `with updates turned off, the copy in the app is used`() {
        fetched(sets(), 1, "yt-dlp" to "2026.9.1").also { sets().activate(FakePython(bundled)) }
        sets().setUpdatesOn(false)
        val python = FakePython(bundled)

        val sets = sets()
        assertNull(sets.activate(python))
        assertEquals(emptyList<String>(), python.calls)
        assertFalse(sets.status.value.updatesOn)
        assertTrue(sets.status.value.fromApp)
    }

    @Test
    fun `a set whose files are gone is forgotten`() {
        val sets = sets()
        fetched(sets, 1, "yt-dlp" to "2026.9.1")
        File(dir, "yt-dlp-2026.9.1.zip").delete()

        assertNull(sets.activate(FakePython(bundled)))
        assertNull(sets.newest())
    }

    @Test
    fun `the last two good sets are kept and older ones deleted`() {
        for ((i, version) in listOf("2026.9.1", "2026.9.20", "2026.10.5").withIndex()) {
            fetched(sets(), i + 1L, "yt-dlp" to version, "gallery-dl" to "1.33.0")
            sets().activate(FakePython(bundled))
        }

        assertFalse(File(dir, "yt-dlp-2026.9.1.zip").exists())
        assertTrue(File(dir, "yt-dlp-2026.9.20.zip").exists())
        assertTrue(File(dir, "yt-dlp-2026.10.5.zip").exists())
        // Shared by the sets kept, so kept too.
        assertTrue(File(dir, "gallery-dl-1.33.0.zip").exists())
    }

    @Test
    fun `a newer set waiting for the next start shows as waiting`() {
        val sets = sets()
        sets.activate(FakePython(bundled))
        fetched(sets, 1, "yt-dlp" to "2026.9.1")

        val status = sets.status.value
        assertTrue(status.fromApp)
        assertTrue(status.started)
        assertEquals("2026.9.1", status.waiting!!["yt-dlp"])
        assertEquals(bundled, status.versions)
    }

    @Test
    fun `an unreadable state starts again from the copy in the app`() {
        fetched(sets(), 1, "yt-dlp" to "2026.9.1")
        File(dir, "state.json").writeText("{ not json")

        val sets = sets()
        assertNull(sets.activate(FakePython(bundled)))
        assertFalse(File(dir, "yt-dlp-2026.9.1.zip").exists())
    }

    @Test
    fun `the app's pins are read from BuildConfig's form`() {
        assertEquals(bundled, EngineSets.parsePins("yt-dlp==2026.8.19,yt-dlp-ejs==0.8.0,gallery-dl==1.32.16"))
    }

    @Test
    fun `statusOf before activate after APK upgrade bumps bundled shows fromApp and new bundled versions`() {
        val oldSets = EngineSets(dir, bundled, pythonVersion = "3.13", appVersionCode = 1)
        fetched(oldSets, 1, "yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1")
        oldSets.activate(FakePython(bundled))
        oldSets.recordCheck(now = 5000L, seen = emptyMap(), note = "Checked")

        val upgradedBundled = mapOf("yt-dlp" to "2026.12.12", "yt-dlp-ejs" to "0.9.0", "gallery-dl" to "1.32.22")
        val upgraded = EngineSets(dir, upgradedBundled, pythonVersion = "3.13", appVersionCode = 2)

        val status = upgraded.status.value
        assertTrue(status.fromApp)
        assertFalse(status.started)
        assertEquals(upgradedBundled, status.versions)
        assertNull(status.waiting)
        assertNull(status.checkedAt)
        assertFalse(File(dir, "yt-dlp-2026.9.1.zip").exists())
        assertFalse(File(dir, "yt-dlp-ejs-0.8.1.zip").exists())
    }

    @Test
    fun `activate after APK upgrade drops older full overlays and partial overlays and deletes their zips`() {
        // 1. Full overlay older than new bundled
        val oldSets = EngineSets(dir, bundled, pythonVersion = "3.13", appVersionCode = 1)
        fetched(oldSets, 1, "yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1", "gallery-dl" to "1.32.20")
        oldSets.activate(FakePython(bundled))
        oldSets.recordTry(4000L)
        oldSets.recordCheck(5000L, emptyMap(), null)

        val newerBundled = mapOf("yt-dlp" to "2026.12.12", "yt-dlp-ejs" to "0.9.0", "gallery-dl" to "1.32.22")
        val upgraded = EngineSets(dir, newerBundled, pythonVersion = "3.13", appVersionCode = 2)
        val python = FakePython(newerBundled)
        assertNull(upgraded.activate(python))
        assertEquals(emptyList<String>(), python.calls)
        assertFalse(File(dir, "yt-dlp-2026.9.1.zip").exists())
        assertFalse(File(dir, "yt-dlp-ejs-0.8.1.zip").exists())
        assertFalse(File(dir, "gallery-dl-1.32.20.zip").exists())
        assertEquals(0L, upgraded.checkedAt())
        assertEquals(0L, upgraded.triedAt())

        // 2. Partial overlay where only gallery-dl was overlaid, then APK bumps yt-dlp
        val oldSets2 = EngineSets(dir, bundled, pythonVersion = "3.13", appVersionCode = 1)
        fetched(oldSets2, 2, "gallery-dl" to "1.33.0")
        oldSets2.activate(FakePython(bundled))
        assertTrue(File(dir, "gallery-dl-1.33.0.zip").exists())

        val ytDlpOnlyBump = bundled + ("yt-dlp" to "2026.12.12") + ("yt-dlp-ejs" to "0.9.0")
        val upgraded2 = EngineSets(dir, ytDlpOnlyBump, pythonVersion = "3.13", appVersionCode = 2)
        val python2 = FakePython(ytDlpOnlyBump)
        assertNull(upgraded2.activate(python2))
        assertEquals(emptyList<String>(), python2.calls)
        assertFalse(File(dir, "gallery-dl-1.33.0.zip").exists())

        // 3. Partial overlay where only yt-dlp was overlaid, then APK bumps gallery-dl
        val oldSets3 = EngineSets(dir, bundled, pythonVersion = "3.13", appVersionCode = 1)
        fetched(oldSets3, 3, "yt-dlp" to "2026.9.1")
        oldSets3.activate(FakePython(bundled))
        assertTrue(File(dir, "yt-dlp-2026.9.1.zip").exists())

        val galleryOnlyBump = bundled + ("gallery-dl" to "1.32.22")
        val upgraded3 = EngineSets(dir, galleryOnlyBump, pythonVersion = "3.13", appVersionCode = 2)
        val python3 = FakePython(galleryOnlyBump)
        assertNull(upgraded3.activate(python3))
        assertEquals(emptyList<String>(), python3.calls)
        assertFalse(File(dir, "yt-dlp-2026.9.1.zip").exists())
    }

    @Test
    fun `activate after Python version change invalidates precompiled overlays before calling runtime use`() {
        val oldSets = EngineSets(dir, bundled, pythonVersion = "3.13", appVersionCode = 1)
        fetched(oldSets, 1, "yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1")
        oldSets.activate(FakePython(bundled))
        oldSets.recordTry(1000L)
        oldSets.recordCheck(2000L, emptyMap(), null)

        val upgraded = EngineSets(dir, bundled, pythonVersion = "3.14", appVersionCode = 2)
        val python = FakePython(bundled)

        assertNull(upgraded.activate(python))
        assertEquals(emptyList<String>(), python.calls)
        assertFalse(File(dir, "yt-dlp-2026.9.1.zip").exists())
        assertFalse(File(dir, "yt-dlp-ejs-0.8.1.zip").exists())
        assertEquals(0L, upgraded.checkedAt())
        assertEquals(0L, upgraded.triedAt())
    }

    @Test
    fun `legacy state without pythonVersion re-runs selftest on compatible TRUSTED sets and drops incompatible ones`() {
        File(dir, "yt-dlp-2026.9.1.zip").writeText("compiled")
        File(dir, "yt-dlp-ejs-0.8.1.zip").writeText("compiled")
        File(dir, "gallery-dl-1.32.10.zip").writeText("compiled")
        // Write a legacy state.json lacking baseline and pythonVersion on sets.
        val legacyJson = JSONObject()
            .put("updatesOn", true)
            .put("checkedAt", 9000L)
            .put("triedAt", 8000L)
            .put("skipped", org.json.JSONArray().put(EngineSets.idOf(bundled + ("gallery-dl" to "1.33.0"))))
            .put("seen", JSONObject())
            .put(
                "sets",
                org.json.JSONArray()
                    .put(
                        JSONObject()
                            .put("versions", JSONObject(bundled + ("yt-dlp" to "2026.9.1") + ("yt-dlp-ejs" to "0.8.1")))
                            .put("files", JSONObject(mapOf("yt-dlp" to "yt-dlp-2026.9.1.zip", "yt-dlp-ejs" to "yt-dlp-ejs-0.8.1.zip")))
                            .put("addedAt", 2L)
                            .put("status", "TRUSTED")
                            .put("failures", 0),
                    )
                    .put(
                        JSONObject()
                            .put("versions", JSONObject(bundled + ("gallery-dl" to "1.32.10")))
                            .put("files", JSONObject(mapOf("gallery-dl" to "gallery-dl-1.32.10.zip")))
                            .put("addedAt", 1L)
                            .put("status", "TRUSTED")
                            .put("failures", 0),
                    ),
            )
        File(dir, "state.json").writeText(legacyJson.toString(1))

        val sets = EngineSets(dir, bundled, pythonVersion = "3.13", appVersionCode = 3)
        // Incompatible legacy set is dropped and its zip deleted; legacy skipped is cleared.
        assertFalse(sets.isSkipped(bundled + ("gallery-dl" to "1.33.0")))
        assertFalse(File(dir, "gallery-dl-1.32.10.zip").exists())
        // Compatible legacy TRUSTED set was downgraded to NEW so activate() runs selftest.status() once.
        val python = FakePython(bundled)
        val active = sets.activate(python)!!
        assertEquals("2026.9.1", active.versions["yt-dlp"])
        assertEquals("3.13", active.pythonVersion)
        assertEquals(EngineSets.Status.TRUSTED, active.status)
        assertEquals(listOf("use yt-dlp-2026.9.1.zip,yt-dlp-ejs-0.8.1.zip", "status"), python.calls)

        // Subsequent launch trusts it without re-running selftest.status().
        val nextPython = FakePython(bundled)
        val nextActive = EngineSets(dir, bundled, pythonVersion = "3.13", appVersionCode = 3).activate(nextPython)!!
        assertEquals("2026.9.1", nextActive.versions["yt-dlp"])
        assertEquals(listOf("use yt-dlp-2026.9.1.zip,yt-dlp-ejs-0.8.1.zip"), nextPython.calls)
    }

    @Test
    fun `UI-only APK upgrade keeps valid TRUSTED overlay active and clears skipped`() {
        val oldSets = EngineSets(dir, bundled, pythonVersion = "3.13", appVersionCode = 3)
        fetched(oldSets, 1, "yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1")
        oldSets.activate(FakePython(bundled))
        val skippedVersions = bundled + ("gallery-dl" to "1.33.0")
        oldSets.skip(skippedVersions)
        oldSets.recordCheck(7000L, emptyMap(), null)
        assertTrue(oldSets.isSkipped(skippedVersions))

        val uiOnlyUpgrade = EngineSets(dir, bundled, pythonVersion = "3.13", appVersionCode = 4)
        assertFalse(uiOnlyUpgrade.isSkipped(skippedVersions))
        assertEquals(7000L, uiOnlyUpgrade.checkedAt())

        val python = FakePython(bundled)
        val active = uiOnlyUpgrade.activate(python)!!
        assertEquals("2026.9.1", active.versions["yt-dlp"])
        assertEquals(EngineSets.Status.TRUSTED, active.status)
        // Still trusted without re-running selftest.status().
        assertEquals(listOf("use yt-dlp-2026.9.1.zip,yt-dlp-ejs-0.8.1.zip"), python.calls)
    }

    @Test
    fun `updatesOn false remains false across an APK upgrade`() {
        val oldSets = EngineSets(dir, bundled, pythonVersion = "3.13", appVersionCode = 1)
        fetched(oldSets, 1, "yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1")
        oldSets.setUpdatesOn(false)

        val newerBundled = mapOf("yt-dlp" to "2026.12.12", "yt-dlp-ejs" to "0.9.0", "gallery-dl" to "1.32.22")
        val upgraded = EngineSets(dir, newerBundled, pythonVersion = "3.14", appVersionCode = 2)

        assertFalse(upgraded.updatesOn())
        assertFalse(upgraded.status.value.updatesOn)
        assertTrue(upgraded.status.value.fromApp)
        assertEquals(newerBundled, upgraded.status.value.versions)
    }

    @Test
    fun `fileFor ignores sets marked BAD after runFinished`() {
        val sets = sets()
        fetched(sets, 1, "yt-dlp" to "2026.9.1")
        sets.activate(FakePython(bundled))
        assertEquals("yt-dlp-2026.9.1.zip", sets.fileFor("yt-dlp", "2026.9.1"))

        sets.runFinished(engineFailed = true)
        sets.runFinished(engineFailed = true)

        // File stays on disk while active until restart, but fileFor must not reuse it.
        assertTrue(File(dir, "yt-dlp-2026.9.1.zip").exists())
        assertNull(sets.fileFor("yt-dlp", "2026.9.1"))
    }

    @Test
    fun `pruned deletes unreferenced zip files in dir while keeping referenced zips and staged tmp files`() {
        val sets = sets()
        fetched(sets, 1, "yt-dlp" to "2026.9.1")
        sets.activate(FakePython(bundled))

        val orphan = File(dir, "gallery-dl-1.33.0.zip").apply { writeText("orphan") }
        val inFlight = File(dir, "gallery-dl-1.34.0.zip.tmp").apply { writeText("staged") }

        sets.pruneSuperseded()

        assertFalse(orphan.exists())
        assertTrue(File(dir, "yt-dlp-2026.9.1.zip").exists())
        assertTrue(inFlight.exists())
    }

    @Test
    fun `gallery-dl import error skips only gallery-dl unit`() {
        val sets = sets()
        val set = fetched(sets, 1, "yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1", "gallery-dl" to "1.33.0")
        val python = object : EngineRuntime {
            override fun use(files: List<File>) = Unit
            override fun drop() = Unit
            override fun status(): String = JSONObject()
                .put("yt_dlp", "2026.9.1")
                .put("yt_dlp_ejs", "0.8.1")
                .put("provider_registered", true)
                .put("gallery_dl", JSONObject.NULL)
                .put("post_links_known", false)
                .put("gallery_dl_error", "ImportError: gallery-dl broken on purpose")
                .toString()
        }

        assertNull(sets.activate(python))
        assertTrue(sets.isSkipped(set.versions))
        assertTrue(sets.isUnitSkipped("gallery-dl", "1.33.0"))
        assertFalse(sets.isUnitSkipped("yt-dlp", "2026.9.1"))
        assertFalse(sets.isSkipped(bundled + ("yt-dlp" to "2026.9.1") + ("yt-dlp-ejs" to "0.8.1")))
        assertTrue(sets.status.value.note!!.contains("gallery-dl broken on purpose"))
    }

    @Test
    fun `post_links_known false skips only gallery-dl unit`() {
        val sets = sets()
        val set = fetched(sets, 1, "yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1", "gallery-dl" to "1.33.0")
        val python = object : EngineRuntime {
            override fun use(files: List<File>) = Unit
            override fun drop() = Unit
            override fun status(): String = JSONObject()
                .put("yt_dlp", "2026.9.1")
                .put("yt_dlp_ejs", "0.8.1")
                .put("provider_registered", true)
                .put("gallery_dl", "1.33.0")
                .put("post_links_known", false)
                .toString()
        }

        assertNull(sets.activate(python))
        assertTrue(sets.isSkipped(set.versions))
        assertTrue(sets.isUnitSkipped("gallery-dl", "1.33.0"))
        assertFalse(sets.isUnitSkipped("yt-dlp", "2026.9.1"))
        assertTrue(sets.status.value.note!!.contains("gallery-dl did not know post links"))
    }

    @Test
    fun `yt-dlp import error skips only yt-dlp unit`() {
        val sets = sets()
        val set = fetched(sets, 1, "yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1", "gallery-dl" to "1.33.0")
        val python = object : EngineRuntime {
            override fun use(files: List<File>) = Unit
            override fun drop() = Unit
            override fun status(): String = JSONObject()
                .put("yt_dlp", JSONObject.NULL)
                .put("yt_dlp_ejs", JSONObject.NULL)
                .put("provider_registered", false)
                .put("yt_dlp_error", "ImportError: yt-dlp broken on purpose")
                .put("gallery_dl", "1.33.0")
                .put("post_links_known", true)
                .toString()
        }

        assertNull(sets.activate(python))
        assertTrue(sets.isSkipped(set.versions))
        assertTrue(sets.isUnitSkipped("yt-dlp", "2026.9.1"))
        assertFalse(sets.isUnitSkipped("gallery-dl", "1.33.0"))
        assertFalse(sets.isSkipped(bundled + ("gallery-dl" to "1.33.0")))
        assertTrue(sets.status.value.note!!.contains("yt-dlp broken on purpose"))
    }

    @Test
    fun `provider_registered false skips only yt-dlp unit`() {
        val sets = sets()
        val set = fetched(sets, 1, "yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1", "gallery-dl" to "1.33.0")
        val python = object : EngineRuntime {
            override fun use(files: List<File>) = Unit
            override fun drop() = Unit
            override fun status(): String = JSONObject()
                .put("yt_dlp", "2026.9.1")
                .put("yt_dlp_ejs", "0.8.1")
                .put("provider_registered", false)
                .put("gallery_dl", "1.33.0")
                .put("post_links_known", true)
                .toString()
        }

        assertNull(sets.activate(python))
        assertTrue(sets.isSkipped(set.versions))
        assertTrue(sets.isUnitSkipped("yt-dlp", "2026.9.1"))
        assertFalse(sets.isUnitSkipped("gallery-dl", "1.33.0"))
        assertTrue(sets.status.value.note!!.contains("YouTube solver did not register"))
    }

    @Test
    fun `single-unit crash in checking infers and skips only the changed unit`() {
        // 1. Only yt-dlp changed from bundled baseline.
        val sets1 = sets()
        val ytOnly = fetched(sets1, 1, "yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1")
        val stateFile = File(dir, "state.json")
        var snapshot = ""
        sets1.activate(FakePython(bundled).apply { duringCheck = { snapshot = stateFile.readText() } })
        stateFile.writeText(snapshot)

        val restarted1 = sets()
        assertNull(restarted1.activate(FakePython(bundled)))
        assertTrue(restarted1.isSkipped(ytOnly.versions))
        assertTrue(restarted1.isUnitSkipped("yt-dlp", "2026.9.1"))
        assertFalse(restarted1.isUnitSkipped("gallery-dl", bundled.getValue("gallery-dl")))

        // 2. Trusted yt-dlp baseline, then only gallery-dl changes and crashes in checking.
        val sets2 = sets()
        fetched(sets2, 2, "yt-dlp" to "2026.9.2", "yt-dlp-ejs" to "0.8.2")
        assertEquals("2026.9.2", sets2.activate(FakePython(bundled))!!.versions["yt-dlp"])

        val sets3 = sets()
        val withBadGdl = fetched(sets3, 3, "yt-dlp" to "2026.9.2", "yt-dlp-ejs" to "0.8.2", "gallery-dl" to "1.33.0")
        var snapshot2 = ""
        sets3.activate(FakePython(bundled).apply { duringCheck = { snapshot2 = stateFile.readText() } })
        stateFile.writeText(snapshot2)

        val restarted2 = sets()
        val fallback = restarted2.activate(FakePython(bundled))!!
        assertEquals("2026.9.2", fallback.versions["yt-dlp"])
        assertEquals(bundled["gallery-dl"], fallback.versions["gallery-dl"])
        assertTrue(restarted2.isSkipped(withBadGdl.versions))
        assertTrue(restarted2.isUnitSkipped("gallery-dl", "1.33.0"))
        assertFalse(restarted2.isUnitSkipped("yt-dlp", "2026.9.2"))
    }

    @Test
    fun `single-unit runFinished fallback infers and skips only the changed unit`() {
        fetched(sets(), 1, "yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1").also { sets().activate(FakePython(bundled)) }
        val combined = fetched(sets(), 2, "yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1", "gallery-dl" to "1.33.0")
        val sets = sets()
        assertEquals(combined.id, sets.activate(FakePython(bundled))!!.id)

        sets.runFinished(engineFailed = true)
        sets.runFinished(engineFailed = true)

        assertTrue(sets.isSkipped(combined.versions))
        assertTrue(sets.isUnitSkipped("gallery-dl", "1.33.0"))
        assertFalse(sets.isUnitSkipped("yt-dlp", "2026.9.1"))
    }

    @Test
    fun `unattributed two-unit crash records combined set skip without skipping either unit`() {
        val sets = sets()
        val both = fetched(sets, 1, "yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1", "gallery-dl" to "1.33.0")
        val stateFile = File(dir, "state.json")
        var snapshot = ""
        sets.activate(FakePython(bundled).apply { duringCheck = { snapshot = stateFile.readText() } })
        stateFile.writeText(snapshot)

        val restarted = sets()
        assertNull(restarted.activate(FakePython(bundled)))
        assertTrue(restarted.isSkipped(both.versions))
        assertFalse(restarted.isUnitSkipped("yt-dlp", "2026.9.1"))
        assertFalse(restarted.isUnitSkipped("gallery-dl", "1.33.0"))
        assertFalse(restarted.isSkipped(bundled + ("yt-dlp" to "2026.9.1") + ("yt-dlp-ejs" to "0.8.1")))
        assertFalse(restarted.isSkipped(bundled + ("gallery-dl" to "1.33.0")))
    }

    @Test
    fun `APK upgrade clears both set-level and unit-level skip entries`() {
        val oldSets = EngineSets(dir, bundled, pythonVersion = "3.13", appVersionCode = 1)
        val combined = bundled + ("yt-dlp" to "2026.9.1") + ("yt-dlp-ejs" to "0.8.1") + ("gallery-dl" to "1.33.0")
        oldSets.skip(combined)
        oldSets.skipUnit("yt-dlp", "2026.9.1")
        oldSets.skipUnit("gallery-dl", "1.33.0")
        assertTrue(oldSets.isSkipped(combined))
        assertTrue(oldSets.isUnitSkipped("yt-dlp", "2026.9.1"))
        assertTrue(oldSets.isUnitSkipped("gallery-dl", "1.33.0"))

        val upgraded = EngineSets(dir, bundled, pythonVersion = "3.13", appVersionCode = 2)
        assertFalse(upgraded.isSkipped(combined))
        assertFalse(upgraded.isUnitSkipped("yt-dlp", "2026.9.1"))
        assertFalse(upgraded.isUnitSkipped("gallery-dl", "1.33.0"))
    }

    @Test
    fun `yt-dlp-ejs version mismatch skips yt-dlp unit and runtime use error infers single changed unit`() {
        val sets = sets()
        fetched(sets, 1, "yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1", "gallery-dl" to "1.33.0")
        val mismatchPython = object : EngineRuntime {
            override fun use(files: List<File>) = Unit
            override fun drop() = Unit
            override fun status(): String = JSONObject()
                .put("yt_dlp", "2026.9.1")
                .put("yt_dlp_ejs", "0.8.0")
                .put("provider_registered", true)
                .put("gallery_dl", "1.33.0")
                .put("post_links_known", true)
                .toString()
        }

        assertNull(sets.activate(mismatchPython))
        assertTrue(sets.isUnitSkipped("yt-dlp", "2026.9.1"))
        assertFalse(sets.isUnitSkipped("gallery-dl", "1.33.0"))

        val sets2 = sets()
        fetched(sets2, 2, "gallery-dl" to "1.33.1")
        val failingUsePython = object : EngineRuntime {
            override fun use(files: List<File>) = throw RuntimeException("zip corrupt on use")
            override fun drop() = Unit
            override fun status(): String = error("should not reach status")
        }

        assertNull(sets2.activate(failingUsePython))
        assertTrue(sets2.isUnitSkipped("gallery-dl", "1.33.1"))
        assertFalse(sets2.isUnitSkipped("yt-dlp", bundled.getValue("yt-dlp")))
    }

    @Test
    fun `add with a missing reused file throws, leaves state unchanged, and removes newly promoted files`() {
        val sets = sets()
        fetched(sets, 1, "yt-dlp" to "2026.9.1")
        sets.activate(FakePython(bundled))
        val stateFile = File(dir, "state.json")
        val stateBefore = stateFile.readText()

        val stagedGalleryDl = File(dir, "gallery-dl-1.33.0.zip.tmp").apply { writeText("compiled-gdl") }
        val incomplete = EngineSets.EngineSet(
            versions = bundled + ("yt-dlp" to "2026.9.2") + ("gallery-dl" to "1.33.0"),
            files = mapOf(
                "yt-dlp" to "yt-dlp-2026.9.2.zip", // missing reused file on disk
                "gallery-dl" to "gallery-dl-1.33.0.zip",
            ),
            addedAt = 2,
            status = EngineSets.Status.NEW,
            pythonVersion = sets.pythonVersion,
        )

        var threw: Exception? = null
        try {
            sets.add(incomplete, mapOf("gallery-dl" to stagedGalleryDl))
        } catch (e: java.io.IOException) {
            threw = e
        }

        assertTrue("Expected IOException when reused file is missing", threw != null)
        assertEquals(stateBefore, stateFile.readText())
        assertFalse("Newly promoted file must not remain on disk", File(dir, "gallery-dl-1.33.0.zip").exists())
        assertEquals("2026.9.1", sets.newest()!!.versions["yt-dlp"])
    }
}
