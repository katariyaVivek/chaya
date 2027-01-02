package com.chaya.app.platform

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

/** One of the Python packages the engine is made of: its name on PyPI and the module it is imported as. */
data class EnginePackage(val name: String, val module: String)

/** yt-dlp, the solver scripts it was built with, and gallery-dl, in the order they go on `sys.path`. */
val ENGINE_PACKAGES = listOf(
    EnginePackage("yt-dlp", "yt_dlp"),
    EnginePackage("yt-dlp-ejs", "yt_dlp_ejs"),
    EnginePackage("gallery-dl", "gallery_dl"),
)

/** What [EngineSets] needs from Python to change which copy of the engine is imported. */
interface EngineRuntime {
    /** Puts [files] (compiled packages) at the front of `sys.path`, in order, and forgets engine modules already imported. */
    fun use(files: List<File>)

    /** Takes them off `sys.path` and forgets their modules, so the next import uses the copy in the app. */
    fun drop()

    /** `chaya_engine.selftest.status()`: the versions imported, as JSON. Throws when the engine cannot be imported. */
    fun status(): String
}

/**
 * The copies of yt-dlp, yt-dlp-ejs and gallery-dl that [EngineUpdater] fetched from PyPI, which one the
 * engine uses, and whether each can be trusted. Kept in `state.json` beside the compiled packages.
 *
 * A new set is used from the next start of the engine, never mid-run. The first time, it is checked before
 * anything else (`selftest.status` must report its versions); if that fails, or if the engine later fails
 * twice in a row with it, the set is skipped from then on and the engine goes back to the last good set, or
 * to the copy in the app. The last two good sets are kept, so there is a fallback besides the app's copy.
 */
