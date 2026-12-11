package com.karnadigital.omnisuite.feature.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.karnadigital.omnisuite.core.engine.DocumentSearchEngine
import com.karnadigital.omnisuite.core.engine.SearchResult
import com.karnadigital.omnisuite.core.model.RecentFile
import com.karnadigital.omnisuite.core.repository.RecentFileRepository
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationText
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDColor
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceRGB
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import javax.inject.Inject

sealed class PdfLoadState {
    object Loading : PdfLoadState()
    data class Success(val pageCount: Int, val fileName: String) : PdfLoadState()
    data class PasswordRequired(
        val fileName: String,
        val incorrectAttempt: Boolean = false
    ) : PdfLoadState()
    data class Error(val message: String, val fileName: String = "") : PdfLoadState()
}

data class PageTextData(val text: String, val positions: List<TextPosition>)

data class SearchMatchRect(val pageIndex: Int, val rects: List<RectF>)

data class SearchHighlightState(
    val query: String = "",
    val matches: List<SearchMatchRect> = emptyList(),
    val currentMatchIndex: Int = 0,
    val isLoading: Boolean = false
) {
    val totalMatches: Int
        get() = matches.size
}

@HiltViewModel
class PdfViewerViewModel @Inject constructor(
    private val recentFileRepository: RecentFileRepository,
    @ApplicationContext private val context: Context
) : ViewModel() {

    private val _loadState = MutableStateFlow<PdfLoadState>(PdfLoadState.Loading)
    val loadState: StateFlow<PdfLoadState> = _loadState.asStateFlow()

    private val _loadedAnnotations = MutableStateFlow<Map<Int, List<TextNoteData>>>(emptyMap())
    val loadedAnnotations: StateFlow<Map<Int, List<TextNoteData>>> = _loadedAnnotations.asStateFlow()

    private var parcelFileDescriptor: ParcelFileDescriptor? = null
    private var pdfRenderer: PdfRenderer? = null
    private var loadJob: Job? = null

    // Snapshot state: plain mutableMap read during composition never triggered
    // recomposition when background exact ratios arrived, leaving every page
    // letterboxed with page-0's (or A4-guess) aspect on a white card.
    private val _pageRatios = MutableStateFlow<Map<Int, Float>>(emptyMap())
    val pageRatios: StateFlow<Map<Int, Float>> = _pageRatios.asStateFlow()

    private fun setPageRatio(pageIndex: Int, ratio: Float) {
        _pageRatios.value = _pageRatios.value + (pageIndex to ratio)
    }

    private var sourceFilePath: String? = null
    private var activeFilePath: String? = null
    private var decryptedRenderFile: File? = null

    init {
        PDFBoxResourceLoader.init(context)
    }

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _searchResults = MutableStateFlow<List<SearchResult>>(emptyList())
    val searchResults: StateFlow<List<SearchResult>> = _searchResults.asStateFlow()

    private val _currentMatchIndex = MutableStateFlow(-1)
    val currentMatchIndex: StateFlow<Int> = _currentMatchIndex.asStateFlow()

    // Search highlight state (with text position data for highlighting)
    private val _searchHighlightState = MutableStateFlow(SearchHighlightState())
    val searchHighlightState: StateFlow<SearchHighlightState> = _searchHighlightState.asStateFlow()

    // Text extraction cache for text selection
    private val extractedTextCache = object : LinkedHashMap<Int, PageTextData>(20, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Int, PageTextData>) = size > 20
    }

    // Search Job Control
    private var searchJob: Job? = null

    // Bitmap cache bounded by BYTES rather than entry count.
    // Deliberately never calls Bitmap.recycle() on eviction: rendered pages are handed to
    // Compose, which may still be drawing that exact instance on the next frame. Recycling
    // here caused "RuntimeException: Canvas: trying to use a recycled bitmap", both on LRU
    // eviction during a fling and on evictAll() from the OutOfMemoryError path, which
    // recycled every currently visible page at once. Dropping the reference is enough:
    // the pixels live in native memory and are reclaimed by the GC.
    private val bitmapCache = object : android.util.LruCache<Int, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 8L).coerceAtMost(64L * 1024L * 1024L).toInt()
    ) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount
    }

    init {
        // Best-effort sweep of stale decrypted copies leaked by a prior crash/kill.
        try {
            context.cacheDir.listFiles { f -> f.name.startsWith("unlocked_") }?.forEach {
                try { it.delete() } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    /**
     * Safely opens the local cached PDF file and reads structural metadata.
     */
    fun loadPdf(filePath: String, password: String? = null) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _loadState.value = PdfLoadState.Loading
            _searchHighlightState.value = SearchHighlightState()
            _searchResults.value = emptyList()
            _currentMatchIndex.value = -1
            _searchQuery.value = ""
            _loadedAnnotations.value = emptyMap()
            withContext(Dispatchers.IO) {
                try {
                    closeRenderer(preservePath = filePath)
                    _pageRatios.value = emptyMap()

                    val file = File(filePath)
                    if (!file.exists() || !file.isFile) {
                        _loadState.value = PdfLoadState.Error("Cached file not found or is invalid.", file.name)
                        return@withContext
                    }

                    sourceFilePath = filePath

                    // Renderer-first: PdfRenderer opens most PDFs (incl. empty-user-password
                    // ones PDFBox flags as encrypted). Only fall back to the PDFBox gate
                    // (password prompt / unlocked copy) when the native renderer refuses.
                    // Previously PDFBox ran first and could veto the whole document.
                    var pfd: ParcelFileDescriptor? = null
                    var renderer: PdfRenderer? = null
                    var renderFile: File? = null
                    if (password == null) {
                        try {
                            pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                            renderer = PdfRenderer(pfd)
                            renderFile = file
                        } catch (e: Exception) {
                            try { renderer?.close() } catch (_: Throwable) {}
                            try { pfd?.close() } catch (_: Throwable) {}
                            renderer = null
                            pfd = null
                        }
                    }
                    if (renderer == null) {
                        renderFile = prepareRenderablePdf(file, password)
                            ?: return@withContext
                        pfd = ParcelFileDescriptor.open(renderFile, ParcelFileDescriptor.MODE_READ_ONLY)
                        renderer = PdfRenderer(pfd)
                    }

                    parcelFileDescriptor = pfd
                    pdfRenderer = renderer
                    activeFilePath = renderFile!!.absolutePath

                    val pageCount = renderer.pageCount
                    if (pageCount == 0) {
                        closeRenderer()
                        _loadState.value = PdfLoadState.Error("This PDF document contains no pages.", file.name)
                        return@withContext
                    }

                    // Graceful progressive loading: inspect page 0 immediately so page 1 displays instantly
                    val firstPageRatio = try {
                        synchronized(renderer) {
                            val page0 = renderer.openPage(0)
                            val ratio = page0.width.toFloat() / page0.height.toFloat()
                            page0.close()
                            ratio
                        }
                    } catch (e: Exception) {
                        0.707f // A4 standard ratio
                    }
                    _pageRatios.value = (0 until pageCount).associateWith { firstPageRatio }

                    // Emit Success immediately so viewer appears without blocking
                    _loadState.value = PdfLoadState.Success(
                        pageCount = pageCount,
                        fileName = file.name
                    )

                    // Progressively read exact subsequent page ratios and annotations in background via PDFBox without touching renderer
                    val thisRenderer = renderer
                    viewModelScope.launch(Dispatchers.IO) {
                        try {
                            PDDocument.load(renderFile).use { doc ->
                                val computed = mutableMapOf<Int, Float>()
                                for (i in 0 until doc.numberOfPages) {
                                    val pg = doc.getPage(i)
                                    val pageWidth = pg.mediaBox.width
                                    val pageHeight = pg.mediaBox.height
                                    val rotated = pg.rotation % 180 != 0
                                    val w = if (rotated) pageHeight else pageWidth
                                    val h = if (rotated) pageWidth else pageHeight
                                    if (h > 0f) {
                                        computed[i] = w / h
                                    }
                                }
                                if (pdfRenderer === thisRenderer) {
                                    _pageRatios.value = _pageRatios.value + computed
                                }

                                val annotationsMap = mutableMapOf<Int, List<TextNoteData>>()
                                for (i in 0 until doc.numberOfPages) {
                                    val pg = doc.getPage(i)
                                    val pageWidth = pg.mediaBox.width
                                    val pageHeight = pg.mediaBox.height
                                    val noteList = pg.annotations
                                        ?.filterIsInstance<PDAnnotationText>()
                                        ?.map { ann ->
                                            val rect = ann.rectangle
                                            val normX = rect.lowerLeftX / pageWidth
                                            val normY = 1f - (rect.upperRightY / pageHeight)
                                            TextNoteData(
                                                text = ann.contents ?: "",
                                                x = normX,
                                                y = normY
                                            )
                                        } ?: emptyList()
                                    if (noteList.isNotEmpty()) {
                                        annotationsMap[i] = noteList
                                    }
                                }
                                if (pdfRenderer === thisRenderer) {
                                    _loadedAnnotations.value = annotationsMap
                                }
                            }
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                    }

                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.printStackTrace()
                    closeRenderer()
                    _loadState.value = PdfLoadState.Error(
                        "Failed to open PDF: ${e.localizedMessage}", File(filePath).name
                    )
                }
            }
        }
    }

    fun submitPassword(password: String) {
        val path = sourceFilePath ?: return
        loadPdf(path, password)
    }

    private fun prepareRenderablePdf(file: File, password: String?): File? {
        if (password == null) {
            return try {
                PDDocument.load(file).use { document ->
                    if (document.isEncrypted) {
                        _loadState.value = PdfLoadState.PasswordRequired(file.name)
                        null
                    } else {
                        file
                    }
                }
            } catch (e: InvalidPasswordException) {
                _loadState.value = PdfLoadState.PasswordRequired(file.name)
                null
            } catch (e: Exception) {
                if (e.message?.contains("encrypted", ignoreCase = true) == true ||
                    e.message?.contains("password", ignoreCase = true) == true ||
                    e.message?.contains("decrypt", ignoreCase = true) == true) {
                    _loadState.value = PdfLoadState.PasswordRequired(file.name)
                } else {
                    _loadState.value = PdfLoadState.Error("Failed to open PDF: ${e.localizedMessage}", file.name)
                }
                null
            }
        }

        return try {
            PDDocument.load(file, password).use { document ->
                if (document.isEncrypted) {
                    createUnlockedCopy(file, document)
                } else {
                    file
                }
            }
        } catch (e: InvalidPasswordException) {
            _loadState.value = PdfLoadState.PasswordRequired(file.name, incorrectAttempt = true)
            null
        } catch (e: Exception) {
            // Don't mask corrupt-file failures as a wrong password.
            _loadState.value = PdfLoadState.Error(
                "Could not unlock PDF: ${e.localizedMessage}", file.name
            )
            null
        }
    }

    private fun createUnlockedCopy(source: File, document: PDDocument): File {
        decryptedRenderFile?.let { if (it.exists()) try { it.delete() } catch (_: Throwable) {} }
        val safeName = source.name.replace(Regex("[^a-zA-Z0-9._-]"), "_").takeLast(40)
        val output = File(context.cacheDir, "unlocked_${System.currentTimeMillis()}_$safeName")
        if (document.isEncrypted) {
            document.isAllSecurityToBeRemoved = true
        }
        document.save(output)
        decryptedRenderFile = output
        return output
    }

    /**
     * Pre-calculated aspect ratio of a given page index to allow Compose list sizing before rendering completes.
     */
    fun getPageAspectRatio(pageIndex: Int): Float {
        return _pageRatios.value[pageIndex] ?: 0.707f
    }

    /**
     * Asynchronously renders a PDF page to a Bitmap at 1.5x resolution scale on Dispatchers.IO.
     * Caches the output in a 5-item LRU memory cache.
     */
    suspend fun renderPage(pageIndex: Int): Bitmap? = withContext(Dispatchers.IO) {
        val renderer = pdfRenderer ?: return@withContext null

        // Check LRU cache first
        val cached = bitmapCache.get(pageIndex)
        if (cached != null) {
            return@withContext cached
        }

        try {
            // PDFRenderer requires thread synchronization since only one page can be open at a time
            synchronized(renderer) {
                if (pageIndex < 0 || pageIndex >= renderer.pageCount) return@withContext null
                val page = renderer.openPage(pageIndex)
                if (page.height > 0) {
                    setPageRatio(pageIndex, page.width.toFloat() / page.height.toFloat())
                }
                try {
                    // Render at 1.5x scale, capped so A0/300dpi pages can't OOM.
                    var width = (page.width * 1.5f).toInt().coerceAtLeast(1)
                    var height = (page.height * 1.5f).toInt().coerceAtLeast(1)
                    val maxDim = 2048
                    if (width > maxDim || height > maxDim) {
                        val scale = maxDim.toFloat() / maxOf(width, height).toFloat()
                        width = (width * scale).toInt().coerceAtLeast(1)
                        height = (height * scale).toInt().coerceAtLeast(1)
                    }

                    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(android.graphics.Color.WHITE) // Fill background

                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

                    bitmapCache.put(pageIndex, bitmap)
                    bitmap
                } finally {
                    try { page.close() } catch (_: Throwable) {}
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            try { bitmapCache.evictAll() } catch (_: Throwable) {}
            e.printStackTrace()
            null
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
        if (query.isBlank()) {
            _searchResults.value = emptyList()
            _currentMatchIndex.value = -1
            return
        }
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val path = activeFilePath ?: return@withContext
                val results = DocumentSearchEngine.searchPdf(path, query)
                _searchResults.value = results
                if (results.isNotEmpty()) {
                    _currentMatchIndex.value = 0
                } else {
                    _currentMatchIndex.value = -1
                }
            }
        }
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

    /**
     * Saves drawing strokes, highlights, and text notes overlay directly into the PDF document streams using Apache PDFBox.
     */
    /**
     * Saves all drawing strokes, highlights, and text notes across multiple pages in a single atomic pass
     * without causing renderer descriptor collisions or app crashes.
     */
    fun saveAllPdfAnnotations(
        pagePaths: Map<Int, List<DrawingPathData>>,
        pageNotes: Map<Int, List<TextNoteData>>,
        onComplete: (Boolean) -> Unit = {}
    ) {
        val path = activeFilePath ?: run {
            onComplete(false)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            var doc: com.tom_roush.pdfbox.pdmodel.PDDocument? = null
            val file = java.io.File(path)
            // Stage in cacheDir, never in the user's own directory. cacheUriToFile can hand
            // back the real file, so writing "annot_<ts>.pdf" next to it littered the user's
            // Downloads folder and left the file behind if the save threw.
            val tempFile = java.io.File(context.cacheDir, "annot_${System.currentTimeMillis()}.pdf")
            var isSuccess = false
            try {
                doc = com.tom_roush.pdfbox.pdmodel.PDDocument.load(file)
                val allPageIndices = (pagePaths.keys + pageNotes.keys).distinct()

                for (pageIndex in allPageIndices) {
                    if (pageIndex < 0 || pageIndex >= doc.numberOfPages) continue
                    val page = doc.getPage(pageIndex)
                    val pageWidth = page.mediaBox.width
                    val pageHeight = page.mediaBox.height
                    val paths = pagePaths[pageIndex] ?: emptyList()
                    val notes = pageNotes[pageIndex] ?: emptyList()

                    // 1. Draw Paths / Highlights
                    if (paths.isNotEmpty()) {
                        val contentStream = com.tom_roush.pdfbox.pdmodel.PDPageContentStream(
                            doc,
                            page,
                            com.tom_roush.pdfbox.pdmodel.PDPageContentStream.AppendMode.APPEND,
                            true,
                            true
                        )

                        paths.forEach { drawPath ->
                            if (drawPath.points.size >= 2) {
                                val color = try { android.graphics.Color.parseColor(drawPath.colorHex) } catch (e: Exception) { android.graphics.Color.BLACK }
                                val r = android.graphics.Color.red(color)
                                val g = android.graphics.Color.green(color)
                                val b = android.graphics.Color.blue(color)

                                if (drawPath.isHighlight) {
                                    contentStream.setStrokingColor(255, 255, 0)
                                    contentStream.setLineWidth(drawPath.strokeWidth)
                                } else {
                                    contentStream.setStrokingColor(r, g, b)
                                    contentStream.setLineWidth(drawPath.strokeWidth)
                                }

                                val firstPoint = drawPath.points.first()
                                val prevPdfX = firstPoint.x * pageWidth
                                val prevPdfY = (1f - firstPoint.y) * pageHeight

                                contentStream.moveTo(prevPdfX, prevPdfY)

                                for (i in 1 until drawPath.points.size) {
                                    val pt = drawPath.points[i]
                                    val pdfX = pt.x * pageWidth
                                    val pdfY = (1f - pt.y) * pageHeight
                                    contentStream.lineTo(pdfX, pdfY)
                                }
                                contentStream.stroke()
                            }
                        }
                        contentStream.close()
                    }

                    // 2. Save Text Notes
                    if (notes.isNotEmpty()) {
                        val existingAnnots = page.annotations ?: mutableListOf()
                        val toKeep = existingAnnots.filter { it !is PDAnnotationText }
                        val newAnnots = mutableListOf<PDAnnotation>()
                        newAnnots.addAll(toKeep)

                        notes.forEach { note ->
                            if (note.text.isNotBlank()) {
                                val textAnnotation = PDAnnotationText()
                                textAnnotation.contents = note.text
                                textAnnotation.setName(PDAnnotationText.NAME_COMMENT)
                                textAnnotation.color = PDColor(
                                    floatArrayOf(1f, 1f, 0f),
                                    PDDeviceRGB.INSTANCE
                                )

                                val rect = PDRectangle()
                                val sizeVal = 20f
                                val pdfX = note.x * pageWidth
                                val pdfY = (1f - note.y) * pageHeight
                                rect.setLowerLeftX(pdfX)
                                rect.setLowerLeftY(pdfY - sizeVal)
                                rect.setUpperRightX(pdfX + sizeVal)
                                rect.setUpperRightY(pdfY)
                                textAnnotation.rectangle = rect

                                newAnnots.add(textAnnotation)
                            }
                        }
                        page.annotations = newAnnots
                    }
                }

                doc.save(tempFile)
                isSuccess = true
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                try {
                    doc?.close()
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            if (isSuccess && tempFile.exists() && tempFile.length() > 0) {
                // Publish atomically. copyTo(overwrite = true) truncates the destination
                // BEFORE streaming, so any mid-copy failure used to leave the user's only
                // copy truncated while the UI still reported success and cleared the
                // in-memory strokes. Stage beside the target, then rename over it.
                val published = try {
                    val parent = file.parentFile ?: file.absoluteFile.parentFile
                    val staged = java.io.File(parent, ".${file.name}.annot.tmp")
                    tempFile.copyTo(staged, overwrite = true)
                    if (!staged.renameTo(file)) {
                        // Some filesystems refuse rename onto an existing name.
                        staged.copyTo(file, overwrite = true)
                        staged.delete()
                    }
                    true
                } catch (e: Throwable) {
                    e.printStackTrace()
                    false
                } finally {
                    try { if (tempFile.exists()) tempFile.delete() } catch (_: Throwable) {}
                }
                withContext(Dispatchers.Main) {
                    closeRenderer()
                    bitmapCache.evictAll()
                    loadPdf(path)
                    onComplete(published)
                }
            } else {
                withContext(Dispatchers.Main) {
                    onComplete(false)
                }
            }
        }
    }

    private fun closeRenderer(preservePath: String? = null) {
        searchJob?.cancel()
        searchJob = null
        val rendererToClose = pdfRenderer
        if (rendererToClose != null) {
            // Same monitor renderPage() holds while a page is open: closing
            // unsynchronized raced renders and produced swallowed nulls.
            synchronized(rendererToClose) {
                try {
                    rendererToClose.close()
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
        try {
            parcelFileDescriptor?.close()
        } catch (e: Exception) {
            e.printStackTrace()
        }
        pdfRenderer = null
        parcelFileDescriptor = null
        try { bitmapCache.evictAll() } catch (_: Throwable) {}
        extractedTextCache.clear()
        val sourcePath = sourceFilePath
        decryptedRenderFile?.let { file ->
            // preservePath: reloading the just-published annotated copy must not
            // delete the very file that is about to be reopened.
            if (file.absolutePath != sourcePath && file.absolutePath != preservePath && file.exists()) {
                try { file.delete() } catch (_: Throwable) {}
            }
        }
        decryptedRenderFile = null
        // Sweep any other stale unlocked_* copies (previous crash may have orphaned them).
        try {
            context.cacheDir.listFiles { f -> f.name.startsWith("unlocked_") }?.forEach {
                if (it.absolutePath != sourcePath && it.absolutePath != preservePath) {
                    try { it.delete() } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {}
    }

    suspend fun extractTextFromPage(pageIndex: Int): String = withContext(Dispatchers.IO) {
        try {
            val file = activeFilePath?.let { File(it) } ?: return@withContext ""
            com.tom_roush.pdfbox.pdmodel.PDDocument.load(file).use { doc ->
                val stripper = com.tom_roush.pdfbox.text.PDFTextStripper()
                stripper.startPage = pageIndex + 1
                stripper.endPage = pageIndex + 1
                stripper.getText(doc) ?: ""
            }
        } catch (e: Exception) {
            ""
        }
    }

    /**
     * Extracts text with position data for text selection.
     */
    suspend fun getPageText(pageIndex: Int): PageTextData? = withContext(Dispatchers.IO) {
        try {
            val file = activeFilePath?.let { File(it) } ?: return@withContext null
            val cached = extractedTextCache[pageIndex]
            if (cached != null) return@withContext cached

            val textPositions = mutableListOf<TextPosition>()
            val stripper = object : PDFTextStripper() {
                override fun processTextPosition(text: TextPosition) {
                    super.processTextPosition(text)
                    textPositions.add(text)
                }
            }
            stripper.sortByPosition = true
            stripper.startPage = pageIndex + 1
            stripper.endPage = pageIndex + 1
            val pageText = com.tom_roush.pdfbox.pdmodel.PDDocument.load(file).use { doc ->
                withTimeoutOrNull(5000) { stripper.getText(doc) } ?: ""
            }

            val cleanedText = pageText.lines()
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .joinToString("\n")

            val data = PageTextData(cleanedText, textPositions)
            extractedTextCache[pageIndex] = data
            data
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Searches PDF and returns matches with text position rectangles for highlighting.
     * Each individual occurrence is a separate match for proper navigation.
     */
    fun searchWithHighlights(query: String) {
        searchJob?.cancel()
        if (query.isBlank()) {
            _searchHighlightState.value = SearchHighlightState(query = query)
            return
        }
        searchJob = viewModelScope.launch(Dispatchers.IO) {
            // Debounce: one full-doc scan per pause, not per keystroke.
            kotlinx.coroutines.delay(300)
            if (!isActive) return@launch
            val matches = mutableListOf<SearchMatchRect>()
            _searchHighlightState.value = SearchHighlightState(
                query = query, matches = emptyList(), isLoading = true
            )
            try {
                val path = activeFilePath ?: return@launch
                PDDocument.load(File(path)).use { doc ->
                val totalPages = doc.numberOfPages
                for (pageIndex in 0 until totalPages) {
                    if (!isActive) return@launch
                    try {
                        val lowerQuery = query.lowercase()
                        val mediaBox = doc.getPage(pageIndex).mediaBox
                        val pageWidthPt = mediaBox.width.coerceAtLeast(1f)
                        val pageHeightPt = mediaBox.height.coerceAtLeast(1f)
                        val textPositions = mutableListOf<TextPosition>()
                        val stripper = object : PDFTextStripper() {
                            override fun processTextPosition(text: TextPosition) {
                                super.processTextPosition(text)
                                textPositions.add(text)
                            }
                        }
                        stripper.sortByPosition = true
                        stripper.startPage = pageIndex + 1
                        stripper.endPage = pageIndex + 1
                        val pageText = withTimeoutOrNull(5000) { stripper.getText(doc) } ?: ""
                        if (!pageText.lowercase().contains(lowerQuery)) continue

                        val sb = StringBuilder()
                        val positionMap = mutableListOf<Int>()
                        textPositions.forEachIndexed { index, tp ->
                            sb.append(tp.unicode)
                            repeat(tp.unicode.length) { positionMap.add(index) }
                        }
                        val rawText = sb.toString().lowercase()
                        var pos = 0
                        while (true) {
                            val found = rawText.indexOf(lowerQuery, pos)
                            if (found == -1) break
                            // Per-character rects in NORMALIZED page coordinates
                            // (0..1), then merged into one rect per text line.
                            // Normalization removes the old hardcoded 1.5x
                            // coupling that broke highlights whenever bitmaps
                            // were capped at 2048px.
                            val charRects = mutableListOf<RectF>()
                            for (i in found until (found + lowerQuery.length)) {
                                if (i < positionMap.size) {
                                    val tp = textPositions[positionMap[i]]
                                    val left = tp.xDirAdj / pageWidthPt
                                    val widthN = tp.widthDirAdj / pageWidthPt
                                    // PDFBox yDirAdj in pdfbox-android is already
                                    // top-origin page space (verified on device:
                                    // flipping put highlights at the page bottom).
                                    val topN = (tp.yDirAdj - tp.heightDir) / pageHeightPt
                                    val bottomN = (tp.yDirAdj + tp.heightDir * 0.2f) / pageHeightPt
                                    charRects.add(RectF(left, topN, left + widthN, bottomN))
                                }
                            }
                            val merged = mergeLineRects(charRects)
                            if (merged.isNotEmpty()) {
                                matches.add(SearchMatchRect(pageIndex, merged))
                            }
                            pos = found + 1
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // skip page
                    }
                    // Progressive publish: highlights appear page by page instead
                    // of only after the entire document has been scanned.
                    if (_searchHighlightState.value.query == query) {
                        _searchHighlightState.value = SearchHighlightState(
                            query = query,
                            matches = matches.toList(),
                            currentMatchIndex = _searchHighlightState.value.currentMatchIndex
                                .coerceIn(0, maxOf(0, matches.size - 1)),
                            isLoading = true
                        )
                    }
                }
                } // use{} closes doc even on timeout/exception
            } catch (e: kotlinx.coroutines.CancellationException) {
                return@launch
            } catch (e: Exception) {
                // search failed — published below as empty (screen shows "No matches")
            }
            if (_searchHighlightState.value.query == query && isActive) {
                _searchHighlightState.value = SearchHighlightState(
                    query = query,
                    matches = matches.toList(),
                    isLoading = false
                )
            }
        }
    }

    /** Merges per-character rects that share a text line into line rects. */
    private fun mergeLineRects(rects: List<RectF>): List<RectF> {
        if (rects.isEmpty()) return rects
        val sorted = rects.sortedWith(compareBy<RectF>({ it.top }, { it.left }))
        val merged = mutableListOf<RectF>()
        for (r in sorted) {
            val last = merged.lastOrNull()
            if (last != null && kotlin.math.abs(last.top - r.top) < 0.01f &&
                kotlin.math.abs(last.bottom - r.bottom) < 0.01f
            ) {
                merged[merged.lastIndex] = RectF(
                    minOf(last.left, r.left), last.top,
                    maxOf(last.right, r.right), last.bottom
                )
            } else {
                merged.add(RectF(r))
            }
        }
        return merged
    }

    fun stopHighlightSearch() {
        searchJob?.cancel()
        searchJob = null
        val current = _searchHighlightState.value
        if (current.isLoading) {
            _searchHighlightState.value = current.copy(isLoading = false)
        }
    }

    fun nextHighlightMatch() {
        val current = _searchHighlightState.value
        if (current.matches.isNotEmpty()) {
            val next = (current.currentMatchIndex + 1) % current.matches.size
            _searchHighlightState.value = current.copy(currentMatchIndex = next)
        }
    }

    fun prevHighlightMatch() {
        val current = _searchHighlightState.value
        if (current.matches.isNotEmpty()) {
            val prev = if (current.currentMatchIndex > 0) current.currentMatchIndex - 1 else current.matches.size - 1
            _searchHighlightState.value = current.copy(currentMatchIndex = prev)
        }
    }

    fun clearHighlightSearch() {
        searchJob?.cancel()
        searchJob = null
        _searchHighlightState.value = SearchHighlightState()
    }

    override fun onCleared() {
        super.onCleared()
        closeRenderer()
    }
}

data class DrawingPointData(val x: Float, val y: Float)
data class DrawingPathData(
    val points: List<DrawingPointData>,
    val colorHex: String,
    val strokeWidth: Float,
    val isHighlight: Boolean
)
data class TextNoteData(
    val text: String,
    val x: Float,
    val y: Float
)
