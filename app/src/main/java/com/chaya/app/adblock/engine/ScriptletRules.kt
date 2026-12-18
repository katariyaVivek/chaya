package com.chaya.app.adblock.engine

/**
 * Scriptlet rules (`example.com##+js(set-constant, ads.enabled, false)`), the part of uBlock Origin's lists that runs a
 * small script at the start of a page: it turns off an ad's property, stops a pop-under's window.open, or takes the
 * ads out of a video player's data before the player reads it. Only scriptlets Chaya's own script carries
 * (`assets/adblock/chaya_scriptlets.js`) are kept, by their full names; the rest are skipped. The ones uBlock keeps
 * for its own lists (`trusted-...`, which rewrite what a page reads) are kept only from those lists.
 *
 * A site written `example.com>>` means the frames inside that site's pages too, whatever their own address.
 *
 * Exceptions: `example.com#@#+js(name, args)` turns that one off on the site, `example.com#@#+js()` all of them.
 */
internal class ScriptletRules private constructor(
    private val bySite: HashMap<String, MutableList<SiteScriptlet>>,
    /** Rules for the frames inside a site's pages (`example.com>>`), by that site. */
    private val framesBySite: HashMap<String, MutableList<SiteScriptlet>>,
    private val generic: List<SiteScriptlet>,
    private val exceptionsBySite: HashMap<String, MutableSet<String>>,
    private val offBySite: Set<String>,
) {
    /** One scriptlet, the sites it is not for, and its key (name and arguments) for exceptions. */
    class SiteScriptlet(val call: List<String>, val except: Array<String>) {
        val key: String = call.joinToString("\u0000")
    }

    /**
     * The scriptlets for a document at [page] (inside [top] when it is a frame), each its name then its arguments,
     * once each, in the lists' order.
     */
    fun forPage(page: PageContext, top: PageContext? = null): List<List<String>> {
        val names = namesOf(page)
        if (names.any { it in offBySite }) return emptyList()
        val excepted = names.mapNotNull { exceptionsBySite[it] }.flatMapTo(HashSet()) { it }
        val seen = HashSet<String>()
        val out = ArrayList<List<String>>()
        fun take(rule: SiteScriptlet) {
            if (rule.key in excepted || !seen.add(rule.key)) return
            if (rule.except.any { DomainConstraint.covers(it, page.host, page.site) }) return
            out += rule.call
        }
        generic.forEach(::take)
        for (name in names) bySite[name]?.forEach(::take)
        if (top != null && framesBySite.isNotEmpty()) {
            for (name in namesOf(top)) framesBySite[name]?.forEach { rule ->
                if (rule.key !in excepted && seen.add(rule.key) &&
                    rule.except.none { DomainConstraint.covers(it, top.host, top.site) }
                ) out += rule.call
            }
        }
        return out
    }

    private fun namesOf(page: PageContext) = CosmeticRules.suffixesOf(page.host) + (page.site.substringBefore('.') + ".*")

    class Builder {
        private val bySite = HashMap<String, MutableList<SiteScriptlet>>()
        private val framesBySite = HashMap<String, MutableList<SiteScriptlet>>()
        private val generic = ArrayList<SiteScriptlet>()
        private val exceptionsBySite = HashMap<String, MutableSet<String>>()
        private val offBySite = HashSet<String>()

        /**
         * Adds a `##+js(...)` or `#@#+js(...)` rule ([separator] is `##` or `#@#`) from a list that is [trusted] or not;
         * false when it is not one, or names a scriptlet Chaya does not carry or that the list may not use.
         */
        fun add(line: String, separator: String, trusted: Boolean = false): Boolean {
            val at = line.indexOf(separator)
            val body = line.substring(at + separator.length).trim()
            if (!body.startsWith("+js(") || !body.endsWith(")")) return false
            val sites = line.substring(0, at).split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            val include = sites.filter { !it.startsWith("~") }
            val except = sites.filter { it.startsWith("~") }.map { it.substring(1).removeSuffix(">>") }.toTypedArray()
            val args = parseArguments(body.substring(4, body.length - 1))

            if (separator == "#@#") {
                if (include.isEmpty()) return false // an exception everywhere is not something the lists rely on
                val names = include.map { it.removeSuffix(">>") }
                if (args.isEmpty()) {
                    offBySite += names
                    return true
                }
                val call = canonical(args, trusted = true) ?: return false
                names.forEach { exceptionsBySite.getOrPut(it) { HashSet() } += SiteScriptlet(call, emptyArray()).key }
                return true
            }
            val call = canonical(args, trusted) ?: return false
            val rule = SiteScriptlet(call, except)
            if (include.isEmpty()) generic += rule
            include.forEach { site ->
                if (site.endsWith(">>")) {
                    val name = site.removeSuffix(">>")
                    bySite.getOrPut(name) { ArrayList(2) } += rule
                    framesBySite.getOrPut(name) { ArrayList(2) } += rule
                } else {
                    bySite.getOrPut(site) { ArrayList(2) } += rule
                }
            }
            return true
        }

        fun build() = ScriptletRules(bySite, framesBySite, generic, exceptionsBySite, offBySite)
    }

    companion object {
        /** Every scriptlet chaya_scriptlets.js carries, by each name the lists use for it. */
        val NAMES: Map<String, String> = buildMap {
            fun names(full: String, vararg aliases: String) {
                put(full, full)
                aliases.forEach { put(it, full) }
            }
            names("set-constant", "set")
            names("abort-on-property-read", "aopr")
            names("abort-on-property-write", "aopw")
            names("abort-current-script", "acs", "abort-current-inline-script", "acis")
            names("addEventListener-defuser", "aeld", "prevent-addEventListener")
            names("no-setTimeout-if", "nostif", "prevent-setTimeout", "setTimeout-defuser")
            names("no-setInterval-if", "nosiif", "prevent-setInterval", "setInterval-defuser")
            names("no-window-open-if", "nowoif", "prevent-window-open", "window.open-defuser")
            names("json-prune")
            names("json-prune-fetch-response", "jpfr")
            names("json-prune-xhr-response", "jpxr")
            names("no-fetch-if", "prevent-fetch")
            names("no-xhr-if", "prevent-xhr")
            names("nano-setTimeout-booster", "nano-stb")
            names("nano-setInterval-booster", "nano-sib")
            names("remove-attr", "ra")
            names("remove-class", "rc")
            names("remove-node-text", "rmnt")
            names("noeval-if", "prevent-eval-if", "noeval")
            names("abort-on-stack-trace", "aost")
            names("nowebrtc")
            names("set-cookie")
            names("remove-cookie", "cookie-remover")
            names("set-local-storage-item")
            names("set-session-storage-item")
            names("href-sanitizer")
            names("xml-prune")
            names("m3u-prune")
            names("refresh-defuser")
            names("no-requestAnimationFrame-if", "norafif", "prevent-requestAnimationFrame")
            names("disable-newtab-links")
            names("popads-dummy")
            names("nobab", "bab-defuser")
            names("nofab", "fuckadblock.js-3.2.0")
            // JSONPath edits (uBlock Origin's YouTube rules): without a value written, they only take things out.
            names("json-edit")
            names("json-edit-fetch-response")
            names("json-edit-xhr-response")
            names("json-edit-fetch-request")
            names("json-edit-xhr-request")
            names("edit-inbound-object")
            names("edit-outbound-object")
            // uBlock Origin keeps these for its own lists: they write whatever the rule says into the page.
            names("trusted-set-constant", "trusted-set")
            names("trusted-replace-xhr-response")
            names("trusted-replace-fetch-response", "trusted-rpfr")
            names("trusted-replace-node-text", "trusted-rpnt", "replace-node-text", "rpnt")
            names("trusted-set-cookie")
            names("trusted-set-local-storage-item")
            names("trusted-set-session-storage-item")
            names("trusted-prevent-xhr")
            names("trusted-prevent-fetch")
            names("trusted-prevent-dom-bypass")
            names("trusted-json-edit")
            names("trusted-json-edit-fetch-response")
            names("trusted-json-edit-xhr-response")
            names("trusted-json-edit-fetch-request")
            names("trusted-json-edit-xhr-request")
            names("trusted-edit-inbound-object")
            names("trusted-edit-outbound-object")
        }

        /** Whether a list must be one of uBlock Origin's own to use the scriptlet named [full]. */
        fun needsTrust(full: String): Boolean = full.startsWith("trusted-")

        /**
         * [args] with its first item, the scriptlet's name, made the full name; null when Chaya does not carry it, or
         * it is one only uBlock Origin's own lists may use and the list is not [trusted].
         */
        private fun canonical(args: List<String>, trusted: Boolean): List<String>? {
            val name = args.firstOrNull()?.removeSuffix(".js") ?: return null
            val full = NAMES[name] ?: return null
            if (needsTrust(full) && !trusted) return null
            return listOf(full) + args.drop(1)
        }

        /**
         * The arguments of `+js(...)`: split at commas (a `\,` is a comma inside one), trimmed, and unquoted when one
         * is wrapped whole in matching quotes.
         */
        fun parseArguments(text: String): List<String> {
            val out = ArrayList<String>()
            val current = StringBuilder()
            var i = 0
            while (i < text.length) {
                val c = text[i]
                when {
                    c == '\\' && i + 1 < text.length && text[i + 1] == ',' -> {
                        current.append(',')
                        i++
                    }
                    c == ',' -> {
                        out += unquote(current.toString().trim())
                        current.setLength(0)
                    }
                    else -> current.append(c)
                }
                i++
            }
            val last = current.toString().trim()
            if (last.isNotEmpty() || out.isNotEmpty()) out += unquote(last)
            return out
        }

        private fun unquote(arg: String): String {
            if (arg.length >= 2 && arg[0] == arg[arg.length - 1] && arg[0] in "'\"`") return arg.substring(1, arg.length - 1)
            return arg
        }
    }
}
