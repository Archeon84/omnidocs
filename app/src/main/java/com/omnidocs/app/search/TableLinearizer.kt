package com.omnidocs.app.search

/**
 * Converts Markdown pipe tables inside note chunks into header-aware semantic sentences
 * for dense vector embeddings (inspired by RAG-Anything's modality-specific table processor).
 *
 * Keeping raw tables in stored `chunkText` preserves clean citations, while enriching the
 * embedded text representation lets semantic search match queries like "Q3 revenue" to
 * tabular rows like `| Q3 | 3400 |`.
 */
object TableLinearizer {

    private val SEPARATOR_CELL_REGEX = Regex("^:?-{2,}:?$")

    /**
     * Returns [text] augmented with header-aware linearized descriptions for any Markdown
     * pipe tables found inside [text]. Returns [text] unchanged if no tables are present.
     */
    fun linearizeTablesForEmbedding(text: String): String {
        if (!text.contains('|')) return text

        val lines = text.replace("\r\n", "\n").lines()
        val summaries = mutableListOf<String>()
        var i = 0

        while (i < lines.size) {
            val line = lines[i].trim()
            if (isPipeRow(line)) {
                val tableRows = mutableListOf<List<String>>()
                while (i < lines.size && isPipeRow(lines[i].trim())) {
                    tableRows.add(parseCells(lines[i].trim()))
                    i++
                }
                val summary = summarizeTable(tableRows)
                if (summary != null) {
                    summaries.add(summary)
                }
            } else {
                i++
            }
        }

        return if (summaries.isEmpty()) {
            text
        } else {
            buildString {
                append(text.trimEnd())
                append("\n\nTable Summary:\n")
                append(summaries.joinToString("\n"))
            }
        }
    }

    private fun isPipeRow(trimmedLine: String): Boolean {
        return trimmedLine.startsWith("|") && trimmedLine.endsWith("|") && trimmedLine.length >= 3
    }

    private fun parseCells(trimmedLine: String): List<String> {
        return trimmedLine
            .removePrefix("|")
            .removeSuffix("|")
            .split('|')
            .map { it.trim().replace("\\|", "|") }
    }

    private fun isSeparatorRow(cells: List<String>): Boolean {
        return cells.isNotEmpty() && cells.all { cell ->
            val t = cell.trim()
            t.isEmpty() || SEPARATOR_CELL_REGEX.matches(t)
        }
    }

    private fun summarizeTable(rows: List<List<String>>): String? {
        if (rows.isEmpty()) return null

        val headerIndex = if (rows.size >= 2 && isSeparatorRow(rows[1])) 0 else -1
        val headers = if (headerIndex == 0) rows[0] else emptyList()
        val dataStart = if (headerIndex == 0) 2 else 0
        val dataRows = rows.drop(dataStart).filter { row ->
            !isSeparatorRow(row) && row.any { it.isNotBlank() }
        }
        if (dataRows.isEmpty()) return null

        val sb = StringBuilder()
        if (headers.any { it.isNotBlank() }) {
            sb.append("Columns: ")
            sb.append(headers.filter { it.isNotBlank() }.joinToString(", "))
            sb.append(". ")
        }

        val cappedRows = dataRows.take(MAX_LINEARIZED_ROWS)
        for ((idx, row) in cappedRows.withIndex()) {
            val pairs = mutableListOf<String>()
            for ((colIdx, value) in row.withIndex()) {
                if (value.isBlank()) continue
                val colName = headers.getOrNull(colIdx)?.takeIf { it.isNotBlank() }
                if (colName != null) {
                    pairs.add("$colName: $value")
                } else {
                    pairs.add(value)
                }
            }
            if (pairs.isNotEmpty()) {
                sb.append("Row ").append(idx + 1).append(": ")
                sb.append(pairs.joinToString("; "))
                sb.append(". ")
            }
        }
        if (dataRows.size > MAX_LINEARIZED_ROWS) {
            sb.append("(${dataRows.size} total rows)")
        }
        return sb.toString().trim().takeIf { it.isNotBlank() }
    }

    private const val MAX_LINEARIZED_ROWS = 25
}
