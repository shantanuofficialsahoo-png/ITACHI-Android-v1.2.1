package com.itachi.android.system

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

data class SpreadsheetData(
    val title: String = "Untitled Sheet",
    val rows: List<List<String>> = defaultRows(),
    val activeRow: Int = -1,
    val activeCol: Int = -1
) {
    companion object {
        fun defaultRows(): List<List<String>> = listOf(
            listOf("Item", "Qty", "Price", "Total"),
            listOf("Hosting", "1", "500", "=B2*C2"),
            listOf("Domain", "1", "800", "=B3*C3"),
            listOf("Design", "2", "1200", "=B4*C4"),
            listOf("Total", "", "", "=SUM(D2:D4)")
        )
    }
}

data class WordDocData(
    val title: String = "Untitled Document",
    val body: String = "Write or ask ITACHI to draft a report, email, or letter here."
)

/**
 * Built-in Excel (spreadsheet + live formula evaluator) and Word document engine.
 * Persists documents to device storage and exports real .csv / .doc files via FileProvider.
 */
class DocEngine(private val context: Context) {

    private val docsDir: File
        get() = File(context.filesDir, "docs").apply { if (!exists()) mkdirs() }

    private val sheetFile: File get() = File(docsDir, "active_sheet.json")
    private val wordFile: File get() = File(docsDir, "active_doc.json")

    fun loadSheet(): SpreadsheetData {
        if (!sheetFile.exists()) return SpreadsheetData()
        return runCatching {
            val jo = JSONObject(sheetFile.readText(Charsets.UTF_8))
            val title = jo.optString("title", "Untitled Sheet")
            val rArr = jo.getJSONArray("rows")
            val rows = mutableListOf<List<String>>()
            for (r in 0 until rArr.length()) {
                val cArr = rArr.getJSONArray(r)
                rows.add((0 until cArr.length()).map { c -> cArr.getString(c) })
            }
            SpreadsheetData(title = title, rows = if (rows.isEmpty()) SpreadsheetData.defaultRows() else rows)
        }.getOrDefault(SpreadsheetData())
    }

    fun saveSheet(data: SpreadsheetData) {
        val rArr = JSONArray()
        for (row in data.rows) {
            rArr.put(JSONArray(row))
        }
        val jo = JSONObject()
            .put("title", data.title)
            .put("rows", rArr)
        sheetFile.writeText(jo.toString(), Charsets.UTF_8)
    }

    fun loadWord(): WordDocData {
        if (!wordFile.exists()) return WordDocData()
        return runCatching {
            val jo = JSONObject(wordFile.readText(Charsets.UTF_8))
            WordDocData(jo.optString("title", "Untitled Document"), jo.optString("body", ""))
        }.getOrDefault(WordDocData())
    }

    fun saveWord(data: WordDocData) {
        val jo = JSONObject().put("title", data.title).put("body", data.body)
        wordFile.writeText(jo.toString(), Charsets.UTF_8)
    }

    fun parseCellRef(ref: String): Pair<Int, Int>? {
        val m = Regex("^([A-Za-z]+)(\\d+)$").matchEntire(ref.trim()) ?: return null
        val colStr = m.groupValues[1].uppercase(Locale.US)
        val rowNum = m.groupValues[2].toIntOrNull() ?: return null
        if (rowNum < 1) return null
        var col = 0
        for (ch in colStr) {
            col = col * 26 + (ch - 'A' + 1)
        }
        return (rowNum - 1) to (col - 1)
    }

    fun colLabel(index: Int): String {
        var n = index
        val sb = StringBuilder()
        while (n >= 0) {
            sb.append(('A' + (n % 26)))
            n = (n / 26) - 1
        }
        return sb.reverse().toString()
    }

    fun updateCell(sheet: SpreadsheetData, cellRef: String, value: String): SpreadsheetData {
        val (rIdx, cIdx) = parseCellRef(cellRef) ?: return sheet
        val maxCols = maxOf(sheet.rows.maxOfOrNull { it.size } ?: 4, cIdx + 1)
        val newRows = sheet.rows.map { it.toMutableList() }.toMutableList()
        while (newRows.size <= rIdx) {
            newRows.add(MutableList(maxCols) { "" })
        }
        for (row in newRows) {
            while (row.size < maxCols) row.add("")
        }
        newRows[rIdx][cIdx] = value
        return sheet.copy(rows = newRows, activeRow = rIdx, activeCol = cIdx).also { saveSheet(it) }
    }

    fun addRow(sheet: SpreadsheetData): SpreadsheetData {
        val cols = sheet.rows.maxOfOrNull { it.size } ?: 4
        val next = sheet.rows + listOf(List(cols) { "" })
        return sheet.copy(rows = next, activeRow = next.lastIndex, activeCol = 0).also { saveSheet(it) }
    }

