package com.janseva.aicaller

import java.util.Locale

object CsvParser {

    /**
     * Parses CSV text containing columns such as `name`, `phone` (or `contact`/`mobile`/`number`),
     * and optional `notes` (or `purpose`). Handles UTF-8 BOM, quoted fields, and deduplicates numbers.
     */
    fun parse(rawCsv: String): List<ContactItem> {
        val cleaned = rawCsv.removePrefix("\uFEFF").replace("\r\n", "\n").replace("\r", "\n")
        val lines = cleaned.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        if (lines.isEmpty()) return emptyList()

        val firstCols = splitCsvLine(lines.first()).map { it.trim().lowercase(Locale.ROOT) }
        val looksLikeHeader = firstCols.any {
            it in setOf(
                "name", "customer", "customer_name", "fullname",
                "phone", "mobile", "contact", "number", "phone_number", "contact_number"
            )
        }

        val nameIdx: Int
        val phoneIdx: Int
        val notesIdx: Int
        val startRow: Int

        if (looksLikeHeader) {
            nameIdx = firstCols.indexOfFirst {
                it.contains("name") || it.contains("customer")
            }.takeIf { it >= 0 } ?: 0
            phoneIdx = firstCols.indexOfFirst {
                it.contains("phone") || it.contains("mobile") || it.contains("contact") || it.contains("number")
            }.takeIf { it >= 0 } ?: if (firstCols.size > 1) 1 else 0
            notesIdx = firstCols.indexOfFirst {
                it.contains("note") || it.contains("purpose") || it.contains("remark") || it.contains("info")
            }
            startRow = 1
        } else {
            // Headerless CSV: assume name,phone[,notes] or phone,name
            val firstPhone = normalizePhone(firstCols.getOrNull(0).orEmpty())
            if (firstPhone != null && firstCols.size >= 2 && normalizePhone(firstCols[1]) == null) {
                phoneIdx = 0
                nameIdx = 1
            } else {
                nameIdx = 0
                phoneIdx = 1
            }
            notesIdx = 2
            startRow = 0
        }

        val seenPhones = HashSet<String>()
        val result = ArrayList<ContactItem>()

        for (i in startRow until lines.size) {
            val cols = splitCsvLine(lines[i])
            val rawPhone = cols.getOrNull(phoneIdx)?.trim().orEmpty()
            val normalized = normalizePhone(rawPhone) ?: continue
            if (!seenPhones.add(normalized)) continue

            val name = cols.getOrNull(nameIdx)?.trim().orEmpty().ifEmpty { "Customer" }
            val notes = if (notesIdx >= 0) cols.getOrNull(notesIdx)?.trim().orEmpty() else ""
            result.add(ContactItem(name = name, phone = normalized, notes = notes))
        }
        return result
    }

    /**
     * Normalizes Indian and international phone numbers while rejecting invalid/injection input.
     */
    fun normalizePhone(raw: String): String? {
        val stripped = raw.replace(Regex("[\\s\\-().]"), "")
        if (stripped.isEmpty()) return null
        if (!stripped.matches(Regex("^\\+?[0-9]{7,15}$"))) return null
        return when {
            stripped.length == 10 && !stripped.startsWith("+") -> "+91$stripped"
            stripped.startsWith("0") && stripped.length == 11 -> "+91${stripped.drop(1)}"
            stripped.startsWith("91") && stripped.length == 12 -> "+$stripped"
            else -> stripped
        }
    }

    fun exportCsv(contacts: List<ContactItem>): String {
        val sb = StringBuilder()
        sb.appendLine("name,phone,status,interest,visit_date,follow_up_note,last_reply,notes,ai_script,error")
        for (c in contacts) {
            sb.append(escapeCsv(c.name)).append(',')
                .append(escapeCsv(c.phone)).append(',')
                .append(escapeCsv(c.status.name)).append(',')
                .append(escapeCsv(c.interest.name)).append(',')
                .append(escapeCsv(c.visitDate)).append(',')
                .append(escapeCsv(c.followUpNote)).append(',')
                .append(escapeCsv(c.lastReply)).append(',')
                .append(escapeCsv(c.notes)).append(',')
                .append(escapeCsv(c.aiScript)).append(',')
                .append(escapeCsv(c.lastError))
                .append('\n')
        }
        return sb.toString()
    }

    private fun escapeCsv(value: String): String {
        val oneLine = value.replace("\r", " ").replace("\n", " ")
        return if (oneLine.contains(',') || oneLine.contains('"')) {
            "\"${oneLine.replace("\"", "\"\"")}\""
        } else {
            oneLine
        }
    }

    private fun splitCsvLine(line: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                ch == '"' -> {
                    if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                        cur.append('"')
                        i++
                    } else {
                        inQuotes = !inQuotes
                    }
                }
                ch == ',' && !inQuotes -> {
                    out.add(cur.toString())
                    cur.setLength(0)
                }
                else -> cur.append(ch)
            }
            i++
        }
        out.add(cur.toString())
        return out
    }
}
