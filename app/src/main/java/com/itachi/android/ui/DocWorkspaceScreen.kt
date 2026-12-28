package com.itachi.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.TableChart
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itachi.android.service.ItachiKernel
import com.itachi.android.service.ItachiUiState

/**
 * Live visual Excel (formulas + highlighted active cell) and Word Document Workspace.
 * Lets the user watch ITACHI fill cells, evaluate formulas (=SUM, =AVERAGE, =B2*C2), and export .csv / .doc.
 */
@Composable
fun DocWorkspaceScreen(
    kernel: ItachiKernel,
    state: ItachiUiState,
    onBack: () -> Unit
) {
    var mode by remember { mutableStateOf("excel") } // "excel" | "word"
    val sheet = state.sheet
    val doc = state.wordDoc
    val accent = ItachiColors.accent(state.deepFocus)

    var selRow by remember { mutableIntStateOf(if (sheet.activeRow >= 0) sheet.activeRow else 0) }
    var selCol by remember { mutableIntStateOf(if (sheet.activeCol >= 0) sheet.activeCol else 0) }
    var formulaDraft by remember(selRow, selCol, sheet.rows) {
        mutableStateOf(sheet.rows.getOrNull(selRow)?.getOrNull(selCol).orEmpty())
    }
    var docTitle by remember(doc.title) { mutableStateOf(doc.title) }
    var docBody by remember(doc.body) { mutableStateOf(doc.body) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ItachiColors.Ground)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
    ) {
        // Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Back",
                    tint = ItachiColors.Ice,
                    modifier = Modifier
                        .size(32.dp)
                        .clickable { onBack() }
                        .padding(4.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text("Office Workspace", fontFamily = OxaniumFont, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, color = ItachiColors.Ice)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DocTabChip("Excel", Icons.Rounded.TableChart, mode == "excel", accent) { mode = "excel" }
                DocTabChip("Word", Icons.Rounded.Description, mode == "word", accent) { mode = "word" }
            }
        }

        if (mode == "excel") {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Formula bar fx
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF0E1622))
                        .border(1.dp, accent.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val cellName = "${kernel.docs.colLabel(selCol)}${selRow + 1}"
                    Text(
                        "$cellName  fx",
                        fontFamily = OxaniumFont,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        color = accent
                    )
                    Spacer(Modifier.width(10.dp))
                    BasicTextField(
                        value = formulaDraft,
                        onValueChange = { formulaDraft = it },
                        textStyle = TextStyle(fontFamily = OxaniumFont, fontSize = 13.sp, color = ItachiColors.Ice),
                        cursorBrush = SolidColor(accent),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        decorationBox = { inner ->
                            if (formulaDraft.isEmpty()) Text("Value or formula e.g. =SUM(D2:D4)", color = ItachiColors.Dim, fontSize = 12.sp)
                            inner()
                        }
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(accent)
                            .clickable {
                                kernel.updateSheetCell("${kernel.docs.colLabel(selCol)}${selRow + 1}", formulaDraft)
                            }
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        Text("Apply", fontFamily = OxaniumFont, fontWeight = FontWeight.Bold, fontSize = 11.sp, color = ItachiColors.Ground)
                    }
                }

                // Live visual spreadsheet grid
                val colCount = sheet.rows.maxOfOrNull { it.size } ?: 4
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .verticalScroll(rememberScrollState())
                        .border(1.dp, accent.copy(alpha = 0.35f), RoundedCornerShape(6.dp))
                ) {
                    // Column headers A, B, C, D...
                    Row(modifier = Modifier.background(Color(0xFF101C2B))) {
                        Box(Modifier.width(40.dp).height(34.dp).border(0.5.dp, Color(0xFF223244)), contentAlignment = Alignment.Center) {
                            Text("#", fontFamily = OxaniumFont, fontSize = 11.sp, color = ItachiColors.Dim)
                        }
                        for (c in 0 until colCount) {
                            Box(Modifier.width(102.dp).height(34.dp).border(0.5.dp, Color(0xFF223244)), contentAlignment = Alignment.Center) {
                                Text(kernel.docs.colLabel(c), fontFamily = OxaniumFont, fontWeight = FontWeight.Bold, fontSize = 12.sp, color = accent)
                            }
                        }
                    }

                    // Data rows
                    sheet.rows.forEachIndexed { r, row ->
                        Row {
                            Box(Modifier.width(40.dp).height(38.dp).background(Color(0xFF0D1622)).border(0.5.dp, Color(0xFF223244)), contentAlignment = Alignment.Center) {
                                Text("${r + 1}", fontFamily = OxaniumFont, fontSize = 11.sp, color = ItachiColors.Mist)
                            }
                            for (c in 0 until colCount) {
                                val isSelected = r == selRow && c == selCol
                                val isItachiActive = r == sheet.activeRow && c == sheet.activeCol
                                val raw = row.getOrNull(c).orEmpty()
                                val computed = kernel.docs.evalCell(sheet, r, c)
                                val bg = when {
                                    isItachiActive -> ItachiColors.Gold.copy(alpha = 0.22f)
                                    isSelected -> accent.copy(alpha = 0.18f)
                                    r == 0 -> Color(0xFF111D2C)
                                    else -> Color(0xFF090F17)
                                }
                                Box(
                                    modifier = Modifier
                                        .width(102.dp)
                                        .height(38.dp)
                                        .background(bg)
                                        .border(
                                            if (isItachiActive) 1.5.dp else if (isSelected) 1.5.dp else 0.5.dp,
                                            if (isItachiActive) ItachiColors.Gold else if (isSelected) accent else Color(0xFF1F2F42)
                                        )
                                        .clickable {
                                            selRow = r
                                            selCol = c
                                            formulaDraft = raw
                                        }
                                        .padding(horizontal = 8.dp),
                                    contentAlignment = Alignment.CenterStart
                                ) {
                                    Text(
                                        text = computed,
                                        fontFamily = if (raw.startsWith("=")) OxaniumFont else AnekFont,
                                        fontWeight = if (r == 0 || raw.startsWith("=")) FontWeight.SemiBold else FontWeight.Normal,
                                        fontSize = 13.sp,
                                        color = if (raw.startsWith("=")) ItachiColors.Verified else ItachiColors.Ice,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }

                // Bottom Excel toolbar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    SmallHudButton("Add Row", Icons.Rounded.Add, accent, Modifier.weight(1f)) {
                        kernel.addSheetRow()
                    }
                    SmallHudButton("Save & Export CSV", Icons.Rounded.Share, ItachiColors.Gold, Modifier.weight(1f)) {
                        runCatching { kernel.docs.exportAndShareCsv(sheet) }
                            .onSuccess { kernel.showNotice("Exported ${it.name}!") }
                            .onFailure { kernel.showNotice("Export error: ${it.message}") }
                    }
                }
                Text(
                    "Voice tip: say \"Excel cell B3 500\" or \"set D5 =SUM(D2:D4)\" to watch ITACHI edit visually!",
                    fontFamily = AnekFont,
                    fontSize = 11.sp,
                    color = ItachiColors.Mist
                )
            }
        } else {
            // Word Document Editor
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                BasicTextField(
                    value = docTitle,
                    onValueChange = { docTitle = it },
                    textStyle = TextStyle(fontFamily = OxaniumFont, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, color = ItachiColors.Ice),
                    cursorBrush = SolidColor(accent),
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF0E1622))
                        .border(1.dp, accent.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                        .padding(12.dp),
                    decorationBox = { inner ->
                        if (docTitle.isEmpty()) Text("Document title…", color = ItachiColors.Dim)
                        inner()
                    }
                )
                BasicTextField(
                    value = docBody,
                    onValueChange = { docBody = it },
                    textStyle = TextStyle(fontFamily = AnekFont, fontSize = 15.sp, lineHeight = 22.sp, color = ItachiColors.Ice),
                    cursorBrush = SolidColor(accent),
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF0A1019))
                        .border(1.dp, accent.copy(alpha = 0.35f), RoundedCornerShape(8.dp))
                        .padding(14.dp),
                    decorationBox = { inner ->
                        if (docBody.isEmpty()) Text("Document text…", color = ItachiColors.Dim)
                        inner()
                    }
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    SmallHudButton("Save Doc", Icons.Rounded.Save, accent, Modifier.weight(1f)) {
                        kernel.saveWordDoc(docTitle, docBody)
                        kernel.showNotice("Word document saved!")
                    }
                    SmallHudButton("Export .DOC", Icons.Rounded.Share, ItachiColors.Gold, Modifier.weight(1f)) {
                        val saved = kernel.saveWordDoc(docTitle, docBody)
                        runCatching { kernel.docs.exportAndShareWord(saved) }
                            .onSuccess { kernel.showNotice("Exported ${it.name}!") }
                            .onFailure { kernel.showNotice("Export error: ${it.message}") }
                    }
                }
            }
        }
    }
}

@Composable
private fun DocTabChip(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, active: Boolean, accent: Color, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) accent.copy(alpha = 0.2f) else Color.Transparent)
            .border(1.dp, if (active) accent else Color(0xFF283444), RoundedCornerShape(8.dp))
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = label, tint = if (active) accent else ItachiColors.Mist, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(5.dp))
        Text(label, fontFamily = OxaniumFont, fontSize = 11.sp, color = if (active) accent else ItachiColors.Mist)
    }
}

@Composable
private fun SmallHudButton(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, color: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(color.copy(alpha = 0.16f))
            .border(1.dp, color, RoundedCornerShape(8.dp))
            .clickable { onClick() }
            .padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = label, tint = color, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, fontFamily = OxaniumFont, fontWeight = FontWeight.SemiBold, fontSize = 11.sp, color = color)
    }
}
