package dev.arohi.agent.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream

class LinuxSandboxTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun testSandboxResultProperties() {
        val res = SandboxResult(0, "output text", 123L)
        assertEquals(0, res.exitCode)
        assertEquals("output text", res.output)
        assertEquals(123L, res.durationMs)
    }

    @Test
    fun testExtractTarGzBasic() {
        // Create a minimal in-memory tar archive with one directory and one regular file
        val tarBytes = ByteArrayOutputStream().use { tarOut ->
            // 1. Directory header: "testdir/"
            val dirHeader = ByteArray(512)
            System.arraycopy("testdir/".toByteArray(), 0, dirHeader, 0, 8)
            dirHeader[156] = '5'.code.toByte() // directory
            tarOut.write(dirHeader)

            // 2. File header: "testdir/hello.txt", size 11 bytes ("hello world")
            val fileHeader = ByteArray(512)
            System.arraycopy("testdir/hello.txt".toByteArray(), 0, fileHeader, 0, 17)
            // size octal: "00000000013 " (11 in octal is 13)
            val sizeStr = "00000000013 "
            System.arraycopy(sizeStr.toByteArray(), 0, fileHeader, 124, sizeStr.length)
            fileHeader[156] = '0'.code.toByte() // regular file
            tarOut.write(fileHeader)

            // 3. File content: "hello world" (11 bytes) + 501 bytes padding to 512
            val content = "hello world".toByteArray()
            tarOut.write(content)
            val pad = 512 - content.size
            tarOut.write(ByteArray(pad))

            // 4. Two empty 512-byte blocks indicating end of archive
            tarOut.write(ByteArray(1024))
            tarOut.toByteArray()
        }

        // Compress with Gzip
        val gzBytes = ByteArrayOutputStream().use { byteOut ->
            GZIPOutputStream(byteOut).use { gz ->
                gz.write(tarBytes)
            }
            byteOut.toByteArray()
        }

        val destDir = tempFolder.newFolder("sandbox_dest")
        LinuxSandbox.extractArchive(ByteArrayInputStream(gzBytes), destDir)

        val dir = File(destDir, "testdir")
        assertTrue("Directory should be created", dir.isDirectory)

        val file = File(destDir, "testdir/hello.txt")
        assertTrue("File should be extracted", file.isFile)
        assertEquals("hello world", file.readText())
    }
}
