package app.rutina.feature.auth.data

import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

internal fun replaceSessionFile(
    destination: Path,
    write: (FileOutputStream) -> Unit,
) {
    val temporary = Files.createTempFile(destination.parent, ".session-", ".tmp")
    try {
        FileOutputStream(temporary.toFile()).use { stream ->
            write(stream)
            stream.fd.sync()
        }
        Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (error: IOException) {
        try {
            Files.deleteIfExists(temporary)
        } catch (cleanupError: IOException) {
            error.addSuppressed(cleanupError)
        }
        throw error
    }
}
