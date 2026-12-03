package dev.edgecompanion.app.support

import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/** Synthetic PDF fixtures generated in-process. No personal or external documents. */
object SyntheticPdfs {
    /** One entry per page; null draws a rectangle only (no text layer). */
    fun platform(pages: List<List<String>?>): ByteArray = ByteArrayOutputStream().use { output ->
        val document = PdfDocument()
        try {
            val paint = Paint().apply { textSize = 8f }
            pages.forEachIndexed { index, lines ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(600, 800, index + 1).create())
                if (lines == null) page.canvas.drawRect(50f, 50f, 300f, 300f, paint)
                else lines.forEachIndexed { line, text -> page.canvas.drawText(text, 20f, 20f + line * 12f, paint) }
                document.finishPage(page)
            }
            document.writeTo(output)
        } finally { document.close() }
        output.toByteArray()
    }

    fun dense(pages: Int, linesPerPage: Int = 60, lineChars: Int = 80): ByteArray = platform((1..pages).map { page ->
        (1..linesPerPage).map { line -> "p$page l$line synthetic ".padEnd(lineChars, 'x') }
    })

    private val padding = intArrayOf(0x28, 0xBF, 0x4E, 0x5E, 0x4E, 0x75, 0x8A, 0x41, 0x64, 0x00, 0x4E, 0x56,
        0xFF, 0xFA, 0x01, 0x08, 0x2E, 0x2E, 0x00, 0xB6, 0xD0, 0x68, 0x3E, 0x80, 0x2F, 0x0C, 0xA9, 0xFE,
        0x64, 0x53, 0x69, 0x7A).map { it.toByte() }.toByteArray()

    private fun pad(password: String): ByteArray {
        val bytes = password.toByteArray(Charsets.ISO_8859_1).take(32).toByteArray()
        return bytes + padding.copyOf(32 - bytes.size)
    }
    private fun md5(vararg parts: ByteArray) = MessageDigest.getInstance("MD5").run { parts.forEach(::update); digest() }
    private fun rc4(key: ByteArray, data: ByteArray): ByteArray {
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) { j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF; s[i] = s[j].also { s[j] = s[i] } }
        var i = 0; j = 0
        return ByteArray(data.size) { n ->
            i = (i + 1) and 0xFF; j = (j + s[i]) and 0xFF; s[i] = s[j].also { s[j] = s[i] }
            (data[n].toInt() xor s[(s[i] + s[j]) and 0xFF]).toByte()
        }
    }
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02X".format(it) }

    /**
     * One-page PDF protected by the Standard security handler (V1/R2, RC4-40, PDF 1.4 spec
     * algorithms 3.2-3.4) with a non-empty user password, so the empty password cannot open it.
     */
    fun passwordProtected(user: String = "synthetic-user", owner: String = "synthetic-owner"): ByteArray {
        val id = md5("synthetic-pdf-id".toByteArray())
        val permissions = -4
        val o = rc4(md5(pad(owner)).copyOf(5), pad(user))
        val pBytes = byteArrayOf(permissions.toByte(), (permissions shr 8).toByte(), (permissions shr 16).toByte(), (permissions shr 24).toByte())
        val key = md5(pad(user), o, pBytes, id).copyOf(5)
        val u = rc4(key, padding)
        val content = "BT /F1 24 Tf 40 700 Td (Synthetic protected page) Tj ET".toByteArray(Charsets.ISO_8859_1)
        val objectKey = md5(key, byteArrayOf(4, 0, 0, 0, 0)).copyOf(10)
        val encrypted = rc4(objectKey, content)
        return raw(listOf(
            "<< /Type /Catalog /Pages 2 0 R >>".toByteArray(),
            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>".toByteArray(),
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 600 800] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>".toByteArray(),
            "<< /Length ${encrypted.size} >>\nstream\n".toByteArray() + encrypted + "\nendstream".toByteArray(),
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>".toByteArray(),
            "<< /Filter /Standard /V 1 /R 2 /O <${hex(o)}> /U <${hex(u)}> /P $permissions >>".toByteArray(),
        ), "/Encrypt 6 0 R /ID [<${hex(id)}> <${hex(id)}>]")
    }

    /** Unencrypted single-page raw PDF with a standard font text object. */
    fun rawText(text: String): ByteArray {
        val content = "BT /F1 24 Tf 40 700 Td ($text) Tj ET".toByteArray(Charsets.ISO_8859_1)
        return raw(listOf(
            "<< /Type /Catalog /Pages 2 0 R >>".toByteArray(),
            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>".toByteArray(),
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 600 800] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>".toByteArray(),
            "<< /Length ${content.size} >>\nstream\n".toByteArray() + content + "\nendstream".toByteArray(),
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>".toByteArray(),
        ), "")
    }

    private fun raw(objects: List<ByteArray>, trailerExtra: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("%PDF-1.4\n%âãÏÓ\n".toByteArray(Charsets.ISO_8859_1))
        val offsets = objects.mapIndexed { index, body ->
            val offset = out.size()
            out.write("${index + 1} 0 obj\n".toByteArray()); out.write(body); out.write("\nendobj\n".toByteArray())
            offset
        }
        val xref = out.size()
        out.write("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n".toByteArray())
        offsets.forEach { out.write("%010d 00000 n \n".format(it).toByteArray()) }
        out.write("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R $trailerExtra >>\nstartxref\n$xref\n%%EOF\n".toByteArray())
        return out.toByteArray()
    }
}
