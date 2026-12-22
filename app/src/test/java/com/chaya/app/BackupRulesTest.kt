package com.chaya.app

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element

/**
 * Chaya promises that all Android app data (history, downloads, open tabs, diagnostics, settings, and WebView cookies)
 * stays on the phone only. These tests parse AndroidManifest.xml, backup_rules.xml (Android 11 and older), and
 * data_extraction_rules.xml (Android 12 and newer) directly so backups or device transfers cannot be re-enabled
 * accidentally.
 */
class BackupRulesTest {

    private val androidNs = "http://schemas.android.com/apk/res/android"
    private val allDomains = setOf("root", "file", "database", "sharedpref", "external")

    @Test
    fun `manifest disables backup and declares both backup and data extraction rules`() {
        val doc = parseXml("src/main/AndroidManifest.xml", namespaceAware = true)
        val applications = doc.getElementsByTagName("application")
        assertEquals("expected a single <application> element", 1, applications.length)
        val app = applications.item(0) as Element

        assertEquals(
            "android:allowBackup must be false",
            "false",
            app.getAttributeNS(androidNs, "allowBackup"),
        )
        assertEquals(
            "android:fullBackupContent must reference @xml/backup_rules",
            "@xml/backup_rules",
            app.getAttributeNS(androidNs, "fullBackupContent"),
        )
        assertEquals(
            "android:dataExtractionRules must reference @xml/data_extraction_rules",
            "@xml/data_extraction_rules",
            app.getAttributeNS(androidNs, "dataExtractionRules"),
        )
    }

    @Test
    fun `backup_rules excludes every storage domain at root path`() {
        val doc = parseXml("src/main/res/xml/backup_rules.xml")
        val root = doc.documentElement
        assertEquals("full-backup-content", root.tagName)
        assertAllDomainsExcluded(root, "backup_rules.xml <full-backup-content>")
    }

    @Test
    fun `data_extraction_rules excludes every storage domain in both cloud-backup and device-transfer`() {
        val doc = parseXml("src/main/res/xml/data_extraction_rules.xml")
        val root = doc.documentElement
        assertEquals("data-extraction-rules", root.tagName)

        listOf("cloud-backup", "device-transfer").forEach { sectionName ->
            val sections = root.getElementsByTagName(sectionName)
            assertEquals("expected a single <$sectionName> element", 1, sections.length)
            val section = sections.item(0) as Element
            assertAllDomainsExcluded(section, "data_extraction_rules.xml <$sectionName>")
        }
    }

    private fun assertAllDomainsExcluded(container: Element, label: String) {
        val includes = container.getElementsByTagName("include")
        assertEquals("$label must not contain <include> rules", 0, includes.length)

        val excludes = container.getElementsByTagName("exclude")
        val excludedRootDomains = mutableSetOf<String>()
        for (i in 0 until excludes.length) {
            val exclude = excludes.item(i) as Element
            if (exclude.getAttribute("path") == ".") {
                excludedRootDomains += exclude.getAttribute("domain")
            }
        }
        val missing = allDomains - excludedRootDomains
        assertTrue("$label is missing path=\".\" exclusions for domains: $missing", missing.isEmpty())
    }

    private fun parseXml(relativePath: String, namespaceAware: Boolean = false): Document {
        val file = File(relativePath)
        assertTrue("Expected file to exist at ${file.absolutePath}", file.isFile)
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = namespaceAware
        }
        val doc = factory.newDocumentBuilder().parse(file)
        assertNotNull("Failed to parse $relativePath", doc.documentElement)
        return doc
    }
}
