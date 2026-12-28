package dev.projectlink.prototype.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class BackupRulesTest {

    private val requiredDomainPathPairs = setOf(
        "database" to ".",
        "database" to "project_link_trust.db",
        "database" to "project_link_trust.db-wal",
        "database" to "project_link_trust.db-shm",
        "file" to ".",
        "sharedpref" to ".",
        "root" to "no_backup",
        "device_database" to ".",
        "device_file" to ".",
        "device_sharedpref" to ".",
        "device_root" to "no_backup",
    )

    @Test
    fun manifest_declaresAllowBackupFalseAndBothRuleFiles() {
        val manifest = parseXml(findProjectFile("android/app/src/main/AndroidManifest.xml"))
        val app = manifest.getElementsByTagName("application").item(0) as Element
        val androidNs = "http://schemas.android.com/apk/res/android"

        assertEquals("false", app.getAttributeNS(androidNs, "allowBackup"))
        assertEquals("@xml/data_extraction_rules", app.getAttributeNS(androidNs, "dataExtractionRules"))
        assertEquals("@xml/backup_rules", app.getAttributeNS(androidNs, "fullBackupContent"))
    }

    @Test
    fun dataExtractionRules_excludesCloudBackupAndDeviceTransferDomains() {
        val doc = parseXml(findProjectFile("android/app/src/main/res/xml/data_extraction_rules.xml"))
        val root = doc.documentElement
        assertEquals("data-extraction-rules", root.tagName)

        val cloud = root.getElementsByTagName("cloud-backup").item(0) as Element
        assertEquals("true", cloud.getAttribute("disableIfNoEncryptionCapabilities"))
        assertExcludesAllRequired(cloud)

        val d2d = root.getElementsByTagName("device-transfer").item(0) as Element
        assertExcludesAllRequired(d2d)
    }

    @Test
    fun legacyBackupRules_excludesAllRequiredDomainsAndSidecars() {
        val doc = parseXml(findProjectFile("android/app/src/main/res/xml/backup_rules.xml"))
        val root = doc.documentElement
        assertEquals("full-backup-content", root.tagName)
        assertExcludesAllRequired(root)
    }

    private fun assertExcludesAllRequired(section: Element) {
        val nodes = section.getElementsByTagName("exclude")
        val found = mutableSetOf<Pair<String, String>>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as Element
            found.add(el.getAttribute("domain") to el.getAttribute("path"))
        }
        for (pair in requiredDomainPathPairs) {
            assertTrue("Missing exclude rule $pair in <${section.tagName}>", pair in found)
        }
    }

    private fun parseXml(file: File) = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
    }.newDocumentBuilder().parse(file)

    private fun findProjectFile(relativeFromRepoRoot: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        repeat(6) {
            if (dir != null) {
                val candidate = File(dir, relativeFromRepoRoot)
                if (candidate.exists()) return candidate
                dir = dir!!.parentFile
            }
        }
        throw IllegalStateException("Could not locate $relativeFromRepoRoot from ${System.getProperty("user.dir")}")
    }
}
