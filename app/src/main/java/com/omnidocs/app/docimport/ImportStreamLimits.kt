package com.omnidocs.app.docimport

import java.io.FilterInputStream
import java.io.InputStream

/**
 * Shared resource limits for untrusted document import streams to prevent memory exhaustion (OOM DoS).
 */
object ImportStreamLimits {
    const val MAX_TEXT_IMPORT_BYTES: Long = 2L * 1024 * 1024 // 2 MB
    const val MAX_TEXT_IMPORT_CHARS: Int = 500_000
    const val MAX_BINARY_IMPORT_BYTES: Long = 25L * 1024 * 1024 // 25 MB
    const val MAX_PDF_PAGES: Int = 200
    const val MAX_PPTX_SLIDES: Int = 200
    const val MAX_XLSX_SHEETS: Int = 50

    class ImportLimitExceededException(message: String) : Exception(message)

    fun openBoundedStream(
        inputStream: InputStream,
        maxBytes: Long,
        fileName: String
    ): InputStream {
        return object : FilterInputStream(inputStream) {
            private var bytesRead: Long = 0L

            override fun read(): Int {
                val b = super.read()
                if (b != -1) {
                    bytesRead++
                    checkLimit()
                }
                return b
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val count = super.read(b, off, len)
                if (count > 0) {
                    bytesRead += count
                    checkLimit()
                }
                return count
            }

            private fun checkLimit() {
                if (bytesRead > maxBytes) {
                    throw ImportLimitExceededException(
                        "\"$fileName\" exceeds maximum import size limit ($maxBytes bytes)"
                    )
                }
            }
        }
    }

    fun readBoundedText(
        inputStream: InputStream,
        fileName: String,
        maxBytes: Long = MAX_TEXT_IMPORT_BYTES,
        maxChars: Int = MAX_TEXT_IMPORT_CHARS
    ): String {
        return openBoundedStream(inputStream, maxBytes, fileName).bufferedReader().use { reader ->
            val buffer = CharArray(8192)
            val sb = StringBuilder()
            var read: Int
            while (reader.read(buffer).also { read = it } != -1) {
                if (sb.length + read > maxChars) {
                    throw ImportLimitExceededException(
                        "\"$fileName\" exceeds maximum import limit of $maxChars characters"
                    )
                }
                sb.append(buffer, 0, read)
            }
            sb.toString()
        }
    }
}
