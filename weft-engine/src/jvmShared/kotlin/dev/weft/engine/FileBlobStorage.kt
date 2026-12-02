package dev.weft.engine

import dev.weft.core.Sha256
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A [BlobStorage] that keeps each blob as a file in [directory]: `<hash>` for a complete blob,
 * `<hash>.part` for a download in progress, and an empty `<hash>.upload` for a blob that still
 * has to be uploaded. Everything survives a restart, which is what lets transfers resume.
 *
 * On Android pass a directory under `context.filesDir`.
 */
public class FileBlobStorage(private val directory: File) : BlobStorage {
    init {
        directory.mkdirs()
        require(directory.isDirectory) { "Cannot create blob directory $directory" }
    }

    private fun file(hash: String, suffix: String = ""): File {
        require(Sha256.isHex(hash)) { "Not a blob hash: $hash" }
        return File(directory, hash + suffix)
    }

    override suspend fun size(hash: String): Long? = withContext(Dispatchers.IO) { file(hash).takeIf { it.isFile }?.length() }

    override suspend fun read(hash: String, offset: Long, length: Int): ByteArray = withContext(Dispatchers.IO) {
        RandomAccessFile(file(hash), "r").use { input ->
            val count = minOf(length.toLong().coerceAtLeast(0), (input.length() - offset).coerceAtLeast(0)).toInt()
            val bytes = ByteArray(count)
            input.seek(offset.coerceAtLeast(0))
            input.readFully(bytes)
            bytes
        }
    }

    override suspend fun store(hash: String, bytes: ByteArray): Unit = withContext(Dispatchers.IO) {
        // Written under another name first, so a crash cannot leave half a blob under its real name.
        val temp = file(hash, ".tmp")
        temp.writeBytes(bytes)
        Files.move(temp.toPath(), file(hash).toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    override suspend fun delete(hash: String): Unit = withContext(Dispatchers.IO) {
        for (suffix in listOf("", ".part", ".upload", ".tmp")) file(hash, suffix).delete()
    }

    override suspend fun partialSize(hash: String): Long = withContext(Dispatchers.IO) { file(hash, ".part").let { if (it.isFile) it.length() else 0L } }

    override suspend fun appendPartial(hash: String, bytes: ByteArray): Unit = withContext(Dispatchers.IO) {
        FileOutputStream(file(hash, ".part"), true).use { it.write(bytes) }
    }

    override suspend fun commitPartial(hash: String): Boolean = withContext(Dispatchers.IO) {
        val part = file(hash, ".part")
        if (!part.isFile) return@withContext false
        val digest = Sha256()
        part.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        if (digest.hex() != hash) {
            part.delete()
            return@withContext false
        }
        Files.move(part.toPath(), file(hash).toPath(), StandardCopyOption.REPLACE_EXISTING)
        true
    }

    override suspend fun pendingUploads(): List<String> = withContext(Dispatchers.IO) {
        directory.listFiles { candidate -> candidate.name.endsWith(".upload") }.orEmpty()
            .sortedBy { it.lastModified() }.map { it.name.removeSuffix(".upload") }.filter(Sha256::isHex)
    }

    override suspend fun setPendingUpload(hash: String, pending: Boolean): Unit = withContext(Dispatchers.IO) {
        val mark = file(hash, ".upload")
        if (pending) { if (!mark.exists()) mark.createNewFile() } else mark.delete()
    }
}