    /** Evaluates spreadsheet formulas like =SUM(B2:B5), =AVERAGE(A1:A4), =MIN(...), =MAX(...), =COUNT(...), =B2*C2 */
    fun evalCell(sheet: SpreadsheetData, r: Int, c: Int, depth: Int = 0): String {
        if (depth > 8) return "#REF!"
        val raw = sheet.rows.getOrNull(r)?.getOrNull(c)?.trim().orEmpty()
        if (!raw.startsWith("=")) return raw
        val expr = raw.substring(1).trim().uppercase(Locale.US)

        // Range functions: SUM, AVERAGE, AVG, MIN, MAX, COUNT
        Regex("^(SUM|AVERAGE|AVG|MIN|MAX|COUNT)\\(([A-Z]+\\d+):([A-Z]+\\d+)\\)$").matchEntire(expr)?.let { m ->
            val fn = m.groupValues[1]
            val start = parseCellRef(m.groupValues[2]) ?: return "#REF!"
            val end = parseCellRef(m.groupValues[3]) ?: return "#REF!"
            val nums = mutableListOf<Double>()
            val rMin = minOf(start.first, end.first)
            val rMax = maxOf(start.first, end.first)
            val cMin = minOf(start.second, end.second)
            val cMax = maxOf(start.second, end.second)
            for (rr in rMin..rMax) {
                for (cc in cMin..cMax) {
                    val v = evalCell(sheet, rr, cc, depth + 1).toDoubleOrNull()
                    if (v != null) nums.add(v)
                }
            }
            if (nums.isEmpty() && fn != "COUNT") return "0"
            val result = when (fn) {
                "SUM" -> nums.sum()
                "AVERAGE", "AVG" -> nums.average()
                "MIN" -> nums.minOrNull() ?: 0.0
                "MAX" -> nums.maxOrNull() ?: 0.0
                "COUNT" -> nums.size.toDouble()
                else -> 0.0
            }
            return formatNum(result)
        }

        // Binary arithmetic: =A1+B1, =B2*C2, =100-B2, =C2/2
        Regex("^([A-Z]+\\d+|[0-9.]+)\\s*([+\\-*/])\\s*([A-Z]+\\d+|[0-9.]+)$").matchEntire(expr)?.let { m ->
            val left = resolveOperand(sheet, m.groupValues[1], depth + 1) ?: return "#VAL!"
            val op = m.groupValues[2]
            val right = resolveOperand(sheet, m.groupValues[3], depth + 1) ?: return "#VAL!"
            val res = when (op) {
                "+" -> left + right
                "-" -> left - right
                "*" -> left * right
                "/" -> if (right == 0.0) return "#DIV/0!" else left / right
                else -> return "#ERR!"
            }
            return formatNum(res)
        }

        // Single cell ref: =A1
        parseCellRef(expr)?.let { (rr, cc) ->
            return evalCell(sheet, rr, cc, depth + 1)
        }
        return raw
    }

    private fun resolveOperand(sheet: SpreadsheetData, token: String, depth: Int): Double? {
        token.toDoubleOrNull()?.let { return it }
        val (rr, cc) = parseCellRef(token) ?: return null
        return evalCell(sheet, rr, cc, depth).toDoubleOrNull()
    }

    private fun formatNum(d: Double): String {
        return if (d % 1.0 == 0.0) d.toLong().toString()
        else String.format(Locale.US, "%.2f", d)
    }

    fun exportAndShareCsv(sheet: SpreadsheetData): File {
        val safeName = sheet.title.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "itachi_sheet" }
        val out = File(docsDir, "$safeName.csv")
        val sb = StringBuilder()
        sheet.rows.forEachIndexed { r, row ->
            val line = row.indices.joinToString(",") { c ->
                val v = evalCell(sheet, r, c)
                if (v.contains(",") || v.contains("\"") || v.contains("\n")) {
                    "\"${v.replace("\"", "\"\"")}\""
                } else v
            }
            sb.append(line).append("\n")
        }
        out.writeText(sb.toString(), Charsets.UTF_8)
        shareFile(out, "text/csv", "Open or share Excel sheet (${sheet.title})")
        return out
    }

    fun exportAndShareWord(doc: WordDocData): File {
        val safeName = doc.title.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "itachi_doc" }
        val out = File(docsDir, "$safeName.doc")
        val htmlBody = doc.body
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\n", "<br/>")
        val html = """
            <!doctype html>
            <html>
            <head><meta charset="utf-8"><title>${doc.title}</title></head>
            <body style="font-family: Calibri, Arial, sans-serif; line-height: 1.5; padding: 24px;">
            <h2>${doc.title}</h2>
            <p>$htmlBody</p>
            </body>
            </html>
        """.trimIndent()
        out.writeText(html, Charsets.UTF_8)
        shareFile(out, "application/msword", "Open or share Word document (${doc.title})")
        return out
    }

    private fun shareFile(file: File, mimeType: String, chooserTitle: String) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val chooser = Intent.createChooser(intent, chooserTitle).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }
}
