package com.karnadigital.omnisuite.feature.viewer

import android.content.Context
import android.net.Uri
import com.karnadigital.omnisuite.core.engine.document.OfficeConverter
import com.karnadigital.omnisuite.core.engine.DocumentSearchEngine
import com.karnadigital.omnisuite.core.engine.SearchResult
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.karnadigital.omnisuite.core.model.RecentFile
import com.karnadigital.omnisuite.core.repository.RecentFileRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.apache.poi.xwpf.usermodel.ParagraphAlignment
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.apache.poi.xwpf.usermodel.IBodyElement
import android.util.Base64
import java.io.File
import java.io.FileInputStream
import javax.inject.Inject

enum class TabStopAlignment { LEFT, CENTER, RIGHT, DECIMAL, CLEAR }

data class DocxTabStop(
    val positionTwips: Long,
    val alignment: TabStopAlignment = TabStopAlignment.LEFT
) {
    val positionPt: Float get() = positionTwips / 20f
}

data class DocxPageGeometry(
    val widthTwips: Long = 11906L,   // Default A4 width in twips (595.3 pt)
    val heightTwips: Long = 16838L,  // Default A4 height in twips (841.9 pt)
    val marginTopTwips: Long = 1440L,    // Default 1 inch in twips (72 pt)
    val marginBottomTwips: Long = 1440L,
    val marginLeftTwips: Long = 1440L,
    val marginRightTwips: Long = 1440L,
    val headerMarginTwips: Long = 720L,
    val footerMarginTwips: Long = 720L,
    val isLandscape: Boolean = false
) {
    val widthPt: Float get() = widthTwips / 20f
    val heightPt: Float get() = heightTwips / 20f
    val marginTopPt: Float get() = marginTopTwips / 20f
    val marginBottomPt: Float get() = marginBottomTwips / 20f
    val marginLeftPt: Float get() = marginLeftTwips / 20f
    val marginRightPt: Float get() = marginRightTwips / 20f
    val headerMarginPt: Float get() = headerMarginTwips / 20f
    val footerMarginPt: Float get() = footerMarginTwips / 20f

    val printableWidthPt: Float get() = (widthPt - marginLeftPt - marginRightPt).coerceAtLeast(100f)
    val printableHeightPt: Float get() = (heightPt - marginTopPt - marginBottomPt).coerceAtLeast(100f)
}

data class DocxRun(
    val text: String,
    val isBold: Boolean,
    val isItalic: Boolean,
    val isUnderline: Boolean,
    val isStrike: Boolean,
    val color: String? = null,
    val fontFamily: String? = null,
    val fontSizePt: Float? = null,
    val hyperlinkUrl: String? = null,
    val imageUrl: String? = null,
    val widthEmu: Long? = null,
    val heightEmu: Long? = null,
    val isPageBreak: Boolean = false,
    val isTab: Boolean = false
)

data class DocxParagraph(
    val runs: List<DocxRun>,
    val alignment: String, // "LEFT", "CENTER", "RIGHT", "JUSTIFY"
    val headingLevel: Int, // 0 = body, 1-6 = heading level
    val isHeading: Boolean,
    val comment: String? = null,
    val spacingAfterPt: Float = 0f,
    val spacingBeforePt: Float = 0f,
    val lineHeightMultiplier: Float = 1.15f,
    val exactLineHeightPt: Float? = null,
    val indentStartPt: Float = 0f,
    val firstLineIndentPt: Float = 0f,
    val tabStops: List<DocxTabStop> = emptyList(),
    val isKeepNext: Boolean = false,
    val isKeepLines: Boolean = false,
    val isPageBreakBefore: Boolean = false,
    val id: String = java.util.UUID.randomUUID().toString(),
    val bulletType: String? = null // null, "bullet", "number"
) {
    // Backward compatibility helpers for UI dp calculations
    val indentStartDp: Int get() = (indentStartPt * (160f / 72f)).toInt()
    val firstLineIndentDp: Int get() = (firstLineIndentPt * (160f / 72f)).toInt()

    fun fullText(): String = runs.joinToString("") { it.text }
}

data class DocxTableCell(
    val paragraphs: List<DocxParagraph>,
    val id: String = java.util.UUID.randomUUID().toString()
)
data class DocxTableRow(
    val cells: List<DocxTableCell>,
    val id: String = java.util.UUID.randomUUID().toString()
)

sealed class DocxBodyElement {
    abstract val elementId: String
    data class Para(val paragraph: DocxParagraph, override val elementId: String = paragraph.id) : DocxBodyElement()
    data class Table(val rows: List<DocxTableRow>, override val elementId: String = java.util.UUID.randomUUID().toString()) : DocxBodyElement()
}

/**
 * Single source of truth for the WebView preview ceiling.
 *
 * DocxViewerScreen picks the WebView branch purely on `docxBase64 != null` but only calls
 * `evaluateJavascript` below [MAX_WEBVIEW_BASE64_CHARS]. Previously the producer allowed
 * 15 MB while the consumer refused anything above ~5.7 MB of source bytes, so every DOCX in
 * that window rendered as a completely blank WebView with no error, because the native
 * LazyColumn fallback sits in the `else` branch that was never taken.
 *
 * Expressed in source bytes because Base64 encodes 3 bytes as 4 chars, and the payload
 * becomes a UTF-16 String on ART (~2 bytes/char), so a 6 MB file costs ~16 MB resident.
 */
object DocxWebViewLimits {
    const val MAX_WEBVIEW_BASE64_CHARS = 8_000_000
    const val MAX_WEBVIEW_BASE64_BYTES = MAX_WEBVIEW_BASE64_CHARS * 3 / 4
}

data class DocxDocument(
    val elements: List<DocxBodyElement>,
    val pageGeometry: DocxPageGeometry = DocxPageGeometry()
)

sealed class DocxLoadState {
    object Loading : DocxLoadState()
    data class Success(
        val document: DocxDocument,
        val fileName: String,
        val docxBase64: String? = null  // Base64-encoded file bytes for WebView rendering
    ) : DocxLoadState()
    data class Error(val message: String) : DocxLoadState()
}

