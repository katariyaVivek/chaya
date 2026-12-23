package com.chaya.app.adblock.engine

import java.util.Locale
import java.util.regex.Pattern

/**
 * Decides what to block and hide, from ad lists in the Adblock Plus format that EasyList and EasyPrivacy use
 * (the lists uBlock Origin starts with), with uBlock Origin's additions its own lists rely on.
 *
 * Network rules block requests: most are a bare host (`||ads.example.com^`), kept in a set and looked up by the
 * request's host and its parents; the rest are indexed by one word of their pattern and tried only on
 * addresses containing that word. Rules for whole pages (`$document`, uBlock's badware and scam sites) are kept
 * apart: they never block what a page loads, only a page sending the person there. Cosmetic rules hide page
 * elements: rules for a site are handed over whole, rules for every site (thousands of `.ad-banner`-like
 * selectors) only for the classes and ids a page actually has.
 *
 * Scriptlets (`##+js(...)`) are handed to the page's start script ([scriptlets]), those Chaya carries.
 *
 * A list's `!#if` blocks are read as uBlock Origin on a phone's Chromium reads them, without HTML filtering.
 *
 * Not supported, so skipped rather than half-applied: procedural selectors other than `:style()` and `:remove()`
 * (`:has-text`...), HTML filters (`##^`), and options that rewrite rather than block (`csp`, `removeparam`,
 * `replace`...) or that Chaya cannot see (`method`, `header`, `ipaddress`).
 */
