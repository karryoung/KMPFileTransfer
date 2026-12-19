package com.kmp.filetransfer

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DesktopPathGuardTest {

    @Test
    fun validateDirectory_acceptsHomeSubdir() {
        val home = File(System.getProperty("user.home")).canonicalFile
        val dir = File(home, "KMPFileTransfer/test-import")
        val validated = DesktopPathGuard.validateDirectory(dir.path)
        assertTrue(validated.path.startsWith(home.path))
    }

    @Test
    fun validateDirectory_acceptsSystemTemp() {
        val dir = File(System.getProperty("java.io.tmpdir"), "kmp-agent-test")
        DesktopPathGuard.validateDirectory(dir.path)
    }

    @Test
    fun validateDirectory_rejectsRelativePath() {
        assertFailsWith<IllegalArgumentException> {
            DesktopPathGuard.validateDirectory("relative/dir")
        }
    }

    @Test
    fun validateDirectory_rejectsOutsideRoots() {
        assertFailsWith<IllegalArgumentException> {
            DesktopPathGuard.validateDirectory("/etc/agent-test")
        }
    }

    @Test
    fun validateDirectory_rejectsTraversalEscape() {
        val escape = File(System.getProperty("user.home"), "../..").absolutePath + "/etc"
        assertFailsWith<IllegalArgumentException> {
            DesktopPathGuard.validateDirectory(escape)
        }
    }

    @Test
    fun validateDirectory_rejectsControlChars() {
        assertFailsWith<IllegalArgumentException> {
            DesktopPathGuard.validateDirectory("/tmp/a\u0001b")
        }
    }
}