package com.chaya.app.adblock.engine

import java.util.Locale

/**
 * One network rule from an ad list, such as `||ads.example.com/banner^$script,third-party`, past parsing.
 *
 * [pattern] is the address pattern without its anchors: `*` stands for anything, `^` for a separator (any
 * character that is not a letter, digit or one of `_-.%`, or the end of the address). It is lower case unless
 * the rule asked for `match-case`. A rule written as a regular expression (`/^https:\/\/[a-z]{8}\.com\//`) has
 * [regex] instead, and its pattern is unused.
 */
internal class NetworkFilter(
    val pattern: String,
    /** `||`: the pattern starts at the beginning of the address's host or of one of its labels. */
    val hostAnchored: Boolean,
    /** `|` at the start: the pattern starts at the beginning of the address. */
    val startAnchored: Boolean,
    /** `|` at the end: the pattern ends at the end of the address. */
    val endAnchored: Boolean,
    val matchCase: Boolean,
    /** The kinds of request it applies to; [RequestType.ALL] when the rule names none. */
    val types: Int,
    /** Rule names no kind of request, so it also applies to requests of unknown kind. */
    val anyType: Boolean,
    /** True for third-party requests only, false for first-party only, null for both. */
    val thirdParty: Boolean?,
    val domains: DomainConstraint?,
    val important: Boolean,
    /** `$denyallow=a.com|b.com`: the rule leaves requests to these hosts (and under them) alone. */
    val denyAllow: Array<String>? = null,
    /** `$to=a.com|~b.com`: the rule applies only to requests to these hosts. */
    val to: DomainConstraint? = null,
    /** `$redirect=noop.js`: what a blocked request gets instead (see RedirectResources); null for an empty answer. */
    val redirect: String? = null,
    val regex: Regex? = null,
) {
    fun matches(
        url: String,
        lowerUrl: String,
        host: String,
        type: Int,
        page: PageContext,
        requestSite: () -> String,
    ): Boolean {
        if (!matchesKind(type, page, requestSite)) return false
        if (!matchesTarget(host, requestSite)) return false
        return matchesAddress(if (matchCase) url else lowerUrl)
    }

    /** Whether the rule's kinds of request, pages and party allow it here; the address is checked apart. */
    fun matchesKind(type: Int, page: PageContext, requestSite: () -> String): Boolean {
        if (anyType) {
            if (type != RequestType.UNKNOWN && types and type == 0) return false
        } else if (type == RequestType.UNKNOWN || types and type == 0) {
            return false
        }
        if (domains != null && !domains.allows(page.host, page.site)) return false
        if (thirdParty != null && thirdParty != (requestSite() != page.site)) return false
        return true
    }

    /** Whether `$denyallow` and `$to` let the rule apply to a request to [host]. */
    fun matchesTarget(host: String, requestSite: () -> String): Boolean {
        if (denyAllow == null && to == null) return true
        if (denyAllow != null && denyAllow.any { host == it || host.endsWith(".$it") }) return false
        if (to != null && !to.allows(host, requestSite())) return false
        return true
    }

    /** Whether the address matches the pattern, honouring the anchors. */
    fun matchesAddress(url: String): Boolean {
        // A list's expression that runs away on a long address (too deep for the phone's engine) matches nothing.
        val expression = regex
        if (expression != null) return runCatching { expression.containsMatchIn(url) }.getOrDefault(false)
        if (hostAnchored) {
            val hostStart = url.indexOf("://").let { if (it < 0) return false else it + 3 }
            val hostEnd = hostEndOf(url, hostStart)
            var start = hostStart
            while (start < hostEnd) {
                if (matchAt(url, start)) return true
                val dot = url.indexOf('.', start)
                if (dot < 0 || dot >= hostEnd) return false
                start = dot + 1
            }
            return false
        }
        if (startAnchored) return matchAt(url, 0)
        if (pattern.isEmpty()) return true
        // Unanchored: try every place the pattern's first plain character appears.
        val first = pattern[0]
        if (first == '*' || first == '^') {
            for (start in 0..url.length) if (matchAt(url, start)) return true
            return false
        }
        var start = url.indexOf(first)
        while (start >= 0) {
            if (matchAt(url, start)) return true
            start = url.indexOf(first, start + 1)
        }
        return false
    }

    private fun matchAt(url: String, start: Int): Boolean = matchFrom(url, start)

    private fun matchFrom(url: String, urlIndex: Int): Boolean {
        var i = 0
        var j = urlIndex
        var starI = -1
        var starJ = 0

        while (true) {
            if (i < pattern.length) {
                when (val c = pattern[i]) {
                    '*' -> {
                        while (i < pattern.length && pattern[i] == '*') i++
                        if (i == pattern.length) return true
                        starI = i
                        starJ = j
                        continue
                    }
                    '^' -> {
                        if (j == url.length) {
                            i++ // a separator may also be the end of the address
                            continue
                        }
                        if (isSeparator(url[j])) {
                            i++
                            j++
                            continue
                        }
                    }
                    else -> {
                        if (j < url.length && url[j] == c) {
                            i++
                            j++
                            continue
                        }
                    }
                }
            } else if (!endAnchored || j == url.length) {
                return true
            }

            if (starI >= 0 && starJ < url.length) {
                starJ++
                j = starJ
                i = starI
                continue
            }
            return false
        }
    }

    companion object {
        fun isSeparator(c: Char): Boolean =
            !(c.isLetterOrDigit() || c == '_' || c == '-' || c == '.' || c == '%')

        /** Where the host part of [url] ends: at its path, query, fragment or port. */
        fun hostEndOf(url: String, hostStart: Int): Int {
            var i = hostStart
            while (i < url.length) {
                val c = url[i]
                if (c == '/' || c == '?' || c == '#' || c == ':') return i
                i++
            }
            return i
        }
    }
}