class EngineSets(
    val dir: File,
    /** The versions inside the app, by package name. */
    val bundled: Map<String, String>,
    /** The Chaquopy Python minor version inside the app (e.g. "3.13"). */
    val pythonVersion: String = PyEnvironment.ANDROID.pythonVersion,
    /** The APK's versionCode; a change clears skipped releases so they can be re-evaluated. */
    val appVersionCode: Int = 0,
) {
    enum class Status { NEW, TRUSTED, BAD }

    /** One version of every package; [files] names the compiled package in [dir] for each one not from the app. */
    data class EngineSet(
        val versions: Map<String, String>,
        val files: Map<String, String>,
        val addedAt: Long,
        val status: Status,
        val failures: Int = 0,
        val pythonVersion: String? = null,
    ) {
        val id: String get() = idOf(versions)
    }

    /** The last answer PyPI gave for a package, so an unchanged one can be asked about with `If-None-Match`. */
    data class Seen(val etag: String?, val version: String)

    /** What the Diagnostics screen shows. */
    data class EngineStatus(
        /** The versions in use, or that will be used when the engine starts. */
        val versions: Map<String, String>,
        val fromApp: Boolean,
        /** Whether the engine has started in this run of the app. */
        val started: Boolean,
        /** A newer set that will be checked and used from the next start. */
        val waiting: Map<String, String>?,
        val checkedAt: Long?,
        val updatesOn: Boolean,
        /** What happened last, in a sentence: an update, a refusal, a fallback. */
        val note: String?,
    )

    private data class CheckFailure(
        val reason: String,
        val failingUnits: Set<String>,
    )

    private data class Baseline(
        val appVersionCode: Int,
        val bundled: Map<String, String>,
        val pythonVersion: String,
    )

    private data class State(
        val sets: List<EngineSet> = emptyList(),
        val skipped: List<String> = emptyList(),
        val seen: Map<String, Seen> = emptyMap(),
        val checkedAt: Long = 0,
        val triedAt: Long = 0,
        val checking: String? = null,
        val updatesOn: Boolean = true,
        val note: String? = null,
        val baseline: Baseline? = null,
    )

    private val currentBaseline = Baseline(appVersionCode, bundled, pythonVersion)
    private val stateFile = File(dir, "state.json")

    // Read from disk on first use, not when the app builds this object on its main thread.
    private var loaded: State? = null
    private var state: State
        get() = loaded ?: load().also { loaded = it }
        set(value) {
            loaded = value
        }

    /** Thrown by [add] when a reused file referenced by a set is missing on disk. */
    internal class MissingSetFileException(message: String) : IOException(message)

    /** The set this run of the app imports, once [activate] has run; null while that is the app's copy. */
    var active: EngineSet? = null
        private set
    private var started = false
    private var generation: Long = 0L
    private val activeStagingDirs = HashSet<String>()

    private val _status by lazy { MutableStateFlow(synchronized(this) { statusOf() }) }
    val status: StateFlow<EngineStatus> get() = _status.asStateFlow()

    @Synchronized
    fun updatesOn(): Boolean = state.updatesOn

    /** Turns fetching updates on or off. Off, the engine uses the copy in the app from its next start. */
    @Synchronized
    fun setUpdatesOn(on: Boolean) = update { it.copy(updatesOn = on) }

    /**
     * Chooses the copy of the engine for this run and puts it on `sys.path` through [runtime]; call before the
     * first `import yt_dlp`. A new set is checked first, and dropped if the check fails. Returns the set in
     * use, or null for the copy in the app.
     */
    @Synchronized
    fun activate(runtime: EngineRuntime): EngineSet? {
        // A check that never finished: the app died while trying that set.
        state.checking?.let { id ->
            val set = state.sets.firstOrNull { it.id == id }
            update { s ->
                markBad(s, id).copy(checking = null, note = set?.let { "${describe(it)} stopped the app while being checked; not used" } ?: s.note)
            }
        }
        active = null
        if (state.updatesOn) {
            while (true) {
                val set = state.sets.filter { it.status != Status.BAD && isCompatible(it) }.maxByOrNull { it.addedAt } ?: break
                val files = set.files.values.map { File(dir, it) }
                if (!files.all { it.isFile }) {
                    update { it.copy(sets = it.sets - set) }
                    continue
                }
                if (set.status == Status.TRUSTED) {
                    if (runCatching { runtime.use(ordered(set)) }.isSuccess) {
                        active = set
                        break
                    }
                    runCatching { runtime.drop() }
                    update { markBad(it, set.id).copy(note = "${describe(set)} could not be loaded; not used") }
                    continue
                }
                update { it.copy(checking = set.id) }
                val failure = runCatching {
                    runtime.use(ordered(set))
                    whyNot(set, JSONObject(runtime.status()))
                }.getOrElse {
                    CheckFailure(
                        reason = "it did not load (${it.message?.lineSequence()?.firstOrNull { l -> l.isNotBlank() } ?: it.javaClass.simpleName})",
                        failingUnits = emptySet(),
                    )
                }
                if (failure == null) {
                    val trusted = set.copy(status = Status.TRUSTED, pythonVersion = pythonVersion)
                    active = trusted
                    update { s -> s.copy(sets = s.sets.map { if (it.id == set.id) trusted else it }, checking = null, note = "Now using ${describe(set)}") }
                    break
                }
                runCatching { runtime.drop() }
                update { markBad(it, set.id, failure.failingUnits).copy(checking = null, note = "${describe(set)} failed its check: ${failure.reason}; not used") }
            }
        }
        started = true
        update { pruned(it) }
        return active
    }

    /**
     * Records how a lookup went. [engineFailed] means the engine itself broke (an error escaped it), not that a
     * link could not be used. Twice in a row with a set from PyPI, and that set is skipped from the next start.
     */
    @Synchronized
    fun runFinished(engineFailed: Boolean) {
        val set = active ?: return
        val current = state.sets.firstOrNull { it.id == set.id } ?: return
        val failures = if (engineFailed) current.failures + 1 else 0
        if (failures == current.failures) return
        if (failures >= FAILURES_BEFORE_FALLBACK) {
            update { markBad(it, set.id).copy(note = "${describe(set)} failed $failures times in a row; the next start goes back to the last good copy") }
        } else {
            update { s -> s.copy(sets = s.sets.map { if (it.id == set.id) it.copy(failures = failures) else it }) }
        }
        active = state.sets.firstOrNull { it.id == set.id }
    }

    // ---- for EngineUpdater ---- //

    @Synchronized
    internal fun seen(name: String): Seen? = state.seen[name]

    @Synchronized
    internal fun checkedAt(): Long = state.checkedAt

    @Synchronized
    internal fun triedAt(): Long = state.triedAt

    @Synchronized
    internal fun recordTry(now: Long) = update { it.copy(triedAt = now) }

    /** A check that reached an answer: PyPI's answers are remembered, and [note] says what came of it. */
    @Synchronized
    internal fun recordCheck(now: Long, seen: Map<String, Seen>, note: String?) =
        update { it.copy(checkedAt = now, seen = it.seen + seen, note = note ?: it.note) }

    @Synchronized
    internal fun recordNote(note: String) = update { it.copy(note = note) }

    /** Whether a set of these versions is already kept, in use or waiting for the next start. */
    @Synchronized
    internal fun isKept(versions: Map<String, String>): Boolean =
        state.sets.any { it.id == idOf(versions) && it.status != Status.BAD && isCompatible(it) }

    @Synchronized
    internal fun isSkipped(versions: Map<String, String>): Boolean =
        idOf(versions) in state.skipped ||
            UNIT_KEYS.any { name ->
                versions[name]?.let { unitSkipKey(name, it) in state.skipped } == true
            }

    @Synchronized
    internal fun isUnitSkipped(name: String, version: String): Boolean =
        unitSkipKey(name, version) in state.skipped

    @Synchronized
    internal fun skip(versions: Map<String, String>) =
        update { it.copy(skipped = (it.skipped - idOf(versions) + idOf(versions)).takeLast(MAX_SKIPPED)) }

    @Synchronized
    internal fun skipUnit(name: String, version: String) {
        val key = unitSkipKey(name, version)
        update { it.copy(skipped = (it.skipped - key + key).takeLast(MAX_SKIPPED)) }
    }

    /** A compiled package already kept for [name] at [version], to use again in a new set. */
    @Synchronized
    internal fun fileFor(name: String, version: String): String? =
        state.sets.firstOrNull {
            it.status != Status.BAD && isCompatible(it) && it.pythonVersion == pythonVersion &&
                it.versions[name] == version && it.files[name] != null && File(dir, it.files[name]!!).isFile
        }?.files?.get(name)

    /** The newest set that is not skipped, whatever its status; what a check compares PyPI's versions with. */
    @Synchronized
    internal fun newest(): EngineSet? = state.sets.filter { it.status != Status.BAD && isCompatible(it) }.maxByOrNull { it.addedAt }

    /** Increments whenever an existing set is marked BAD or dropped/pruned. */
    @Synchronized
    internal fun generation(): Long = generation

    /** Creates and registers an in-flight staging directory inside [dir] that [pruned] will never delete. */
    @Synchronized
    internal fun createStagingDir(): File {
        if (!dir.isDirectory && !dir.mkdirs()) {
            throw IOException("Could not create engine directory: $dir")
        }
        repeat(10) {
            val name = "$STAGING_DIR_PREFIX${UUID.randomUUID()}"
            val candidate = File(dir, name)
            if (candidate.mkdir()) {
                activeStagingDirs += name
                return candidate
            }
        }
        throw IOException("Could not create staging directory in $dir")
    }

    /** Deletes a staging directory and unregisters it once its attempt ends. */
    @Synchronized
    internal fun releaseStagingDir(stagingDir: File) {
        stagingDir.deleteRecursively()
        activeStagingDirs -= stagingDir.name
    }

    /** Removes crash-left staging directories and stray temp files when no staging attempt owns them. */
    @Synchronized
    internal fun cleanupStaleStaging() {
        dir.listFiles()?.forEach { entry ->
            when {
                entry.isDirectory && entry.name.startsWith(STAGING_DIR_PREFIX) && entry.name !in activeStagingDirs ->
                    entry.deleteRecursively()
                entry.isFile && activeStagingDirs.isEmpty() &&
                    (entry.name.endsWith(".zip.tmp") || entry.name.endsWith(".whl.download")) ->
                    entry.delete()
            }
        }
    }

    /** Adds a set fetched from PyPI; promotes any [staged] `.zip.tmp` files before pruning. */
    @Synchronized
    internal fun add(set: EngineSet, staged: Map<String, File> = emptyMap()) {
        for ((name, fileName) in set.files) {
            if (name !in staged && !File(dir, fileName).isFile) {
                throw MissingSetFileException("Reused package $fileName for $name is missing")
            }
        }
        val promoted = ArrayList<File>(staged.size)
        try {
            for ((name, tmp) in staged) {
                val targetName = set.files[name]
                    ?: throw IOException("No target filename for staged package $name")
                val target = File(dir, targetName)
                if (!tmp.isFile) throw IOException("Staged package $targetName is missing")
                if (!tmp.renameTo(target)) {
                    if (target.exists() && target.delete() && tmp.renameTo(target)) {
                        promoted += target
                    } else {
                        throw IOException("Could not move staged package into place: $targetName")
                    }
                } else {
                    promoted += target
                }
            }
            for ((name, fileName) in set.files) {
                if (!File(dir, fileName).isFile) {
                    throw MissingSetFileException("Package $fileName for $name is missing")
                }
            }
            val stamped = if (set.pythonVersion == null) set.copy(pythonVersion = pythonVersion) else set
            update { s -> pruned(s.copy(sets = s.sets.filter { it.id != stamped.id } + stamped)) }
        } catch (e: Exception) {
            val referenced = state.sets.flatMap { it.files.values }.toSet()
            promoted.filter { it.name !in referenced }.forEach { it.delete() }
            throw e
        }
    }

    /** Removes any sets no longer compatible with the app's bundled versions and Python, and their unused files. */
    @Synchronized
    internal fun pruneSuperseded() = update { pruned(it) }

    // ---- state ---- //

    private fun ordered(set: EngineSet): List<File> =
        ENGINE_PACKAGES.mapNotNull { pkg -> set.files[pkg.name]?.let { File(dir, it) } }

    private fun JSONObject.nonBlankString(key: String): String? =
        if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

    /** Why a set's self-test answer does not show it working, with per-unit attribution, or null when it does. */
    private fun whyNot(set: EngineSet, status: JSONObject): CheckFailure? {
        val reasons = mutableListOf<String>()
        val failingUnits = LinkedHashSet<String>()

        val ytDlpError = status.nonBlankString("yt_dlp_error")
        if (ytDlpError != null) {
            reasons += "yt-dlp did not load ($ytDlpError)"
            failingUnits += "yt-dlp"
        } else {
            for (pkg in YT_DLP_PACKAGES) {
                val wanted = set.versions[pkg.name] ?: continue
                val got = status.nonBlankString(pkg.module).orEmpty()
                if (!PyVersion.same(got, wanted)) {
                    reasons += "${pkg.name} reported $got instead of $wanted"
                    failingUnits += "yt-dlp"
                }
            }
            if (!status.optBoolean("provider_registered")) {
                reasons += "the YouTube solver did not register"
                failingUnits += "yt-dlp"
            }
        }

        val galleryDlError = status.nonBlankString("gallery_dl_error")
        if (galleryDlError != null) {
            reasons += "gallery-dl did not load ($galleryDlError)"
            failingUnits += "gallery-dl"
        } else {
            val wanted = set.versions["gallery-dl"]
            if (wanted != null) {
                val got = status.nonBlankString("gallery_dl").orEmpty()
                if (!PyVersion.same(got, wanted)) {
                    reasons += "gallery-dl reported $got instead of $wanted"
                    failingUnits += "gallery-dl"
                }
            }
            if (!status.optBoolean("post_links_known")) {
                reasons += "gallery-dl did not know post links"
                failingUnits += "gallery-dl"
            }
        }

        return if (reasons.isEmpty()) null else CheckFailure(reasons.joinToString("; "), failingUnits)
    }

    private fun changedUnits(set: EngineSet, baseline: Map<String, String>): Set<String> {
        val changed = LinkedHashSet<String>()
        if (YT_DLP_PACKAGES.any { pkg ->
                val setVer = set.versions[pkg.name]
                val baseVer = baseline[pkg.name]
                setVer != null && baseVer != null && !PyVersion.same(setVer, baseVer)
            }
        ) {
            changed += "yt-dlp"
        }
        val setGdl = set.versions["gallery-dl"]
        val baseGdl = baseline["gallery-dl"]
        if (setGdl != null && baseGdl != null && !PyVersion.same(setGdl, baseGdl)) {
            changed += "gallery-dl"
        }
        return changed
    }

    private fun markBad(state: State, id: String, failingUnits: Set<String> = emptySet()): State {
        val set = state.sets.firstOrNull { it.id == id }
        val attributedUnits = when {
            failingUnits.isNotEmpty() -> failingUnits
            set != null -> {
                val fallbackBaseline = state.sets
                    .filter { it.id != id && it.status == Status.TRUSTED && isCompatible(it) }
                    .maxByOrNull { it.addedAt }
                    ?.versions
                    ?: bundled
                changedUnits(set, fallbackBaseline).takeIf { it.size == 1 }.orEmpty()
            }
            else -> emptySet()
        }
        var nextSkipped = state.skipped - id + id
        if (set != null) {
            for (unit in attributedUnits) {
                val version = set.versions[unit] ?: continue
                val bundledVersion = bundled[unit]
                if (bundledVersion != null && PyVersion.same(version, bundledVersion)) continue
                val key = unitSkipKey(unit, version)
                nextSkipped = nextSkipped - key + key
            }
        }
        return state.copy(
            sets = state.sets.map { if (it.id == id) it.copy(status = Status.BAD) else it },
            skipped = nextSkipped.takeLast(MAX_SKIPPED),
        )
    }

    /**
     * Whether [set] can safely overlay the current APK's [bundled] packages and [pythonVersion].
     * Incompatible sets are dropped on load and never activated or displayed.
     */
    internal fun isCompatible(set: EngineSet): Boolean {
        if (set.pythonVersion != null && set.pythonVersion != pythonVersion) return false
        if (set.files.isEmpty()) return false
        val knownNames = ENGINE_PACKAGES.map { it.name }.toSet()
        if (set.files.keys.any { it !in knownNames }) return false
        for (pkg in ENGINE_PACKAGES) {
            val bundledVersion = bundled[pkg.name] ?: return false
            val setVersion = set.versions[pkg.name] ?: return false
            val cmp = PyVersion.compare(setVersion, bundledVersion)
            if (cmp < 0) return false
            if (pkg.name in set.files) {
                if (cmp <= 0) return false
            } else {
                if (!PyVersion.same(setVersion, bundledVersion)) return false
            }
        }
        return true
    }

    private fun sameBaseline(a: Baseline, b: Baseline): Boolean =
        a.appVersionCode == b.appVersionCode &&
            a.pythonVersion == b.pythonVersion &&
            a.bundled.keys == b.bundled.keys &&
            a.bundled.all { (k, v) -> b.bundled[k]?.let { PyVersion.same(v, it) } == true }

    private fun reconcile(loaded: State): State {
        val baselineChanged = loaded.baseline == null || !sameBaseline(loaded.baseline, currentBaseline)
        val (compatible, incompatible) = loaded.sets.partition { isCompatible(it) }
        if (incompatible.isNotEmpty()) {
            val keptFiles = compatible.flatMap { it.files.values }.toSet()
            incompatible.flatMap { it.files.values }
                .filter { it !in keptFiles }
                .forEach { File(dir, it).delete() }
        }
        val reconciledSets = compatible.map { set ->
            if (set.pythonVersion == null && set.status == Status.TRUSTED) {
                set.copy(status = Status.NEW)
            } else {
                set
            }
        }
        val compatibleIds = reconciledSets.map { it.id }.toSet()
        val invalidated = incompatible.isNotEmpty()
        return loaded.copy(
            sets = reconciledSets,
            skipped = if (baselineChanged) emptyList() else loaded.skipped,
            checkedAt = if (invalidated) 0L else loaded.checkedAt,
            triedAt = if (invalidated) 0L else loaded.triedAt,
            checking = loaded.checking?.takeIf { it in compatibleIds },
            updatesOn = loaded.updatesOn,
            note = if (invalidated) null else loaded.note,
            baseline = currentBaseline,
        )
    }

    /**
     * Keeps the set in use, the two newest compatible trusted sets, and the newest compatible new set if it is
     * newer than those; deletes the rest and any compiled package no kept set names.
     */
    private fun pruned(state: State): State {
        val eligible = state.sets.filter { isCompatible(it) }
        val trusted = eligible.filter { it.status == Status.TRUSTED }.sortedByDescending { it.addedAt }.take(KEPT_TRUSTED)
        val newestTrusted = trusted.firstOrNull()?.addedAt ?: Long.MIN_VALUE
        val fresh = eligible.filter { it.status == Status.NEW && it.addedAt > newestTrusted }.maxByOrNull { it.addedAt }
        val inUse = active?.let { a -> state.sets.firstOrNull { it.id == a.id } }
        val kept = state.sets.filter { it in trusted || it == fresh || it == inUse }
        val keptFiles = kept.flatMap { it.files.values }.toSet()
        (state.sets - kept.toSet()).flatMap { it.files.values }.filter { it !in keptFiles }.forEach { File(dir, it).delete() }
        dir.listFiles { f -> f.isFile && f.name.endsWith(".zip") && f.name !in keptFiles }?.forEach { it.delete() }
        dir.listFiles { f -> f.isDirectory && f.name.startsWith(STAGING_DIR_PREFIX) && f.name !in activeStagingDirs }
            ?.forEach { it.deleteRecursively() }
        return state.copy(sets = kept)
    }

    private fun setsInvalidated(before: List<EngineSet>, after: List<EngineSet>): Boolean {
        val afterById = after.associateBy { it.id }
        return before.any { prev ->
            val next = afterById[prev.id]
            next == null || (prev.status != Status.BAD && next.status == Status.BAD)
        }
    }

    private fun update(change: (State) -> State) {
        val before = state
        val after = change(before)
        if (setsInvalidated(before.sets, after.sets)) {
            generation++
        }
        state = after
        save(state)
        _status.value = statusOf()
    }

    private fun statusOf(): EngineStatus {
        val s = state
        val inUse = when {
            started -> active
            !s.updatesOn -> null
            else -> s.sets.filter { it.status == Status.TRUSTED && isCompatible(it) }.maxByOrNull { it.addedAt }
        }
        val waiting = s.sets.filter { it.status == Status.NEW && isCompatible(it) }.maxByOrNull { it.addedAt }
            ?.takeIf { s.updatesOn && it.addedAt > (inUse?.addedAt ?: Long.MIN_VALUE) }
        return EngineStatus(
            versions = inUse?.versions ?: bundled,
            fromApp = inUse == null,
            started = started,
            waiting = waiting?.versions,
            checkedAt = s.checkedAt.takeIf { it > 0 },
            updatesOn = s.updatesOn,
            note = s.note,
        )
    }

    private fun load(): State {
        if (!stateFile.isFile) return State(baseline = currentBaseline)
        val parsed = runCatching { parse(JSONObject(stateFile.readText())) }.getOrElse {
            // Unreadable: start again from the copy in the app, without leaving compiled packages behind.
            dir.listFiles { f -> f.name.endsWith(".zip") }?.forEach { it.delete() }
            return State(baseline = currentBaseline)
        }
        val reconciled = reconcile(parsed)
        if (reconciled != parsed) {
            save(reconciled)
        }
        return reconciled
    }

    private fun save(state: State) {
        dir.mkdirs()
        val temp = File(dir, "state.json.tmp")
        temp.writeText(toJson(state).toString(1))
        if (!temp.renameTo(stateFile)) {
            stateFile.delete()
            temp.renameTo(stateFile)
        }
    }

    private fun toJson(state: State) = JSONObject().apply {
        put("updatesOn", state.updatesOn)
        put("checkedAt", state.checkedAt)
        put("triedAt", state.triedAt)
        state.checking?.let { put("checking", it) }
        state.note?.let { put("note", it) }
        state.baseline?.let { b ->
            put("baseline", JSONObject().apply {
                put("appVersionCode", b.appVersionCode)
                put("bundled", JSONObject(b.bundled))
                put("pythonVersion", b.pythonVersion)
            })
        }
        put("skipped", JSONArray(state.skipped))
        put("seen", JSONObject().apply {
            state.seen.forEach { (name, seen) ->
                put(name, JSONObject().put("version", seen.version).apply { seen.etag?.let { put("etag", it) } })
            }
        })
        put("sets", JSONArray().apply {
            state.sets.forEach { set ->
                put(JSONObject().apply {
                    put("versions", JSONObject(set.versions))
                    put("files", JSONObject(set.files))
                    put("addedAt", set.addedAt)
                    put("status", set.status.name)
                    put("failures", set.failures)
                    set.pythonVersion?.let { put("pythonVersion", it) }
                })
            }
        })
    }

    private fun parse(json: JSONObject): State {
        fun JSONObject.strings(): Map<String, String> = keys().asSequence().associateWith { getString(it) }
        val seen = json.optJSONObject("seen") ?: JSONObject()
        val sets = json.optJSONArray("sets") ?: JSONArray()
        val skipped = json.optJSONArray("skipped") ?: JSONArray()
        val baseline = json.optJSONObject("baseline")?.let { b ->
            val py = b.optString("pythonVersion").ifEmpty { null }
            val bundledObj = b.optJSONObject("bundled")
            if (b.has("appVersionCode") && py != null && bundledObj != null) {
                Baseline(
                    appVersionCode = b.getInt("appVersionCode"),
                    bundled = bundledObj.strings(),
                    pythonVersion = py,
                )
            } else {
                null
            }
        }
        return State(
            updatesOn = json.optBoolean("updatesOn", true),
            checkedAt = json.optLong("checkedAt"),
            triedAt = json.optLong("triedAt"),
            checking = json.optString("checking").ifEmpty { null },
            note = json.optString("note").ifEmpty { null },
            baseline = baseline,
            skipped = (0 until skipped.length()).map { skipped.getString(it) },
            seen = seen.keys().asSequence().associateWith { name ->
                val entry = seen.getJSONObject(name)
                Seen(entry.optString("etag").ifEmpty { null }, entry.getString("version"))
            },
            sets = (0 until sets.length()).map { i ->
                val set = sets.getJSONObject(i)
                EngineSet(
                    versions = set.getJSONObject("versions").strings(),
                    files = set.getJSONObject("files").strings(),
                    addedAt = set.getLong("addedAt"),
                    status = Status.valueOf(set.getString("status")),
                    failures = set.optInt("failures"),
                    pythonVersion = set.optString("pythonVersion").ifEmpty { null },
                )
            },
        )
    }

    companion object {
        const val FAILURES_BEFORE_FALLBACK = 2
        const val KEPT_TRUSTED = 2
        const val MAX_SKIPPED = 20
        private const val STAGING_DIR_PREFIX = "staging-"
        private val UNIT_KEYS = listOf("yt-dlp", "gallery-dl")
        private val YT_DLP_PACKAGES = ENGINE_PACKAGES.filter { it.name == "yt-dlp" || it.name == "yt-dlp-ejs" }

        fun idOf(versions: Map<String, String>) = ENGINE_PACKAGES.joinToString(", ") { "${it.name} ${versions[it.name]}" }

        fun unitSkipKey(name: String, version: String) = "$name $version"

        /** Reads the app's pins, `yt-dlp==2026.8.19,yt-dlp-ejs==0.8.0,…`, as BuildConfig carries them. */
        fun parsePins(pins: String): Map<String, String> =
            pins.split(',').map { it.trim() }.filter { it.contains("==") }
                .associate { it.substringBefore("==").trim() to it.substringAfter("==").trim() }

        /** "yt-dlp 2026.9.1 and gallery-dl 1.33.0": the packages of [set] that do not come from the app. */
        fun describe(set: EngineSet): String =
            ENGINE_PACKAGES.filter { set.files.containsKey(it.name) }
                .joinToString(" and ") { "${it.name} ${set.versions[it.name]}" }
                .ifEmpty { "the app's own copy" }
    }
}