@HiltViewModel
class DocxViewerViewModel @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: Context,
    private val recentFileRepository: RecentFileRepository,
    private val officeConverter: OfficeConverter
) : ViewModel() {

    private val _loadState = MutableStateFlow<DocxLoadState>(DocxLoadState.Loading)
    val loadState: StateFlow<DocxLoadState> = _loadState.asStateFlow()

    private val _saveStatus = kotlinx.coroutines.flow.MutableSharedFlow<String>()
    val saveStatus = _saveStatus.asSharedFlow()

    private var activeDocument: XWPFDocument? = null
    private var activeLegacyDocument: org.apache.poi.hwpf.HWPFDocument? = null
    private var activeFilePath: String? = null

    private var loadJob: Job? = null
    private var searchJob: Job? = null

    // Snapshot taken when an edit session starts so "Exit editor" (cancel) can
    // restore the exact pre-edit document + view payload. Without this, exiting
    // edit mode kept the mutated in-memory model while the WebView showed the
    // original bytes, and re-entering the viewer after edits could land on a
    // recreated WebView rendering stale/rejected payloads (blank screen).
    private var editSnapshot: DocxLoadState.Success? = null

    fun beginEditSession() {
        val current = _loadState.value as? DocxLoadState.Success ?: return
        if (editSnapshot == null) editSnapshot = current
    }

    fun isEditSessionDirty(): Boolean {
        val snap = editSnapshot ?: return false
        val current = _loadState.value as? DocxLoadState.Success ?: return false
        return current.document != snap.document
    }

    fun cancelEditSession() {
        val snap = editSnapshot ?: return
        editSnapshot = null
        undoStack.clear()
        redoStack.clear()
        _canUndo.value = false
        _canRedo.value = false
        lastTextEditTime = 0L
        lastTableCellEditTime = 0L
        _loadState.value = snap
        refreshSearch()
    }

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _searchResults = MutableStateFlow<List<SearchResult>>(emptyList())
    val searchResults: StateFlow<List<SearchResult>> = _searchResults.asStateFlow()

    private val _currentMatchIndex = MutableStateFlow(-1)
    val currentMatchIndex: StateFlow<Int> = _currentMatchIndex.asStateFlow()

    // Undo / Redo Stacks for Docx Document State
    private val undoStack = java.util.ArrayDeque<DocxDocument>()
    private val redoStack = java.util.ArrayDeque<DocxDocument>()

    private var lastTextEditTime = 0L
    private var lastEditedIndex = -1
    private var lastTableCellEditTime = 0L
    private var lastEditedTableCell = ""

    private val _canUndo = MutableStateFlow(false)
    val canUndo: StateFlow<Boolean> = _canUndo.asStateFlow()

    private val _canRedo = MutableStateFlow(false)
    val canRedo: StateFlow<Boolean> = _canRedo.asStateFlow()

    private val _isSaving = MutableStateFlow(false)
    val isSaving: StateFlow<Boolean> = _isSaving.asStateFlow()

    private fun pushUndoState(doc: DocxDocument) {
        undoStack.push(doc)
        if (undoStack.size > 25) undoStack.removeLast()
        redoStack.clear()
        _canUndo.value = undoStack.isNotEmpty()
        _canRedo.value = false
    }

    fun captureUndoSnapshot() {
        val current = (_loadState.value as? DocxLoadState.Success)?.document ?: return
        pushUndoState(current)
    }

    fun undo() {
        if (undoStack.isEmpty()) return
        val currentSuccess = _loadState.value as? DocxLoadState.Success ?: return
        redoStack.push(currentSuccess.document)
        val previous = undoStack.pop()
        _canUndo.value = undoStack.isNotEmpty()
        _canRedo.value = redoStack.isNotEmpty()
        lastTextEditTime = 0L
        lastTableCellEditTime = 0L
        _loadState.value = currentSuccess.copy(document = previous)
    }

    fun redo() {
        if (redoStack.isEmpty()) return
        val currentSuccess = _loadState.value as? DocxLoadState.Success ?: return
        undoStack.push(currentSuccess.document)
        val next = redoStack.pop()
        _canUndo.value = undoStack.isNotEmpty()
        _canRedo.value = redoStack.isNotEmpty()
        lastTextEditTime = 0L
        lastTableCellEditTime = 0L
        _loadState.value = currentSuccess.copy(document = next)
    }

    /**
     * Safely reads DOCX/DOC paragraphs inside coroutines using Apache POI,
     * translating typography run formats, and updating Room DB logs.
     */
    fun loadWordFile(filePath: String) {
        loadJob?.cancel()
        editSnapshot = null
        loadJob = viewModelScope.launch {
            _loadState.value = DocxLoadState.Loading
            withContext(Dispatchers.IO) {
                // Free previous document reference if any
                try {
                    activeDocument?.close()
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                try {
                    activeLegacyDocument?.close()
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                activeDocument = null
                activeLegacyDocument = null
                activeFilePath = null

                var fileInputStream: FileInputStream? = null
                var doc: XWPFDocument? = null
                var legacyDoc: org.apache.poi.hwpf.HWPFDocument? = null
                var base64ForWebView: String? = null
                try {
                    val file = File(filePath)
                    if (!file.exists() || !file.isFile) {
                        _loadState.value = DocxLoadState.Error("Target Word document does not exist or is corrupted.")
                        return@withContext
                    }

                    // Read raw bytes for WebView rendering (DOCX files only).
                    // Above DocxWebViewLimits the WebView cannot render the payload, so we
                    // must NOT produce it: emitting null routes the screen to the native
                    // Compose renderer instead of a blank WebView.
                    val maxBase64Bytes = DocxWebViewLimits.MAX_WEBVIEW_BASE64_BYTES
                    base64ForWebView = if (!filePath.endsWith(".doc", ignoreCase = true) && file.length() <= maxBase64Bytes) {
                        Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
                    } else null

                    fileInputStream = FileInputStream(file)

                    if (filePath.endsWith(".doc", ignoreCase = true)) {
                        legacyDoc = org.apache.poi.hwpf.HWPFDocument(fileInputStream)
                        val parsedDoc = parseLegacyDocument(legacyDoc)

                        activeLegacyDocument = legacyDoc
                        activeFilePath = filePath

                        _loadState.value = DocxLoadState.Success(
                            document = parsedDoc,
                            fileName = file.name,
                            docxBase64 = null  // WebView rendering not supported for legacy .doc
                        )
                    } else {
                        doc = XWPFDocument(fileInputStream)
                        val parsedDoc = parseDocument(doc)

                        activeDocument = doc
                        activeFilePath = filePath

                        _loadState.value = DocxLoadState.Success(
                            document = parsedDoc,
                            fileName = file.name,
                            docxBase64 = base64ForWebView
                        )
                    }

                } catch (t: Throwable) {
                    t.printStackTrace()
                    try {
                        doc?.close()
                    } catch (ex: Throwable) {
                        ex.printStackTrace()
                    }
                    try {
                        legacyDoc?.close()
                    } catch (ex: Throwable) {
                        ex.printStackTrace()
                    }
                    if (base64ForWebView != null) {
                        _loadState.value = DocxLoadState.Success(
                            document = DocxDocument(emptyList()),
                            fileName = File(filePath).name,
                            docxBase64 = base64ForWebView
                        )
                    } else {
                        android.util.Log.e("DocxViewerViewModel", "Failed to parse Word document", t)
                        val detail = t.message?.takeIf { it.isNotBlank() } ?: t.localizedMessage ?: t.javaClass.simpleName
                        val errorMsg = if (t.javaClass.simpleName !in detail) "${t.javaClass.simpleName}: $detail" else detail
                        _loadState.value = DocxLoadState.Error("Word document parser failure: $errorMsg")
                    }
                } finally {
                    try {
                        fileInputStream?.close()
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
            }
        }
    }

    private fun extractNumber(value: Any?): Long? {
        return when (value) {
            null -> null
            is Number -> value.toLong()
            is String -> value.toLongOrNull()
            else -> value.toString().toLongOrNull()
        }
    }

    private fun parseLegacyDocument(doc: org.apache.poi.hwpf.HWPFDocument): DocxDocument {
        val elements = mutableListOf<DocxBodyElement>()
        val range = doc.range
        val numParagraphs = range.numParagraphs()
        for (i in 0 until numParagraphs) {
            val paragraph = range.getParagraph(i)
            val runs = mutableListOf<DocxRun>()
            val numCharacterRuns = paragraph.numCharacterRuns()
            for (j in 0 until numCharacterRuns) {
                val run = paragraph.getCharacterRun(j)
                val text = run.text() ?: ""
                runs.add(
                    DocxRun(
                        text = text,
                        isBold = run.isBold,
                        isItalic = run.isItalic,
                        isUnderline = run.getUnderlineCode() != 0,
                        isStrike = run.isStrikeThrough,
                        fontFamily = run.fontName,
                        fontSizePt = if (run.fontSize > 0) run.fontSize / 2f else null
                    )
                )
            }
            val alignment = when (paragraph.justification) {
                1 -> "CENTER"
                2 -> "RIGHT"
                3 -> "JUSTIFY"
                else -> "LEFT"
            }
            elements.add(
                DocxBodyElement.Para(
                    DocxParagraph(
                        runs = runs,
                        alignment = alignment,
                        headingLevel = 0,
                        isHeading = false,
                        comment = null
                    )
                )
            )
        }
        return DocxDocument(elements = elements, pageGeometry = DocxPageGeometry())
    }

    private fun loadParagraphComments(filePath: String): Map<Int, String> {
        val commentsFile = File("$filePath.comments")
        if (!commentsFile.exists()) return emptyMap()
        val map = mutableMapOf<Int, String>()
        try {
            commentsFile.readLines().forEach { line ->
                val idx = line.indexOf(':')
                if (idx != -1) {
                    val pIdx = line.substring(0, idx).toIntOrNull()
                    val commentText = line.substring(idx + 1)
                    if (pIdx != null) {
                        map[pIdx] = commentText
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return map
    }

    private fun saveParagraphComments(filePath: String, comments: Map<Int, String>) {
        val commentsFile = File("$filePath.comments")
        try {
            val lines = comments.filter { it.value.isNotBlank() }
                .map { "${it.key}:${it.value}" }
            commentsFile.writeText(lines.joinToString("\n"))
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun isOnOff(onOff: org.openxmlformats.schemas.wordprocessingml.x2006.main.CTOnOff?): Boolean {
        if (onOff == null) return false
        if (!onOff.isSetVal()) return true
        val v = onOff.`val`?.toString()?.lowercase() ?: return true
        return v != "0" && v != "false" && v != "off" && v != "none"
    }

    private fun parseDocument(doc: XWPFDocument): DocxDocument {
        val elements = mutableListOf<DocxBodyElement>()
        val commentsMap = activeFilePath?.let { loadParagraphComments(it) } ?: emptyMap()
        var globalParaIndex = 0

        for (bodyElement in doc.bodyElements) {
            when (bodyElement) {
                is org.apache.poi.xwpf.usermodel.XWPFParagraph -> {
                    val parsed = parseParagraph(bodyElement, commentsMap[globalParaIndex])
                    elements.add(DocxBodyElement.Para(parsed))
                    globalParaIndex++
                }
                is org.apache.poi.xwpf.usermodel.XWPFTable -> {
                    val rows = mutableListOf<DocxTableRow>()
                    for (row in bodyElement.rows) {
                        val cells = mutableListOf<DocxTableCell>()
                        for (cell in row.tableCells) {
                            val cellParas = cell.paragraphs.map { parseParagraph(it, null) }
                            cells.add(DocxTableCell(cellParas))
                        }
                        rows.add(DocxTableRow(cells))
                    }
                    elements.add(DocxBodyElement.Table(rows))
                }
            }
        }

        // Parse sectPr (Page Size & Margins) with fallback to paragraph-level sectPr
        var geometry = DocxPageGeometry()
        try {
            val sectPr = doc.document?.body?.sectPr
                ?: doc.paragraphs.lastOrNull()?.ctp?.pPr?.sectPr
                ?: doc.paragraphs.asReversed().mapNotNull { it.ctp?.pPr?.sectPr }.firstOrNull()

            var widthTwips = 11906L  // default A4 width (or 12240 for Letter)
            var heightTwips = 16838L // default A4 height (or 15840 for Letter)
            var isLandscape = false
            var topTwips = 720L      // default 0.5 inch (36 pt)
            var bottomTwips = 720L
            var leftTwips = 720L
            var rightTwips = 720L
            var headerTwips = 360L
            var footerTwips = 360L

            if (sectPr != null) {
                val pgSz = sectPr.pgSz
                if (pgSz != null) {
                    val rawW = extractNumber(pgSz.w)
                    val rawH = extractNumber(pgSz.h)
                    if (rawW != null && rawW > 0) widthTwips = rawW
                    if (rawH != null && rawH > 0) heightTwips = rawH
                    isLandscape = pgSz.orient?.toString()?.equals("landscape", ignoreCase = true) == true ||
                            (widthTwips > heightTwips)
                }

                val pgMar = sectPr.pgMar
                if (pgMar != null) {
                    extractNumber(pgMar.top)?.let { if (it >= 0) topTwips = it }
                    extractNumber(pgMar.bottom)?.let { if (it >= 0) bottomTwips = it }
                    extractNumber(pgMar.left)?.let { if (it >= 0) leftTwips = it }
                    extractNumber(pgMar.right)?.let { if (it >= 0) rightTwips = it }
                    extractNumber(pgMar.header)?.let { if (it >= 0) headerTwips = it }
                    extractNumber(pgMar.footer)?.let { if (it >= 0) footerTwips = it }
                }
            }

            geometry = DocxPageGeometry(
                widthTwips = widthTwips,
                heightTwips = heightTwips,
                marginTopTwips = topTwips,
                marginBottomTwips = bottomTwips,
                marginLeftTwips = leftTwips,
                marginRightTwips = rightTwips,
                headerMarginTwips = headerTwips,
                footerMarginTwips = footerTwips,
                isLandscape = isLandscape
            )
        } catch (e: Exception) {
            e.printStackTrace()
        }

        return DocxDocument(elements = elements, pageGeometry = geometry)
    }

    private fun sanitizeBulletText(input: String): String {
        if (input.isEmpty()) return input
        val sb = StringBuilder(input.length)
        for (i in input.indices) {
            val ch = input[i]
            val code = ch.code
            val mapped = when {
                // Common Wingdings / Symbol / Private-Use Word bullets (0xF000..0xF0FF)
                code in 0xF000..0xF0FF -> {
                    when (code) {
                        0xF0B7 -> "•" // Standard bullet
                        0xF0A7 -> "▪" // Small square bullet
                        0xF0D8 -> "➢" // Arrow bullet
                        0xF0FC -> "✓" // Checkmark
                        0xF0E0 -> "✉" // Envelope
                        0xF071 -> "◆" // Diamond
                        0xF076 -> "❖" // Star diamond
                        0xF0A8 -> "◻" // White square
                        0xF0A4 -> "★" // Star
                        0xF06E -> "■" // Black square
                        0xF075 -> "✦" // Four point star
                        else -> "•"
                    }
                }
                code in 0x2022..0x2024 -> "•"
                code == 0x25AA || code == 0x25AB -> "▪"
                code == 0x25BA || code == 0x25B6 -> "▶"
                code == 0x25CA || code == 0x25C6 -> "◆"
                ch == '\u2022' -> "•"
                else -> ch.toString()
            }
            sb.append(mapped)
        }
        return sb.toString()
    }

    private fun parseParagraph(
        paragraph: org.apache.poi.xwpf.usermodel.XWPFParagraph,
        comment: String?
    ): DocxParagraph {
        val runs = mutableListOf<DocxRun>()
        for (run in paragraph.runs) {
            var isPageBreak = false
            var hasTab = false

            try {
                val ctr = run.ctr
                if (ctr != null) {
                    val brList = ctr.brList
                    if (brList != null) {
                        for (br in brList) {
                            if (br.type?.toString()?.equals("page", ignoreCase = true) == true) {
                                isPageBreak = true
                            }
                        }
                    }
                    val tabList = ctr.tabList
                    if (tabList != null && tabList.isNotEmpty()) {
                        hasTab = true
                    }
                }
            } catch (e: Exception) {
                // Ignore XML inspection errors
            }

            var text = run.text() ?: run.getText(0) ?: ""
            text = sanitizeBulletText(text)
            if (hasTab && !text.contains("\t")) {
                text = "\t$text"
            }

            val isBold = run.isBold
            val isItalic = run.isItalic
            val isUnderline = run.underline != org.apache.poi.xwpf.usermodel.UnderlinePatterns.NONE
            val isStrike = run.isStrikeThrough
            val color = run.color
            val fontFamily = run.fontFamily
            val fontSize = run.fontSize
            val hyperlinkUrl = if (run is org.apache.poi.xwpf.usermodel.XWPFHyperlinkRun) {
                run.getHyperlink(paragraph.document)?.url
            } else null

            var imageUrl: String? = null
            var emuWidth: Long? = null
            var emuHeight: Long? = null
            try {
                val pictures = run.embeddedPictures
                if (pictures != null && pictures.isNotEmpty()) {
                    val pic = pictures[0]
                    val picData = pic.pictureData?.data
                    if (picData != null) {
                        val ext = pic.pictureData?.suggestFileExtension() ?: "png"
                        try {
                            val ctPic = pic.javaClass.getMethod("getCTPic").invoke(pic)
                            val spPr = ctPic?.javaClass?.getMethod("getSpPr")?.invoke(ctPic)
                            val xfrm = spPr?.javaClass?.getMethod("getXfrm")?.invoke(spPr)
                            val extVal = xfrm?.javaClass?.getMethod("getExt")?.invoke(xfrm)
                            if (extVal != null) {
                                emuWidth = (extVal.javaClass.getMethod("getCx").invoke(extVal) as? Number)?.toLong()
                                emuHeight = (extVal.javaClass.getMethod("getCy").invoke(extVal) as? Number)?.toLong()
                            }
                        } catch (_: Throwable) {
                            // Reflection dimensions optional
                        }
                        val tempPicFile = File(context.cacheDir, "docx_img_${pic.hashCode()}.$ext")
                        if (!tempPicFile.exists()) {
                            tempPicFile.writeBytes(picData)
                        }
                        imageUrl = tempPicFile.absolutePath
                    }
                }
            } catch (t: Throwable) {
                t.printStackTrace()
            }

            runs.add(DocxRun(
                text = text, isBold = isBold, isItalic = isItalic,
                isUnderline = isUnderline, isStrike = isStrike,
                color = color, fontFamily = fontFamily,
                fontSizePt = if (fontSize > 0) fontSize.toFloat() else null,
                hyperlinkUrl = hyperlinkUrl, imageUrl = imageUrl,
                widthEmu = emuWidth, heightEmu = emuHeight,
                isPageBreak = isPageBreak, isTab = hasTab
            ))
        }

        val alignment = when (paragraph.alignment) {
            org.apache.poi.xwpf.usermodel.ParagraphAlignment.CENTER -> "CENTER"
            org.apache.poi.xwpf.usermodel.ParagraphAlignment.RIGHT -> "RIGHT"
            org.apache.poi.xwpf.usermodel.ParagraphAlignment.BOTH -> "JUSTIFY"
            else -> "LEFT"
        }

        val styleId = paragraph.styleID?.lowercase() ?: ""
        val headingLevel = when {
            styleId.contains("heading1") || styleId == "title" -> 1
            styleId.contains("heading2") -> 2
            styleId.contains("heading3") -> 3
            styleId.contains("heading4") -> 4
            styleId.contains("heading5") || styleId.contains("heading6") -> 5
            else -> 0
        }

        // Parse w:spacing (line, lineRule, before, after)
        var lineHeightMultiplier = 1.15f
        var exactLineHeightPt: Float? = null
        var spacingBeforePt = 0f
        var spacingAfterPt = 0f
        var isKeepNext = headingLevel in 1..3
        var isKeepLines = false
        var isPageBreakBefore = false
        val tabStops = mutableListOf<DocxTabStop>()
        var parsedBulletType: String? = null
        var rawIndentLeftTwips: Long = 0L
        var rawFirstLineTwips: Long = 0L

        try {
            val ctp = paragraph.ctp
            val pPr = ctp?.pPr
            if (pPr != null) {
                if (isOnOff(pPr.keepNext)) isKeepNext = true
                if (isOnOff(pPr.keepLines)) isKeepLines = true
                if (isOnOff(pPr.pageBreakBefore)) isPageBreakBefore = true

                val spacing = pPr.spacing
                if (spacing != null) {
                    val rawLine = extractNumber(spacing.line)
                    val lineRuleStr = spacing.lineRule?.toString()?.lowercase() ?: "auto"
                    if (rawLine != null && rawLine > 0) {
                        if (lineRuleStr == "exact" || lineRuleStr == "atleast") {
                            exactLineHeightPt = rawLine / 20f
                        } else {
                            lineHeightMultiplier = (rawLine / 240f).coerceIn(0.85f, 3.0f)
                        }
                    }
                    val rawBefore = extractNumber(spacing.before)
                    if (rawBefore != null && rawBefore > 0) {
                        spacingBeforePt = rawBefore / 20f
                    }
                    val rawAfter = extractNumber(spacing.after)
                    if (rawAfter != null && rawAfter > 0) {
                        spacingAfterPt = rawAfter / 20f
                    }
                }

                // Check w:numPr for bullet / numbering lists
                val numPr = pPr.numPr
                if (numPr != null) {
                    val numId = extractNumber(numPr.numId?.`val`)
                    if (numId != null && numId > 0) {
                        // POI numFmt check
                        val fmt = try { paragraph.numFmt } catch (_: Throwable) { null }
                        parsedBulletType = if (fmt != null && fmt.lowercase().contains("bullet")) {
                            "bullet"
                        } else if (fmt != null) {
                            "number"
                        } else {
                            "bullet"
                        }
                    }
                }

                // Check indentation from XML pPr.ind
                val ind = pPr.ind
                if (ind != null) {
                    val left = extractNumber(ind.left) ?: extractNumber(ind.start)
                    if (left != null) rawIndentLeftTwips = left
                    val firstLine = extractNumber(ind.firstLine)
                    val hanging = extractNumber(ind.hanging)
                    if (firstLine != null) {
                        rawFirstLineTwips = firstLine
                    } else if (hanging != null) {
                        rawFirstLineTwips = -hanging
                    }
                }

                val ctTabs = pPr.tabs
                if (ctTabs != null) {
                    for (tab in ctTabs.tabList) {
                        val pos = extractNumber(tab.pos) ?: continue
                        val align = when (tab.`val`?.toString()?.lowercase()) {
                            "right" -> TabStopAlignment.RIGHT
                            "center" -> TabStopAlignment.CENTER
                            "decimal" -> TabStopAlignment.DECIMAL
                            "clear" -> TabStopAlignment.CLEAR
                            else -> TabStopAlignment.LEFT
                        }
                        tabStops.add(DocxTabStop(pos, align))
                    }
                }
            }
        } catch (e: Exception) {
            // Ignore XML inspection errors
        }

        // Check high-level POI numbering if XML didn't catch it
        if (parsedBulletType == null) {
            try {
                if (paragraph.numID != null) {
                    val fmt = paragraph.numFmt
                    parsedBulletType = if (fmt != null && fmt.lowercase().contains("bullet")) "bullet" else "number"
                }
            } catch (_: Throwable) {
                // Ignore POI numbering errors
            }
        }

        // If paragraph text begins with a bullet character, mark bulletType
        val fullRunText = runs.joinToString("") { it.text }.trimStart()
        if (parsedBulletType == null) {
            if (fullRunText.startsWith("•") || fullRunText.startsWith("▪") || fullRunText.startsWith("➢") || fullRunText.startsWith("◆")) {
                parsedBulletType = "bullet"
            }
        }

        // Fallbacks from POI high-level getters if XML was absent
        if (spacingBeforePt == 0f && paragraph.spacingBefore > 0) {
            spacingBeforePt = paragraph.spacingBefore / 20f
        }
        if (spacingAfterPt == 0f && paragraph.spacingAfter > 0) {
            spacingAfterPt = paragraph.spacingAfter / 20f
        }

        if (rawIndentLeftTwips == 0L && paragraph.indentationLeft > 0) {
            rawIndentLeftTwips = paragraph.indentationLeft.toLong()
        }
        if (rawFirstLineTwips == 0L && paragraph.indentationFirstLine != 0) {
            rawFirstLineTwips = paragraph.indentationFirstLine.toLong()
        }

        val indentStartPt = (rawIndentLeftTwips / 20f).coerceAtLeast(0f)
        val firstLineIndentPt = rawFirstLineTwips / 20f

        return DocxParagraph(
            runs = runs,
            alignment = alignment,
            headingLevel = headingLevel,
            isHeading = headingLevel > 0,
            comment = comment,
            spacingAfterPt = spacingAfterPt,
            spacingBeforePt = spacingBeforePt,
            lineHeightMultiplier = lineHeightMultiplier,
            exactLineHeightPt = exactLineHeightPt,
            indentStartPt = indentStartPt,
            firstLineIndentPt = firstLineIndentPt,
            tabStops = tabStops,
            isKeepNext = isKeepNext,
            isKeepLines = isKeepLines,
            isPageBreakBefore = isPageBreakBefore,
            bulletType = parsedBulletType
        )
    }

    /**
     * Updates the text of the paragraph at index in the document stream in-memory.
     */
    fun updateParagraphText(index: Int, newText: String) {
        val current = (_loadState.value as? DocxLoadState.Success) ?: return
        val elements = current.document.elements.toMutableList()
        if (index !in elements.indices) return
        val paraElement = elements[index] as? DocxBodyElement.Para ?: return
        val oldPara = paraElement.paragraph

        val now = System.currentTimeMillis()
        if (now - lastTextEditTime > 1500L || lastEditedIndex != index) {
            pushUndoState(current.document)
        }
        lastTextEditTime = now
        lastEditedIndex = index

        val newRuns = if (oldPara.runs.isEmpty()) {
            listOf(DocxRun(text = newText, isBold = oldPara.isHeading, isItalic = false, isUnderline = false, isStrike = false))
        } else if (oldPara.runs.size == 1) {
            listOf(oldPara.runs[0].copy(text = newText))
        } else {
            val baseRun = oldPara.runs[0]
            listOf(baseRun.copy(text = newText))
        }

        val newPara = oldPara.copy(runs = newRuns)
        elements[index] = DocxBodyElement.Para(newPara)
        val newDoc = current.document.copy(elements = elements)
        _loadState.value = current.copy(document = newDoc)
    }

    /**
     * Applies typography, color, size, alignment, and bullet formatting to paragraph.
     */
    fun applyParagraphFormatting(
        index: Int,
        isBold: Boolean? = null,
        isItalic: Boolean? = null,
        isUnderline: Boolean? = null,
        isStrike: Boolean? = null,
        colorHex: String? = null,
        fontSizePt: Float? = null,
        alignment: String? = null,
        headingLevel: Int? = null,
        bulletType: String? = null
    ) {
        val current = (_loadState.value as? DocxLoadState.Success) ?: return
        val elements = current.document.elements.toMutableList()
        if (index !in elements.indices) return
        val paraElement = elements[index] as? DocxBodyElement.Para ?: return
        val oldPara = paraElement.paragraph

        pushUndoState(current.document)

        val updatedRuns = if (oldPara.runs.isEmpty()) {
            listOf(
                DocxRun(
                    text = "",
                    isBold = isBold ?: false,
                    isItalic = isItalic ?: false,
                    isUnderline = isUnderline ?: false,
                    isStrike = isStrike ?: false,
                    color = if (colorHex == "CLEAR") null else colorHex,
                    fontSizePt = fontSizePt
                )
            )
        } else {
            oldPara.runs.map { run ->
                run.copy(
                    isBold = isBold ?: run.isBold,
                    isItalic = isItalic ?: run.isItalic,
                    isUnderline = isUnderline ?: run.isUnderline,
                    isStrike = isStrike ?: run.isStrike,
                    color = if (colorHex == "CLEAR") null else (colorHex ?: run.color),
                    fontSizePt = fontSizePt ?: run.fontSizePt
                )
            }
        }

        val newHeadingLevel = headingLevel ?: oldPara.headingLevel
        val newPara = oldPara.copy(
            runs = updatedRuns,
            alignment = alignment ?: oldPara.alignment,
            headingLevel = newHeadingLevel,
            isHeading = newHeadingLevel > 0,
            bulletType = if (bulletType == "NONE") null else (bulletType ?: oldPara.bulletType)
        )

        elements[index] = DocxBodyElement.Para(newPara)
        _loadState.value = current.copy(document = current.document.copy(elements = elements))
    }

    /**
     * Inserts a new paragraph either after or before the specified index.
     * Returns the index of the newly inserted element.
     */
    fun insertParagraph(index: Int, text: String = "", after: Boolean = true, headingLevel: Int = 0): Int {
        val current = (_loadState.value as? DocxLoadState.Success) ?: return -1
        val elements = current.document.elements.toMutableList()
        pushUndoState(current.document)

        val insertIndex = if (elements.isEmpty()) {
            0
        } else if (after) {
            (index + 1).coerceIn(0, elements.size)
        } else {
            index.coerceIn(0, elements.size)
        }

        val newPara = DocxParagraph(
            runs = listOf(
                DocxRun(
                    text = text,
                    isBold = headingLevel > 0,
                    isItalic = false,
                    isUnderline = false,
                    isStrike = false
                )
            ),
            alignment = "LEFT",
            headingLevel = headingLevel,
            isHeading = headingLevel > 0
        )

        elements.add(insertIndex, DocxBodyElement.Para(newPara))
        _loadState.value = current.copy(document = current.document.copy(elements = elements))
        return insertIndex
    }

    /**
     * Deletes the paragraph at index. Returns the index that should now be active.
     */
    fun deleteParagraph(index: Int): Int {
        val current = (_loadState.value as? DocxLoadState.Success) ?: return -1
        val elements = current.document.elements.toMutableList()
        if (index !in elements.indices) return -1

        if (elements.size <= 1) {
            // Keep at least one empty paragraph
            val para = (elements[0] as? DocxBodyElement.Para)?.paragraph
            if (para != null) {
                elements[0] = DocxBodyElement.Para(
                    para.copy(runs = listOf(DocxRun(text = "", isBold = false, isItalic = false, isUnderline = false, isStrike = false)))
                )
                _loadState.value = current.copy(document = current.document.copy(elements = elements))
            }
            return 0
        }

        pushUndoState(current.document)
        elements.removeAt(index)
        _loadState.value = current.copy(document = current.document.copy(elements = elements))
        return (index - 1).coerceAtLeast(0)
    }

    /**
     * Inserts an image into the document flow.
     */
    fun insertImage(index: Int, imagePath: String) {
        val current = (_loadState.value as? DocxLoadState.Success) ?: return
        val elements = current.document.elements.toMutableList()
        pushUndoState(current.document)

        val imgRun = DocxRun(
            text = "",
            isBold = false,
            isItalic = false,
            isUnderline = false,
            isStrike = false,
            imageUrl = imagePath,
            widthEmu = 2743200L,
            heightEmu = 1828800L
        )

        val newPara = DocxParagraph(
            runs = listOf(imgRun),
            alignment = "CENTER",
            headingLevel = 0,
            isHeading = false
        )

        val insertIndex = if (index in elements.indices) index + 1 else elements.size
        elements.add(insertIndex, DocxBodyElement.Para(newPara))
        _loadState.value = current.copy(document = current.document.copy(elements = elements))
    }

    /**
     * Inserts a table with given rows and columns.
     */
    fun insertTable(index: Int, rows: Int = 2, cols: Int = 2) {
        val current = (_loadState.value as? DocxLoadState.Success) ?: return
        val elements = current.document.elements.toMutableList()
        pushUndoState(current.document)

        val tableRows = (0 until rows.coerceAtLeast(1)).map {
            val cells = (0 until cols.coerceAtLeast(1)).map {
                DocxTableCell(
                    paragraphs = listOf(
                        DocxParagraph(
                            runs = listOf(DocxRun(text = "", isBold = false, isItalic = false, isUnderline = false, isStrike = false)),
                            alignment = "LEFT",
                            headingLevel = 0,
                            isHeading = false
                        )
                    )
                )
            }
            DocxTableRow(cells)
        }

        val insertIndex = if (index in elements.indices) index + 1 else elements.size
        elements.add(insertIndex, DocxBodyElement.Table(tableRows))
        _loadState.value = current.copy(document = current.document.copy(elements = elements))
    }

    /**
     * Inserts a hyperlink into the document flow.
     */
    fun insertHyperlink(index: Int, text: String, url: String) {
        val current = (_loadState.value as? DocxLoadState.Success) ?: return
        val elements = current.document.elements.toMutableList()
        pushUndoState(current.document)

        val displayText = if (text.isNotBlank()) text else url
        val linkRun = DocxRun(
            text = displayText,
            isBold = false,
            isItalic = false,
            isUnderline = true,
            isStrike = false,
            color = "#2563EB",
            hyperlinkUrl = url
        )

        val newPara = DocxParagraph(
            runs = listOf(linkRun),
            alignment = "LEFT",
            headingLevel = 0,
            isHeading = false
        )

        val insertIndex = if (index in elements.indices) index + 1 else elements.size
        elements.add(insertIndex, DocxBodyElement.Para(newPara))
        _loadState.value = current.copy(document = current.document.copy(elements = elements))
    }

    /**
     * Inserts a page break indicator into the document flow.
     */
    fun insertPageBreak(index: Int) {
        val current = (_loadState.value as? DocxLoadState.Success) ?: return
        val elements = current.document.elements.toMutableList()
        pushUndoState(current.document)

        val breakRun = DocxRun(
            text = "--- Page Break ---",
            isBold = false,
            isItalic = true,
            isUnderline = false,
            isStrike = false,
            color = "#9CA3AF"
        )

        val newPara = DocxParagraph(
            runs = listOf(breakRun),
            alignment = "CENTER",
            headingLevel = 0,
            isHeading = false
        )

        val insertIndex = if (index in elements.indices) index + 1 else elements.size
        elements.add(insertIndex, DocxBodyElement.Para(newPara))
        _loadState.value = current.copy(document = current.document.copy(elements = elements))
    }

    /**
     * Updates text of a specific cell in a table.
     */
    fun updateTableCellText(tableIndex: Int, rowIndex: Int, colIndex: Int, text: String) {
        val current = (_loadState.value as? DocxLoadState.Success) ?: return
        val elements = current.document.elements.toMutableList()
        val tableElement = elements.getOrNull(tableIndex) as? DocxBodyElement.Table ?: return
        val rows = tableElement.rows.toMutableList()
        val row = rows.getOrNull(rowIndex) ?: return
        val cells = row.cells.toMutableList()
        val cell = cells.getOrNull(colIndex) ?: return

        val now = System.currentTimeMillis()
        val cellKey = "$tableIndex-$rowIndex-$colIndex"
        if (now - lastTableCellEditTime > 1500L || lastEditedTableCell != cellKey) {
            pushUndoState(current.document)
        }
        lastTableCellEditTime = now
        lastEditedTableCell = cellKey

        val newPara = DocxParagraph(
            runs = listOf(DocxRun(text = text, isBold = false, isItalic = false, isUnderline = false, isStrike = false)),
            alignment = "LEFT",
            headingLevel = 0,
            isHeading = false
        )
        cells[colIndex] = cell.copy(paragraphs = listOf(newPara))
        rows[rowIndex] = row.copy(cells = cells)
        elements[tableIndex] = DocxBodyElement.Table(rows, tableElement.elementId)
        _loadState.value = current.copy(document = current.document.copy(elements = elements))
    }

    /**
     * Adds a row to a table.
     */
    fun insertTableRow(tableIndex: Int, atRowIndex: Int) {
        val current = (_loadState.value as? DocxLoadState.Success) ?: return
        val elements = current.document.elements.toMutableList()
        val tableElement = elements.getOrNull(tableIndex) as? DocxBodyElement.Table ?: return
        val rows = tableElement.rows.toMutableList()
        val colCount = rows.firstOrNull()?.cells?.size ?: 2

        pushUndoState(current.document)
        val newCells = (0 until colCount).map {
            DocxTableCell(
                paragraphs = listOf(
                    DocxParagraph(
                        runs = listOf(DocxRun(text = "", isBold = false, isItalic = false, isUnderline = false, isStrike = false)),
                        alignment = "LEFT",
                        headingLevel = 0,
                        isHeading = false
                    )
                )
            )
        }
        val insertPos = (atRowIndex + 1).coerceIn(0, rows.size)
        rows.add(insertPos, DocxTableRow(newCells))
        elements[tableIndex] = DocxBodyElement.Table(rows, tableElement.elementId)
        _loadState.value = current.copy(document = current.document.copy(elements = elements))
    }

    /**
     * Deletes a row from a table, or deletes the whole table if only 1 row remains.
     */
    fun deleteTableRow(tableIndex: Int, atRowIndex: Int) {
        val current = (_loadState.value as? DocxLoadState.Success) ?: return
        val elements = current.document.elements.toMutableList()
        val tableElement = elements.getOrNull(tableIndex) as? DocxBodyElement.Table ?: return
        val rows = tableElement.rows.toMutableList()
        if (rows.size <= 1) {
            pushUndoState(current.document)
            elements.removeAt(tableIndex)
            _loadState.value = current.copy(document = current.document.copy(elements = elements))
            return
        }
        pushUndoState(current.document)
        rows.removeAt(atRowIndex.coerceIn(0, rows.size - 1))
        elements[tableIndex] = DocxBodyElement.Table(rows, tableElement.elementId)
        _loadState.value = current.copy(document = current.document.copy(elements = elements))
    }

    /**
     * Deletes any body element at index.
     */
    fun deleteBodyElement(index: Int): Int {
        return deleteParagraph(index)
    }

    /**
     * Backward-compatible updateParagraph.
     */
    fun updateParagraph(
        index: Int,
        newText: String,
        isBold: Boolean = false,
        isItalic: Boolean = false,
        isUnderline: Boolean = false,
        colorHex: String? = null,
        comment: String? = null
    ) {
        updateParagraphText(index, newText)
        applyParagraphFormatting(
            index = index,
            isBold = isBold,
            isItalic = isItalic,
            isUnderline = isUnderline,
            colorHex = colorHex
        )
    }

    fun insertImageIntoParagraph(index: Int, imagePath: String) {
        insertImage(index, imagePath)
    }

    /**
     * Appends a new paragraph to the document.
     */
    fun appendParagraph(text: String) {
        val current = (_loadState.value as? DocxLoadState.Success) ?: return
        insertParagraph(index = current.document.elements.size - 1, text = text, after = true)
    }

    /**
     * Synchronizes the in-memory DocxDocument back into an Apache POI XWPFDocument.
     */
    private fun syncDocumentToPoi(docxDoc: DocxDocument, poiDoc: XWPFDocument) {
        // Clear existing body elements safely
        while (poiDoc.bodyElements.isNotEmpty()) {
            try {
                poiDoc.removeBodyElement(0)
            } catch (_: Exception) {
                break
            }
        }

        for (element in docxDoc.elements) {
            when (element) {
                is DocxBodyElement.Para -> {
                    val p = poiDoc.createParagraph()
                    p.alignment = when (element.paragraph.alignment) {
                        "CENTER" -> org.apache.poi.xwpf.usermodel.ParagraphAlignment.CENTER
                        "RIGHT" -> org.apache.poi.xwpf.usermodel.ParagraphAlignment.RIGHT
                        "JUSTIFY" -> org.apache.poi.xwpf.usermodel.ParagraphAlignment.BOTH
                        else -> org.apache.poi.xwpf.usermodel.ParagraphAlignment.LEFT
                    }
                    if (element.paragraph.headingLevel in 1..6) {
                        p.style = "Heading${element.paragraph.headingLevel}"
                    }
                    if (element.paragraph.spacingBeforePt > 0f) {
                        p.spacingBefore = (element.paragraph.spacingBeforePt * 20).toInt()
                    }
                    if (element.paragraph.spacingAfterPt > 0f) {
                        p.spacingAfter = (element.paragraph.spacingAfterPt * 20).toInt()
                    }

                    val runs = element.paragraph.runs
                    if (runs.isEmpty()) {
                        p.createRun().setText("")
                    } else {
                        for (run in runs) {
                            val r = p.createRun()
                            if (run.text.isNotEmpty()) {
                                r.setText(run.text)
                            }
                            r.isBold = run.isBold
                            r.isItalic = run.isItalic
                            r.underline = if (run.isUnderline) {
                                org.apache.poi.xwpf.usermodel.UnderlinePatterns.SINGLE
                            } else {
                                org.apache.poi.xwpf.usermodel.UnderlinePatterns.NONE
                            }
                            r.isStrikeThrough = run.isStrike
                            if (!run.color.isNullOrBlank() && run.color != "auto") {
                                r.setColor(run.color.replace("#", ""))
                            }
                            if (run.fontSizePt != null && run.fontSizePt > 0) {
                                r.fontSize = run.fontSizePt.toInt()
                            }
                            if (!run.fontFamily.isNullOrBlank()) {
                                r.fontFamily = run.fontFamily
                            }
                            if (run.imageUrl != null) {
                                val imgFile = File(run.imageUrl)
                                if (imgFile.exists() && imgFile.isFile) {
                                    try {
                                        val fis = FileInputStream(imgFile)
                                        val picType = if (imgFile.extension.equals("png", ignoreCase = true)) {
                                            org.apache.poi.xwpf.usermodel.Document.PICTURE_TYPE_PNG
                                        } else {
                                            org.apache.poi.xwpf.usermodel.Document.PICTURE_TYPE_JPEG
                                        }
                                        val w = (run.widthEmu ?: org.apache.poi.util.Units.toEMU(300.0)).toInt()
                                        val h = (run.heightEmu ?: org.apache.poi.util.Units.toEMU(200.0)).toInt()
                                        r.addPicture(fis, picType, imgFile.name, w, h)
                                        fis.close()
                                    } catch (e: Exception) {
                                        e.printStackTrace()
                                    }
                                }
                            }
                        }
                    }
                }
                is DocxBodyElement.Table -> {
                    val numRows = element.rows.size.coerceAtLeast(1)
                    val numCols = (element.rows.firstOrNull()?.cells?.size ?: 1).coerceAtLeast(1)
                    val table = poiDoc.createTable(numRows, numCols)
                    element.rows.forEachIndexed { rIdx, row ->
                        val poiRow = if (rIdx < table.rows.size) table.getRow(rIdx) else table.createRow()
                        row.cells.forEachIndexed { cIdx, cell ->
                            val poiCell = if (cIdx < poiRow.tableCells.size) poiRow.getCell(cIdx) else poiRow.createCell()
                            val text = cell.paragraphs.joinToString("\n") { it.runs.joinToString("") { r -> r.text } }
                            poiCell.setText(text)
                        }
                    }
                }
            }
        }
    }

    /**
     * Commits all in-memory changes back to the offline storage path and refreshes docxBase64 for View Mode.
     */
    fun commitChanges(onSuccess: (() -> Unit)? = null) {
        viewModelScope.launch {
            if (activeLegacyDocument != null) {
                _saveStatus.emit("Editing is not supported for legacy Word (.doc) documents. Please save as .docx format to edit.")
                return@launch
            }
            val currentSuccess = _loadState.value as? DocxLoadState.Success ?: run {
                _saveStatus.emit("No active document loaded.")
                return@launch
            }
            val filePath = activeFilePath ?: run {
                _saveStatus.emit("No active document file path.")
                return@launch
            }

            _isSaving.value = true
            var savedSuccessfully = false
            withContext(Dispatchers.IO) {
                var fileOutputStream: java.io.FileOutputStream? = null
                try {
                    val doc = activeDocument ?: XWPFDocument()
                    syncDocumentToPoi(currentSuccess.document, doc)
                    activeDocument = doc

                    val f = File(filePath)
                    // Atomic save: write tmp first so a crash can't zero the original.
                    val tmp = File("${f.absolutePath}.tmp")
                    fileOutputStream = java.io.FileOutputStream(tmp)
                    doc.write(fileOutputStream)
                    fileOutputStream.flush()
                    fileOutputStream.close()
                    fileOutputStream = null
                    if (!tmp.renameTo(f)) {
                        f.delete()
                        if (!tmp.renameTo(f)) throw java.io.IOException("Atomic save rename failed")
                    }

                    recentFileRepository.insertRecentFile(
                        RecentFile(
                            fileUri = Uri.fromFile(f).toString(),
                            fileName = f.name,
                            mimeType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                            fileSize = f.length(),
                            lastOpened = System.currentTimeMillis(),
                            isOperation = true
                        )
                    )

                    // Re-encode Base64 so WebView instantly reflects edits when switching to View Mode.
                    // MUST use the same ceiling as the initial load: anything above it is
                    // refused by the WebView renderer, which previously produced a
                    // permanently blank viewer for edited 6-15 MB documents.
                    val newBase64 = if (f.length() <= DocxWebViewLimits.MAX_WEBVIEW_BASE64_BYTES) {
                        Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
                    } else null
                    withContext(Dispatchers.Main) {
                        val saved = currentSuccess.copy(document = currentSuccess.document, docxBase64 = newBase64)
                        _loadState.value = saved
                        editSnapshot = saved
                    }

                    _saveStatus.emit("Word document changes committed successfully!")
                    savedSuccessfully = true
                } catch (e: Exception) {
                    e.printStackTrace()
                    _saveStatus.emit("Failed to save changes: ${e.localizedMessage}")
                } finally {
                    try {
                        fileOutputStream?.close()
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
            }
            _isSaving.value = false
            if (savedSuccessfully) {
                onSuccess?.invoke()
            }
        }
    }

    /**
     * Converts the current active Word document directly to PDF and writes it to a SAF URI.
     */
    fun exportToPdf(
        outputUri: Uri,
        onSuccess: (fileSize: Long, fileName: String) -> Unit,
        onFailure: (String) -> Unit
    ) {
        viewModelScope.launch {
            if (activeLegacyDocument != null) {
                onFailure("Exporting to PDF is not supported for legacy Word (.doc) documents. Please save as .docx to export.")
                return@launch
            }
            val docxPath = activeFilePath
            if (docxPath == null) {
                onFailure("No active document loaded.")
                return@launch
            }
            val docxFile = File(docxPath)
            val tempPdfFile = File(context.cacheDir, "temp_export_${System.currentTimeMillis()}.pdf")
            try {
                withContext(Dispatchers.IO) {
                    officeConverter.convertDocxToPdf(docxFile, tempPdfFile)
                }

                val fileSize = tempPdfFile.length()
                withContext(Dispatchers.IO) {
                    val out = context.contentResolver.openOutputStream(outputUri)
                        ?: throw java.io.IOException("Could not open destination for export")
                    out.use { outputStream ->
                        tempPdfFile.inputStream().use { inputStream ->
                            inputStream.copyTo(outputStream)
                            outputStream.flush()
                        }
                    }
                }

                val outName = getFileName(outputUri) ?: (docxFile.nameWithoutExtension + ".pdf")
                recentFileRepository.insertRecentFile(
                    RecentFile(
                        fileUri = outputUri.toString(),
                        fileName = outName,
                        mimeType = "application/pdf",
                        fileSize = fileSize,
                        lastOpened = System.currentTimeMillis(),
                        isOperation = true
                    )
                )

                withContext(Dispatchers.Main) {
                    onSuccess(fileSize, outName)
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    onFailure(e.localizedMessage ?: "Conversion failed")
                }
            } finally {
                if (tempPdfFile.exists()) {
                    tempPdfFile.delete()
                }
            }
        }
    }

    fun getFileName(uri: Uri): String? {
        if (uri.scheme == "content") {
            try {
                context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        if (idx != -1) return cursor.getString(idx)
                    }
                }
            } catch (_: Exception) {}
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    fun registerExportedPdf(outputUri: Uri, fileName: String, fileSize: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            recentFileRepository.insertRecentFile(
                RecentFile(
                    fileUri = outputUri.toString(),
                    fileName = fileName,
                    mimeType = "application/pdf",
                    fileSize = fileSize,
                    lastOpened = System.currentTimeMillis(),
                    isOperation = true
                )
            )
        }
    }

    /**
     * Searches the in-memory parsed model (body elements incl. table cells).
     * Previously this re-opened and re-parsed the file on disk per keystroke,
     * with no debounce/cancellation, and only counted top-level paragraphs —
     * so the Kotlin counter disagreed with the WebView/JS highlight count and
     * `pageIndex` (paragraph index) pointed at the wrong LazyColumn item
     * whenever a table preceded the match.
     * Result.pageIndex is now the body-element index; extraData is
     * "elementIndex:charStart:charEnd" (paragraph-local) for native highlight.
     */
    fun setSearchQuery(query: String) {
        _searchQuery.value = query
        searchJob?.cancel()
        if (query.isBlank()) {
            _searchResults.value = emptyList()
            _currentMatchIndex.value = -1
            return
        }
        searchJob = viewModelScope.launch {
            delay(250)
            val document = (_loadState.value as? DocxLoadState.Success)?.document ?: return@launch
            val results = withContext(Dispatchers.Default) {
                searchInModel(document, query)
            }
            if (_searchQuery.value != query) return@launch
            _searchResults.value = results
            _currentMatchIndex.value = if (results.isNotEmpty()) 0 else -1
        }
    }

    fun refreshSearch() {
        val q = _searchQuery.value
        if (q.isNotBlank()) setSearchQuery(q)
    }

    private fun searchInModel(document: DocxDocument, query: String): List<SearchResult> {
        val results = mutableListOf<SearchResult>()
        document.elements.forEachIndexed { elementIndex, element ->
            fun scanParagraph(paragraph: DocxParagraph) {
                val text = paragraph.fullText()
                if (text.isEmpty()) return
                for (pos in com.karnadigital.omnisuite.core.util.TextSearchUtils.findAllMatchIndices(text, query)) {
                    val start = maxOf(0, pos - 25)
                    val end = minOf(text.length, pos + query.length + 25)
                    val snippet = (if (start > 0) "..." else "") +
                        text.substring(start, end).replace('\n', ' ').trim() +
                        (if (end < text.length) "..." else "")
                    results.add(
                        SearchResult(
                            pageIndex = elementIndex,
                            textSnippet = snippet,
                            extraData = "$elementIndex:$pos:${pos + query.length}"
                        )
                    )
                }
            }
            when (element) {
                is DocxBodyElement.Para -> scanParagraph(element.paragraph)
                is DocxBodyElement.Table -> element.rows.forEach { row ->
                    row.cells.forEach { cell -> cell.paragraphs.forEach { scanParagraph(it) } }
                }
            }
        }
        return results
    }

    fun nextMatch() {
        val results = _searchResults.value
        if (results.isEmpty()) return
        val nextIndex = (_currentMatchIndex.value + 1) % results.size
        _currentMatchIndex.value = nextIndex
    }

    fun prevMatch() {
        val results = _searchResults.value
        if (results.isEmpty()) return
        val prevIndex = (_currentMatchIndex.value - 1 + results.size) % results.size
        _currentMatchIndex.value = prevIndex
    }

    override fun onCleared() {
        super.onCleared()
        try {
            activeDocument?.close()
        } catch (e: Exception) {
            e.printStackTrace()
        }
        try {
            activeLegacyDocument?.close()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