class FilterEngine private constructor(
    private val resolver: DomainResolver,
    private val important: FilterSet,
    private val redirects: FilterSet,
    private val blocking: FilterSet,
    private val exceptions: FilterSet,
    private val documents: FilterSet,
    private val popupFilters: List<NetworkFilter>,
    private val popupExceptions: List<NetworkFilter>,
    private val pageExceptions: List<Pair<NetworkFilter, Int>>,
    private val cosmetics: CosmeticRules,
    private val scriptletRules: ScriptletRules,
    /** Rules in use, for the settings screen. */
    val ruleCount: Int,
) {

    /** A request the lists block, and what it gets instead: an empty answer, or the stand-in [redirect] names. */
    class Block internal constructor(val redirect: String?)

    /** What the lists say about the page at [url]. */
    fun page(url: String): PageContext {
        val lower = url.lowercase(Locale.ROOT)
        val host = hostOf(lower)
        val site = if (host.isEmpty()) "" else resolver.siteOf(host)
        var flags = 0
        val placeholder = PageContext(url, host, site, allowAll = false, noHiding = false, noGenericHiding = false)
        for ((filter, flag) in pageExceptions) {
            if (flags and flag == flag) continue
            if (filter.domains != null && !filter.domains.allows(host, site)) continue
            if (filter.matchesAddress(if (filter.matchCase) url else lower)) flags = flags or flag
        }
        if (flags == 0) return placeholder
        return PageContext(
            url, host, site,
            allowAll = flags and PAGE_DOCUMENT != 0,
            noHiding = flags and (PAGE_DOCUMENT or PAGE_ELEMHIDE) != 0,
            noGenericHiding = flags and PAGE_GENERICHIDE != 0,
        )
    }

    /** Whether a request for [url], of kind [type] (see [RequestType]), made by [page] should be blocked. */
    fun shouldBlock(url: String, type: Int, page: PageContext): Boolean = block(url, type, page) != null

    /** The lists' answer to a request for [url], of kind [type], made by [page]: null to let it through. */
    fun block(url: String, type: Int, page: PageContext): Block? {
        if (page.allowAll) return null
        val lower = url.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null
        val host = hostOf(lower)
        if (host.isEmpty()) return null
        var site: String? = null
        val requestSite = { site ?: resolver.siteOf(host).also { site = it } }
        var cachedTokens: List<String>? = null
        val tokens = { cachedTokens ?: uniqueTokens(lower).also { cachedTokens = it } }

        if (!important.isEmpty()) {
            important.findFirst(url, lower, host, type, page, requestSite, tokens)?.let {
                return Block(it.redirect)
            }
        }
        if (!redirects.isEmpty()) {
            redirects.findFirst(url, lower, host, type, page, requestSite, tokens)?.let {
                if (exceptions.matchesAny(url, lower, host, type, page, requestSite, tokens)) return null
                return Block(it.redirect)
            }
        }
        if (!blocking.matchesAny(url, lower, host, type, page, requestSite, tokens)) return null
        if (exceptions.matchesAny(url, lower, host, type, page, requestSite, tokens)) return null
        return Block(null)
    }

    /** Whether a new window opening [url] from [page] is an ad pop-up. */
    fun shouldBlockPopup(url: String, page: PageContext): Boolean {
        if (page.allowAll) return false
        val lower = url.lowercase(Locale.ROOT)
        val host = hostOf(lower)
        if (host.isEmpty()) return false
        val requestSite = { resolver.siteOf(host) }
        val blocking = popupFilters.firstOrNull { it.matchesPopup(url, lower, host, page, requestSite) } ?: return false
        if (blocking.important) return true
        return popupExceptions.none { it.matchesPopup(url, lower, host, page, requestSite) }
    }

    /**
     * Whether [url] is a page the lists keep the person from (`$document`: uBlock's badware, scam and fake-download
     * sites), unless the lists also let that page show everything.
     */
    fun isBlockedPage(url: String, page: PageContext): Boolean {
        if (page.allowAll) return false
        val lower = url.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        val host = hostOf(lower)
        if (host.isEmpty()) return false
        val requestSite = { resolver.siteOf(host) }
        var cachedTokens: List<String>? = null
        val tokens = { cachedTokens ?: uniqueTokens(lower).also { cachedTokens = it } }
        if (!documents.matchesAny(url, lower, host, RequestType.UNKNOWN, page, requestSite, tokens)) return false
        return !page(url).allowAll
    }

    /**
     * Whether the page should be stopped from going to [url], or a window from opening it: an ad pop-up by the lists,
     * an address on a host the lists block outright (`||ads.example^`, rules for every kind of request), as uBlock
     * Origin blocks such a page, or a page the lists keep people from ([isBlockedPage]).
     */
    fun shouldBlockNavigation(url: String, page: PageContext): Boolean =
        shouldBlockPopup(url, page) || shouldBlock(url, RequestType.UNKNOWN, page) || isBlockedPage(url, page)

    /**
     * The scriptlets to run in a document at [frame] (the page itself, or a frame's own address), each its name then
     * its arguments. [top] is the page the frame is in, for rules written for a page's frames (`example.com>>##+js`).
     */
    fun scriptlets(frame: PageContext, top: PageContext? = null): List<List<String>> =
        if (frame.allowAll || top?.allowAll == true) emptyList() else scriptletRules.forPage(frame, top)

    private fun NetworkFilter.matchesPopup(
        url: String,
        lower: String,
        host: String,
        page: PageContext,
        site: () -> String,
    ) =
        (domains == null || domains.allows(page.host, page.site)) &&
            (thirdParty == null || thirdParty == (site() != page.site)) &&
            matchesTarget(host, site) &&
            matchesAddress(if (matchCase) url else lower)

    /**
     * CSS hiding what the lists hide on [page] whatever it contains: rules for its site and the few rules for
     * every site that cannot be looked up by a class or id. Empty when nothing is hidden there.
     */
    fun pageCss(page: PageContext): String =
        if (page.allowAll || page.noHiding) "" else cosmetics.pageCss(page)

    /** CSS hiding the rules for every site that start with one of [tokens] (`.class` or `#id` names on the page). */
    fun genericCss(page: PageContext, tokens: Collection<String>): String =
        if (page.allowAll || page.noHiding || page.noGenericHiding) "" else cosmetics.genericCss(page, tokens)

    /**
     * The procedural selectors for [page] (uBlock Origin's `:has-text()`, `:upward()`...), which the page script runs
     * (`chaya-hide`); empty where nothing is hidden.
     */
    fun procedural(page: PageContext): List<String> =
        if (page.allowAll || page.noHiding) emptyList() else cosmetics.procedural(page)

    /** Whether rules for every site apply on [page], so the page script should report its classes and ids. */
    fun hidesGenerically(page: PageContext): Boolean = !(page.allowAll || page.noHiding || page.noGenericHiding)

    /**
     * Network rules of one kind (blocking, exceptions, or whole pages), indexed for lookup: bare hosts in a set,
     * rules for one host by that host, the rest by a word of their pattern; those without one by the sites they
     * are for (`$domain=`), and the few left tried on every request.
     */
    internal class FilterSet {
        val hosts = HashSet<String>()
        val byHost = HashMap<String, MutableList<NetworkFilter>>()
        val byToken = HashMap<String, MutableList<NetworkFilter>>()
        val byPage = HashMap<String, MutableList<NetworkFilter>>()
        val untokenized = ArrayList<NetworkFilter>()

        fun isEmpty(): Boolean =
            hosts.isEmpty() && byHost.isEmpty() && byToken.isEmpty() && byPage.isEmpty() && untokenized.isEmpty()

        /**
         * Returns the first matching filter in this tier, exiting on the first hit.
         * Used for `important` and `redirects` tiers (which never store bare `hosts`).
         */
        fun findFirst(
            url: String,
            lower: String,
            host: String,
            type: Int,
            page: PageContext,
            requestSite: () -> String,
            tokens: () -> List<String>,
        ): NetworkFilter? {
            if (isEmpty()) return null
            if (byHost.isNotEmpty()) {
                var suffix = host
                while (true) {
                    byHost[suffix]?.let { list ->
                        for (f in list) {
                            if (f.matchesKind(type, page, requestSite) && f.matchesTarget(host, requestSite)) {
                                return f
                            }
                        }
                    }
                    val dot = suffix.indexOf('.')
                    if (dot < 0) break
                    suffix = suffix.substring(dot + 1)
                }
            }
            return findNonHost(url, lower, host, type, page, requestSite, tokens)
        }

        /** Returns `true` on the first matching rule in this tier (including bare-host rules). */
        fun matchesAny(
            url: String,
            lower: String,
            host: String,
            type: Int,
            page: PageContext,
            requestSite: () -> String,
            tokens: () -> List<String>,
        ): Boolean {
            if (isEmpty()) return false
            if (hosts.isNotEmpty() || byHost.isNotEmpty()) {
                // A bare `||host^` rule applies to the host and everything under it.
                var suffix = host
                while (true) {
                    if (suffix in hosts) return true
                    byHost[suffix]?.let { list ->
                        for (f in list) {
                            if (f.matchesKind(type, page, requestSite) && f.matchesTarget(host, requestSite)) {
                                return true
                            }
                        }
                    }
                    val dot = suffix.indexOf('.')
                    if (dot < 0) break
                    suffix = suffix.substring(dot + 1)
                }
            }
            return findNonHost(url, lower, host, type, page, requestSite, tokens) != null
        }

        private fun findNonHost(
            url: String,
            lower: String,
            host: String,
            type: Int,
            page: PageContext,
            requestSite: () -> String,
            tokens: () -> List<String>,
        ): NetworkFilter? {
            if (byToken.isNotEmpty()) {
                for (token in tokens()) {
                    byToken[token]?.let { list ->
                        for (f in list) if (f.matches(url, lower, host, type, page, requestSite)) return f
                    }
                }
            }
            for (f in untokenized) if (f.matches(url, lower, host, type, page, requestSite)) return f
            if (byPage.isNotEmpty()) {
                var name = page.host
                while (true) {
                    byPage[name]?.let { list ->
                        for (f in list) if (f.matches(url, lower, host, type, page, requestSite)) return f
                    }
                    val dot = name.indexOf('.')
                    if (dot < 0) break
                    name = name.substring(dot + 1)
                }
                byPage[page.siteWildcard]?.let { list ->
                    for (f in list) if (f.matches(url, lower, host, type, page, requestSite)) return f
                }
            }
            return null
        }
    }

    /** Collects rules line by line, then builds the engine. Not thread-safe; build once, then share the engine. */
    class Builder(private val resolver: DomainResolver) {
        private val important = FilterSet()
        private val redirects = FilterSet()
        private val blocking = FilterSet()
        private val exceptions = FilterSet()
        private val documents = FilterSet()
        private val popupFilters = ArrayList<NetworkFilter>()
        private val popupExceptions = ArrayList<NetworkFilter>()
        private val pageExceptions = ArrayList<Pair<NetworkFilter, Int>>()
        private val cosmetics = CosmeticRules.Builder()
        private val scriptlets = ScriptletRules.Builder()
        /** Network rules, read once every list is in so a `$badfilter` can take back a rule from any list. */
        private val networkLines = ArrayList<String>()
        private val badFilters = HashSet<String>()
        private var count = 0

        /** The `!#if` blocks the line being read is in: whether each one's lines apply. */
        private val conditions = ArrayList<Boolean>()

        /**
         * Whether the list being read is one of uBlock Origin's own, which may use the scriptlets uBlock keeps for
         * them (`trusted-...`).
         */
        var trusted: Boolean = false

        /** Adds one line of a list; comments, blank lines and rules this engine does not support are skipped. */
        fun add(rawLine: String) {
            val line = rawLine.trim()
            if (line.startsWith("!#")) {
                directive(line)
                return
            }
            if (conditions.isNotEmpty() && !conditions.last()) return
            if (line.isEmpty() || line[0] == '!' || line[0] == '[') return
            val cosmetic = CosmeticRules.separatorIn(line)
            if (cosmetic != null) {
                val added = if (line.startsWith("+js(", line.indexOf(cosmetic) + cosmetic.length)) {
                    scriptlets.add(line, cosmetic, trusted)
                } else {
                    cosmetics.add(line, cosmetic)
                }
                if (added) count++
                return
            }
            // Scriptlet and CSS-injecting rules in AdGuard's syntax (`#$#`, `#%#`...) are not applied.
            if (line.contains('#') && OTHER_COSMETIC.containsMatchIn(line)) return
            if (line.contains("badfilter")) {
                badfilterRemoved(line)?.let { takenBack ->
                    badFilters += normalized(takenBack)
                    return
                }
            }
            networkLines += line
        }

        /** Adds a whole list; an `!#if` it leaves open ends with it. */
        fun addAll(lines: Sequence<String>) {
            lines.forEach(::add)
            conditions.clear()
        }

        fun build(): FilterEngine {
            for (line in networkLines) {
                if (badFilters.isNotEmpty() && normalized(line) in badFilters) continue
                if (addNetwork(line)) count++
            }
            networkLines.clear()
            return FilterEngine(
                resolver, important, redirects, blocking, exceptions, documents, popupFilters, popupExceptions,
                pageExceptions, cosmetics.build(), scriptlets.build(), count,
            )
        }

        /** `!#if`, `!#else` and `!#endif`; other `!#` lines (an `!#include` left in a list) are comments. */
        private fun directive(line: String) {
            val outer = conditions.isEmpty() || conditions.last()
            when {
                line.startsWith("!#if ") || line == "!#if" -> conditions += outer && ListConditions.holds(line.substring(4))
                line.startsWith("!#else") -> if (conditions.isNotEmpty()) {
                    val enclosing = conditions.size < 2 || conditions[conditions.size - 2]
                    conditions[conditions.size - 1] = enclosing && !conditions.last()
                }
                line.startsWith("!#endif") -> if (conditions.isNotEmpty()) conditions.removeAt(conditions.size - 1)
            }
        }

        private fun addNetwork(line: String): Boolean {
            val exception = line.startsWith("@@")
            var body = if (exception) line.substring(2) else line
            var options = ""
            val dollar = body.lastIndexOf('$')
            if (dollar >= 0 && !(body.startsWith("/") && body.endsWith("/"))) {
                options = body.substring(dollar + 1)
                body = body.substring(0, dollar)
            }
            val isRegex = body.length >= 2 && body.startsWith("/") && body.endsWith("/")

            var positive = 0
            var negative = 0
            var thirdParty: Boolean? = null
            var domains: DomainConstraint? = null
            var important = false
            var matchCase = false
            var popup = false
            var document = false
            var pageFlags = 0
            var denyAllow: Array<String>? = null
            var to: DomainConstraint? = null
            var redirect: String? = null
            var all = false
            if (options.isNotEmpty()) {
                for (rawOption in options.split(',')) {
                    val option = rawOption.trim()
                    if (option.isEmpty()) continue
                    val negated = option.startsWith("~")
                    val name = (if (negated) option.substring(1) else option).substringBefore('=').lowercase(Locale.ROOT)
                    val value = option.substringAfter('=', "")
                    val kind = RequestType.ofOption(name)
                    when {
                        kind != null -> if (negated) negative = negative or kind else positive = positive or kind
                        name == "third-party" || name == "3p" || name == "strict3p" -> thirdParty = !negated
                        name == "first-party" || name == "1p" || name == "strict1p" -> thirdParty = negated
                        name == "domain" || name == "from" -> domains = DomainConstraint.parse(value, '|')
                        name == "to" -> to = DomainConstraint.parse(value, '|') ?: return false
                        name == "denyallow" -> denyAllow = value.lowercase(Locale.ROOT).split('|').map { it.trim() }
                            .filter { it.isNotEmpty() && !it.startsWith("~") }.toTypedArray().takeIf { it.isNotEmpty() }
                            ?: return false
                        name == "important" -> important = true
                        name == "match-case" -> matchCase = true
                        name == "popup" -> popup = true
                        name == "document" || name == "doc" -> if (exception) pageFlags = pageFlags or PAGE_DOCUMENT else document = true
                        name == "elemhide" || name == "ehide" -> if (exception) pageFlags = pageFlags or PAGE_ELEMHIDE else return false
                        name == "generichide" || name == "ghide" -> if (exception) pageFlags = pageFlags or PAGE_GENERICHIDE else return false
                        // A blocking rule that hands the page a harmless stand-in: the stand-in when Chaya has it.
                        name == "redirect" -> if (exception) return false else redirect = value.lowercase(Locale.ROOT).substringBefore(':')
                        name == "empty" -> if (exception) return false else redirect = "empty"
                        name == "mp4" -> if (exception) return false else redirect = "noopmp4-1s"
                        // Every kind of request, and pop-ups and pages too.
                        name == "all" -> all = true
                        else -> return false // rewrites, redirect-rule, csp, removeparam, method, header...
                    }
                }
            }

            var pattern = body
            var hostAnchored = false
            var startAnchored = false
            var endAnchored = false
            var regex: Regex? = null
            if (isRegex) {
                regex = compileRegex(body.substring(1, body.length - 1), matchCase) ?: return false
                // A regular expression with nothing to narrow it would be tried on every address of every page.
                if (domains == null && to == null && positive == 0 && thirdParty == null && !popup && pageFlags == 0) {
                    if (regexToken(body.substring(1, body.length - 1)) == null) return false
                }
            } else {
                if (pattern.startsWith("||")) {
                    hostAnchored = true
                    pattern = pattern.substring(2)
                } else if (pattern.startsWith("|")) {
                    startAnchored = true
                    pattern = pattern.substring(1)
                }
                if (pattern.endsWith("|")) {
                    endAnchored = true
                    pattern = pattern.dropLast(1)
                }
                while (pattern.startsWith("*") && !hostAnchored && !startAnchored) pattern = pattern.substring(1)
                while (pattern.endsWith("*") && !endAnchored) pattern = pattern.dropLast(1)
                if (!matchCase) pattern = pattern.lowercase(Locale.ROOT)
                // A rule matching everything with nothing to narrow it would block the web; lists never mean that.
                if (pattern.isEmpty() && domains == null && to == null && !popup && pageFlags == 0) return false
            }

            val anyType = positive == 0 && negative == 0
            val types = when {
                positive != 0 -> positive
                negative != 0 -> RequestType.ALL and negative.inv()
                else -> RequestType.ALL
            }
            val filter = NetworkFilter(
                pattern, hostAnchored, startAnchored, endAnchored, matchCase, types, anyType, thirdParty, domains,
                important, denyAllow, to, redirect, regex,
            )

            if (pageFlags != 0) {
                pageExceptions += filter to pageFlags
                return true
            }
            if (popup || all) (if (exception) popupExceptions else popupFilters) += filter
            // Whole pages are never blocked as a request, only as a place the page or a pop-up sends the person.
            if ((document || all) && !exception) add(documents, filter, regex, pattern, hostAnchored, endAnchored)
            // A rule only for pop-ups or pages (`$popup`, `$doc`) leaves the page's own requests alone.
            if (all || !anyType || !(popup || document)) {
                val target = when {
                    exception -> exceptions
                    filter.important -> this.important
                    filter.redirect != null -> redirects
                    else -> blocking
                }
                add(target, filter, regex, pattern, hostAnchored, endAnchored)
            }
            return true
        }

        private fun add(
            set: FilterSet,
            filter: NetworkFilter,
            regex: Regex?,
            pattern: String,
            hostAnchored: Boolean,
            endAnchored: Boolean,
        ) {
            if (regex == null) {
                val bareHost = hostAnchored && !endAnchored && pattern.endsWith("^") &&
                    pattern.dropLast(1).let { h -> h.isNotEmpty() && h.all { it.isLetterOrDigit() || it == '.' || it == '-' } }
                if (bareHost) {
                    val host = pattern.dropLast(1)
                    val plain = filter.anyType && filter.thirdParty == null && filter.domains == null &&
                        !filter.important && filter.denyAllow == null && filter.to == null && filter.redirect == null
                    if (plain) set.hosts += host else set.byHost.getOrPut(host) { ArrayList(1) } += filter
                    return
                }
            }
            val token = if (regex != null) regexToken(regex.pattern) else bestToken(pattern, filter.hostAnchored || filter.startAnchored, endAnchored)
            val pages = filter.domains?.include
            when {
                token != null -> set.byToken.getOrPut(token) { ArrayList(1) } += filter
                // Found through the page instead: such a rule cannot apply on any other.
                !pages.isNullOrEmpty() -> pages.forEach { set.byPage.getOrPut(it) { ArrayList(1) } += filter }
                else -> set.untokenized += filter
            }
        }
    }

    internal companion object {
        const val PAGE_DOCUMENT = 1
        const val PAGE_ELEMHIDE = 2
        const val PAGE_GENERICHIDE = 4
        private val OTHER_COSMETIC = Regex("#@?[?$%]#")

        /** The rule with its `badfilter` option removed, or null when `badfilter` is not one of its options. */
        fun badfilterRemoved(line: String): String? {
            val dollar = line.lastIndexOf('$')
            if (dollar < 0) return null
            val options = line.substring(dollar + 1).split(',')
            if (options.none { it.trim() == "badfilter" }) return null
            val kept = options.filter { it.trim() != "badfilter" }
            return if (kept.all { it.trim().isEmpty() }) {
                line.substring(0, dollar)
            } else {
                line.substring(0, dollar) + "$" + kept.joinToString(",")
            }
        }

        /** Words in nearly every address; a rule indexed by one of them would be tried on almost every request. */
        private val COMMON_WORDS = setOf("http", "https", "www", "com", "net", "org", "js", "html", "php", "cdn")

        fun isTokenChar(c: Char): Boolean = c in 'a'..'z' || c in '0'..'9' || c == '%'

        /** Deduplicated tokens of length >= 2 in [lower], avoiding substring allocations for duplicates. */
        fun uniqueTokens(lower: String): List<String> {
            val out = ArrayList<String>(16)
            var seen: HashSet<String>? = null
            var start = -1
            for (i in 0..lower.length) {
                val word = i < lower.length && isTokenChar(lower[i])
                if (word && start < 0) start = i
                if (!word && start >= 0) {
                    val len = i - start
                    if (len >= 2) {
                        if (seen != null) {
                            val token = lower.substring(start, i)
                            if (seen.add(token)) out += token
                        } else {
                            var dup = false
                            for (k in 0 until out.size) {
                                val existing = out[k]
                                if (existing.length == len && lower.regionMatches(start, existing, 0, len)) {
                                    dup = true
                                    break
                                }
                            }
                            if (!dup) {
                                val token = lower.substring(start, i)
                                out += token
                                if (out.size == 32) seen = HashSet(out)
                            }
                        }
                    }
                    start = -1
                }
            }
            return out
        }

        /**
         * A rule's text for comparing with a `$badfilter`: its options in one order, the separator left where it was.
         * A `$badfilter` rule names the rule it takes back exactly, give or take the order of its options.
         */
        fun normalized(line: String): String {
            val body = line.trim().trimEnd('$', ',')
            if (body.startsWith("/") && body.endsWith("/")) return body
            val dollar = body.lastIndexOf('$')
            if (dollar < 0) return body
            val options = body.substring(dollar + 1).split(',').map { it.trim() }.filter { it.isNotEmpty() }.sorted()
            return if (options.isEmpty()) body.substring(0, dollar) else body.substring(0, dollar) + "$" + options.joinToString(",")
        }

        /**
         * A list's regular expression (written for JavaScript) as one this phone can run, or null when it cannot: the
         * syntax the two disagree on is refused rather than read differently.
         */
        fun compileRegex(source: String, matchCase: Boolean): Regex? {
            if (!isSupportedRegex(source)) return null
            return runCatching {
                if (matchCase) {
                    Pattern.compile(source).toRegex()
                } else {
                    Pattern.compile(source, Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE).toRegex()
                }
            }.getOrNull()
        }

        /**
         * Rejects regex constructs where JavaScript, Android ICU/JVM, and Windows Rust `regex` disagree: empty
         * patterns, `[^]`, lookarounds, backreferences, named capture groups, and character-class intersections (`&&`
         * inside `[...]`). Escaped sequences and character-class literals are skipped so valid patterns still compile.
         */
        private fun isSupportedRegex(source: String): Boolean {
            if (source.isEmpty()) return false
            var inClass = false
            var i = 0
            while (i < source.length) {
                val c = source[i]
                if (inClass) {
                    when {
                        c == '\\' -> {
                            if (i + 1 >= source.length) return false
                            i += 2
                        }
                        c == '&' && i + 1 < source.length && source[i + 1] == '&' -> return false
                        c == ']' -> {
                            inClass = false
                            i++
                        }
                        else -> i++
                    }
                } else {
                    when (c) {
                        '\\' -> {
                            if (i + 1 >= source.length) return false
                            val next = source[i + 1]
                            if (next in '1'..'9') return false
                            if (next == 'k' && i + 2 < source.length && source[i + 2] == '<') return false
                            i += 2
                        }
                        '[' -> {
                            if (i + 2 < source.length && source[i + 1] == '^' && source[i + 2] == ']') return false
                            inClass = true
                            i++
                            if (i < source.length && source[i] == '^') i++
                            if (i < source.length && source[i] == ']') i++
                        }
                        '(' -> {
                            if (i + 2 < source.length && source[i + 1] == '?') {
                                val c2 = source[i + 2]
                                if (c2 == '=' || c2 == '!' || c2 == '<') return false
                                if (c2 == 'P' && i + 3 < source.length && source[i + 3] == '<') return false
                            }
                            i++
                        }
                        else -> i++
                    }
                }
            }
            return true
        }

        /**
         * A word every address the regular expression [source] matches holds whole, to index the rule by: a run of
         * letters and digits written plainly, outside any group or class and not made optional, with a separator
         * written plainly on each side (`\/`, `\.`, `=`, `-`) or the start or end of the address. Null when there is
         * no such word, or the expression has an alternative at its top.
         */
        fun regexToken(source: String): String? {
            // The expression as a row of items: a plain character, or ANY (anything else), START or END.
            val items = ArrayList<Int>()
            val optional = ArrayList<Boolean>()
            fun item(code: Int) {
                items += code
                optional += false
            }
            var i = 0
            while (i < source.length) {
                when (val c = source[i]) {
                    '\\' -> {
                        if (i + 1 >= source.length) return null
                        val next = source[i + 1]
                        // \d, \w, \b, \x2f... stand for more than one character; \/ and \. for themselves.
                        item(if (next.isLetterOrDigit()) ANY else next.code)
                        i += 2
                    }
                    '[' -> {
                        i = endOfClass(source, i)
                        item(ANY)
                    }
                    '(' -> {
                        var depth = 1
                        i++
                        while (i < source.length && depth > 0) {
                            when (source[i]) {
                                '\\' -> i++
                                '[' -> i = endOfClass(source, i) - 1
                                '(' -> depth++
                                ')' -> depth--
                            }
                            i++
                        }
                        item(ANY)
                    }
                    '|' -> return null
                    '^' -> {
                        item(if (items.isEmpty()) START else ANY)
                        i++
                    }
                    '$' -> {
                        item(END)
                        i++
                    }
                    '?', '*', '+' -> {
                        if (optional.isNotEmpty()) optional[optional.size - 1] = true
                        i++
                    }
                    '{' -> {
                        if (optional.isNotEmpty()) optional[optional.size - 1] = true
                        i = source.indexOf('}', i).let { if (it < 0) return null else it + 1 }
                    }
                    '.' -> {
                        item(ANY)
                        i++
                    }
                    else -> {
                        item(c.lowercaseChar().code)
                        i++
                    }
                }
            }
            fun isWord(k: Int) = !optional[k] && items[k] >= 0 && isTokenChar(items[k].toChar())
            fun isSeparator(k: Int) = !optional[k] && items[k] >= 0 && !isTokenChar(items[k].toChar())
            var best: String? = null
            var bestScore = 0
            var start = -1
            for (k in 0..items.size) {
                if (k < items.size && isWord(k)) {
                    if (start < 0) start = k
                    continue
                }
                if (start < 0) continue
                val left = start > 0 && (items[start - 1] == START || isSeparator(start - 1))
                val right = k < items.size && (items[k] == END || isSeparator(k))
                if (left && right && k - start >= 3) {
                    val word = buildString { for (w in start until k) append(items[w].toChar()) }
                    val score = word.length + if (word in COMMON_WORDS) 0 else 100
                    if (score > bestScore) {
                        best = word
                        bestScore = score
                    }
                }
                start = -1
            }
            return best
        }

        private const val ANY = -1
        private const val START = -2
        private const val END = -3

        /** Where the character class opening at [open] in [source] ends: just after its `]`. */
        private fun endOfClass(source: String, open: Int): Int {
            var i = open + 1
            if (i < source.length && source[i] == '^') i++
            if (i < source.length && source[i] == ']') i++
            while (i < source.length && source[i] != ']') {
                if (source[i] == '\\') i++
                i++
            }
            return minOf(i + 1, source.length)
        }

        /**
         * The word of [pattern] to index the rule by: a run of letters and digits that is a whole word in any
         * address the rule matches, so it is bounded by separators or anchors and never by a `*`. The longest
         * uncommon one, or null when there is none and the rule must be tried on every request.
         */
        fun bestToken(pattern: String, anchoredStart: Boolean, anchoredEnd: Boolean): String? {
            val lower = pattern.lowercase(Locale.ROOT)
            var best: String? = null
            var bestScore = 0
            var start = -1
            for (i in 0..lower.length) {
                val word = i < lower.length && isTokenChar(lower[i])
                if (word && start < 0) start = i
                if (!word && start >= 0) {
                    val leftBounded = if (start == 0) anchoredStart else lower[start - 1] != '*'
                    val rightBounded = if (i == lower.length) anchoredEnd else lower[i] != '*'
                    if (leftBounded && rightBounded && i - start >= 2) {
                        val candidate = lower.substring(start, i)
                        val score = (i - start) + if (candidate in COMMON_WORDS) 0 else 100
                        if (score > bestScore) {
                            best = candidate
                            bestScore = score
                        }
                    }
                    start = -1
                }
            }
            return best
        }

        /** The host of an address, lower case, without user, port or trailing dot; empty when there is none. */
        fun hostOf(url: String): String {
            val schemeEnd = url.indexOf("://")
            if (schemeEnd < 0) return ""
            val authority = schemeEnd + 3
            var pathStart = authority
            while (pathStart < url.length && url[pathStart] != '/' && url[pathStart] != '?' && url[pathStart] != '#') {
                pathStart++
            }
            // user:password@host — the host starts after the last @ before the path.
            val at = url.lastIndexOf('@', pathStart - 1)
            val start = if (at >= authority) at + 1 else authority
            val end = if (start < pathStart && url[start] == '[') {
                val close = url.indexOf(']', start + 1)
                if (close in (start + 1) until pathStart) close + 1 else pathStart
            } else {
                var i = start
                while (i < pathStart && url[i] != ':') i++
                i
            }
            return url.substring(start, end).lowercase(Locale.ROOT).trimEnd('.')
        }
    }
}

