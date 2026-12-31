package co.shaypunter.worldexplorer.data

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** The rules Android follows when it backs up the location database (#7615). */
class BackupRulesTest {

    private val databaseFiles =
        setOf("world-explorer.db", "world-explorer.db-wal", "world-explorer.db-shm")

    private fun rules(path: String): Element =
        DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/$path")).documentElement

    private fun Element.all(tag: String): List<Element> {
        val nodes = getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun List<Element>.databasePaths(): Set<String> {
        assertTrue(all { it.getAttribute("domain") == "database" })
        return map { it.getAttribute("path") }.toSet()
    }

    @Test
    fun android12AndNewerOnlyMakeAnEncryptedCloudCopy() {
        val rules = rules("xml/data_extraction_rules.xml")
        val cloud = rules.all("cloud-backup").single()
        assertEquals("true", cloud.getAttribute("disableIfNoEncryptionCapabilities"))
        assertEquals(databaseFiles, cloud.all("include").databasePaths())

        val transfer = rules.all("device-transfer").single()
        assertEquals(databaseFiles, transfer.all("include").databasePaths())
    }

    @Test
    fun android9To11OnlyMakeAnEncryptedCloudCopy() {
        val byFlag = rules("xml-v28/backup_rules.xml").all("include")
            .groupBy { it.getAttribute("requireFlags") }
        assertEquals(setOf("clientSideEncryption", "deviceToDeviceTransfer"), byFlag.keys)
        byFlag.values.forEach { assertEquals(databaseFiles, it.databasePaths()) }
    }

    @Test
    fun android7And8BackUpNothing() {
        val rules = rules("xml/backup_rules.xml")
        assertTrue(rules.all("include").isEmpty())
        val excluded = rules.all("exclude")
        assertTrue(excluded.all { it.getAttribute("path") == "." })
        assertEquals(
            setOf("root", "file", "database", "sharedpref", "external"),
            excluded.map { it.getAttribute("domain") }.toSet()
        )
    }
}
