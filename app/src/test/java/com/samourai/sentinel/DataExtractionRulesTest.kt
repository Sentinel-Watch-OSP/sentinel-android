package com.samourai.sentinel

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #695: allowBackup=false is not enough on Android 12+ to stop
 * device-to-device transfers. The manifest must also point at
 * data extraction rules that exclude every backup domain for
 * both cloud-backup and device-transfer, plus fullBackupContent
 * false for API 30 and below.
 */
class DataExtractionRulesTest {

    private val domains = listOf("root", "file", "database", "sharedpref", "external")

    @Test
    fun manifestDisablesBackupAndPointsAtExtractionRules() {
        val application = applicationBlock()
        assertTrue(application.contains("""android:allowBackup="false""""))
        assertTrue(application.contains("""android:fullBackupContent="false""""))
        assertTrue(
            application.contains(
                """android:dataExtractionRules="@xml/data_extraction_rules""""
            )
        )
    }

    @Test
    fun rulesExcludeEveryDomainFromCloudBackupAndDeviceTransfer() {
        val xml = source("app/src/main/res/xml/data_extraction_rules.xml")
        assertFalse(xml.contains("<include"))
        val exclude = Regex("""<exclude\s+domain="([a-z]+)"\s+path="\."\s*/>""")
        for (sectionName in listOf("cloud-backup", "device-transfer")) {
            val section = xml.substringAfter("<$sectionName")
                .substringBefore("</$sectionName>")
            val excluded = exclude.findAll(section).map { it.groupValues[1] }.toList()
            for (domain in domains) {
                assertTrue(
                    "$sectionName must exclude domain $domain",
                    domain in excluded,
                )
            }
        }
    }

    private fun applicationBlock(): String {
        val manifest = source("app/src/main/AndroidManifest.xml")
        return manifest.substringAfter("<application")
            .substringBefore(">")
    }

    private fun source(relative: String): String {
        val file = sequenceOf(File(relative), File(relative.removePrefix("app/")))
            .firstOrNull { it.isFile }
            ?: error("missing $relative from ${File(".").absolutePath}")
        return file.readText()
    }
}
