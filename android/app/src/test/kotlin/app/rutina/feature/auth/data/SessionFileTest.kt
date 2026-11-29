package app.rutina.feature.auth.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files

class SessionFileTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun writesFirstSessionAndReplacesPreviousSession() {
        val destination = temporaryFolder.root.resolve("rutina-session").toPath()

        replaceSessionFile(destination) { it.write("first session".toByteArray()) }
        assertEquals("first session", Files.readAllBytes(destination).decodeToString())

        replaceSessionFile(destination) { it.write("second session".toByteArray()) }
        assertEquals("second session", Files.readAllBytes(destination).decodeToString())
    }

    @Test
    fun writeFailurePropagatesAndPreservesPreviousSession() {
        val destination = temporaryFolder.newFile("rutina-session").toPath()
        Files.write(destination, "previous session".toByteArray())

        assertThrows(IOException::class.java) {
            replaceSessionFile(destination) {
                it.write("partial session".toByteArray())
                throw IOException("write failed")
            }
        }

        assertEquals("previous session", Files.readAllBytes(destination).decodeToString())
        assertEquals(listOf("rutina-session"), temporaryFolder.root.list()?.toList())
    }

    @Test
    fun moveFailurePropagatesAndCleansUpTemporaryFile() {
        val destination = temporaryFolder.newFolder("rutina-session").toPath()
        val existing = destination.resolve("existing")
        Files.write(existing, "preserved".toByteArray())

        assertThrows(IOException::class.java) {
            replaceSessionFile(destination) { it.write("new session".toByteArray()) }
        }

        assertEquals("preserved", Files.readAllBytes(existing).decodeToString())
        assertEquals(listOf("rutina-session"), temporaryFolder.root.list()?.toList())
    }
}