/**
 * The conditions of a list's `!#if` lines, as uBlock Origin answers them on a phone's Chromium: a mobile Chromium
 * browser, without HTML filtering or IP addresses. Names it does not know are false, as uBlock reads them.
 */
internal object ListConditions {
    private val TRUE = setOf("env_chromium", "env_mobile", "cap_user_stylesheet", "ext_ublock")

    /** Whether `!#if` [expression] holds: names, `!`, `&&`, `||` and parentheses. */
    fun holds(expression: String): Boolean = Parser(expression.trim()).or()

    private class Parser(val text: String) {
        var at = 0
        fun or(): Boolean {
            var value = and()
            while (take("||")) value = and() || value
            return value
        }
        fun and(): Boolean {
            var value = unary()
            while (take("&&")) value = unary() && value
            return value
        }
        fun unary(): Boolean {
            skip()
            if (take("!")) return !unary()
            if (take("(")) {
                val value = or()
                take(")")
                return value
            }
            val start = at
            while (at < text.length && (text[at].isLetterOrDigit() || text[at] == '_')) at++
            return text.substring(start, at) in TRUE
        }
        fun take(token: String): Boolean {
            skip()
            if (!text.startsWith(token, at)) return false
            at += token.length
            return true
        }
        fun skip() {
            while (at < text.length && text[at] == ' ') at++
        }
    }
}
