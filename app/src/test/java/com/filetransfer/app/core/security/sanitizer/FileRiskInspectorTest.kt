package com.filetransfer.app.core.security.sanitizer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class FileRiskInspectorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun inspectFileName_flagsHighRiskExtensions() {
        val riskyNames = listOf("app-release.apk", "payload.EXE", "install.sh", "classes.dex", "patch.bat")
        for (name in riskyNames) {
            val result = FileRiskInspector.inspectFileName(name)
            assertEquals(FileRiskLevel.HIGH_RISK_EXTENSION, result.level)
            assertTrue(result.isRisky)
        }
    }

    @Test
    fun inspectFileName_allowsSafeExtensions() {
        val safeNames = listOf("report.pdf", "photo.jpg", "archive.zip", "notes.txt")
        for (name in safeNames) {
            val result = FileRiskInspector.inspectFileName(name)
            assertEquals(FileRiskLevel.SAFE, result.level)
            assertFalse(result.isRisky)
        }
    }

    @Test
    fun inspectFile_detectsExecutableSpoofedAsPdfOrImage() {
        val exeAsPdf = tempFolder.newFile("invoice.pdf")
        FileOutputStream(exeAsPdf).use { it.write(byteArrayOf(0x4D, 0x5A, 0x90.toByte(), 0x00)) }
        val pdfResult = FileRiskInspector.inspectFile(exeAsPdf)
        assertEquals(FileRiskLevel.SPOOFED_EXTENSION, pdfResult.level)
        assertTrue(pdfResult.isRisky)

        val elfAsJpg = tempFolder.newFile("avatar.jpg")
        FileOutputStream(elfAsJpg).use { it.write(byteArrayOf(0x7F, 0x45, 0x4C, 0x46, 0x02)) }
        val jpgResult = FileRiskInspector.inspectFile(elfAsJpg)
        assertEquals(FileRiskLevel.SPOOFED_EXTENSION, jpgResult.level)
        assertTrue(jpgResult.isRisky)
    }

    @Test
    fun inspectFile_detectsApkSpoofedAsPdfOrZip() {
        val apkAsPdf = tempFolder.newFile("document.pdf")
        ZipOutputStream(FileOutputStream(apkAsPdf)).use { zos ->
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zos.write("<manifest/>".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("classes.dex"))
            zos.write(byteArrayOf(0x64, 0x65, 0x78, 0x0A))
            zos.closeEntry()
        }

        val result = FileRiskInspector.inspectFile(apkAsPdf)
        assertEquals(FileRiskLevel.SPOOFED_EXTENSION, result.level)
        assertTrue(result.isRisky)
    }

    @Test
    fun inspectFile_allowsValidPdfPngAndNormalZip() {
        val validPdf = tempFolder.newFile("valid.pdf")
        FileOutputStream(validPdf).use { it.write("%PDF-1.7\n...".toByteArray()) }
        assertEquals(FileRiskLevel.SAFE, FileRiskInspector.inspectFile(validPdf).level)

        val validPng = tempFolder.newFile("valid.png")
        FileOutputStream(validPng).use {
            it.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00))
        }
        assertEquals(FileRiskLevel.SAFE, FileRiskInspector.inspectFile(validPng).level)

        val normalZip = tempFolder.newFile("docs.zip")
        ZipOutputStream(FileOutputStream(normalZip)).use { zos ->
            zos.putNextEntry(ZipEntry("readme.txt"))
            zos.write("hello".toByteArray())
            zos.closeEntry()
        }
        assertEquals(FileRiskLevel.SAFE, FileRiskInspector.inspectFile(normalZip).level)
    }
}
