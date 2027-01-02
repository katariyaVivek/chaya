package com.chaya.app.platform

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Keeps yt-dlp, its solver scripts (yt-dlp-ejs) and gallery-dl current. Sites change often and these ship
 * fixes within days, but the copies inside the app only change with a new APK.
 *
 * About once a day it asks PyPI's JSON API for the latest release of each. A newer one is fetched as its
 * pure-Python wheel, checked against the SHA-256 PyPI lists for it, and compiled for the phone's Python; the
 * set is then handed to [EngineSets], which checks it and uses it from the engine's next start. yt-dlp and
 * yt-dlp-ejs go together: the ejs release is the one the new yt-dlp names. A release that needs a newer
 * library than the app carries, or another Python, is refused. The requests carry nothing about the person.
 */
class EngineUpdater(
    private val sets: EngineSets,
    /** Compiles a wheel into a package Python imports without compiling it again on each start. */
    private val compile: (wheel: File, out: File, expectedModule: String) -> Unit,
    /** The version of a library inside the app (`requests`, `urllib3`…), or null when it has none. */
    private val installedVersion: (name: String) -> String?,
    client: OkHttpClient = defaultClient(),
    private val pypi: HttpUrl = "https://pypi.org/".toHttpUrl(),
    /** Wheels are only fetched from these hosts; PyPI keeps its files on files.pythonhosted.org. */
    wheelHosts: Set<String> = setOf("files.pythonhosted.org"),
    private val environment: PyEnvironment = PyEnvironment.forPython(sets.pythonVersion),
    private val clock: () -> Long = System::currentTimeMillis,
    /** Requires HTTPS for PyPI API and wheel URLs; disable only in tests against a local cleartext server. */
    private val requireHttps: Boolean = true,
) {
    private val httpClient: OkHttpClient = if (!client.followRedirects && !client.followSslRedirects) {
        client
    } else {
        client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val pypiHosts: Set<String> = setOf(pypi.host.lowercase(Locale.ROOT))
    private val allowedWheelHosts: Set<String> = wheelHosts.map { it.lowercase(Locale.ROOT) }.toSet()
    private val checkLock = Mutex()

    init {
        require(!requireHttps || pypi.isHttps) { "PyPI URL must use HTTPS" }
    }
    enum class Outcome { NOT_DUE, UP_TO_DATE, DOWNLOADED, REFUSED, FAILED }

    /** A release PyPI offers that Chaya will not use; remembered, so it is not fetched again. */
    private class Refused(message: String) : Exception(message)

    /** Signals that [EngineSets] changed mid-check so planning should restart once from live state. */
    private class StaleEngineState(message: String) : IOException(message)

    private data class ValidatedWheel(val url: HttpUrl, val sha256: String)

    private data class PlannedUnit(
        val unitName: String,
        val desired: String,
        val versions: Map<String, String>,
        val existingFiles: Map<String, String>,
        val toFetch: Map<Pair<String, String>, ValidatedWheel>,
        val fallback: Map<String, String>,
        val refused: Boolean,
        val refusalReason: String? = null,
    )

    private data class UnitResolution(
        val versions: Map<String, String>,
        val files: Map<String, String>,
        val staged: Map<String, File>,
        val refused: Boolean,
        val refusalReason: String? = null,
    )

    /** Whether to ask PyPI now: updates are on, a day has passed since the last answer, and hours since a failed try. */
    fun isUpdateDue(): Boolean {
        if (!sets.updatesOn()) return false
        val now = clock()
        return now - sets.checkedAt() >= CHECK_EVERY_MILLIS && now - sets.triedAt() >= RETRY_AFTER_MILLIS
    }

    suspend fun updateIfDue(): Outcome = checkLock.withLock {
        if (isUpdateDue()) checkLocked() else Outcome.NOT_DUE
    }

    /** Asks PyPI now and fetches a newer set if there is one. */
    suspend fun check(): Outcome = checkLock.withLock {
        checkLocked()
    }

    private suspend fun checkLocked(): Outcome = withContext(Dispatchers.IO) {
        sets.recordTry(clock())
        sets.cleanupStaleStaging()
        val seen = HashMap<String, EngineSets.Seen>()
        try {
            val latest = listOf("yt-dlp", "gallery-dl").associateWith { name ->
                currentCoroutineContext().ensureActive()
                latestVersion(name).also { seen[name] = it }.version
            }
            val releases = HashMap<String, JSONObject>()
            fun release(name: String, version: String) =
                releases.getOrPut("$name==$version") { releaseJson(name, version) }

            for (attempt in 0..1) {
                currentCoroutineContext().ensureActive()
                val allStaged = LinkedHashMap<String, File>()
                val stagingDir = sets.createStagingDir()
                try {
                    val startGeneration = sets.generation()
                    val previous = sets.newest()
                    val ytDlpFallback = fallbackUnit(previous, YT_DLP_UNIT)
                    val galleryDlFallback = fallbackUnit(previous, GALLERY_DL_UNIT)

                    val ytDlpPlan = planUnit(
                        unitName = "yt-dlp",
                        latestVersion = latest.getValue("yt-dlp"),
                        fallback = ytDlpFallback,
                        otherFallback = galleryDlFallback,
                        previous = previous,
                        resolveVersions = { desiredYtDlp ->
                            // yt-dlp checks its solver scripts against the ejs release it was built with.
                            val ejs = ejsFor(release("yt-dlp", desiredYtDlp))
                            linkedMapOf("yt-dlp" to desiredYtDlp, "yt-dlp-ejs" to ejs)
                        },
                        release = ::release,
                    )

                    currentCoroutineContext().ensureActive()

                    val galleryDlPlan = planUnit(
                        unitName = "gallery-dl",
                        latestVersion = latest.getValue("gallery-dl"),
                        fallback = galleryDlFallback,
                        otherFallback = ytDlpFallback,
                        previous = previous,
                        resolveVersions = { desiredGalleryDl ->
                            linkedMapOf("gallery-dl" to desiredGalleryDl)
                        },
                        release = ::release,
                    )

                    currentCoroutineContext().ensureActive()
                    if (sets.generation() != startGeneration) {
                        throw StaleEngineState("Engine sets changed while planning updates")
                    }

                    val plannedCombined = orderedVersions(ytDlpPlan.versions + galleryDlPlan.versions)
                    val plannedAnyRefused = ytDlpPlan.refused || galleryDlPlan.refused
                    val plannedRefusalNote = listOfNotNull(ytDlpPlan.refusalReason, galleryDlPlan.refusalReason)
                        .takeIf { it.isNotEmpty() }
                        ?.let { "Not updated: ${it.joinToString("; ")}" }

                    val (chosenYtDlpPlan, chosenGalleryDlPlan) = if (sets.isSkipped(plannedCombined)) {
                        val ytDlpOnly = ytDlpPlan to fallbackPlan("gallery-dl", galleryDlFallback, galleryDlPlan.refused, galleryDlPlan.refusalReason)
                        val galleryDlOnly = fallbackPlan("yt-dlp", ytDlpFallback, ytDlpPlan.refused, ytDlpPlan.refusalReason) to galleryDlPlan
                        val candidate = listOf(ytDlpOnly, galleryDlOnly).firstOrNull { (yt, gdl) ->
                            val candidateVersions = orderedVersions(yt.versions + gdl.versions)
                            hasNonBundled(candidateVersions) && !sets.isKept(candidateVersions) && !sets.isSkipped(candidateVersions)
                        }
                        if (candidate == null) {
                            sets.recordCheck(clock(), seen, plannedRefusalNote)
                            return@withContext Outcome.REFUSED
                        }
                        candidate
                    } else {
                        if (!hasNonBundled(plannedCombined)) {
                            sets.pruneSuperseded()
                            sets.recordCheck(clock(), seen, plannedRefusalNote)
                            return@withContext if (plannedAnyRefused) Outcome.REFUSED else Outcome.UP_TO_DATE
                        }
                        if (sets.isKept(plannedCombined)) {
                            sets.recordCheck(clock(), seen, plannedRefusalNote)
                            return@withContext if (plannedAnyRefused) Outcome.REFUSED else Outcome.UP_TO_DATE
                        }
                        ytDlpPlan to galleryDlPlan
                    }

                    val ytDlpResult = stageUnit(chosenYtDlpPlan, stagingDir)
                    allStaged.putAll(ytDlpResult.staged)
                    currentCoroutineContext().ensureActive()
                    val galleryDlResult = stageUnit(chosenGalleryDlPlan, stagingDir)
                    allStaged.putAll(galleryDlResult.staged)
                    currentCoroutineContext().ensureActive()

                    if (sets.generation() != startGeneration) {
                        throw StaleEngineState("Engine sets changed while staging updates")
                    }

                    val versions = orderedVersions(ytDlpResult.versions + galleryDlResult.versions)
                    val files = LinkedHashMap<String, String>()
                    val combinedFiles = ytDlpResult.files + galleryDlResult.files
                    for (pkg in ENGINE_PACKAGES) {
                        combinedFiles[pkg.name]?.let { files[pkg.name] = it }
                    }

                    val anyRefused = ytDlpResult.refused || galleryDlResult.refused
                    val refusalReasons = listOfNotNull(ytDlpResult.refusalReason, galleryDlResult.refusalReason)
                    val refusalNote = refusalReasons.takeIf { it.isNotEmpty() }?.let { "Not updated: ${it.joinToString("; ")}" }

                    val fromPypi = ENGINE_PACKAGES.map { it.name }.filter { !PyVersion.same(versions.getValue(it), bundled(it)) }
                    if (fromPypi.isEmpty()) {
                        sets.pruneSuperseded()
                        sets.recordCheck(clock(), seen, refusalNote)
                        return@withContext if (anyRefused) Outcome.REFUSED else Outcome.UP_TO_DATE
                    }
                    if (sets.isKept(versions)) {
                        sets.recordCheck(clock(), seen, refusalNote)
                        return@withContext if (anyRefused) Outcome.REFUSED else Outcome.UP_TO_DATE
                    }
                    if (sets.isSkipped(versions)) {
                        sets.recordCheck(clock(), seen, refusalNote)
                        return@withContext Outcome.REFUSED
                    }

                    sets.add(
                        EngineSets.EngineSet(versions, files, clock(), EngineSets.Status.NEW, pythonVersion = sets.pythonVersion),
                        allStaged,
                    )
                    val described = fromPypi.joinToString(" and ") { "$it ${versions[it]}" }
                    val note = if (refusalReasons.isEmpty()) {
                        "Fetched $described; used from the next start"
                    } else {
                        "Fetched $described; used from the next start (skipped: ${refusalReasons.joinToString("; ")})"
                    }
                    sets.recordCheck(clock(), seen, note)
                    return@withContext Outcome.DOWNLOADED
                } catch (e: StaleEngineState) {
                    if (attempt == 0) continue
                    throw e
                } catch (e: EngineSets.MissingSetFileException) {
                    if (attempt == 0) continue
                    throw e
                } finally {
                    allStaged.values.forEach { it.delete() }
                    sets.releaseStagingDir(stagingDir)
                }
            }
            Outcome.FAILED
        } catch (e: IOException) {
            sets.recordNote("Could not check for engine updates: ${e.message}")
            Outcome.FAILED
        } catch (e: org.json.JSONException) {
            sets.recordNote("Could not read PyPI's answer: ${e.message}")
            Outcome.FAILED
        }
    }

    private fun orderedVersions(combined: Map<String, String>): LinkedHashMap<String, String> {
        val ordered = LinkedHashMap<String, String>()
        for (pkg in ENGINE_PACKAGES) {
            ordered[pkg.name] = combined.getValue(pkg.name)
        }
        return ordered
    }

    private fun hasNonBundled(versions: Map<String, String>): Boolean =
        ENGINE_PACKAGES.any { !PyVersion.same(versions.getValue(it.name), bundled(it.name)) }

    private fun fallbackPlan(
        unitName: String,
        fallback: Map<String, String>,
        refused: Boolean,
        refusalReason: String?,
    ) = PlannedUnit(
        unitName = unitName,
        desired = fallback.getValue(unitName),
        versions = fallback,
        existingFiles = filesForExisting(fallback),
        toFetch = emptyMap(),
        fallback = fallback,
        refused = refused,
        refusalReason = refusalReason,
    )

    private fun fallbackUnit(previous: EngineSets.EngineSet?, unitPackages: List<String>): Map<String, String> {
        if (previous != null) {
            val prevVersions = unitPackages.associateWith { previous.versions.getValue(it) }
            val allReusable = prevVersions.all { (name, version) ->
                PyVersion.same(version, bundled(name)) || sets.fileFor(name, version) != null
            }
            if (allReusable) return prevVersions
        }
        return unitPackages.associateWith { bundled(it) }
    }

    private fun filesForExisting(versions: Map<String, String>): Map<String, String> {
        val files = LinkedHashMap<String, String>()
        for ((name, version) in versions) {
            if (!PyVersion.same(version, bundled(name))) {
                files[name] = sets.fileFor(name, version)
                    ?: throw StaleEngineState("Kept package for $name $version is missing")
            }
        }
        return files
    }

    private fun planUnit(
        unitName: String,
        latestVersion: String,
        fallback: Map<String, String>,
        otherFallback: Map<String, String>,
        previous: EngineSets.EngineSet?,
        resolveVersions: (desired: String) -> Map<String, String>,
        release: (name: String, version: String) -> JSONObject,
    ): PlannedUnit {
        val desired = newerOrBundled(unitName, latestVersion)
        if (PyVersion.same(desired, bundled(unitName))) {
            val bundledUnit = fallback.keys.associateWith { bundled(it) }
            return PlannedUnit(unitName, desired, bundledUnit, emptyMap(), emptyMap(), fallback, refused = false)
        }
        if (sets.isUnitSkipped(unitName, desired)) {
            return fallbackPlan(unitName, fallback, refused = true, refusalReason = null)
        }
        if (previous != null && PyVersion.same(previous.versions.getValue(unitName), desired)) {
            val prevUnit = fallback.keys.associateWith { previous.versions.getValue(it) }
            val allReusable = prevUnit.all { (name, version) ->
                PyVersion.same(version, bundled(name)) || sets.fileFor(name, version) != null
            }
            if (allReusable) {
                return PlannedUnit(unitName, desired, prevUnit, filesForExisting(prevUnit), emptyMap(), fallback, refused = false)
            }
        }

        return try {
            val unitVersions = resolveVersions(desired)
            val validationVersions = otherFallback + unitVersions
            val existingFiles = LinkedHashMap<String, String>()
            val toFetch = ArrayList<Pair<String, String>>()
            for ((name, version) in unitVersions) {
                if (PyVersion.same(version, bundled(name))) continue
                val existing = sets.fileFor(name, version)
                if (existing != null) {
                    existingFiles[name] = existing
                } else {
                    toFetch += name to version
                }
            }
            val validated = LinkedHashMap<Pair<String, String>, ValidatedWheel>()
            for (pkg in toFetch) {
                val (name, version) = pkg
                validated[pkg] = validate(name, version, release(name, version), validationVersions)
            }
            PlannedUnit(unitName, desired, unitVersions, existingFiles, validated, fallback, refused = false)
        } catch (e: Refused) {
            sets.skipUnit(unitName, desired)
            fallbackPlan(unitName, fallback, refused = true, refusalReason = e.message)
        }
    }

    private suspend fun stageUnit(plan: PlannedUnit, stagingDir: File): UnitResolution {
        if (plan.toFetch.isEmpty()) {
            return UnitResolution(plan.versions, plan.existingFiles, emptyMap(), plan.refused, plan.refusalReason)
        }
        val unitStaged = LinkedHashMap<String, File>()
        val unitFiles = LinkedHashMap(plan.existingFiles)
        return try {
            for ((pkg, wheel) in plan.toFetch) {
                currentCoroutineContext().ensureActive()
                val (name, version) = pkg
                unitStaged[name] = stageWheel(name, version, wheel, stagingDir)
                unitFiles[name] = "$name-$version.zip"
            }
            UnitResolution(plan.versions, unitFiles, unitStaged, refused = false)
        } catch (e: Refused) {
            unitStaged.values.forEach { it.delete() }
            sets.skipUnit(plan.unitName, plan.desired)
            UnitResolution(plan.fallback, filesForExisting(plan.fallback), emptyMap(), refused = true, refusalReason = e.message)
        } catch (e: Exception) {
            unitStaged.values.forEach { it.delete() }
            throw e
        }
    }

    private fun bundled(name: String) = sets.bundled.getValue(name)

    private fun newerOrBundled(name: String, latest: String) =
        if (PyVersion.compare(latest, bundled(name)) > 0) latest else bundled(name)

    /** The latest release of [name], or the one PyPI named last time when it answers that nothing changed. */
    private fun latestVersion(name: String): EngineSets.Seen {
        val previous = sets.seen(name)
        val request = Request.Builder().url(pypi.resolve("pypi/$name/json")!!)
            .apply { previous?.etag?.let { header("If-None-Match", it) } }
            .build()
        executeWithAllowedRedirects(request, pypiHosts).use { response ->
            if (response.code == 304 && previous != null) return previous
            if (!response.isSuccessful) throw IOException("PyPI answered ${response.code} for $name")
            val version = JSONObject(response.body!!.string()).getJSONObject("info").getString("version")
            if (!PyVersion.isValid(version) || PyVersion.isPrerelease(version)) throw IOException("$name $version is not a release")
            return EngineSets.Seen(response.header("ETag"), version)
        }
    }

    private fun releaseJson(name: String, version: String): JSONObject {
        val request = Request.Builder().url(pypi.resolve("pypi/$name/$version/json")!!).build()
        executeWithAllowedRedirects(request, pypiHosts).use { response ->
            if (!response.isSuccessful) throw IOException("PyPI answered ${response.code} for $name $version")
            return JSONObject(response.body!!.string())
        }
    }

    /** The yt-dlp-ejs version a yt-dlp release names (`yt-dlp-ejs==0.8.0; extra == "default"`). */
    private fun ejsFor(release: JSONObject): String {
        val version = requirements(release)
            .filter { it.name == "yt-dlp-ejs" && it.appliesTo(environment, setOf("default")) }
            .firstNotNullOfOrNull { requirement -> requirement.specifiers.singleOrNull { it.first == "==" }?.second }
            ?: throw Refused("yt-dlp ${release.getJSONObject("info").optString("version")} does not name its yt-dlp-ejs")
        if (!PyVersion.isValid(version) || version.endsWith(".*")) throw Refused("yt-dlp names yt-dlp-ejs $version")
        return version
    }

    private fun requirements(release: JSONObject): List<PyRequirement> {
        val lines = release.getJSONObject("info").optJSONArray("requires_dist") ?: JSONArray()
        return (0 until lines.length()).mapNotNull { i ->
            val line = lines.getString(i)
            PyRequirement.parse(line) ?: if (Regex("""\bextra\b""").containsMatchIn(line)) null else throw Refused("cannot read its requirement \"$line\"")
        }
    }

    /**
     * Checks that [name] [version] can run beside what the app carries and has an acceptable pure-Python wheel.
     */
    private fun validate(name: String, version: String, release: JSONObject, versions: Map<String, String>): ValidatedWheel {
        val label = "$name $version"
        val info = release.getJSONObject("info")
        info.optString("requires_python").takeIf { it.isNotBlank() && it != "null" }?.let { spec ->
            val python = PyRequirement.parse("python $spec")
            if (python == null || !python.allows(environment.pythonFullVersion)) throw Refused("$label needs Python $spec")
        }
        for (requirement in requirements(release)) {
            val engine = ENGINE_PACKAGES.firstOrNull { it.name == requirement.name }
            if (engine != null) {
                val applies = requirement.appliesTo(environment) || requirement.appliesTo(environment, setOf("default"))
                if (applies && !requirement.allows(versions.getValue(engine.name))) {
                    throw Refused("$label needs ${requirement.name} ${spec(requirement)}")
                }
                continue
            }
            val required = requirement.appliesTo(environment)
            if (!required && !requirement.appliesTo(environment, setOf("default"))) continue
            val installed = try {
                installedVersion(requirement.name)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw IOException("could not tell which ${requirement.name} the app has: ${e.message}")
            }
            if (installed == null) {
                // A library yt-dlp only uses when it is there (mutagen, brotli…) may be missing; a required one may not.
                if (required) throw Refused("$label needs ${requirement.name}, which the app does not have")
            } else if (!requirement.allows(installed)) {
                throw Refused("$label needs ${requirement.name} ${spec(requirement)}; the app has $installed")
            }
        }

        val wheel = pureWheel(release) ?: throw Refused("$label has no pure-Python wheel")
        val url = wheel.getString("url").toHttpUrlOrNull()
        if (url == null || (requireHttps && !url.isHttps)) throw Refused("$label's wheel URL must use HTTPS")
        if (url.host.lowercase(Locale.ROOT) !in allowedWheelHosts) throw Refused("$label's wheel is not on PyPI's file host")
        val size = wheel.optLong("size", -1)
        if (size > MAX_WHEEL_BYTES) throw Refused("$label's wheel is too large ($size bytes)")
        val sha256 = wheel.getJSONObject("digests").getString("sha256").lowercase(Locale.ROOT)
        return ValidatedWheel(url, sha256)
    }

    /**
     * Fetches, verifies and compiles [name] [version]'s wheel into a staged `.zip.tmp` file inside [stagingDir].
     * The caller promotes the staged file inside [EngineSets.add] and deletes it in `finally` if not promoted.
     */
    private suspend fun stageWheel(name: String, version: String, validated: ValidatedWheel, stagingDir: File): File {
        val label = "$name $version"
        stagingDir.mkdirs()
        val engine = ENGINE_PACKAGES.first { it.name == name }
        val download = File(stagingDir, "$name-$version.whl.download")
        val compiled = File(stagingDir, "$name-$version.zip.tmp")
        try {
            currentCoroutineContext().ensureActive()
            download(validated.url, download, validated.sha256, label)
            currentCoroutineContext().ensureActive()
            checkWheel(download, engine, version, label)
            currentCoroutineContext().ensureActive()
            try {
                compile(download, compiled, engine.module)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw IOException("could not compile $label: ${e.message}")
            }
            currentCoroutineContext().ensureActive()
            if (!compiled.isFile) throw IOException("could not compile $label")
            return compiled
        } catch (e: Exception) {
            compiled.delete()
            throw e
        } finally {
            download.delete()
        }
    }

    private fun spec(requirement: PyRequirement) = requirement.specifiers.joinToString(",") { it.first + it.second }

    /** The release's `py3-none-any` wheel, not yanked. */
    private fun pureWheel(release: JSONObject): JSONObject? {
        val urls = release.optJSONArray("urls") ?: return null
        return (0 until urls.length()).map { urls.getJSONObject(it) }.firstOrNull { file ->
            val filename = file.optString("filename")
            file.optString("packagetype") == "bdist_wheel" && !file.optBoolean("yanked") &&
                filename.endsWith("-none-any.whl") &&
                filename.removeSuffix("-none-any.whl").substringAfterLast('-').split('.').any { it == "py3" }
        }
    }

    private fun executeWithAllowedRedirects(initialRequest: Request, allowedHosts: Set<String>): Response {
        var current = initialRequest
        if (requireHttps && !current.url.isHttps) {
            throw IOException("Refused cleartext request to ${current.url.host}")
        }
        if (current.url.host.lowercase(Locale.ROOT) !in allowedHosts) {
            throw IOException("Refused request to disallowed host ${current.url.host}")
        }
        var redirects = 0
        while (true) {
            val response = httpClient.newCall(current).execute()
            if (response.code !in REDIRECT_CODES) return response
            val location = response.header("Location")?.trim()
            if (location.isNullOrEmpty()) return response
            if (redirects >= MAX_REDIRECTS) {
                response.close()
                throw IOException("Too many redirects (exceeded $MAX_REDIRECTS)")
            }
            val target = current.url.resolve(location)
            if (target == null) {
                response.close()
                throw IOException("Blocked redirect to invalid URL")
            }
            if ((requireHttps && !target.isHttps) || (current.url.isHttps && !target.isHttps)) {
                response.close()
                throw IOException("Blocked insecure redirect to ${target.scheme}://${target.host}")
            }
            if (target.host.lowercase(Locale.ROOT) !in allowedHosts) {
                response.close()
                throw IOException("Blocked redirect to disallowed host ${target.host}")
            }
            response.close()
            current = current.newBuilder().url(target).build()
            redirects++
        }
    }

    private fun download(url: HttpUrl, into: File, sha256: String, label: String) {
        val request = Request.Builder().url(url).build()
        executeWithAllowedRedirects(request, allowedWheelHosts).use { response ->
            if (!response.isSuccessful) throw IOException("the wheel for $label answered ${response.code}")
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            response.body!!.byteStream().use { input ->
                into.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_WHEEL_BYTES) throw IOException("the wheel for $label is too large")
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                    }
                }
            }
            val got = digest.digest().joinToString("") { "%02x".format(it) }
            if (got != sha256) throw IOException("the wheel for $label does not match PyPI's SHA-256")
        }
    }

    /** A wheel is a zip holding only the package, its metadata naming [engine] and [version], and no compiled code. */
    private fun checkWheel(wheel: File, engine: EnginePackage, version: String, label: String) {
        val zip = try {
            ZipFile(wheel)
        } catch (e: IOException) {
            throw IOException("the wheel for $label is not a zip")
        }
        zip.use { archive ->
            val seenNames = HashSet<String>()
            var distInfoDir: String? = null
            var dataDir: String? = null
            var hasInit = false
            var metadataEntry: ZipEntry? = null
            var metadataBytes: ByteArray? = null
            var declaredTotal = 0L
            var actualTotal = 0L
            val buffer = ByteArray(64 * 1024)

            val entries = archive.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val name = entry.name
                if (name.isEmpty() || name.startsWith("/") || '\\' in name || '\u0000' in name) {
                    throw IOException("the wheel for $label has an unsafe path $name")
                }
                if (!seenNames.add(name)) {
                    throw IOException("the wheel for $label has duplicate entry $name")
                }
                val normalized = if (entry.isDirectory && name.endsWith("/")) name.dropLast(1) else name
                val parts = normalized.split('/')
                if (parts.any { it.isEmpty() || it == "." || it == ".." }) {
                    throw IOException("the wheel for $label has an unsafe path $name")
                }
                if (!entry.isDirectory && parts.size < 2) {
                    throw IOException("the wheel for $label has a disallowed root entry $name")
                }
                val top = parts[0]
                when {
                    top == engine.module -> Unit
                    top.endsWith(".dist-info") -> {
                        if (distInfoDir == null) {
                            distInfoDir = top
                        } else if (distInfoDir != top) {
                            throw IOException("the wheel for $label has multiple metadata directories")
                        }
                    }
                    top.endsWith(".data") -> {
                        if (dataDir == null) {
                            dataDir = top
                        } else if (dataDir != top) {
                            throw IOException("the wheel for $label has multiple data directories")
                        }
                    }
                    else -> throw IOException("the wheel for $label holds unexpected entry $name")
                }

                if (!entry.isDirectory && isNativeBinary(name)) {
                    throw Refused("$label's wheel holds native code")
                }
                if (!entry.isDirectory && name == "${engine.module}/__init__.py") {
                    hasInit = true
                }
                val isMetadata = !entry.isDirectory && name.count { it == '/' } == 1 && name.endsWith(".dist-info/METADATA")
                if (isMetadata) {
                    if (metadataEntry != null) {
                        throw IOException("the wheel for $label has multiple metadata files")
                    }
                    metadataEntry = entry
                }

                val declaredSize = entry.size
                if (declaredSize > MAX_WHEEL_ENTRY_BYTES || (isMetadata && declaredSize > MAX_METADATA_BYTES)) {
                    throw IOException("the wheel for $label has an oversized entry $name")
                }
                if (declaredSize > 0) {
                    declaredTotal += declaredSize
                    if (declaredTotal > MAX_WHEEL_UNCOMPRESSED_BYTES) {
                        throw IOException("the wheel for $label exceeds uncompressed size limit")
                    }
                }
                if (!entry.isDirectory) {
                    val metadataOut = if (isMetadata) ByteArrayOutputStream() else null
                    var entryBytes = 0L
                    archive.getInputStream(entry).use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            entryBytes += read
                            actualTotal += read
                            if (entryBytes > MAX_WHEEL_ENTRY_BYTES || (isMetadata && entryBytes > MAX_METADATA_BYTES)) {
                                throw IOException("the wheel for $label has an oversized entry $name")
                            }
                            if (actualTotal > MAX_WHEEL_UNCOMPRESSED_BYTES) {
                                throw IOException("the wheel for $label exceeds uncompressed size limit")
                            }
                            metadataOut?.write(buffer, 0, read)
                        }
                    }
                    if (metadataOut != null) {
                        metadataBytes = metadataOut.toByteArray()
                    }
                }
            }

            if (dataDir != null && distInfoDir != null &&
                dataDir.removeSuffix(".data") != distInfoDir.removeSuffix(".dist-info")
            ) {
                throw IOException("the wheel for $label has a mismatched data directory")
            }
            if (!hasInit) throw IOException("the wheel for $label lacks ${engine.module}")
            val rawMetadata = metadataBytes ?: throw IOException("the wheel for $label has no metadata")

            var statedName: String? = null
            var statedVersion: String? = null
            for (line in String(rawMetadata, Charsets.UTF_8).lineSequence()) {
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                val header = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                val value = line.substring(colon + 1).trim()
                when (header) {
                    "name" -> if (statedName == null) statedName = value
                    "version" -> if (statedVersion == null) statedVersion = value
                }
            }
            if (statedName == null || PyRequirement.normalise(statedName) != PyRequirement.normalise(engine.name)) {
                throw IOException("the wheel for $label says it is named $statedName")
            }
            if (statedVersion == null || !PyVersion.same(statedVersion, version)) {
                throw IOException("the wheel for $label says it is $statedVersion")
            }
        }
    }

    companion object {
        const val CHECK_EVERY_MILLIS = 24L * 60 * 60 * 1000
        const val RETRY_AFTER_MILLIS = 6L * 60 * 60 * 1000
        const val MAX_WHEEL_BYTES = 50L * 1024 * 1024
        const val MAX_WHEEL_ENTRY_BYTES = 16L * 1024 * 1024
        const val MAX_WHEEL_UNCOMPRESSED_BYTES = 100L * 1024 * 1024
        const val MAX_METADATA_BYTES = 1L * 1024 * 1024
        const val MAX_REDIRECTS = 5
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val NATIVE = listOf(".so", ".pyd", ".dll", ".dylib")
        private val YT_DLP_UNIT = listOf("yt-dlp", "yt-dlp-ejs")
        private val GALLERY_DL_UNIT = listOf("gallery-dl")

        internal fun isNativeBinary(entryName: String): Boolean {
            val fileName = entryName.substringAfterLast('/').lowercase(Locale.ROOT)
            if (NATIVE.any { fileName.endsWith(it) }) return true
            val soIndex = fileName.indexOf(".so.")
            if (soIndex > 0) {
                val suffix = fileName.substring(soIndex + 4)
                if (suffix.isNotEmpty() && suffix.all { it in '0'..'9' || it == '.' } && suffix.any { it in '0'..'9' }) {
                    return true
                }
            }
            return false
        }

        private fun defaultClient() = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