/**
 * Which pages a rule applies on (`domain=a.com|~b.a.com`). A name ending in `.*` stands for that name under any
 * ending (`example.*` for example.com, example.co.uk...).
 */
internal class DomainConstraint(
    /** The sites named (a host, or `name.*` for every site of that name); empty when the rule names only exclusions. */
    val include: Array<String>,
    private val exclude: Array<String>,
) {
    fun allows(host: String, site: String): Boolean {
        if (exclude.any { covers(it, host, site) }) return false
        return include.isEmpty() || include.any { covers(it, host, site) }
    }

    companion object {
        fun covers(domain: String, host: String, site: String): Boolean {
            if (domain.endsWith(".*")) return site.substringBefore('.') == domain.dropLast(2)
            return host == domain || host.endsWith(".$domain")
        }

        /** Parses `a.com|~b.a.com` (a `domain=` option) or `a.com,~b.a.com` (a cosmetic rule's sites). */
        fun parse(value: String, separator: Char): DomainConstraint? {
            val include = ArrayList<String>()
            val exclude = ArrayList<String>()
            for (raw in value.split(separator)) {
                val name = raw.trim().lowercase(Locale.ROOT)
                if (name.isEmpty()) continue
                if (name.startsWith("~")) exclude += name.substring(1) else include += name
            }
            if (include.isEmpty() && exclude.isEmpty()) return null
            return DomainConstraint(include.toTypedArray(), exclude.toTypedArray())
        }
    }
}

/**
 * The page a request comes from, worked out once per page: its host, its site (the name registered for it,
 * such as example.co.uk), and what the lists' page-wide exceptions say about it.
 */
class PageContext internal constructor(
    val url: String,
    val host: String,
    val site: String,
    /** A `$document` exception: nothing on this page is blocked or hidden. */
    val allowAll: Boolean,
    /** An `$elemhide` exception: nothing on this page is hidden. */
    val noHiding: Boolean,
    /** A `$generichide` exception: only rules written for this site hide anything. */
    val noGenericHiding: Boolean,
) {
    /** Precomputed `name.*` wildcard key for `byPage` lookups. */
    internal val siteWildcard: String = site.substringBefore('.') + ".*"
}

/** The name a host is registered under (www.example.co.uk → example.co.uk); first and third party compare these. */
fun interface DomainResolver {
    fun siteOf(host: String): String
}
