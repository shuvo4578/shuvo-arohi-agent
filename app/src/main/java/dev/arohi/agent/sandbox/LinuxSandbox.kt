package dev.arohi.agent.sandbox

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Paths
import java.util.zip.GZIPInputStream

/** Output and exit code of a command executed inside the embedded Linux sandbox. */
data class SandboxResult(
    val exitCode: Int,
    val output: String,
    val durationMs: Long,
    val timedOut: Boolean = false,
)

/**
 * Manages the self-contained PRoot + Alpine Linux guest environment inside the app.
 * Requires no root and no external Termux app.
 */
class LinuxSandbox(
    private val context: Context,
    private val workspaceStorage: dev.arohi.agent.agent.WorkspaceStorage =
        dev.arohi.agent.agent.WorkspaceStorage(context),
) {
    val sandboxDir = File(context.filesDir, "sandbox")
    val rootfsDir = File(sandboxDir, "rootfs")
    val workspaceDir = workspaceStorage.root
    val libDir = File(sandboxDir, "lib")
    private val markerFile = File(rootfsDir, ".installed")

    fun isInstalled(): Boolean = markerFile.exists() && File(rootfsDir, "bin/busybox").exists()

    /** Ensures Alpine rootfs is unpacked, DNS configured, and loader symlinks are ready. */
    suspend fun ensureInstalled(): Boolean = withContext(Dispatchers.IO) {
        if (isInstalled()) {
            ensureSymlinks()
            return@withContext true
        }
        try {
            installRootfs()
            ensureSymlinks()
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    /** Deletes existing rootfs and re-extracts cleanly from assets. */
    suspend fun reset(): Boolean = withContext(Dispatchers.IO) {
        rootfsDir.deleteRecursively()
        ensureInstalled()
    }

    private fun ensureSymlinks() {
        libDir.mkdirs()
        val nativeLibDir = File(context.applicationInfo.nativeLibraryDir)
        val tallocTarget = File(nativeLibDir, "libtalloc.so")
        val tallocLink = File(libDir, "libtalloc.so.2")
        if (tallocTarget.exists() && !tallocLink.exists()) {
            try {
                Files.createSymbolicLink(tallocLink.toPath(), tallocTarget.toPath())
            } catch (_: Exception) {}
        }
    }

    private fun installRootfs() {
        sandboxDir.mkdirs()
        rootfsDir.mkdirs()

        // Unpack alpine rootfs from assets (handles both .tar.gz and uncompressed .tar)
        val assetsList = context.assets.list("") ?: emptyArray()
        val assetName = when {
            "alpine-rootfs.tar.gz" in assetsList -> "alpine-rootfs.tar.gz"
            "alpine-rootfs.tar" in assetsList -> "alpine-rootfs.tar"
            else -> "alpine-rootfs.tar"
        }
        context.assets.open(assetName).use { rawIn ->
            extractArchive(rawIn, rootfsDir)
        }

        // Configure default DNS in /etc/resolv.conf
        val etcDir = File(rootfsDir, "etc")
        etcDir.mkdirs()
        File(etcDir, "resolv.conf").writeText("nameserver 8.8.8.8\nnameserver 1.1.1.1\n")

        // Mark installation complete
        markerFile.writeText("3.24.4")
    }

    /** Executes a shell command inside the Alpine PRoot environment. */
    suspend fun exec(
        command: String,
        workingDir: String = "/workspace",
        timeoutSeconds: Int = 180,
        environment: Map<String, String> = emptyMap(),
        maxOutputChars: Int = 12_000,
        onOutputChunk: ((String) -> Unit)? = null,
    ): SandboxResult = withContext(Dispatchers.IO) {
        if (!ensureInstalled()) {
            return@withContext SandboxResult(-1, "Failed to initialize Linux sandbox environment", 0L)
        }

        val nativeLibDir = File(context.applicationInfo.nativeLibraryDir)
        val prootBin = File(nativeLibDir, "libproot.so")
        val prootLoader = File(nativeLibDir, "libproot-loader.so")

        if (!prootBin.exists()) {
            return@withContext SandboxResult(
                -1,
                "PRoot binary not found at ${prootBin.path}. Device may not be supported.",
                0L,
            )
        }

        val startTime = System.currentTimeMillis()
        try {
            workspaceStorage.ensureReady()
        } catch (error: IOException) {
            return@withContext SandboxResult(-1, "Could not prepare the shared project workspace: ${error.message}", 0L)
        }
        if (!workspaceDir.isDirectory && !workspaceDir.mkdirs()) {
            return@withContext SandboxResult(-1, "Could not create the shared project workspace", 0L)
        }
        val workspaceMountPoint = File(rootfsDir, "workspace")
        if (!workspaceMountPoint.isDirectory && !workspaceMountPoint.mkdirs()) {
            return@withContext SandboxResult(-1, "Could not prepare the Linux workspace mount point", 0L)
        }
        val cmd = mutableListOf(
            prootBin.absolutePath,
            "--kill-on-exit",
            "--link2symlink",
            "-0",
            "-r", rootfsDir.absolutePath,
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "${workspaceDir.absolutePath}:/workspace",
        )

        val sdcard = File("/sdcard")
        if (sdcard.exists() && sdcard.canRead()) {
            cmd.add("-b")
            cmd.add("/sdcard:/sdcard")
        }

        cmd.add("-w")
        cmd.add(workingDir)
        cmd.add("/bin/sh")
        cmd.add("-c")
        cmd.add(command)

        val pb = ProcessBuilder(cmd)
        pb.redirectErrorStream(true)
        val prootTmp = File(sandboxDir, "tmp").apply { mkdirs() }
        val env = pb.environment()
        env.clear()
        env["HOME"] = "/root"
        env["USER"] = "root"
        env["TERM"] = "xterm-256color"
        env["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        env["LD_LIBRARY_PATH"] = nativeLibDir.absolutePath
        env["PROOT_LOADER"] = prootLoader.absolutePath
        env["PROOT_TMP_DIR"] = prootTmp.absolutePath
        env["TMPDIR"] = "/tmp"
        env.putAll(environment)

        val process = pb.start()
        val outputBuilder = StringBuilder()
        var timedOut = false

        val readJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                val reader = process.inputStream.bufferedReader()
                val buffer = CharArray(1024)
                var readChars = 0
                while (isActive && reader.read(buffer).also { readChars = it } != -1) {
                    val chunk = String(buffer, 0, readChars)
                    if (outputBuilder.length < maxOutputChars) {
                        outputBuilder.append(chunk.take(maxOutputChars - outputBuilder.length))
                    }
                    onOutputChunk?.invoke(chunk)
                }
            } catch (_: Exception) {}
        }

        val timedOutDeferred = withTimeoutOrNull(timeoutSeconds * 1000L) {
            readJob.join()
            false
        } == null

        if (timedOutDeferred) {
            timedOut = true
            readJob.cancel()
            process.destroyForcibly()
            outputBuilder.append("\nCommand timed out after $timeoutSeconds seconds")
        }

        val exitCode = if (timedOut) -1 else process.waitFor()
        val duration = System.currentTimeMillis() - startTime
        SandboxResult(exitCode, outputBuilder.toString(), duration, timedOut)
    }

    companion object {
        /** Extracts an archive stream (auto-detects Gzip or plain Tar) into [destDir]. */
        fun extractArchive(stream: InputStream, destDir: File) {
            val buffered = java.io.BufferedInputStream(stream)
            buffered.mark(4)
            val b1 = buffered.read()
            val b2 = buffered.read()
            buffered.reset()
            val inStream = if (b1 == 0x1F && b2 == 0x8B) {
                GZIPInputStream(buffered)
            } else {
                buffered
            }
            extractTar(inStream, destDir)
        }

        /** Extracts a tar input stream into [destDir] handling files, dirs, and symlinks. */
        fun extractTar(tarStream: InputStream, destDir: File) {
            val header = ByteArray(512)
            while (true) {
                val bytesRead = readFully(tarStream, header)
                if (bytesRead < 512 || isAllZero(header)) break

                val name = parseString(header, 0, 100).trim()
                if (name.isEmpty()) continue

                // Parse mode (octal, bytes 100-107)
                val modeStr = parseString(header, 100, 8).trim()
                val mode = modeStr.toIntOrNull(8) ?: 0

                // Parse size (octal, bytes 124-135)
                val sizeStr = parseString(header, 124, 12).trim()
                val size = sizeStr.toLongOrNull(8) ?: 0L

                // Typeflag (byte 156)
                val type = header[156].toInt().toChar()

                // Prefix (bytes 345-499)
                val prefix = parseString(header, 345, 155).trim()
                val fullName = if (prefix.isNotEmpty()) "$prefix/$name" else name

                val cleanPath = fullName.removePrefix("./").removePrefix("/")
                if (cleanPath.isEmpty() || cleanPath.contains("..")) continue

                val targetFile = File(destDir, cleanPath)

                when (type) {
                    '5' -> {
                        // Directory
                        targetFile.mkdirs()
                    }
                    '2' -> {
                        // Symbolic link (linkname at bytes 157-256)
                        val linkTarget = parseString(header, 157, 100).trim()
                        targetFile.parentFile?.mkdirs()
                        if (targetFile.exists() || Files.isSymbolicLink(targetFile.toPath())) {
                            targetFile.delete()
                        }
                        try {
                            Files.createSymbolicLink(targetFile.toPath(), Paths.get(linkTarget))
                        } catch (_: Exception) {}
                    }
                    '0', '\u0000' -> {
                        // Regular file
                        targetFile.parentFile?.mkdirs()
                        targetFile.outputStream().use { out ->
                            var remaining = size
                            val buf = ByteArray(8192)
                            while (remaining > 0) {
                                val toRead = minOf(remaining, buf.size.toLong()).toInt()
                                val r = tarStream.read(buf, 0, toRead)
                                if (r == -1) break
                                out.write(buf, 0, r)
                                remaining -= r
                            }
                        }
                        // Tar files are padded to 512-byte blocks
                        val pad = ((512 - (size % 512)) % 512).toInt()
                        if (pad > 0) {
                            skipFully(tarStream, pad.toLong())
                        }
                        // Set executable permission if executable bit is set
                        if ((mode and 73) != 0) { // 0111 octal = 73 decimal
                            targetFile.setExecutable(true, false)
                        }
                    }
                    else -> {
                        // Unknown or skipped block type, skip payload
                        if (size > 0) {
                            val pad = ((512 - (size % 512)) % 512).toInt()
                            skipFully(tarStream, size + pad)
                        }
                    }
                }
            }
        }

        private fun parseString(buffer: ByteArray, offset: Int, length: Int): String {
            var end = offset
            val max = offset + length
            while (end < max && buffer[end] != 0.toByte()) {
                end++
            }
            return String(buffer, offset, end - offset, Charsets.UTF_8)
        }

        private fun isAllZero(buffer: ByteArray): Boolean {
            for (b in buffer) {
                if (b != 0.toByte()) return false
            }
            return true
        }

        private fun readFully(stream: InputStream, buffer: ByteArray): Int {
            var total = 0
            while (total < buffer.size) {
                val r = stream.read(buffer, total, buffer.size - total)
                if (r == -1) break
                total += r
            }
            return total
        }

        private fun skipFully(stream: InputStream, count: Long) {
            var remaining = count
            val buf = ByteArray(4096)
            while (remaining > 0) {
                val toRead = minOf(remaining, buf.size.toLong()).toInt()
                val r = stream.read(buf, 0, toRead)
                if (r <= 0) break
                remaining -= r
            }
        }
    }
}
