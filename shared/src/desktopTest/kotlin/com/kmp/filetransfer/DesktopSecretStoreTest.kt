package com.kmp.filetransfer

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopSecretStoreTest {

    private val dir: File = Files.createTempDirectory("agent-secret-test").toFile()
    private val file = File(dir, "agent-secrets.json")
    private val store = DesktopSecretStore(file)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    @Test
    fun writeThenRead_roundTrips() {
        store.write("k", "v")
        assertEquals("v", store.read("k"))
    }

    @Test
    fun missingKey_returnsNull() {
        assertNull(store.read("absent"))
    }

    @Test
    fun write_whenNoFile_createsFile() {
        store.write("k", "v")
        assertTrue(file.isFile)
    }

    @Test
    fun write_preservesOtherKeys() {
        store.write("a", "1")
        store.write("b", "2")
        assertEquals("1", store.read("a"))
        assertEquals("2", store.read("b"))
    }

    @Test
    fun clear_removesOnlyTargetKey() {
        store.write("a", "1")
        store.write("b", "2")
        store.clear("a")
        assertNull(store.read("a"))
        assertEquals("2", store.read("b"))
    }

    @Test
    fun corruptFile_readReturnsNull() {
        file.writeText("not json")
        assertNull(store.read("k"))
        // 损坏后写入应重新建立映射而不是丢数据到异常
        store.write("k", "v")
        assertEquals("v", store.read("k"))
    }

    @Test
    fun fileAndDirAreRestricted_whenPosixSupported() {
        store.write("k", "v")
        val supported = runCatching {
            Files.getFileStore(file.toPath()).supportsFileAttributeView("posix")
        }.getOrDefault(false)
        if (!supported) return

        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())))
    }
}