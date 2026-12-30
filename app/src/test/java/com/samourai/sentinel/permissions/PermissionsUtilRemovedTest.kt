package com.samourai.sentinel.permissions

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #446 F4: PermissionsUtil had no callers, shadowed a live camera
 * request code, and its rationale branch logged "no permission
 * requested" without asking. The class is gone; camera asks stay on
 * the SentinelActivity path and the fragment-local paths.
 */
class PermissionsUtilRemovedTest {

    @Test
    fun `PermissionsUtil is no longer in the tree`() {
        val candidates = sequenceOf(
            File("app/src/main/java/com/samourai/sentinel/permissions/PermissionsUtil.java"),
            File("src/main/java/com/samourai/sentinel/permissions/PermissionsUtil.java"),
            File("../app/src/main/java/com/samourai/sentinel/permissions/PermissionsUtil.java"),
        )
        assertFalse(candidates.any { it.isFile })
    }

    @Test
    fun `no remaining production reference to PermissionsUtil`() {
        val roots = sequenceOf(
            File("app/src/main"),
            File("src/main"),
            File("../app/src/main"),
        ).filter { it.isDirectory }.toList()
        assertTrue(roots.isNotEmpty())
        roots.forEach { root ->
            root.walkTopDown()
                .filter { it.isFile && (it.extension == "kt" || it.extension == "java" || it.extension == "xml") }
                .forEach { file ->
                    val text = file.readText()
                    assertFalse(
                        "${file.path} still mentions PermissionsUtil",
                        text.contains("PermissionsUtil"),
                    )
                }
        }
    }
}
