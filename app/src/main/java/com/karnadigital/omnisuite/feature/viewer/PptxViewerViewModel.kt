package com.karnadigital.omnisuite.feature.viewer

import android.content.Context
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.karnadigital.omnisuite.core.engine.SearchResult
import com.karnadigital.omnisuite.core.util.CustomGeomPath
import com.karnadigital.omnisuite.core.util.PptxStyleResolver
import com.karnadigital.omnisuite.core.util.ResolvedRunStyle
import com.karnadigital.omnisuite.core.util.ThemeFontScheme
import com.karnadigital.omnisuite.core.util.parseCustomGeomPath
import com.karnadigital.omnisuite.core.model.RecentFile
import com.karnadigital.omnisuite.core.repository.RecentFileRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.apache.poi.sl.usermodel.Placeholder
import org.apache.poi.sl.usermodel.Shape
import org.apache.poi.xslf.usermodel.XMLSlideShow
import org.apache.poi.xslf.usermodel.XSLFSlide
import org.apache.poi.xslf.usermodel.XSLFShape
import org.apache.poi.xslf.usermodel.XSLFPictureData
import org.apache.poi.xslf.usermodel.XSLFTextParagraph
import org.apache.poi.xslf.usermodel.XSLFTextRun
import org.apache.poi.xslf.usermodel.XSLFTable
import org.apache.poi.xslf.usermodel.XSLFTextShape
import android.util.Base64
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import javax.inject.Inject

data class PptxTextRun(
    val text: String,
    val isBold: Boolean = false,
    val isItalic: Boolean = false,
    val isUnderline: Boolean = false,
    val textColorHex: String? = null,
    val fontSizePt: Float = 14f,
    val fontFamily: String? = null
)

/**
 * Text-box / table-cell padding derived from `<a:bodyPr>` lIns/tIns/rIns/bIns (EMU).
 * Horizontal values (left/right) are stored as a fraction of slide width;
 * vertical values (top/bottom) as a fraction of slide height. The renderer
 * multiplies by the slide size in dp, so no EMU conversion is needed at draw time.
 * Defaults match the OOXML spec defaults (lIns 91440, tIns 45720, rIns 91440,
 * bIns 45720 EMU) for a 16:9 widescreen slide.
 */
data class Insets(
    val left: Float = 0.01f,
    val top: Float = 0.009f,
    val right: Float = 0.01f,
    val bottom: Float = 0.009f
)

/** Autofit mode from `<a:bodyPr>` — shrink text, resize shape, or none. */
enum class AutoFitMode { NONE, NORM_AUTOFIT, SP_AUTO_FIT }

/** Vertical text alignment from `<a:bodyPr anchor="t|ctr|b">`. */
enum class VerticalAnchor { TOP, CENTER, BOTTOM }

data class PptxParagraph(
    val runs: List<PptxTextRun>,
    val bulletLevel: Int = 0,
    val hasBullet: Boolean = false,
    val bulletChar: String = "•",
    /** Typeface for the bullet glyph from `<a:buFont>` (e.g. Wingdings). */
    val bulletFont: String? = null,
    /** Bullet colour from `<a:buClr>`, as #RRGGBB. */
    val bulletColorHex: String? = null,
    /** Bullet size as a percentage of text size from `<a:buSzPct val="...">`. */
    val bulletSizePct: Float? = null,
    val alignment: String = "LEFT", // "LEFT", "CENTER", "RIGHT", "JUSTIFY"
    val spaceBeforePt: Float = 0f,
    val spaceAfterPt: Float = 0f,
    /** Line-spacing multiplier: 1.0 = single (100% spcPct). From `<a:lnSpc>`. */
    val lineSpacingMul: Float = 1.0f,
    /** Numbering scheme from `<a:buAutoNum type>`, e.g. "arabicPeriod". Null = bullet/none. */
    val numberingType: String? = null
) {
    val fullText: String get() = runs.joinToString("") { it.text }
    val primaryText: String get() = runs.firstOrNull()?.text ?: ""
    val isBold: Boolean get() = runs.firstOrNull()?.isBold ?: false
    val isItalic: Boolean get() = runs.firstOrNull()?.isItalic ?: false
    val isUnderline: Boolean get() = runs.firstOrNull()?.isUnderline ?: false
    val textColorHex: String? get() = runs.firstOrNull()?.textColorHex
    val fontSizePt: Float get() = runs.firstOrNull()?.fontSizePt ?: 14f
}

enum class ShapeGeometryType {
    RECTANGLE, ROUNDED_RECTANGLE, ELLIPSE, HEXAGON, TRIANGLE, DIAMOND, CHEVRON,
    STAR, PENTAGON, RIGHT_ARROW, CALLOUT, PARALLELOGRAM, LINE, NONE
}

/** DrawingML custom-geometry model shared with the PPTX-to-PDF renderer. */


data class ShapeBorder(
    val strokeColorHex: String? = null,
    val strokeWidthDp: Float = 1.5f
)

data class PptxTextShape(
    val id: String,
    val isTitle: Boolean = false,
    val paragraphs: List<PptxParagraph> = emptyList(),
    val shapeGeometry: ShapeGeometryType = ShapeGeometryType.RECTANGLE,
    val shapeBorder: ShapeBorder? = null,
    val shapeLeft: Float = 0.05f,
    val shapeTop: Float = 0.05f,
    val shapeWidth: Float = 0.9f,
    val shapeHeight: Float = 0.15f,
    val backgroundColorHex: String? = null,
    val zOrder: Int = 0,
    val rotationDegrees: Float = 0f,
    /** Text-box / cell padding from `<a:bodyPr>` (fraction of slide w/h). */
    val insets: Insets = Insets(),
    /** Autofit mode from `<a:bodyPr>`. */
    val autoFit: AutoFitMode = AutoFitMode.NONE,
    /** normAutofit fontScale in thousandths (e.g. 80000 = 80%). Null = use default. */
    val fontScale: Int? = null,
    /** normAutofit lnSpcReduction in thousandths. Null = no reduction. */
    val lnSpcReduction: Int? = null,
    /** True if shape is full-bleed background or master layout decorative shape. */
    val isBackgroundShape: Boolean = false,
    /** Parsed `<a:custGeom>` outline; renderer prefers it over [shapeGeometry]. */
    val customPath: CustomGeomPath? = null,
    /** Vertical text alignment from `<a:bodyPr anchor>`. */
    val verticalAnchor: VerticalAnchor = VerticalAnchor.TOP
) {
    val fullText: String get() = paragraphs.joinToString("\n") { it.fullText }
    val primaryText: String get() = paragraphs.firstOrNull()?.primaryText ?: ""
    val isBold: Boolean get() = paragraphs.firstOrNull()?.isBold ?: false
    val isItalic: Boolean get() = paragraphs.firstOrNull()?.isItalic ?: false
    val isUnderline: Boolean get() = paragraphs.firstOrNull()?.isUnderline ?: false
    val textColorHex: String? get() = paragraphs.firstOrNull()?.textColorHex
    val fontSizePt: Float get() = paragraphs.firstOrNull()?.fontSizePt ?: 14f
}

data class PptxImage(
    val filePath: String,
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
    val zOrder: Int = 0,
    val id: String = "",
    /** Geometry to clip this image to when it is a picture-fill of an AutoShape. */
    val clipGeometry: ShapeGeometryType = ShapeGeometryType.RECTANGLE,
    /** True when sourced from an AutoShape spPr blipFill rather than a true p:pic. */
    val isShapeFill: Boolean = false,
    /** Parsed `<a:custGeom>` outline for clipping picture-fills of custom shapes. */
    val customClip: CustomGeomPath? = null,
    /** Rotation from `<a:xfrm rot="...">`, in degrees. */
    val rotationDegrees: Float = 0f,
    /** Horizontal flip from `<a:xfrm flipH="1">`. */
    val flipH: Boolean = false,
    /** Vertical flip from `<a:xfrm flipV="1">`. */
    val flipV: Boolean = false,
    /**
     * Opacity from `<a:blip><a:alphaModFix amt="...">`, 0..1. Template watermarks
     * are typically drawn at ~20% and rendered fully opaque without this.
     */
    val alphaFactor: Float = 1f
)

data class PptxSlide(
    val slideNumber: Int,
    val title: PptxTextShape,
    val textShapes: List<PptxTextShape>,
    val images: List<PptxImage> = emptyList(),
    val backgroundImage: PptxImage? = null,
    val speakerNotes: String? = null,
    val bgColorHex: String? = null,
    val aspectRatio: Float = 16f / 9f,
    val slideWidthPt: Float = 960f,
    val slideHeightPt: Float = 540f
)

data class PptxPresentation(val slides: List<PptxSlide>)

sealed class PptxLoadState {
    object Loading : PptxLoadState()
    data class Success(
        val presentation: PptxPresentation,
        val fileName: String,
        val slideBitmaps: List<android.graphics.Bitmap> = emptyList()
    ) : PptxLoadState()
    data class Error(val message: String) : PptxLoadState()
}

@HiltViewModel
class PptxViewerViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val recentFileRepository: RecentFileRepository,
    private val officeConverter: com.karnadigital.omnisuite.core.engine.document.OfficeConverter
) : ViewModel() {

    private val _loadState = MutableStateFlow<PptxLoadState>(PptxLoadState.Loading)
    val loadState: StateFlow<PptxLoadState> = _loadState.asStateFlow()

    private val _saveStatus = MutableSharedFlow<String>()
    val saveStatus = _saveStatus.asSharedFlow()

    private val undoStack = java.util.ArrayDeque<ByteArray>()
    private val redoStack = java.util.ArrayDeque<ByteArray>()

    private val _canUndo = MutableStateFlow(false)
    val canUndo: StateFlow<Boolean> = _canUndo.asStateFlow()

    private val _canRedo = MutableStateFlow(false)
    val canRedo: StateFlow<Boolean> = _canRedo.asStateFlow()

    private val _isSaving = MutableStateFlow(false)
    val isSaving: StateFlow<Boolean> = _isSaving.asStateFlow()

    private var activePresentation: org.apache.poi.sl.usermodel.SlideShow<*, *>? = null
    private var activeFilePath: String? = null
    private var sourceUriString: String? = null

    private val tempImageCache = mutableMapOf<String, File>()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _searchResults = MutableStateFlow<List<SearchResult>>(emptyList())
    val searchResults: StateFlow<List<SearchResult>> = _searchResults.asStateFlow()

    private val _currentMatchIndex = MutableStateFlow(-1)
    val currentMatchIndex: StateFlow<Int> = _currentMatchIndex.asStateFlow()

    private var searchJob: Job? = null

    /**
     * XSLFShape.getXmlObject() is public final; graphic-frame subclasses such as
     * XSLFTable return their CTGraphicalObjectFrame from it. There is no
     * fetchXmlObject anywhere in POI, so a null result here means the shape simply
     * has no XMLBeans backing object — previously the dead second branch hid that.
     */
    private fun getXmlObjectReflection(obj: Any): Any? {
        return try {
            obj.javaClass.getMethod("getXmlObject").invoke(obj)
        } catch (_: Throwable) {
            null
        }
    }

    /** Reflectively reads a String-valued XMLBeans property, e.g. `getBuChar().getChar()`. */
    private fun xmlStringProp(parent: Any?, getter: String, prop: String): String? = try {
        parent?.javaClass?.getMethod(getter)?.invoke(parent)
            ?.javaClass?.getMethod(prop)?.invoke(parent.javaClass.getMethod(getter).invoke(parent)) as? String
    } catch (_: Throwable) { null }

    /** Reflectively reads an Int-valued XMLBeans property, e.g. `getBuSzPct().getVal()`. */
    private fun xmlIntProp(parent: Any?, getter: String, prop: String): Int? = try {
        val v = parent?.javaClass?.getMethod(getter)?.invoke(parent)
            ?.javaClass?.getMethod(prop)?.invoke(parent.javaClass.getMethod(getter).invoke(parent))
        when (v) {
            is Number -> v.toInt()
            else -> v?.toString()?.toIntOrNull()
        }
    } catch (_: Throwable) { null }

    private fun extractLongValue(obj: Any?): Long? {
        if (obj == null) return null
        if (obj is Number) return obj.toLong()
        try {
            val longValMethod = obj.javaClass.getMethod("getLongValue")
            val v = longValMethod.invoke(obj)
            if (v is Number) return v.toLong()
        } catch (_: Throwable) { }
        try {
            val str = obj.toString().trim()
            val num = str.toLongOrNull()
            if (num != null) return num
            val doubleNum = str.toDoubleOrNull()
            if (doubleNum != null) return doubleNum.toLong()
        } catch (_: Throwable) { }
        return null
    }

    /**
     * Extracts normalized shape bounds (left, top, width, height: 0.0f..1.0f).
     * 1. Checks XMLBeans on shape itself.
     * 2. If placeholder without direct xfrm, resolves from Slide Layout or Slide Master.
     * 3. Falls back to reflection getAnchor() if available.
     */
    /**
     * Clamps a normalized [x, y, w, h] rect to the slide so that x+w and y+h can
     * never exceed 1. Clamping each component independently used to leave a shape
     * anchored at x=1.0 with a full width, which the view model's width clamp then
     * collapsed into a 5%-wide sliver.
     */
    private fun clampRect(x: Float, y: Float, w: Float, h: Float): FloatArray =
        com.karnadigital.omnisuite.core.engine.document.PptxGeometry.clampRect(x, y, w, h)

    private fun getShapeNormalizedBounds(
        shape: Any,
        slide: Any?,
        slideWidthEmu: Long,
        slideHeightEmu: Long
    ): FloatArray? {
        // Strategy 1: XML direct EMU extraction
        val directXml = getXmlShapeBoundsNormalized(shape, slideWidthEmu, slideHeightEmu)
        if (directXml != null) return directXml

        // Strategy 2: If placeholder, resolve from Slide Layout / Master
        if (slide is XSLFSlide && shape is XSLFShape) {
            try {
                val phDetails = try { shape.placeholderDetails } catch (_: Throwable) { null }
                val phType = phDetails?.placeholder
                if (phType != null) {
                    // Check slide layout
                    val layoutShapes: List<XSLFShape> = try { slide.slideLayout?.shapes ?: emptyList() } catch (_: Throwable) { emptyList() }
                    for (lShape in layoutShapes) {
                        if (lShape.placeholderDetails?.placeholder == phType) {
                            val lBounds = getXmlShapeBoundsNormalized(lShape, slideWidthEmu, slideHeightEmu)
                            if (lBounds != null) return lBounds
                        }
                    }
                    // Check slide master
                    val masterShapes: List<XSLFShape> = try { slide.slideLayout?.slideMaster?.shapes ?: emptyList() } catch (_: Throwable) { emptyList() }
                    for (mShape in masterShapes) {
                        if (mShape.placeholderDetails?.placeholder == phType) {
                            val mBounds = getXmlShapeBoundsNormalized(mShape, slideWidthEmu, slideHeightEmu)
                            if (mBounds != null) return mBounds
                        }
                    }
                }
            } catch (_: Throwable) { }
        }

        // Strategy 3: Try getAnchor() via reflection
        try {
            val anchor = shape.javaClass.getMethod("getAnchor").invoke(shape)
            if (anchor != null) {
                val x = (anchor.javaClass.getMethod("getX").invoke(anchor) as? Number)?.toDouble()
                val y = (anchor.javaClass.getMethod("getY").invoke(anchor) as? Number)?.toDouble()
                val w = (anchor.javaClass.getMethod("getWidth").invoke(anchor) as? Number)?.toDouble()
                val h = (anchor.javaClass.getMethod("getHeight").invoke(anchor) as? Number)?.toDouble()

                val slideWPt = if (slideWidthEmu > 0) slideWidthEmu / 12700.0 else 720.0
                val slideHPt = if (slideHeightEmu > 0) slideHeightEmu / 12700.0 else 540.0

                if (x != null && y != null && w != null && h != null && w > 0 && h > 0) {
                    return clampRect(
                        (x / slideWPt).toFloat(),
                        (y / slideHPt).toFloat(),
                        (w / slideWPt).toFloat(),
                        (h / slideHPt).toFloat()
                    )
                }
            }
        } catch (_: Throwable) { }

        return null
    }

    /**
     * Extracts shape bounds from XMLBeans, trying multiple XML paths:
     * - CTShape/CTPicture → getSpPr() → getXfrm()
     * - CTGroupShape children → getGrpSpPr()
     * - Direct xfrm search via getNvSpPr parent traversal
     */
    private fun getXmlShapeBoundsNormalized(
        shape: Any,
        slideWidthEmu: Long,
        slideHeightEmu: Long
    ): FloatArray? {
        if (slideWidthEmu <= 0 || slideHeightEmu <= 0) return null
        try {
            val xml = getXmlObjectReflection(shape) ?: return null

            var xfrm: Any? = null
            xfrm = tryGetXfrm(xml, "getSpPr")
            if (xfrm == null) xfrm = tryGetXfrm(xml, "getGrpSpPr")
            if (xfrm == null) {
                for (methodName in listOf("getCxnSpPr", "getNvSpPr", "getNvPicPr", "getNvCxnSpPr")) {
                    xfrm = tryGetXfrm(xml, methodName)
                    if (xfrm != null) break
                }
            }
            if (xfrm == null) {
                xfrm = try { xml.javaClass.getMethod("getXfrm").invoke(xml) } catch (_: Throwable) { null }
            }

            if (xfrm == null) return null

            val off = try { xfrm.javaClass.getMethod("getOff").invoke(xfrm) } catch (_: Throwable) { null }
            val ext = try { xfrm.javaClass.getMethod("getExt").invoke(xfrm) } catch (_: Throwable) { null }

            val rawX = try { off?.javaClass?.getMethod("getX")?.invoke(off) } catch (_: Throwable) { null }
            val rawY = try { off?.javaClass?.getMethod("getY")?.invoke(off) } catch (_: Throwable) { null }
            val rawCx = try { ext?.javaClass?.getMethod("getCx")?.invoke(ext) } catch (_: Throwable) { null }
            val rawCy = try { ext?.javaClass?.getMethod("getCy")?.invoke(ext) } catch (_: Throwable) { null }

            val rawXVal = extractLongValue(rawX)
            val rawYVal = extractLongValue(rawY)
            val rawCxVal = extractLongValue(rawCx)
            val rawCyVal = extractLongValue(rawCy)

            if (rawXVal != null && rawYVal != null && rawCxVal != null && rawCyVal != null && rawCxVal > 0 && rawCyVal > 0) {
                var curX: Long = rawXVal
                var curY: Long = rawYVal
                var curCx: Long = rawCxVal
                var curCy: Long = rawCyVal

                // Apply parent group transforms recursively if shape is nested in a group shape
                var parentShape = (shape as? XSLFShape)?.parent
                while (parentShape is org.apache.poi.xslf.usermodel.XSLFGroupShape) {
                    val groupXml = getXmlObjectReflection(parentShape)
                    if (groupXml != null) {
                        val grpXfrm = tryGetXfrm(groupXml, "getGrpSpPr")
                            ?: try { groupXml.javaClass.getMethod("getXfrm").invoke(groupXml) } catch (_: Throwable) { null }
                        if (grpXfrm != null) {
                            val gOff = try { grpXfrm.javaClass.getMethod("getOff").invoke(grpXfrm) } catch (_: Throwable) { null }
                            val gExt = try { grpXfrm.javaClass.getMethod("getExt").invoke(grpXfrm) } catch (_: Throwable) { null }
                            val gChOff = try { grpXfrm.javaClass.getMethod("getChOff").invoke(grpXfrm) } catch (_: Throwable) { null }
                            val gChExt = try { grpXfrm.javaClass.getMethod("getChExt").invoke(grpXfrm) } catch (_: Throwable) { null }

                            val gX = extractLongValue(try { gOff?.javaClass?.getMethod("getX")?.invoke(gOff) } catch (_: Throwable) { null }) ?: 0L
                            val gY = extractLongValue(try { gOff?.javaClass?.getMethod("getY")?.invoke(gOff) } catch (_: Throwable) { null }) ?: 0L
                            val gCx = extractLongValue(try { gExt?.javaClass?.getMethod("getCx")?.invoke(gExt) } catch (_: Throwable) { null }) ?: slideWidthEmu
                            val gCy = extractLongValue(try { gExt?.javaClass?.getMethod("getCy")?.invoke(gExt) } catch (_: Throwable) { null }) ?: slideHeightEmu

                            val chX = extractLongValue(try { gChOff?.javaClass?.getMethod("getX")?.invoke(gChOff) } catch (_: Throwable) { null }) ?: gX
                            val chY = extractLongValue(try { gChOff?.javaClass?.getMethod("getY")?.invoke(gChOff) } catch (_: Throwable) { null }) ?: gY
                            val chCx = extractLongValue(try { gChExt?.javaClass?.getMethod("getCx")?.invoke(gChExt) } catch (_: Throwable) { null }) ?: gCx
                            val chCy = extractLongValue(try { gChExt?.javaClass?.getMethod("getCy")?.invoke(gChExt) } catch (_: Throwable) { null }) ?: gCy

                            val scaleX = if (chCx > 0) gCx.toDouble() / chCx.toDouble() else 1.0
                            val scaleY = if (chCy > 0) gCy.toDouble() / chCy.toDouble() else 1.0

                            curX = (gX + (curX - chX) * scaleX).toLong()
                            curY = (gY + (curY - chY) * scaleY).toLong()
                            curCx = (curCx * scaleX).toLong()
                            curCy = (curCy * scaleY).toLong()
                        }
                    }
                    parentShape = parentShape.parent
                }

                return clampRect(
                    curX.toFloat() / slideWidthEmu.toFloat(),
                    curY.toFloat() / slideHeightEmu.toFloat(),
                    curCx.toFloat() / slideWidthEmu.toFloat(),
                    curCy.toFloat() / slideHeightEmu.toFloat()
                )
            }
        } catch (_: Throwable) { }
        return null
    }

    /** Helper: tries parentObj.getMethodName().getXfrm() via reflection */
    private fun tryGetXfrm(parentObj: Any, prMethodName: String): Any? {
        return try {
            val pr = parentObj.javaClass.getMethod(prMethodName).invoke(parentObj) ?: return null
            pr.javaClass.getMethod("getXfrm").invoke(pr)
        } catch (_: Throwable) { null }
    }

    /**
     * Extracts a long attribute (e.g. inset EMU) from an XML object via reflection.
     * Returns null if the getter is absent or returns null.
     */
    private fun extractLongAttr(obj: Any?, getterName: String): Long? {
        if (obj == null) return null
        return try {
            val v = obj.javaClass.getMethod(getterName).invoke(obj)
            extractLongValue(v)
        } catch (_: Throwable) { null }
    }

    /**
     * Extracts text-box padding (bodyPr lIns/tIns/rIns/bIns) and autofit mode from a
     * text shape's `<a:txBody>/<a:bodyPr>`. Insets are converted to a fraction of the
     * slide width/height so the renderer can multiply by the slide size in dp.
     * Falls back to OOXML spec defaults (lIns 91440, tIns 45720, rIns 91440, bIns 45720
     * EMU) when the source omits them.
     */
    private fun extractBodyPr(
        shape: Any,
        slideWidthEmu: Long,
        slideHeightEmu: Long
    ): BodyPrResult {
        val w = if (slideWidthEmu > 0) slideWidthEmu.toFloat() else 9144000f
        val h = if (slideHeightEmu > 0) slideHeightEmu.toFloat() else 5143500f
        var insets = Insets()
        var autoFit = AutoFitMode.NONE
        var fontScale: Int? = null
        var lnSpcReduction: Int? = null
        var anchor = VerticalAnchor.TOP
        try {
            // Typed XMLBeans access: reflective getMethod on the ooxml schema classes
            // can fail with NoClassDefFoundError (CTFlatText) on the Android classloader.
            val xml = getXmlObjectReflection(shape) ?: return BodyPrResult(insets, autoFit, fontScale, lnSpcReduction, anchor)
            val txBody = (xml as? org.openxmlformats.schemas.presentationml.x2006.main.CTShape)?.txBody
                ?: return BodyPrResult(insets, autoFit, fontScale, lnSpcReduction, anchor)
            val bodyPr = txBody.bodyPr
                ?: return BodyPrResult(insets, autoFit, fontScale, lnSpcReduction, anchor)

            val lIns = extractLongAttr(bodyPr, "getLIns")
            val tIns = extractLongAttr(bodyPr, "getTIns")
            val rIns = extractLongAttr(bodyPr, "getRIns")
            val bIns = extractLongAttr(bodyPr, "getBIns")
            insets = Insets(
                left = ((lIns ?: 91440L).toFloat() / w).coerceAtLeast(0f),
                top = ((tIns ?: 45720L).toFloat() / h).coerceAtLeast(0f),
                right = ((rIns ?: 91440L).toFloat() / w).coerceAtLeast(0f),
                bottom = ((bIns ?: 45720L).toFloat() / h).coerceAtLeast(0f)
            )

            // normAutofit (shrink text on overflow)
            val normAuto = try { bodyPr.normAutofit } catch (_: Throwable) { null }
            if (normAuto != null) {
                autoFit = AutoFitMode.NORM_AUTOFIT
                fontScale = try {
                    val v = normAuto.javaClass.getMethod("getFontScale").invoke(normAuto)
                    (v as? Number)?.toInt()
                } catch (_: Throwable) { null }
                lnSpcReduction = try {
                    val v = normAuto.javaClass.getMethod("getLnSpcReduction").invoke(normAuto)
                    (v as? Number)?.toInt()
                } catch (_: Throwable) { null }
            }

            // spAutoFit (resize shape to fit text) — only if normAutofit not present
            val spAuto = try { bodyPr.spAutoFit } catch (_: Throwable) { null }
            if (spAuto != null && autoFit == AutoFitMode.NONE) {
                autoFit = AutoFitMode.SP_AUTO_FIT
            }

            // Vertical text alignment: a:bodyPr/@anchor (t | ctr | b | just).
            // Read via the typed CT accessor — reflective getMethod on the schema
            // classes fails with NoClassDefFoundError (CTFlatText) on Android.
            anchor = try {
                when (bodyPr.anchor) {
                    org.openxmlformats.schemas.drawingml.x2006.main.STTextAnchoringType.CTR -> VerticalAnchor.CENTER
                    org.openxmlformats.schemas.drawingml.x2006.main.STTextAnchoringType.B -> VerticalAnchor.BOTTOM
                    else -> VerticalAnchor.TOP
                }
            } catch (_: Throwable) { VerticalAnchor.TOP }
        } catch (_: Throwable) { }
        return BodyPrResult(insets, autoFit, fontScale, lnSpcReduction, anchor)
    }

    private data class BodyPrResult(
        val insets: Insets,
        val autoFit: AutoFitMode,
        val fontScale: Int?,
        val lnSpcReduction: Int?,
        val anchor: VerticalAnchor = VerticalAnchor.TOP
    )

    /**
     * Extracts the line-spacing multiplier from a paragraph's `<a:pPr>/<a:lnSpc>`.
     * spcPct (e.g. 100000 = 100% = single → 1.0) takes priority; spcPts (exact leading in
     * hundredths of a point) is converted relative to [refFontPt]. Returns 1.0 (single)
     * when unspecified.
     */
    private fun extractLineSpacingMul(pPr: Any?, refFontPt: Float): Float {
        if (pPr == null) return 1.0f
        return try {
            val lnSpc = try { pPr.javaClass.getMethod("getLnSpc").invoke(pPr) } catch (_: Throwable) { null } ?: return 1.0f
            // spcPct: percentage in 1/1000th of a percent (100000 = 100%)
            val spcPct = try {
                val pct = lnSpc.javaClass.getMethod("getSpcPct").invoke(lnSpc)
                val v = try { pct?.javaClass?.getMethod("getVal")?.invoke(pct) } catch (_: Throwable) { null }
                extractLongValue(v)
            } catch (_: Throwable) { null }
            if (spcPct != null) {
                (spcPct.toFloat() / 100000f).coerceAtLeast(0.2f)
            } else {
                // spcPts: exact leading in hundredths of a point
                val spcPts = try {
                    val pts = lnSpc.javaClass.getMethod("getSpcPts").invoke(lnSpc)
                    val v = try { pts?.javaClass?.getMethod("getVal")?.invoke(pts) } catch (_: Throwable) { null }
                    extractLongValue(v)
                } catch (_: Throwable) { null }
                if (spcPts != null) {
                    val leadingPt = spcPts.toFloat() / 100f
                    val ref = if (refFontPt > 0) refFontPt else 14f
                    (leadingPt / ref).coerceAtLeast(0.2f)
                } else 1.0f
            }
        } catch (_: Throwable) { 1.0f }
    }

    /**
     * Extracts the numbering scheme from a paragraph's `<a:pPr>/<a:buAutoNum type>`.
     * Returns the scheme string (e.g. "arabicPeriod", "alphaLcParenR") or null.
     */
    private fun extractNumberingType(pPr: Any?): String? {
        if (pPr == null) return null
        return try {
            val autoNum = try { pPr.javaClass.getMethod("getBuAutoNum").invoke(pPr) } catch (_: Throwable) { null } ?: return null
            val typeObj = try { autoNum.javaClass.getMethod("getType").invoke(autoNum) } catch (_: Throwable) { null }
            val s = typeObj?.toString()
            if (s.isNullOrBlank() || s.startsWith("org.apache")) null else s
        } catch (_: Throwable) { null }
    }

    /**
     * Extracts table geometry (gridCol widths, row heights, per-cell margins) from a
     * `<a:tbl>`. Widths/heights are in EMU; cell margins are converted to a fraction of
     * the slide size. Returns null if the table XML cannot be read.
     */
    private fun extractTableGeometry(
        shape: Any,
        slideWidthEmu: Long,
        slideHeightEmu: Long
    ): TableGeometry? {
        val w = if (slideWidthEmu > 0) slideWidthEmu.toFloat() else 9144000f
        val h = if (slideHeightEmu > 0) slideHeightEmu.toFloat() else 5143500f
        try {
            // A table is an XSLFTable, whose getXmlObject() returns a
            // CTGraphicalObjectFrame — that type has no getTbl(), so the previous
            // reflective lookup always failed and every table fell back to equal
            // column widths and equal row heights. XSLFTable.getCTTable() is public.
            val tbl = (shape as? XSLFTable)?.ctTable ?: return null

            val gridCols = try {
                tbl.tblGrid?.gridColList?.map { col -> (col.w as? Number)?.toLong() ?: 0L } ?: emptyList()
            } catch (_: Throwable) { emptyList() }

            // tcPr margins are a union type (Object), so unwrap explicitly.
            fun margin(v: Any?, default: Long): Long = when (v) {
                is Number -> v.toLong()
                null -> default
                else -> extractLongValue(v) ?: default
            }

            val rows = try {
                tbl.trList.map { tr ->
                    val cells = tr.tcList.map { tc ->
                        val tcPr = tc.tcPr
                        CellMargins(
                            left = (margin(tcPr?.marL, 45720L).toFloat() / w),
                            top = (margin(tcPr?.marT, 45720L).toFloat() / h),
                            right = (margin(tcPr?.marR, 45720L).toFloat() / w),
                            bottom = (margin(tcPr?.marB, 45720L).toFloat() / h)
                        )
                    }
                    TableRow((tr.h as? Number)?.toLong() ?: 0L, cells)
                }
            } catch (_: Throwable) { emptyList<TableRow>() }

            return TableGeometry(gridCols, rows)
        } catch (_: Throwable) { return null }
    }

    private data class CellMargins(val left: Float, val top: Float, val right: Float, val bottom: Float)
    private data class TableRow(val heightEmu: Long, val cells: List<CellMargins>)
    private data class TableGeometry(val gridColWidthsEmu: List<Long>, val rows: List<TableRow>)

    /**
     * Extracts blipId (e.g. "rId2") from XML structure for picture extraction.
     * Prioritizes modern vector <asvg:svgBlip> over legacy raster fallbacks.
     */
    private fun extractBlipEmbedId(xml: Any): String? {
        val xmlStr = try { xml.toString() } catch (_: Throwable) { "" }

        // Priority 1: Check for SVG vector blip (asvg:svgBlip) in XML string or extLst
        if (xmlStr.isNotBlank()) {
            val svgMatch = Regex("""(?:asvg:svgBlip|svgBlip)[^>]*(?:r:embed|embed|r:link|link)=["'](rId\d+)["']""", RegexOption.IGNORE_CASE).find(xmlStr)
            if (svgMatch != null) {
                return svgMatch.groupValues[1]
            }
        }

        // Priority 2: Standard OOXML blip extraction
        try {
            var blipFill: Any? = null
            try { blipFill = xml.javaClass.getMethod("getBlipFill").invoke(xml) } catch (_: Throwable) {}
            if (blipFill == null) {
                try {
                    val spPr = xml.javaClass.getMethod("getSpPr").invoke(xml)
                    if (spPr != null) blipFill = spPr.javaClass.getMethod("getBlipFill").invoke(spPr)
                } catch (_: Throwable) {}
            }
            if (blipFill != null) {
                val blip = try { blipFill.javaClass.getMethod("getBlip").invoke(blipFill) } catch (_: Throwable) { null }
                if (blip != null) {
                    val blipXmlStr = try { blip.toString() } catch (_: Throwable) { "" }
                    if (blipXmlStr.isNotBlank()) {
                        val svgMatch = Regex("""(?:asvg:svgBlip|svgBlip)[^>]*(?:r:embed|embed|r:link|link)=["'](rId\d+)["']""", RegexOption.IGNORE_CASE).find(blipXmlStr)
                        if (svgMatch != null) {
                            return svgMatch.groupValues[1]
                        }
                    }
                    val embed = try { blip.javaClass.getMethod("getEmbed").invoke(blip) as? String } catch (_: Throwable) { null }
                    if (!embed.isNullOrBlank()) return embed
                }
            }
        } catch (_: Throwable) { }

        // Priority 3: Any embed/link
        if (xmlStr.isNotBlank()) {
            val match = Regex("""(?:r:embed|embed|r:link|link)=["'](rId\d+)["']""", RegexOption.IGNORE_CASE).find(xmlStr)
            if (match != null) {
                return match.groupValues[1]
            }
        }

        return null
    }

    /**
     * Resolves raw image bytes and contentType from a blip relationship ID.
     *
     * [owner] is the part the relationship actually lives on. A picture inherited
     * from a slide layout or master registers its rId against that part, not
     * against the slide, so resolving everything against the slide made inherited
     * artwork disappear.
     */
    private fun resolvePictureBytesFromBlipId(owner: Any, blipId: String): Pair<ByteArray, String?>? {
        if (owner !is XSLFSlide) return null
        try {
            val relDoc = owner.getRelationById(blipId)
            if (relDoc is XSLFPictureData) {
                return Pair(relDoc.data, relDoc.contentType)
            }
        } catch (_: Throwable) { }

        try {
            val sheetPart = owner.packagePart
            val rel = sheetPart?.getRelationship(blipId)
            if (rel != null) {
                val part = sheetPart.getRelatedPart(rel) ?: sheetPart.getPackage()?.getPart(rel)
                val bytes = part?.inputStream?.use { stream -> stream.readBytes() }
                if (bytes != null && bytes.isNotEmpty()) {
                    return Pair(bytes, part.contentType)
                }
            }
        } catch (_: Throwable) { }

        // Last resort: scan every picture in the package. Part names are
        // /ppt/media/imageN.png and never contain the relationship id, so matching
        // on the id (as this used to) could never succeed.
        try {
            val slideShow = owner.slideShow
            for (pd in slideShow.pictureData) {
                try {
                    val rel = pd.packagePart?.getRelationship(blipId) ?: continue
                    if (rel != null) return Pair(pd.data, pd.contentType)
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) { }

        return null
    }

    data class PicCrop(val l: Float = 0f, val t: Float = 0f, val r: Float = 0f, val b: Float = 0f)

    private fun xmlFor(shape: Any): Any? = try { getXmlObjectReflection(shape) } catch (_: Throwable) { null }

    /**
     * Reads `<a:blip><a:alphaModFix amt>` / `<a:alphaMod amt>` as an opacity
     * multiplier. Missing means fully opaque. Template watermark art relies on
     * this and rendered as a solid block when it was ignored.
     */
    private fun extractBlipAlphaFactor(xml: Any?): Float {
        if (xml == null) return 1f
        return try {
            val xmlStr = xml.toString()
            var alpha = 1f
            // alphaModFix must be excluded from the alphaMod pattern: a plain
            // "alphaMod" match would also hit "alphaModFix" and apply the same
            // factor twice (0.2 * 0.2 = 0.04).
            for (m in Regex("""<[^>:/]*:?alphaModFix[^>]*amt=["'](\d+)["']""").findAll(xmlStr)) {
                alpha *= (m.groupValues[1].toLongOrNull() ?: 100000L).toFloat() / 100000f
            }
            for (m in Regex("""<[^>:/]*:?alphaMod(?!Fix)[^>]*amt=["'](\d+)["']""").findAll(xmlStr)) {
                alpha *= (m.groupValues[1].toLongOrNull() ?: 100000L).toFloat() / 100000f
            }
            alpha.coerceIn(0f, 1f)
        } catch (_: Throwable) { 1f }
    }

    private fun extractBlipCrop(xml: Any): PicCrop? {
        val xmlStr = try { xml.toString() } catch (_: Throwable) { "" }
        if (xmlStr.isBlank()) return null
        val match = Regex("""<[^>]*srcRect[^>]*>""", RegexOption.IGNORE_CASE).find(xmlStr)
        if (match != null) {
            val tag = match.value
            fun getAttr(attr: String): Float {
                val m = Regex("""$attr=["'](\d+)["']""", RegexOption.IGNORE_CASE).find(tag)
                val v = m?.groupValues?.get(1)?.toIntOrNull() ?: 0
                return (v.toFloat() / 100000f).coerceIn(0f, 0.99f)
            }
            val l = getAttr("l")
            val t = getAttr("t")
            val r = getAttr("r")
            val b = getAttr("b")
            if (l > 0f || t > 0f || r > 0f || b > 0f) {
                return PicCrop(l, t, r, b)
            }
        }
        return null
    }

    /**
     * Extracts picture data from ANY shape (PictureShape, Shape with blipFill, etc.).
     * Prioritizes modern vector graphics (SVG) in XML before falling back to POI raster PictureData.
     */
    private fun extractPictureDataFromShape(shape: Any, slide: Any): Triple<ByteArray, String?, PicCrop?>? {
        // Relationships are registered against the sheet that owns the shape. A
        // layout or master picture must be resolved against that part, not the slide.
        val owner: Any = try {
            (shape as? XSLFShape)?.parent ?: slide
        } catch (_: Throwable) { slide }

        // Priority 1: Check XML for <asvg:svgBlip> or modern vector graphic embed ID FIRST
        try {
            val xml = getXmlObjectReflection(shape)
            if (xml != null) {
                val crop = extractBlipCrop(xml)
                val blipId = extractBlipEmbedId(xml)
                if (!blipId.isNullOrBlank()) {
                    val resolved = resolvePictureBytesFromBlipId(owner, blipId)
                        ?: resolvePictureBytesFromBlipId(slide, blipId)
                    if (resolved != null) return Triple(resolved.first, resolved.second, crop)
                }
            }
        } catch (_: Throwable) { }

        // Priority 2: POI PictureShape pictureData
        if (shape is org.apache.poi.sl.usermodel.PictureShape<*, *>) {
            try {
                val pd = shape.pictureData
                val data = pd?.data
                if (data != null && data.isNotEmpty()) {
                    val xml = getXmlObjectReflection(shape)
                    val crop = if (xml != null) extractBlipCrop(xml) else null
                    return Triple(data, pd.contentType, crop)
                }
            } catch (_: Throwable) { }
        }

        try {
            val method = shape.javaClass.getMethod("getPictureData")
            val pd = method.invoke(shape)
            if (pd != null) {
                val data = pd.javaClass.getMethod("getData").invoke(pd) as? ByteArray
                if (data != null && data.isNotEmpty()) {
                    val ct = try { pd.javaClass.getMethod("getContentType").invoke(pd) as? String } catch (_: Throwable) { null }
                    val xml = getXmlObjectReflection(shape)
                    val crop = if (xml != null) extractBlipCrop(xml) else null
                    return Triple(data, ct, crop)
                }
            }
        } catch (_: Throwable) { }

        return null
    }

    /** True only for genuine <p:pic> picture shapes — not AutoShapes with picture fill. */
    private fun isTruePictureShape(shape: Any): Boolean {
        if (shape is org.apache.poi.sl.usermodel.PictureShape<*, *>) return true
        return try {
            val xml = getXmlObjectReflection(shape) ?: return false
            val clsName = xml.javaClass.name
            clsName.contains("CTPicture") && !clsName.contains("CTShape") && !clsName.contains("CTGroupShape")
        } catch (_: Throwable) { false }
    }

    /** Thin wrapper over the shared DrawingML parser ([parseCustomGeomPath]). */
    private fun extractCustomGeomPath(shape: Any): CustomGeomPath? {
        return try {
            val xml = getXmlObjectReflection(shape) ?: return null
            val xmlStr = try { xml.toString() } catch (_: Throwable) { return null }
            parseCustomGeomPath(xmlStr)
        } catch (_: Throwable) { null }
    }

    /** True when an AutoShape carries <a:blipFill> inside <p:spPr> (picture fill). */
    private fun hasSpPictureFill(shape: Any): Boolean {
        return try {
            val xml = getXmlObjectReflection(shape) ?: return false
            val spPr = try { xml.javaClass.getMethod("getSpPr").invoke(xml) } catch (_: Throwable) { null }
                ?: return false
            val blipFill = try { spPr.javaClass.getMethod("getBlipFill").invoke(spPr) } catch (_: Throwable) { null }
            blipFill != null
        } catch (_: Throwable) { false }
    }

    private fun savePicBytesToTempFile(slideIndex: Int, dataBytes: ByteArray, contentType: String?, crop: PicCrop? = null): File {
        val cropSuffix = if (crop != null) "_c_${crop.l}_${crop.t}_${crop.r}_${crop.b}" else ""
        // A 32-bit contentHashCode collides often enough across a large deck to show
        // the wrong image, so key the cache on a full SHA-1 digest.
        val digest = java.security.MessageDigest.getInstance("SHA-1")
            .digest(dataBytes).joinToString("") { "%02x".format(it) }
        val cacheKey = "${slideIndex}_$digest$cropSuffix"
        val cachedFile = tempImageCache[cacheKey]
        if (cachedFile != null && cachedFile.exists() && cachedFile.length() > 0) {
            return cachedFile
        }
        val suggestExt = contentType?.substringAfter("/")?.substringBefore("+")?.lowercase() ?: "png"
        val tempFile = File.createTempFile("pptx_img_", ".$suggestExt")

        if (crop != null && (suggestExt == "png" || suggestExt == "jpeg" || suggestExt == "jpg" || suggestExt == "webp")) {
            try {
                val bitmap = android.graphics.BitmapFactory.decodeByteArray(dataBytes, 0, dataBytes.size)
                if (bitmap != null) {
                    val origW = bitmap.width
                    val origH = bitmap.height
                    val startX = (crop.l * origW).toInt().coerceIn(0, origW - 1)
                    val startY = (crop.t * origH).toInt().coerceIn(0, origH - 1)
                    val cropW = ((1f - crop.l - crop.r) * origW).toInt().coerceIn(1, origW - startX)
                    val cropH = ((1f - crop.t - crop.b) * origH).toInt().coerceIn(1, origH - startY)
                    val cropped = android.graphics.Bitmap.createBitmap(bitmap, startX, startY, cropW, cropH)
                    tempFile.outputStream().use { out ->
                        cropped.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                    }
                    tempImageCache[cacheKey] = tempFile
                    return tempFile
                }
            } catch (_: Throwable) {}
        }

        tempFile.outputStream().use { it.write(dataBytes) }
        tempImageCache[cacheKey] = tempFile
        return tempFile
    }

    private fun cleanTextRunString(raw: String): String {
        return raw
            .replace("\uF0A7", "") // Wingdings square bullet
            .replace("\uF0B7", "") // Symbol bullet
            .replace("\uF06C", "") // Wingdings circle bullet
            .replace("\uF0D8", "")
            .replace("\uF076", "")
            .replace(Regex("""^[\'`‘’-]\s*"""), "")
    }

    private var currentThemeColors: MutableMap<String, String>? = null

    private fun getThemeColors(): MutableMap<String, String> {
        var map = currentThemeColors
        if (map == null) {
            map = mutableMapOf()
            currentThemeColors = map
        }
        return map
    }

    private fun extractThemeColorScheme(slide: org.apache.poi.sl.usermodel.Slide<*, *>): Map<String, String> {
        val map = mutableMapOf<String, String>()
        if (slide !is XSLFSlide) return map
        try {
            val theme = try { slide.theme } catch (_: Throwable) { null }
                ?: try { slide.slideLayout?.slideMaster?.theme } catch (_: Throwable) { null }
            if (theme != null) {
                val ctTheme = getXmlObjectReflection(theme)
                if (ctTheme != null) {
                    val themeElements = try { ctTheme.javaClass.getMethod("getThemeElements").invoke(ctTheme) } catch (_: Throwable) { null }
                    val clrScheme = try { themeElements?.javaClass?.getMethod("getClrScheme")?.invoke(themeElements) } catch (_: Throwable) { null }
                    if (clrScheme != null) {
                        val methods = listOf(
                            "getDk1", "getLt1", "getDk2", "getLt2",
                            "getAccent1", "getAccent2", "getAccent3",
                            "getAccent4", "getAccent5", "getAccent6",
                            "getHlink", "getFolHlink"
                        )
                        for (mName in methods) {
                            try {
                                val colorObj = clrScheme.javaClass.getMethod(mName).invoke(clrScheme)
                                val hex = extractColorFromSolidFill(colorObj)
                                if (hex != null) {
                                    val key = mName.removePrefix("get").lowercase()
                                    map[key] = hex
                                }
                            } catch (_: Throwable) {}
                        }
                    }
                }
            }
        } catch (_: Throwable) {}
        return map
    }

    private fun resolveSchemeColor(schemeName: String): String? {
        val s = schemeName.lowercase()
        for ((key, hex) in getThemeColors()) {
            if (s.contains(key)) return hex
        }
        return when {
            s.contains("accent1") -> "#1E40AF" // Blue
            s.contains("accent2") -> "#EA580C" // Orange
            s.contains("accent3") -> "#0D9488" // Teal
            s.contains("accent4") -> "#7C3AED" // Purple
            s.contains("accent5") -> "#16A34A" // Green
            s.contains("accent6") -> "#E11D48" // Rose/Red
            s.contains("tx1") || s.contains("dk1") -> "#0F172A" // Dark slate
            s.contains("tx2") || s.contains("dk2") -> "#334155" // Slate
            s.contains("bg1") || s.contains("lt1") -> "#FFFFFF"
            s.contains("bg2") || s.contains("lt2") -> "#F8FAFC"
            s.contains("hlink") -> "#2563EB"
            else -> null
        }
    }

    /**
     * Reads DrawingML alpha transforms (`a:alpha`, `a:alphaMod`, `a:alphaModFix`,
     * `a:alphaOff` children of a color element) and returns the combined opacity
     * fraction 0..1. Missing = opaque. Ignoring this painted 15%-wash fills solid.
     */
    private fun extractColorAlphaFraction(colorObj: Any?): Float {
        if (colorObj == null) return 1f
        return try {
            val kids: List<*> = try {
                colorObj.javaClass.getMethod("getAlphaArray").invoke(colorObj) as? Array<*> as? List<*>
                    ?: (colorObj.javaClass.getMethod("getAlphaList").invoke(colorObj) as? List<*>)
            } catch (_: Throwable) {
                try { colorObj.javaClass.getMethod("getAlphaList").invoke(colorObj) as? List<*> } catch (_: Throwable) { null }
            } ?: return combinedAlphaFromMods(colorObj, 1f)
            var alpha = 1f
            for (kid in kids) {
                if (kid == null) continue
                val name = kid.javaClass.simpleName.lowercase()
                val amt = readFixedPercent(kid) ?: if (name.contains("modfix")) 100000L else continue
                alpha = when {
                    name.contains("alphaoff") -> (alpha + amt.toFloat() / 100000f).coerceIn(0f, 1f)
                    name.startsWith("alpha") && !name.contains("mod") -> (amt.toFloat() / 100000f).coerceIn(0f, 1f)
                    else -> (alpha * amt.toFloat() / 100000f).coerceIn(0f, 1f)
                }
            }
            // Reflective getters miss some bean shapes; fall back to raw XML scan.
            if (alpha >= 1f) combinedAlphaFromMods(colorObj, alpha) else alpha
        } catch (_: Throwable) { 1f }
    }

    private fun readFixedPercent(obj: Any): Long? {
        return try {
            val v = obj.javaClass.getMethod("getVal").invoke(obj) ?: return null
            when (v) {
                is Number -> v.toLong()
                else -> v.toString().toLongOrNull()
            }
        } catch (_: Throwable) { null }
    }

    private fun combinedAlphaFromMods(colorObj: Any?, base: Float): Float {
        // Last-resort regex over the color element XML (mirrors extractBlipCrop approach).
        return try {
            val xmlStr = colorObj.toString()
            var alpha = base
            val aAbs = Regex("""<[^>:/]*:?alpha[ >][^>]*val=["'](\d+)["']""").find(xmlStr)?.groupValues?.get(1)?.toLongOrNull()
            if (aAbs != null) alpha = (aAbs.toFloat() / 100000f).coerceIn(0f, 1f)
            for (m in Regex("""<[^>:/]*:?alphaModFix[^>]*amt=["'](\d+)["']""").findAll(xmlStr)) {
                alpha *= ((m.groupValues[1].toLongOrNull() ?: 100000L).toFloat() / 100000f)
            }
            for (m in Regex("""<[^>:/]*:?alphaMod[ >][^>]*amt=["'](\d+)["']""").findAll(xmlStr)) {
                alpha *= ((m.groupValues[1].toLongOrNull() ?: 100000L).toFloat() / 100000f)
            }
            alpha.coerceIn(0f, 1f)
        } catch (_: Throwable) { base }
    }

    private fun withAlpha(hexRgb: String, colorObj: Any?): String {
        val a = extractColorAlphaFraction(colorObj)
        if (a >= 0.999f) return hexRgb
        val ai = (a * 255f).toInt().coerceIn(0, 255)
        return "#" + String.format("%02X", ai) + hexRgb.removePrefix("#")
    }

    private fun extractColorFromSolidFill(solidFill: Any?): String? {
        if (solidFill == null) return null
        try {
            val srgb = try { solidFill.javaClass.getMethod("getSrgbClr").invoke(solidFill) } catch (_: Throwable) { null }
            if (srgb != null) {
                val hexBytes = try { srgb.javaClass.getMethod("getVal").invoke(srgb) as? ByteArray } catch (_: Throwable) { null }
                val hex = hexBytes?.joinToString("") { String.format("%02X", it) }
                if (!hex.isNullOrBlank()) return withAlpha("#$hex", srgb)
            }
            val schemeClr = try { solidFill.javaClass.getMethod("getSchemeClr").invoke(solidFill) } catch (_: Throwable) { null }
            if (schemeClr != null) {
                val valObj = try { schemeClr.javaClass.getMethod("getVal").invoke(schemeClr) } catch (_: Throwable) { null }
                val valStr = valObj?.toString() ?: ""
                val resolved = resolveSchemeColor(valStr)
                if (resolved != null) return withAlpha(resolved, schemeClr)
            }
            val sysClr = try { solidFill.javaClass.getMethod("getSysClr").invoke(solidFill) } catch (_: Throwable) { null }
            if (sysClr != null) {
                val lastClrBytes = try { sysClr.javaClass.getMethod("getLastClr").invoke(sysClr) as? ByteArray } catch (_: Throwable) { null }
                val hex = lastClrBytes?.joinToString("") { String.format("%02X", it) }
                if (!hex.isNullOrBlank()) return withAlpha("#$hex", sysClr)
            }
            val prstClr = try { solidFill.javaClass.getMethod("getPrstClr").invoke(solidFill) } catch (_: Throwable) { null }
            if (prstClr != null) {
                val valObj = try { prstClr.javaClass.getMethod("getVal").invoke(prstClr)?.toString()?.lowercase() } catch (_: Throwable) { null }
                if (valObj != null) {
                    when (valObj) {
                        "white" -> return "#FFFFFF"
                        "black" -> return "#000000"
                        "gray", "grey" -> return "#808080"
                        "lightgray", "lightgrey" -> return "#D3D3D3"
                        "darkgray", "darkgrey" -> return "#A9A9A9"
                        "blue" -> return "#0000FF"
                        "red" -> return "#FF0000"
                        "green" -> return "#008000"
                        "yellow" -> return "#FFFF00"
                    }
                }
            }
        } catch (_: Throwable) {}
        return null
    }

    private fun extractBgFromSlideObject(slideObj: Any): String? {
        try {
            val ctSlide = getXmlObjectReflection(slideObj) ?: return null
            val cSld = try { ctSlide.javaClass.getMethod("getCSld").invoke(ctSlide) } catch (_: Throwable) { null } ?: return null
            val bg = try { cSld.javaClass.getMethod("getBg").invoke(cSld) } catch (_: Throwable) { null } ?: return null

            val bgPr = try { bg.javaClass.getMethod("getBgPr").invoke(bg) } catch (_: Throwable) { null }
            if (bgPr != null) {
                val solidFill = try { bgPr.javaClass.getMethod("getSolidFill").invoke(bgPr) } catch (_: Throwable) { null }
                if (solidFill != null) {
                    val color = extractColorFromSolidFill(solidFill)
                    if (color != null) return color
                }
                val gradFill = try { bgPr.javaClass.getMethod("getGradFill").invoke(bgPr) } catch (_: Throwable) { null }
                if (gradFill != null && gradFill is org.apache.xmlbeans.XmlObject) {
                    val gsLst = try { gradFill.javaClass.getMethod("getGsLst").invoke(gradFill) } catch (_: Throwable) { null }
                    if (gsLst != null && gsLst is org.apache.xmlbeans.XmlObject) {
                        val gsArray = try { gsLst.selectChildren(javax.xml.namespace.QName("http://schemas.openxmlformats.org/drawingml/2006/main", "gs")) } catch (_: Throwable) { null }
                        if (gsArray != null && gsArray.isNotEmpty()) {
                            val firstGs = gsArray[0]
                            val solidFill2 = try { firstGs.javaClass.getMethod("getSolidFill").invoke(firstGs) } catch (_: Throwable) { null }
                            if (solidFill2 != null) {
                                val color = extractColorFromSolidFill(solidFill2)
                                if (color != null) return color
                            }
                        }
                    }
                }
            }

            val bgRef = try { bg.javaClass.getMethod("getBgRef").invoke(bg) } catch (_: Throwable) { null }
            if (bgRef != null) {
                val schemeClr = try { bgRef.javaClass.getMethod("getSchemeClr").invoke(bgRef) } catch (_: Throwable) { null }
                if (schemeClr != null) {
                    val valObj = try { schemeClr.javaClass.getMethod("getVal").invoke(schemeClr) } catch (_: Throwable) { null }
                    val resolved = resolveSchemeColor(valObj?.toString() ?: "")
                    if (resolved != null) return resolved
                }
                val idx = try { bgRef.javaClass.getMethod("getVal").invoke(bgRef) } catch (_: Throwable) { null }
                if (idx is Int && idx > 0) {
                    val themeColors = getThemeColors()
                    val themeColorKeys = listOf("lt1", "dk1", "lt2", "dk2", "accent1", "accent2", "accent3", "accent4", "accent5", "accent6", "hlink", "folHlink")
                    val keyIndex = idx / 100 - 1
                    if (keyIndex >= 0 && keyIndex < themeColorKeys.size) {
                        return themeColors[themeColorKeys[keyIndex]]
                    }
                }
            }
        } catch (_: Throwable) {}
        return null
    }

    /**
     * Safely reads slide background color in hex from XMLBeans without touching java.awt.Color.
     * Checks slide, then slide layout, then slide master.
     */
    private fun getSlideBgColorHex(slide: org.apache.poi.sl.usermodel.Slide<*, *>): String? {
        if (slide !is XSLFSlide) return null
        val directBg = extractBgFromSlideObject(slide)
        if (directBg != null) return directBg

        try {
            val layout = slide.slideLayout
            if (layout != null) {
                val layoutBg = extractBgFromSlideObject(layout)
                if (layoutBg != null) return layoutBg
            }
        } catch (_: Throwable) {}

        try {
            val master = slide.slideLayout?.slideMaster
            if (master != null) {
                val masterBg = extractBgFromSlideObject(master)
                if (masterBg != null) return masterBg
            }
        } catch (_: Throwable) {}

        return null
    }

    /**
     * Safely extracts text run color without touching java.awt.Color.
     */
    private fun extractTextRunColorHex(run: org.apache.poi.sl.usermodel.TextRun): String? {
        if (run is XSLFTextRun) {
            try {
                val xmlRun = getXmlObjectReflection(run) ?: return null
                val rPr = try { xmlRun.javaClass.getMethod("getRPr").invoke(xmlRun) } catch (t: Throwable) { null } ?: return null
                val solidFill = try { rPr.javaClass.getMethod("getSolidFill").invoke(rPr) } catch (t: Throwable) { null } ?: return null
                return extractColorFromSolidFill(solidFill)
            } catch (t: Throwable) {
                // Ignore
            }
        }
        return null
    }

    /**
     * Extracts typeface name from text run properties or XML latin tag.
     * Theme references (`+mj-lt`/`+mn-lt`) are resolved against the active font
     * scheme rather than discarded, which is what previously forced every themed
     * deck to fall back to the system sans-serif.
     */
    private fun extractRunTypeface(r: org.apache.poi.sl.usermodel.TextRun, themeFonts: ThemeFontScheme = ThemeFontScheme()): String? {
        fun clean(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            if (raw.startsWith("org.apache.poi") || raw.startsWith("org.apache.xmlbeans")) return null
            return themeFonts.resolve(raw)
        }
        clean(try { r.fontFamily } catch (_: Throwable) { null })?.let { return it }
        if (r is XSLFTextRun) {
            try {
                val xmlRun = getXmlObjectReflection(r)
                val rPr = try { xmlRun?.javaClass?.getMethod("getRPr")?.invoke(xmlRun) } catch (_: Throwable) { null }
                if (rPr != null) {
                    val latin = try { rPr.javaClass.getMethod("getLatin").invoke(rPr) } catch (_: Throwable) { null }
                    val typeface = try { latin?.javaClass?.getMethod("getTypeface")?.invoke(latin) as? String } catch (_: Throwable) { null }
                    clean(typeface)?.let { return it }
                }
            } catch (_: Throwable) {}
        }
        return null
    }

    /**
     * Extracts shape preset geometry (ellipse, roundRect, hexagon, etc.), border outline, and fill color.
     * Supports solidFill, gradFill, and theme style fillRef (<p:style>).
     */
    private fun extractShapeGeometryAndBorder(shape: Any): Triple<ShapeGeometryType, ShapeBorder?, String?> {
        var geometry = ShapeGeometryType.RECTANGLE
        var border: ShapeBorder? = null
        var bgColor: String? = null

        try {
            // 1. POI shape type
            if (shape is org.apache.poi.sl.usermodel.SimpleShape<*, *>) {
                val st = try { shape.shapeType } catch (_: Throwable) { null }
                if (st != null) {
                    val stName = st.name.lowercase()
                    if (stName.contains("ellipse") || stName.contains("oval") || stName.contains("circle")) {
                        geometry = ShapeGeometryType.ELLIPSE
                    } else if (stName.contains("round") && stName.contains("rect")) {
                        geometry = ShapeGeometryType.ROUNDED_RECTANGLE
                    } else if (stName.contains("hexagon")) {
                        geometry = ShapeGeometryType.HEXAGON
                    } else if (stName.contains("triangle")) {
                        geometry = ShapeGeometryType.TRIANGLE
                    } else if (stName.contains("diamond")) {
                        geometry = ShapeGeometryType.DIAMOND
                    } else if (stName.contains("chevron")) {
                        geometry = ShapeGeometryType.CHEVRON
                    } else if (stName.contains("star")) {
                        geometry = ShapeGeometryType.STAR
                    } else if (stName.contains("pentagon")) {
                        geometry = ShapeGeometryType.PENTAGON
                    } else if (stName.contains("arrow")) {
                        geometry = ShapeGeometryType.RIGHT_ARROW
                    } else if (stName.contains("callout") || stName.contains("balloon")) {
                        geometry = ShapeGeometryType.CALLOUT
                    } else if (stName.contains("parallelogram")) {
                        geometry = ShapeGeometryType.PARALLELOGRAM
                    } else if (stName.contains("line") || stName.contains("connector")) {
                        geometry = ShapeGeometryType.LINE
                    }
                }
            }

            // 2. XML SpPr
            val xml = getXmlObjectReflection(shape)
            if (xml != null) {
                val spPr = try { xml.javaClass.getMethod("getSpPr").invoke(xml) } catch (_: Throwable) { null }
                if (spPr != null) {
                    // Check prstGeom
                    val prstGeom = try { spPr.javaClass.getMethod("getPrstGeom").invoke(spPr) } catch (_: Throwable) { null }
                    if (prstGeom != null) {
                        val prst = try { prstGeom.javaClass.getMethod("getPrst").invoke(prstGeom)?.toString()?.lowercase() } catch (_: Throwable) { null }
                        if (prst != null) {
                            if (prst.contains("ellipse") || prst.contains("oval") || prst.contains("circle")) {
                                geometry = ShapeGeometryType.ELLIPSE
                            } else if (prst.contains("roundrect")) {
                                geometry = ShapeGeometryType.ROUNDED_RECTANGLE
                            } else if (prst.contains("hexagon")) {
                                geometry = ShapeGeometryType.HEXAGON
                            } else if (prst.contains("triangle")) {
                                geometry = ShapeGeometryType.TRIANGLE
                            } else if (prst.contains("diamond")) {
                                geometry = ShapeGeometryType.DIAMOND
                            } else if (prst.contains("chevron")) {
                                geometry = ShapeGeometryType.CHEVRON
                            } else if (prst.contains("star")) {
                                geometry = ShapeGeometryType.STAR
                            } else if (prst.contains("pentagon")) {
                                geometry = ShapeGeometryType.PENTAGON
                            } else if (prst.contains("arrow")) {
                                geometry = ShapeGeometryType.RIGHT_ARROW
                            } else if (prst.contains("callout") || prst.contains("wedge")) {
                                geometry = ShapeGeometryType.CALLOUT
                            } else if (prst.contains("parallelogram")) {
                                geometry = ShapeGeometryType.PARALLELOGRAM
                            } else if (prst.contains("line") || prst.contains("connector")) {
                                geometry = ShapeGeometryType.LINE
                            }
                        }
                    }

                    // Check background fill: solidFill
                    val solidFill = try { spPr.javaClass.getMethod("getSolidFill").invoke(spPr) } catch (_: Throwable) { null }
                    if (solidFill != null) {
                        bgColor = extractColorFromSolidFill(solidFill)
                    }

                    // Check gradFill (gradient fill)
                    if (bgColor == null) {
                        val gradFill = try { spPr.javaClass.getMethod("getGradFill").invoke(spPr) } catch (_: Throwable) { null }
                        if (gradFill != null && gradFill is org.apache.xmlbeans.XmlObject) {
                            val gsLst = try { gradFill.javaClass.getMethod("getGsLst").invoke(gradFill) } catch (_: Throwable) { null }
                            if (gsLst is org.apache.xmlbeans.XmlObject) {
                                val gsArray = try { gsLst.selectChildren(javax.xml.namespace.QName("http://schemas.openxmlformats.org/drawingml/2006/main", "gs")) } catch (_: Throwable) { null }
                                if (gsArray != null && gsArray.isNotEmpty()) {
                                    val firstGs = gsArray[0]
                                    val sf = try { firstGs.javaClass.getMethod("getSolidFill").invoke(firstGs) } catch (_: Throwable) { null }
                                    if (sf != null) bgColor = extractColorFromSolidFill(sf)
                                }
                            }
                        }
                    }

                    // Check line outline: ln
                    val ln = try { spPr.javaClass.getMethod("getLn").invoke(spPr) } catch (_: Throwable) { null }
                    if (ln != null) {
                        val noFill = try { ln.javaClass.getMethod("getNoFill").invoke(ln) } catch (_: Throwable) { null }
                        val lnFill = try { ln.javaClass.getMethod("getSolidFill").invoke(ln) } catch (_: Throwable) { null }
                        val lnColor = if (lnFill != null) extractColorFromSolidFill(lnFill) else null
                        val lnW = extractLongAttr(ln, "getW")
                        val widthDp = if (lnW != null && lnW > 0) (lnW.toFloat() / 12700f).coerceIn(0.5f, 4f) else 0.75f
                        if (noFill == null && lnColor != null) {
                            border = ShapeBorder(strokeColorHex = lnColor, strokeWidthDp = widthDp)
                        } else if (geometry == ShapeGeometryType.ELLIPSE && noFill == null) {
                            val strokeHex = lnColor ?: resolveSchemeColor("tx1") ?: "#334155"
                            border = ShapeBorder(strokeColorHex = strokeHex, strokeWidthDp = 0.75f)
                        }
                    } else if (geometry == ShapeGeometryType.ELLIPSE) {
                        val strokeHex = resolveSchemeColor("tx1") ?: "#334155"
                        border = ShapeBorder(strokeColorHex = strokeHex, strokeWidthDp = 0.75f)
                    }
                }

                // 3. Check shape style (<p:style><a:fillRef> & <a:lnRef>) for theme accents
                val style = try { xml.javaClass.getMethod("getStyle").invoke(xml) } catch (_: Throwable) { null }
                if (style != null) {
                    if (bgColor == null) {
                        val fillRef = try { style.javaClass.getMethod("getFillRef").invoke(style) } catch (_: Throwable) { null }
                        if (fillRef != null) {
                            val schemeClr = try { fillRef.javaClass.getMethod("getSchemeClr").invoke(fillRef) } catch (_: Throwable) { null }
                            if (schemeClr != null) {
                                val valObj = try { schemeClr.javaClass.getMethod("getVal").invoke(schemeClr) } catch (_: Throwable) { null }
                                bgColor = resolveSchemeColor(valObj?.toString() ?: "")
                            }
                            if (bgColor == null) {
                                val srgb = try { fillRef.javaClass.getMethod("getSrgbClr").invoke(fillRef) } catch (_: Throwable) { null }
                                if (srgb != null) {
                                    val hexBytes = try { srgb.javaClass.getMethod("getVal").invoke(srgb) as? ByteArray } catch (_: Throwable) { null }
                                    val hex = hexBytes?.joinToString("") { String.format("%02X", it) }
                                    if (!hex.isNullOrBlank()) bgColor = "#$hex"
                                }
                            }
                            if (bgColor == null) {
                                val idx = try { fillRef.javaClass.getMethod("getIdx").invoke(fillRef) as? Number } catch (_: Throwable) { null }
                                if (idx != null && idx.toInt() > 0) {
                                    bgColor = resolveSchemeColor("accent1")
                                }
                            }
                        }
                    }
                    if (border == null) {
                        val lnRef = try { style.javaClass.getMethod("getLnRef").invoke(style) } catch (_: Throwable) { null }
                        if (lnRef != null) {
                            val schemeClr = try { lnRef.javaClass.getMethod("getSchemeClr").invoke(lnRef) } catch (_: Throwable) { null }
                            val lnColor = if (schemeClr != null) {
                                val valObj = try { schemeClr.javaClass.getMethod("getVal").invoke(schemeClr) } catch (_: Throwable) { null }
                                resolveSchemeColor(valObj?.toString() ?: "")
                            } else null
                            if (lnColor != null) {
                                border = ShapeBorder(strokeColorHex = lnColor, strokeWidthDp = 1f)
                            }
                        }
                    }
                }
            }

            // No invented fills: a geometric preset with no authored fill/line stays
            // transparent (border-only handled by renderer). Inventing accent1 blue
            // is what made every picture-filled/decorative shape render as a crude blob.
            // Also detect custGeom so custom geometry is not silently downgraded to RECTANGLE.
            if (geometry == ShapeGeometryType.RECTANGLE) {
                try {
                    val spPr = try { xml?.javaClass?.getMethod("getSpPr")?.invoke(xml) } catch (_: Throwable) { null }
                    val custGeom = try { spPr?.javaClass?.getMethod("getCustGeom")?.invoke(spPr) } catch (_: Throwable) { null }
                    if (custGeom != null) {
                        // Custom geometry path present — keep RECTANGLE box but mark border
                        // so renderer does not treat it as a plain missing-geometry text box.
                        if (bgColor == null && border == null) {
                            border = ShapeBorder(
                                strokeColorHex = resolveSchemeColor("tx2") ?: "#64748B",
                                strokeWidthDp = 1f
                            )
                        }
                    }
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}

        return Triple(geometry, border, bgColor)
    }

    /**
     * Extracts rotation in degrees (0..359) from shape XML xfrm.getRot().
     */
    /** `<a:xfrm flipH="1">` — images had no flip support, so mirrored artwork rendered unmirrored. */
    private fun extractXfrmFlipH(shape: Any): Boolean {
        val xfrm = shapeXfrm(shape) ?: return false
        return try { xfrm.javaClass.getMethod("getFlipH").invoke(xfrm) as? Boolean ?: false }
        catch (_: Throwable) { false }
    }

    /** `<a:xfrm flipV="1">`. */
    private fun extractXfrmFlipV(shape: Any): Boolean {
        val xfrm = shapeXfrm(shape) ?: return false
        return try { xfrm.javaClass.getMethod("getFlipV").invoke(xfrm) as? Boolean ?: false }
        catch (_: Throwable) { false }
    }

    /** The `<a:xfrm>` of a shape, group or graphic frame. */
    private fun shapeXfrm(shape: Any): Any? {
        return try {
            val xml = getXmlObjectReflection(shape) ?: return null
            tryGetXfrm(xml, "getSpPr")
                ?: tryGetXfrm(xml, "getGrpSpPr")
                ?: try { xml.javaClass.getMethod("getXfrm").invoke(xml) } catch (_: Throwable) { null }
        } catch (_: Throwable) { null }
    }

    private fun extractShapeRotationDegrees(shape: Any): Float {
        try {
            val xml = getXmlObjectReflection(shape) ?: return 0f
            val xfrm = tryGetXfrm(xml, "getSpPr")
                ?: tryGetXfrm(xml, "getGrpSpPr")
                ?: try { xml.javaClass.getMethod("getXfrm").invoke(xml) } catch (_: Throwable) { null }
            if (xfrm != null) {
                val rot = try { xfrm.javaClass.getMethod("getRot").invoke(xfrm) } catch (_: Throwable) { null }
                val rotVal = extractLongValue(rot)
                if (rotVal != null && rotVal != 0L) {
                    return ((rotVal / 60000f) % 360f + 360f) % 360f
                }
            }
        } catch (_: Throwable) {}
        return 0f
    }

    private fun extractParagraphRunsWithLineBreaks(
        p: org.apache.poi.sl.usermodel.TextParagraph<*, *, *>,
        isTitle: Boolean,
        bulletLevel: Int = 0,
        ownerShape: org.apache.poi.xslf.usermodel.XSLFTextShape? = null,
        ownerSlide: org.apache.poi.xslf.usermodel.XSLFSlide? = null,
        ownerPpt: org.apache.poi.xslf.usermodel.XMLSlideShow? = null,
        themeFonts: ThemeFontScheme = ThemeFontScheme()
    ): List<PptxTextRun> {
        val runs = mutableListOf<PptxTextRun>()
        val pRuns: List<org.apache.poi.sl.usermodel.TextRun> = try { p.textRuns } catch (t: Throwable) { emptyList() }

        /**
         * Effective properties for a run: explicit `a:rPr` first, then the full
         * OOXML inheritance chain. POI returns null for an unset `sz`, which is
         * the normal case for text inherited from a layout, so the resolved value
         * is what must drive the rendered size.
         */
        fun styleFor(r: org.apache.poi.sl.usermodel.TextRun): ResolvedRunStyle {
            val resolved = PptxStyleResolver.resolveRunStyle(
                run = r as? XSLFTextRun,
                shape = ownerShape,
                slide = ownerSlide,
                ppt = ownerPpt,
                themeFonts = themeFonts,
                isTitle = isTitle,
                level = bulletLevel
            )
            val size = resolved.fontSizePt
                ?: try { r.fontSize?.toFloat() } catch (_: Throwable) { null }
            return resolved.copy(fontSizePt = size)
        }
        val pText = try { (p as? XSLFTextParagraph)?.text ?: pRuns.joinToString("") { it.rawText ?: "" } } catch (t: Throwable) { "" }

        // Check if paragraph XML contains <a:br> line breaks
        val xmlPara = getXmlObjectReflection(p)
        val domNode = try {
            val method = xmlPara?.javaClass?.getMethod("getDomNode")
            method?.invoke(xmlPara) as? org.w3c.dom.Node
        } catch (_: Throwable) { null }

        if (domNode != null) {
            val childNodes = domNode.childNodes
            var runIdx = 0
            for (i in 0 until childNodes.length) {
                val child = childNodes.item(i) ?: continue
                val nodeName = child.nodeName.lowercase()
                if (nodeName == "a:br" || nodeName == "br") {
                    if (runs.isNotEmpty()) {
                        val last = runs.removeAt(runs.size - 1)
                        runs.add(last.copy(text = last.text + "\n"))
                    } else {
                        // A leading <a:br> has no run to inherit from; size it from the
                        // first run in the paragraph, or the built-in default.
                        val brSize = pRuns.firstOrNull()?.let { styleFor(it).fontSizePt }
                        runs.add(PptxTextRun(text = "\n", isBold = isTitle, fontSizePt = brSize ?: if (isTitle) 24f else 14f))
                    }
                } else if (nodeName == "a:r" || nodeName == "r") {
                    if (runIdx < pRuns.size) {
                        val r = pRuns[runIdx++]
                        var rText = try { r.rawText ?: "" } catch (t: Throwable) { "" }
                        if (rText.isBlank()) {
                            rText = try {
                                val method = r.javaClass.getMethod("getText")
                                val t = method.invoke(r) as? String
                                if (t != null && !t.startsWith("org.apache.poi") && !t.startsWith("org.apache.xmlbeans")) t else ""
                            } catch (t: Throwable) { "" }
                        }
                        if (rText.startsWith("org.apache.poi") || rText.startsWith("org.apache.xmlbeans") || (rText.startsWith("<") && rText.endsWith(">"))) {
                            continue
                        }
                        rText = cleanTextRunString(rText)
                        if (rText.isNotEmpty()) {
                            // Resolve through the full OOXML inheritance chain
                            // (a:rPr -> a:defRPr -> shape/layout/master styles), exactly
                            // like the pRuns fallback below. POI alone returns null for
                            // inherited sz/b/i/u and drops +mj-lt/+mn-lt theme fonts, so
                            // reading them raw here produced hardcoded-size text that
                            // overflowed its box (clipped "…" / overlapping shapes).
                            val st = styleFor(r)
                            val isBold = st.isBold ?: try { r.isBold } catch (t: Throwable) { isTitle }
                            val isItalic = st.isItalic ?: try { r.isItalic } catch (t: Throwable) { false }
                            val isUnderline = st.isUnderline ?: try { r.isUnderlined } catch (t: Throwable) { false }
                            val colorHex = extractTextRunColorHex(r)
                            val fontSizePt = st.fontSizePt ?: (if (isTitle) 24f else 14f)
                            val family = st.typeface ?: extractRunTypeface(r, themeFonts)
                            runs.add(PptxTextRun(rText, isBold, isItalic, isUnderline, colorHex, fontSizePt, family))
                        }
                    }
                }
            }
        }

        // If runs is still empty, parse from pRuns directly
        if (runs.isEmpty()) {
            for (r in pRuns) {
                var rText = try { r.rawText ?: "" } catch (t: Throwable) { "" }
                if (rText.isBlank()) {
                    rText = try {
                        val method = r.javaClass.getMethod("getText")
                        val t = method.invoke(r) as? String
                        if (t != null && !t.startsWith("org.apache.poi") && !t.startsWith("org.apache.xmlbeans")) t else ""
                    } catch (t: Throwable) { "" }
                }
                if (rText.startsWith("org.apache.poi") || rText.startsWith("org.apache.xmlbeans") || (rText.startsWith("<") && rText.endsWith(">"))) {
                    continue
                }
                rText = cleanTextRunString(rText)
                if (rText.isNotEmpty()) {
                    val st = styleFor(r)
                    val isBold = st.isBold ?: try { r.isBold } catch (t: Throwable) { isTitle }
                    val isItalic = st.isItalic ?: false
                    val isUnderline = st.isUnderline ?: false
                    val colorHex = extractTextRunColorHex(r)
                    val fontSizePt = st.fontSizePt ?: (if (isTitle) 24f else 14f)
                    val family = st.typeface ?: extractRunTypeface(r)
                    runs.add(PptxTextRun(rText, isBold, isItalic, isUnderline, colorHex, fontSizePt, family))
                }
            }
        }

        // Final fallback if runs is empty but paragraph text is non-empty
        if (runs.isEmpty()) {
            val cleaned = cleanTextRunString(pText)
            if (cleaned.isNotBlank() &&
                !cleaned.startsWith("org.apache.poi") &&
                !cleaned.startsWith("org.apache.xmlbeans") &&
                !(cleaned.startsWith("<") && cleaned.endsWith(">"))
            ) {
                val fallbackSize = pRuns.firstOrNull()?.let { styleFor(it).fontSizePt }
                runs.add(PptxTextRun(text = cleaned, isBold = isTitle, fontSizePt = fallbackSize ?: (if (isTitle) 24f else 14f)))
            }
        }

        return runs
    }

    private fun setRunProperties(
        r: XSLFTextRun,
        textColorHex: String?,
        fontSizePt: Float,
        isBold: Boolean? = null,
        isItalic: Boolean? = null,
        isUnderline: Boolean? = null
    ) {
        try {
            r.fontSize = fontSizePt.toDouble()
            if (isBold != null) r.isBold = isBold
            if (isItalic != null) r.isItalic = isItalic
            if (isUnderline != null) r.isUnderlined = isUnderline
        } catch (t: Throwable) {}

        val xmlRun = getXmlObjectReflection(r) ?: return
        try {
            val rPr = try {
                xmlRun.javaClass.getMethod("getRPr").invoke(xmlRun)
                    ?: xmlRun.javaClass.getMethod("addNewRPr").invoke(xmlRun)
            } catch (t: Throwable) {
                try { xmlRun.javaClass.getMethod("addNewRPr").invoke(xmlRun) } catch (t2: Throwable) { null }
            }

            if (rPr != null) {
                if (isBold != null) {
                    try { rPr.javaClass.getMethod("setB", Boolean::class.javaPrimitiveType).invoke(rPr, isBold) } catch (_: Throwable) {}
                }
                if (isItalic != null) {
                    try { rPr.javaClass.getMethod("setI", Boolean::class.javaPrimitiveType).invoke(rPr, isItalic) } catch (_: Throwable) {}
                }
                if (isUnderline != null) {
                    try {
                        val method = rPr.javaClass.methods.firstOrNull { it.name == "setU" && it.parameterTypes.size == 1 }
                        if (method != null) {
                            val paramType = method.parameterTypes[0]
                            val enumVal = if (paramType.isEnum) {
                                paramType.enumConstants.firstOrNull { it.toString().equals(if (isUnderline) "sng" else "none", ignoreCase = true) }
                            } else null
                            if (enumVal != null) {
                                method.invoke(rPr, enumVal)
                            }
                        }
                    } catch (_: Throwable) {}
                }
                if (fontSizePt > 0f) {
                    try {
                        rPr.javaClass.getMethod("setSz", Int::class.javaPrimitiveType).invoke(rPr, (fontSizePt * 100).toInt())
                    } catch (_: Throwable) {
                        try {
                            rPr.javaClass.getMethod("setSz", Long::class.javaPrimitiveType).invoke(rPr, (fontSizePt * 100).toLong())
                        } catch (_: Throwable) {}
                    }
                }
                if (textColorHex != null) {
                    try { rPr.javaClass.getMethod("unsetSolidFill").invoke(rPr) } catch (t: Throwable) {}
                    val solidFill = rPr.javaClass.getMethod("addNewSolidFill").invoke(rPr)
                    val srgbClr = solidFill.javaClass.getMethod("addNewSrgbClr").invoke(solidFill)
                    val color = android.graphics.Color.parseColor(textColorHex)
                    val rgbBytes = byteArrayOf(
                        ((color shr 16) and 0xFF).toByte(),
                        ((color shr 8) and 0xFF).toByte(),
                        (color and 0xFF).toByte()
                    )
                    srgbClr.javaClass.getMethod("setVal", ByteArray::class.java).invoke(srgbClr, rgbBytes)
                } else {
                    try { rPr.javaClass.getMethod("unsetSolidFill").invoke(rPr) } catch (t: Throwable) {}
                }
            }
        } catch (t: Throwable) {
            t.printStackTrace()
        }
    }

    private fun setSlideBgColorHex(slide: org.apache.poi.sl.usermodel.Slide<*, *>, colorHex: String) {
        if (slide is XSLFSlide) {
            try {
                val color = android.graphics.Color.parseColor(colorHex)
                val rgbBytes = byteArrayOf(
                    ((color shr 16) and 0xFF).toByte(),
                    ((color shr 8) and 0xFF).toByte(),
                    (color and 0xFF).toByte()
                )
                val ctSlide = getXmlObjectReflection(slide)
                if (ctSlide != null) {
                    val cSld = try {
                        ctSlide.javaClass.getMethod("getCSld").invoke(ctSlide)
                            ?: ctSlide.javaClass.getMethod("addNewCSld").invoke(ctSlide)
                    } catch (t: Throwable) {
                        try { ctSlide.javaClass.getMethod("addNewCSld").invoke(ctSlide) } catch (t2: Throwable) { null }
                    }
                    if (cSld != null) {
                        val bg = try {
                            cSld.javaClass.getMethod("getBg").invoke(cSld)
                                ?: cSld.javaClass.getMethod("addNewBg").invoke(cSld)
                        } catch (t: Throwable) {
                            try { cSld.javaClass.getMethod("addNewBg").invoke(cSld) } catch (t2: Throwable) { null }
                        }
                        if (bg != null) {
                            try {
                                val isSetBgPr = bg.javaClass.getMethod("isSetBgPr").invoke(bg) as Boolean
                                if (isSetBgPr) {
                                    val bgPr = bg.javaClass.getMethod("getBgPr").invoke(bg)
                                    if (bgPr != null) {
                                        val unsetMethods = listOf("unsetSolidFill", "unsetGradFill", "unsetBlipFill", "unsetPattFill", "unsetGrpFill")
                                        unsetMethods.forEach { m ->
                                            try { bgPr.javaClass.getMethod(m).invoke(bgPr) } catch (t: Throwable) {}
                                        }
                                    }
                                }
                            } catch (t: Throwable) {}
                            val bgPr = try {
                                bg.javaClass.getMethod("getBgPr").invoke(bg)
                                    ?: bg.javaClass.getMethod("addNewBgPr").invoke(bg)
                            } catch (t: Throwable) {
                                try { bg.javaClass.getMethod("addNewBgPr").invoke(bg) } catch (t2: Throwable) { null }
                            }
                            if (bgPr != null) {
                                val solidFill = bgPr.javaClass.getMethod("addNewSolidFill").invoke(bgPr)
                                val srgbClr = solidFill.javaClass.getMethod("addNewSrgbClr").invoke(solidFill)
                                srgbClr.javaClass.getMethod("setVal", ByteArray::class.java).invoke(srgbClr, rgbBytes)
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                t.printStackTrace()
            }
        }
    }

    /**
     * Extracts slide dimensions in EMUs without calling ppt.getPageSize() (which returns java.awt.Dimension).
     */
    private fun getSlideDimensionsEmu(ppt: org.apache.poi.sl.usermodel.SlideShow<*, *>): Pair<Long, Long> {
        if (ppt is XMLSlideShow) {
            try {
                val ctPresentation = getXmlObjectReflection(ppt)
                    ?: try { ppt.javaClass.getMethod("getCTPresentation").invoke(ppt) } catch (t: Throwable) { null }
                if (ctPresentation != null) {
                    val sldSz = ctPresentation.javaClass.getMethod("getSldSz").invoke(ctPresentation)
                    if (sldSz != null) {
                        val cx = (sldSz.javaClass.getMethod("getCx").invoke(sldSz) as? Number)?.toLong() ?: 9144000L
                        val cy = (sldSz.javaClass.getMethod("getCy").invoke(sldSz) as? Number)?.toLong() ?: 5143500L
                        return Pair(cx, cy)
                    }
                }
            } catch (t: Throwable) {
                // Fall back to standard 16:9 widescreen in EMUs (10 inches x 5.625 inches)
            }
        }
        // Default: 9144000 x 5143500 (10 x 5.625 in = 16:9 standard PPTX)
        return Pair(9144000L, 5143500L)
    }

    private fun parseAllSlides(ppt: org.apache.poi.sl.usermodel.SlideShow<*, *>): List<PptxSlide> {
        val (slideWidthEmu, slideHeightEmu) = getSlideDimensionsEmu(ppt)
        val slideAspectRatio = if (slideHeightEmu > 0) slideWidthEmu.toFloat() / slideHeightEmu.toFloat() else (16f / 9f)
        val slideWidthPt = if (slideWidthEmu > 0) (slideWidthEmu / 12700f) else 960f
        val slideHeightPt = if (slideHeightEmu > 0) (slideHeightEmu / 12700f) else 540f
        val slides = mutableListOf<PptxSlide>()

        getThemeColors().clear()
        val themeFonts = PptxStyleResolver.extractThemeFontScheme(
            ppt as? XMLSlideShow, ppt.slides.firstOrNull() as? XSLFSlide
        )
        if (ppt.slides.isNotEmpty()) {
            getThemeColors().putAll(extractThemeColorScheme(ppt.slides[0]))
        }

        for ((index, slide) in ppt.slides.withIndex()) {
            val textShapes = mutableListOf<PptxTextShape>()
            val images = mutableListOf<PptxImage>()
            var backgroundImage: PptxImage? = null
            val bgColorHex = getSlideBgColorHex(slide)

            // Extract Slide Background Picture if present (slide -> layout -> master)
            try {
                if (slide is XSLFSlide) {
                    val candidateSlides = listOfNotNull(slide, slide.slideLayout, slide.slideLayout?.slideMaster)
                    for (candidate in candidateSlides) {
                        val ctSlide = getXmlObjectReflection(candidate)
                        if (ctSlide != null) {
                            val cSld = try { ctSlide.javaClass.getMethod("getCSld").invoke(ctSlide) } catch (_: Throwable) { null }
                            val bg = try { cSld?.javaClass?.getMethod("getBg")?.invoke(cSld) } catch (_: Throwable) { null }
                            if (bg != null) {
                                val bgBlipId = extractBlipEmbedId(bg)
                                if (!bgBlipId.isNullOrBlank()) {
                                    val resolved = resolvePictureBytesFromBlipId(candidate, bgBlipId)
                                        ?: resolvePictureBytesFromBlipId(slide, bgBlipId)
                                    if (resolved != null) {
                                        val bgFile = savePicBytesToTempFile(index, resolved.first, resolved.second)
                                        backgroundImage = PptxImage(bgFile.absolutePath, 0f, 0f, 1f, 1f, id = "bg_$index", alphaFactor = extractBlipAlphaFactor(bg))
                                        break
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) { }

            // Extract Speaker Notes safely
            val speakerNotes: String? = try {
                val notesObj = try { slide.notes } catch (t: Throwable) { null }
                if (notesObj != null) {
                    val shapes = try { notesObj.shapes } catch (t: Throwable) { emptyList() }
                    var noteText: String? = null
                    for (sh in shapes) {
                        if (sh is org.apache.poi.sl.usermodel.TextShape<*, *>) {
                            val t = try { sh.text } catch (t2: Throwable) { null }
                            if (!t.isNullOrBlank()) {
                                noteText = t
                                break
                            }
                        }
                    }
                    noteText
                } else null
            } catch (t: Throwable) {
                null
            }

            var titleShape: PptxTextShape? = null
            var bodyCount = 0
            // Running Y cursor for text shapes whose anchor cannot be resolved from
            // the file. Stacking every such shape at one fixed rect overlapped real
            // content; flowing them below each other keeps all text visible.
            var fallbackTop = 0.05f

            // Helper function to recursively flatten group shapes and collect all shapes
            val allShapes = mutableListOf<org.apache.poi.sl.usermodel.Shape<*, *>>()
            fun collectShapes(shapeList: List<org.apache.poi.sl.usermodel.Shape<*, *>>, isMasterOrLayout: Boolean = false) {
                for (sh in shapeList) {
                    if (isMasterOrLayout && sh is org.apache.poi.sl.usermodel.SimpleShape<*, *> && sh.isPlaceholder) {
                        // Skip master/layout placeholders so placeholder prompt text doesn't render
                        continue
                    }
                    if (sh is org.apache.poi.sl.usermodel.GroupShape<*, *>) {
                        val nested = try { sh.shapes } catch (t: Throwable) { emptyList() }
                        collectShapes(nested, isMasterOrLayout)
                    } else {
                        allShapes.add(sh)
                    }
                }
            }
            val showMaster = try {
                if (slide is XSLFSlide) {
                    (slide.javaClass.getMethod("getDisplayMasterShapes").invoke(slide) as? Boolean) ?: true
                } else true
            } catch (_: Throwable) { true }
            if (showMaster && slide is XSLFSlide) {
                try {
                    val masterShapes = slide.slideLayout?.slideMaster?.shapes ?: emptyList()
                    collectShapes(masterShapes, isMasterOrLayout = true)
                } catch (_: Throwable) { }
                try {
                    val layoutShapes = slide.slideLayout?.shapes ?: emptyList()
                    collectShapes(layoutShapes, isMasterOrLayout = true)
                } catch (_: Throwable) { }
            }
            val rootShapes = try { slide.shapes } catch (t: Throwable) { emptyList() }
            collectShapes(rootShapes, isMasterOrLayout = false)

            // Z-order counter: shapes are processed in document order, which matches z-order
            // Use the index in allShapes as the z-order to ensure correct layering
            for ((shapeIndex, shape) in allShapes.withIndex()) {
                val shapeZOrder = shapeIndex
                try {
                    // 1. Picture handling with fill-type awareness.
                    // True <p:pic> -> standalone image. AutoShape <p:spPr><a:blipFill>
                    // (image-with-shapes background) -> image clipped to that shape's
                    // geometry, NOT a second crude rectangle + duplicate text box.
                    val picTriple = extractPictureDataFromShape(shape, slide)
                    val isTruePic = isTruePictureShape(shape)
                    val isShapeFillPic = !isTruePic && picTriple != null && hasSpPictureFill(shape)
                    // Pre-read geometry so picture-fill can reuse it for clipping.
                    val (earlyGeom, earlyBorder, earlyBg) = extractShapeGeometryAndBorder(shape)
                    // Custom outline for custGeom shapes (parsed lazily; regex scan only).
                    val earlyCustomPath = if (earlyGeom == ShapeGeometryType.RECTANGLE) extractCustomGeomPath(shape) else null
                    if (picTriple != null && picTriple.first.isNotEmpty()) {
                        val file = savePicBytesToTempFile(index, picTriple.first, picTriple.second, picTriple.third)
                        val bounds = getShapeNormalizedBounds(shape, slide, slideWidthEmu, slideHeightEmu)
                        if (bounds == null) {
                            android.util.Log.d("PptxParser", "slide $index: unresolved bounds for picture '${shape.shapeName}', skipping")
                            continue
                        }
                        val left = bounds[0]
                        val top = bounds[1]
                        val width = bounds[2]
                        val height = bounds[3]

                        val imageArea = width * height
                        val isBackground = imageArea >= 0.85f && left <= 0.05f && top <= 0.05f

                        val imgZOrder = shapeZOrder
                        val imgId = "img_${index}_${images.size}"
                        val rot = extractShapeRotationDegrees(shape)
                        val flipH = extractXfrmFlipH(shape)
                        val flipV = extractXfrmFlipV(shape)
                        val alpha = extractBlipAlphaFactor(xmlFor(shape))
                        // A full-bleed picture is still real content. It is promoted to the
                        // background slot only when that slot is free and is otherwise kept
                        // at its real bounds -- previously the else branch was never taken
                        // once a background existed, so the picture was dropped entirely.
                        if (isBackground && backgroundImage == null && isTruePic) {
                            backgroundImage = PptxImage(file.absolutePath, left, top, width, height, imgZOrder, id = "bg_${index}", alphaFactor = alpha)
                        } else if (isShapeFillPic) {
                            images.add(PptxImage(file.absolutePath, left, top, width, height, imgZOrder, id = imgId, clipGeometry = earlyGeom, isShapeFill = true, customClip = earlyCustomPath, rotationDegrees = rot, flipH = flipH, flipV = flipV, alphaFactor = alpha))
                        } else if (isTruePic) {
                            images.add(PptxImage(file.absolutePath, left, top, width, height, imgZOrder, id = imgId, rotationDegrees = rot, flipH = flipH, flipV = flipV, alphaFactor = alpha))
                        } else if (isBackground && backgroundImage == null) {
                            backgroundImage = PptxImage(file.absolutePath, left, top, width, height, imgZOrder, id = "bg_${index}", alphaFactor = alpha)
                        }
                    }

                    // 2. Process text or geometric shape (including decorative/background shapes with no text)
                    val isTextShape = shape is org.apache.poi.sl.usermodel.TextShape<*, *>
                    val shapeText = if (isTextShape) try { (shape as org.apache.poi.sl.usermodel.TextShape<*, *>).text ?: "" } catch (t: Throwable) { "" } else ""
                    val (shapeGeom, shapeBorder, shapeBg) = Triple(earlyGeom, earlyBorder, earlyBg)
                    // Picture-filled AutoShape with no text is already emitted as clipped
                    // image above — emitting an empty rect on top is the "crude cube" bug.
                    if (isShapeFillPic && shapeText.isBlank()) {
                        continue
                    }
                    val hasVisualPresence = shapeBg != null || shapeBorder != null ||
                            shapeGeom != ShapeGeometryType.RECTANGLE || earlyCustomPath != null

                    if (shape !is org.apache.poi.sl.usermodel.TableShape<*, *> && (shapeText.isNotBlank() || hasVisualPresence)) {
                        val isTitle = if (isTextShape) {
                            val ts = shape as org.apache.poi.sl.usermodel.TextShape<*, *>
                            try {
                                ts.placeholder == Placeholder.TITLE || ts.placeholder == Placeholder.CENTERED_TITLE
                            } catch (t: Throwable) {
                                ts.shapeName.lowercase().contains("title")
                            }
                        } else false

                        val bounds = getShapeNormalizedBounds(shape, slide, slideWidthEmu, slideHeightEmu)
                        if (bounds == null && shapeText.isBlank()) {
                            // No position and no content: dropping it is correct. Inventing
                            // a slot here used to stack unrelated shapes into a fake column
                            // that overlapped real content.
                            android.util.Log.d("PptxParser", "slide $index: no bounds or text for '${shape.shapeName}', skipping")
                            continue
                        }
                        // Text must still render even when its anchor cannot be resolved —
                        // losing content is worse than a default position. Flow such
                        // shapes below each other instead of stacking them all at one
                        // fixed rect. Height is estimated from the shape's own text at
                        // the renderer's default size, so it scales with content.
                        val shapeLeft: Float
                        val shapeTop: Float
                        val shapeWidthVal: Float
                        val shapeHeightVal: Float
                        if (bounds != null) {
                            shapeLeft = bounds[0]
                            shapeTop = bounds[1]
                            shapeWidthVal = bounds[2]
                            shapeHeightVal = bounds[3]
                        } else {
                            val estPt = if (isTitle) 24f else 14f
                            val slideHPt = if (slideHeightEmu > 0) slideHeightEmu / 12700f else 540f
                            val textLines = shapeText.lines()
                            val wrappedLines = textLines.sumOf { l -> maxOf(1, (l.length + 69) / 70) }
                            val estH = (wrappedLines * estPt * 1.2f / slideHPt).coerceIn(0.03f, 0.85f)
                            shapeLeft = 0.05f
                            shapeTop = fallbackTop.coerceAtMost(0.9f)
                            shapeWidthVal = 0.9f
                            shapeHeightVal = estH
                            fallbackTop = (fallbackTop + estH + 0.02f).coerceAtMost(0.95f)
                        }

                        val paragraphs = if (isTextShape) try { (shape as org.apache.poi.sl.usermodel.TextShape<*, *>).textParagraphs } catch (t: Throwable) { emptyList() } else emptyList()
                        val shapeParagraphs = mutableListOf<PptxParagraph>()

                        if (paragraphs.isNotEmpty()) {
                            for (p in paragraphs) {
                                val bulletLevel = try { p.indentLevel } catch (t: Throwable) { 0 }
                                val paragraphRuns = extractParagraphRunsWithLineBreaks(
                                    p, isTitle, bulletLevel,
                                    shape as? XSLFTextShape, slide as? XSLFSlide, ppt as? XMLSlideShow, themeFonts
                                )

                                if (paragraphRuns.isNotEmpty()) {
                                    val rawBulletChar = try {
                                        if (p is XSLFTextParagraph) p.bulletCharacter
                                        else (p.javaClass.getMethod("getBulletCharacter").invoke(p) as? String)
                                    } catch (_: Throwable) { null }

                                    val defaultFontSize = if (isTitle) 26f else 14f
                                    val refFontPt = paragraphRuns.maxOfOrNull {
                                        if (it.fontSizePt > 0) it.fontSizePt else defaultFontSize
                                    } ?: defaultFontSize

                                    val pPr = try {
                                        val xmlPara = getXmlObjectReflection(p)
                                        if (xmlPara != null) {
                                            try { xmlPara.javaClass.getMethod("getPPr").invoke(xmlPara) } catch (_: Throwable) { null }
                                        } else null
                                    } catch (_: Throwable) { null }

                                    val hasBulletFromXml = if (rawBulletChar.isNullOrBlank() && bulletLevel == 0) {
                                        try {
                                            if (pPr != null) {
                                                val autoNumScheme = try {
                                                    pPr.javaClass.getMethod("getBuAutoNum").invoke(pPr)
                                                } catch (_: Throwable) { null }
                                                val buChar = try {
                                                    pPr.javaClass.getMethod("getBuChar").invoke(pPr)
                                                } catch (_: Throwable) { null }
                                                autoNumScheme != null || buChar != null
                                            } else false
                                        } catch (_: Throwable) { false }
                                    } else false

                                    // <a:buNone/> explicitly suppresses the bullet and must win over
                                    // indentLevel, which otherwise forces a bullet onto every indented
                                    // paragraph regardless of what the file says.
                                    val buNone = try { pPr?.javaClass?.getMethod("getBuNone")?.invoke(pPr) != null } catch (_: Throwable) { false }

                                    val hasBullet = !buNone &&
                                        (bulletLevel > 0 || !rawBulletChar.isNullOrBlank() || hasBulletFromXml)
                                    val numberingType = extractNumberingType(pPr)
                                    // The <a:buChar> glyph from XML wins over POI's bulletCharacter,
                                    // which returns the raw Wingdings/Symbol code point that
                                    // cleanTextRunString then strips.
                                    val buCharXml = xmlStringProp(pPr, "getBuChar", "getChar")
                                    val bulletFont = xmlStringProp(pPr, "getBuFont", "getTypeface")
                                    val bulletSizePct = xmlIntProp(pPr, "getBuSzPct", "getVal")?.let { it / 1000f }?.takeIf { it > 0f }
                                    val bulletColorHex = try {
                                        val buClr = pPr?.javaClass?.getMethod("getBuClr")?.invoke(pPr)
                                        if (buClr != null) {
                                            extractColorFromSolidFill(buClr.javaClass.getMethod("getSrgbClr").invoke(buClr))
                                        } else null
                                    } catch (_: Throwable) { null }

                                    val bulletChar = when {
                                        !hasBullet -> ""
                                        numberingType != null -> ""
                                        !buCharXml.isNullOrBlank() -> buCharXml
                                        !rawBulletChar.isNullOrBlank() -> rawBulletChar
                                        else -> "•"
                                    }
                                    val alignment = try {
                                        when (p.textAlign) {
                                            org.apache.poi.sl.usermodel.TextParagraph.TextAlign.CENTER -> "CENTER"
                                            org.apache.poi.sl.usermodel.TextParagraph.TextAlign.RIGHT -> "RIGHT"
                                            org.apache.poi.sl.usermodel.TextParagraph.TextAlign.JUSTIFY -> "JUSTIFY"
                                            org.apache.poi.sl.usermodel.TextParagraph.TextAlign.LEFT -> "LEFT"
                                            else -> "LEFT"
                                        }
                                    } catch (t: Throwable) { "LEFT" }

                                     val spaceBefore = try { (p.spaceBefore ?: 0.0).toFloat().coerceAtLeast(0f) } catch (t: Throwable) { 0f }
                                     val spaceAfter = try { (p.spaceAfter ?: 0.0).toFloat().coerceAtLeast(0f) } catch (t: Throwable) { 0f }
                                     val lineSpacingMul = extractLineSpacingMul(pPr, refFontPt)

                                     shapeParagraphs.add(
                                         PptxParagraph(
                                             runs = paragraphRuns,
                                             bulletLevel = bulletLevel,
                                             hasBullet = hasBullet,
                                             bulletChar = bulletChar,
                                             bulletFont = bulletFont,
                                             bulletColorHex = bulletColorHex,
                                             bulletSizePct = bulletSizePct,
                                             alignment = alignment,
                                             spaceBeforePt = spaceBefore,
                                             spaceAfterPt = spaceAfter,
                                             lineSpacingMul = lineSpacingMul,
                                             numberingType = numberingType
                                         )
                                     )
                                 }
                             }
                         }

                        // If no paragraphs parsed but shape has text
                        if (shapeParagraphs.isEmpty() &&
                            shapeText.isNotBlank() &&
                            !shapeText.startsWith("org.apache.poi") &&
                            !shapeText.startsWith("org.apache.xmlbeans") &&
                            !(shapeText.startsWith("<") && shapeText.endsWith(">"))
                        ) {
                            shapeParagraphs.add(
                                PptxParagraph(
                                    runs = listOf(
                                        PptxTextRun(
                                            text = cleanTextRunString(shapeText).trim(),
                                            isBold = isTitle,
                                            fontSizePt = if (isTitle) 24f else 14f
                                        )
                                    ),
                                    bulletLevel = 0,
                                    hasBullet = false,
                                    bulletChar = "",
                                    alignment = "LEFT"
                                )
                            )
                        }

                        if (shapeParagraphs.isNotEmpty() || hasVisualPresence) {
                            val isDistinctTitle = isTitle && titleShape == null
                            val textZOrder = shapeZOrder
                            val bodyPr = extractBodyPr(shape, slideWidthEmu, slideHeightEmu)

                            val sId = try { (shape as? XSLFShape)?.shapeId } catch (_: Throwable) { null }
                            val rotDeg = extractShapeRotationDegrees(shape)
                            val isBgShape = (shapeWidthVal >= 0.88f && shapeHeightVal >= 0.88f && shapeParagraphs.isEmpty()) ||
                                (shapeLeft <= 0.02f && shapeTop <= 0.02f && shapeWidthVal >= 0.95f && shapeHeightVal >= 0.95f)
                            val parsedShape = PptxTextShape(
                                id = if (isDistinctTitle) "title" else (if (sId != null) "shape_$sId" else "body_$bodyCount"),
                                isTitle = isTitle,
                                paragraphs = shapeParagraphs,
                                shapeGeometry = shapeGeom,
                                shapeBorder = shapeBorder,
                                shapeLeft = shapeLeft,
                                shapeTop = shapeTop,
                                shapeWidth = shapeWidthVal,
                                shapeHeight = shapeHeightVal,
                                backgroundColorHex = shapeBg,
                                zOrder = textZOrder,
                                rotationDegrees = rotDeg,
                                insets = bodyPr.insets,
                                autoFit = bodyPr.autoFit,
                                fontScale = bodyPr.fontScale,
                                lnSpcReduction = bodyPr.lnSpcReduction,
                                isBackgroundShape = isBgShape,
                                customPath = earlyCustomPath,
                                verticalAnchor = bodyPr.anchor
                            )

                            if (isDistinctTitle) {
                                titleShape = parsedShape
                            } else {
                                textShapes.add(parsedShape)
                                bodyCount++
                            }
                        }
                    } else if (shape is org.apache.poi.sl.usermodel.TableShape<*, *>) {
                        val numRows = try { shape.numberOfRows } catch (t: Throwable) { 0 }
                        val numCols = try { shape.numberOfColumns } catch (t: Throwable) { 0 }
                        val tableBounds = getShapeNormalizedBounds(shape, slide, slideWidthEmu, slideHeightEmu)
                        val tLeft = tableBounds?.get(0) ?: 0.05f
                        val tTop = tableBounds?.get(1) ?: 0.35f
                        val tWidth = tableBounds?.get(2) ?: 0.9f
                        val tHeight = tableBounds?.get(3) ?: 0.5f

                        val tableGeo = extractTableGeometry(shape, slideWidthEmu, slideHeightEmu)

                        val colWidths = tableGeo?.gridColWidthsEmu?.takeIf { it.size == numCols }
                            ?: List(numCols) { (slideWidthEmu / numCols) }
                        val totalGridW = colWidths.sum().toFloat().coerceAtLeast(1f)
                        val colOffset = FloatArray(numCols + 1)
                        for (c in 0 until numCols) {
                            colOffset[c + 1] = colOffset[c] + colWidths[c].toFloat() / totalGridW
                        }

                        val rowHeights = tableGeo?.rows?.map { it.heightEmu }?.takeIf { it.size == numRows }
                            ?: List(numRows) { (slideHeightEmu / numRows) }
                        val totalGridH = rowHeights.sum().toFloat().coerceAtLeast(1f)
                        val rowOffset = FloatArray(numRows + 1)
                        for (r in 0 until numRows) {
                            rowOffset[r + 1] = rowOffset[r] + rowHeights[r].toFloat() / totalGridH
                        }

                        // Covered targets of a spanning cell must not emit their own
                        // boxes, or merged cells render as overlapping fragments.
                        val covered = mutableSetOf<Pair<Int, Int>>()
                        for (r in 0 until numRows) {
                            for (c in 0 until numCols) {
                                if ((r to c) in covered) continue
                                val cell = try { shape.getCell(r, c) } catch (t: Throwable) { null } ?: continue
                                // A merged cell occupies the span of the cells it absorbs.
                                val gridSpan = (try { cell.gridSpan } catch (_: Throwable) { 1 }).coerceAtLeast(1)
                                val rowSpan = (try { cell.rowSpan } catch (_: Throwable) { 1 }).coerceAtLeast(1)
                                val lastC = (c + gridSpan).coerceAtMost(numCols)
                                val lastR = (r + rowSpan).coerceAtMost(numRows)
                                for (rr in r until lastR) {
                                    for (cc in c until lastC) {
                                        if (rr != r || cc != c) covered.add(rr to cc)
                                    }
                                }
                                // Continuation target of a merge (unit spans but flagged
                                // merged): the origin cell already covers it.
                                val isMergeContinuation = (try { cell.isMerged } catch (_: Throwable) { false }) &&
                                    gridSpan <= 1 && rowSpan <= 1
                                if (isMergeContinuation) continue
                                val text = try { cell.text ?: "" } catch (t: Throwable) { "" }
                                run {
                                    val cellLeft = (tLeft + colOffset[c] * tWidth).coerceIn(0f, 1f)
                                    val cellTop = (tTop + rowOffset[r] * tHeight).coerceIn(0f, 1f)
                                    val cellW = ((colOffset[lastC] - colOffset[c]) * tWidth).coerceIn(0.01f, 1f - cellLeft)
                                    val cellH = ((rowOffset[lastR] - rowOffset[r]) * tHeight).coerceIn(0.01f, 1f - cellTop)

                                    val cellParas = try { cell.textParagraphs } catch (_: Throwable) { emptyList() }
                                    val cellShapeParas = mutableListOf<PptxParagraph>()
                                    
                                    if (cellParas.isNotEmpty()) {
                                        for (cp in cellParas) {
                                            val cpRuns = try { cp.textRuns } catch (_: Throwable) { emptyList() }
                                            val cRuns = mutableListOf<PptxTextRun>()
                                            for (cr in cpRuns) {
                                                val crText = cleanTextRunString(try { cr.rawText ?: "" } catch (_: Throwable) { "" })
                                                if (crText.isNotEmpty()) {
                                                    // Resolve through the file's inheritance chain
                                                    // with the cell as shape scope (a cell IS an
                                                    // XSLFTextShape), falling back to POI and only
                                                    // then to constants — same rule as body text.
                                                    val st = PptxStyleResolver.resolveRunStyle(
                                                        run = cr as? XSLFTextRun,
                                                        shape = cell as? XSLFTextShape,
                                                        slide = slide as? XSLFSlide,
                                                        ppt = ppt as? XMLSlideShow,
                                                        themeFonts = themeFonts,
                                                        isTitle = false,
                                                        level = cp.indentLevel
                                                    )
                                                    val isB = st.isBold ?: try { cr.isBold } catch (_: Throwable) { false }
                                                    val isI = st.isItalic ?: try { cr.isItalic } catch (_: Throwable) { false }
                                                    val isU = st.isUnderline ?: try { cr.isUnderlined } catch (_: Throwable) { false }
                                                    val cHex = extractTextRunColorHex(cr)
                                                    val fSPoi = try { cr.fontSize?.toFloat() } catch (_: Throwable) { null }
                                                    val fam = st.typeface ?: extractRunTypeface(cr, themeFonts)
                                                    cRuns.add(PptxTextRun(crText, isB, isI, isU, cHex, st.fontSizePt ?: fSPoi ?: 14f, fam))
                                                }
                                            }
                                            if (cRuns.isNotEmpty()) {
                                                // Real paragraph alignment from the file; never
                                                // force bullets or LEFT inside tables.
                                                val cpAlign = try {
                                                    when (cp.textAlign) {
                                                        org.apache.poi.sl.usermodel.TextParagraph.TextAlign.CENTER -> "CENTER"
                                                        org.apache.poi.sl.usermodel.TextParagraph.TextAlign.RIGHT -> "RIGHT"
                                                        org.apache.poi.sl.usermodel.TextParagraph.TextAlign.JUSTIFY -> "JUSTIFY"
                                                        else -> "LEFT"
                                                    }
                                                } catch (_: Throwable) { "LEFT" }
                                                cellShapeParas.add(
                                                    PptxParagraph(
                                                        runs = cRuns,
                                                        bulletLevel = cp.indentLevel,
                                                        hasBullet = false,
                                                        bulletChar = "",
                                                        alignment = cpAlign
                                                    )
                                                )
                                            }
                                        }
                                    }
                                    
                                    // Fallback only when the cell actually has text but no
                                    // parsed paragraphs: empty cells keep an empty box so
                                    // the grid still renders instead of floating fragments.
                                    if (cellShapeParas.isEmpty() && text.isNotBlank()) {
                                        val firstParagraph = try { cell.textParagraphs.firstOrNull() } catch (t: Throwable) { null }
                                        val firstRun = try { firstParagraph?.textRuns?.firstOrNull() } catch (t: Throwable) { null }
                                        val fst = if (firstRun != null) PptxStyleResolver.resolveRunStyle(
                                            run = firstRun as? XSLFTextRun,
                                            shape = cell as? XSLFTextShape,
                                            slide = slide as? XSLFSlide,
                                            ppt = ppt as? XMLSlideShow,
                                            themeFonts = themeFonts,
                                            isTitle = false,
                                            level = 0
                                        ) else null
                                        val isBold = fst?.isBold ?: try { firstRun?.isBold ?: false } catch (t: Throwable) { false }
                                        val isItalic = fst?.isItalic ?: try { firstRun?.isItalic ?: false } catch (t: Throwable) { false }
                                        val isUnderline = fst?.isUnderline ?: try { firstRun?.isUnderlined ?: false } catch (t: Throwable) { false }
                                        val colorHex = firstRun?.let { extractTextRunColorHex(it) }
                                        val fSize: Float? = fst?.fontSizePt
                                            ?: try { firstRun?.fontSize?.toFloat() } catch (t: Throwable) { null }
                                        val fontSizePt = if (fSize != null && fSize > 0) fSize else 14f
                                        val fam = fst?.typeface
                                            ?: firstRun?.let { extractRunTypeface(it, themeFonts) }
                                        cellShapeParas.add(
                                            PptxParagraph(
                                                runs = listOf(
                                                    PptxTextRun(
                                                        text = text.trim(),
                                                        isBold = isBold,
                                                        isItalic = isItalic,
                                                        isUnderline = isUnderline,
                                                        textColorHex = colorHex,
                                                        fontSizePt = fontSizePt,
                                                        fontFamily = fam
                                                    )
                                                ),
                                                bulletLevel = 0,
                                                hasBullet = false,
                                                bulletChar = "",
                                                alignment = "LEFT"
                                            )
                                        )
                                    }

                                    val cellMargins = tableGeo?.rows?.getOrNull(r)?.cells?.getOrNull(c)
                                        ?: CellMargins(
                                            left = 45720f / (if (slideWidthEmu > 0) slideWidthEmu.toFloat() else 9144000f),
                                            top = 45720f / (if (slideHeightEmu > 0) slideHeightEmu.toFloat() else 5143500f),
                                            right = 45720f / (if (slideWidthEmu > 0) slideWidthEmu.toFloat() else 9144000f),
                                            bottom = 45720f / (if (slideHeightEmu > 0) slideHeightEmu.toFloat() else 5143500f)
                                        )

                                    // Read the cell's real outline. POI's getBorderColor
                                    // returns java.awt.Color, unavailable on Android, so the
                                    // colour is read straight from the XML. Any of the four
                                    // edges may carry it — first explicit edge wins.
                                    val cellBorder = try {
                                        val tcPr = (shape as? XSLFTable)?.ctTable
                                            ?.getTrList()?.getOrNull(r)?.getTcList()?.getOrNull(c)?.tcPr
                                        val ln = listOfNotNull(tcPr?.lnL, tcPr?.lnR, tcPr?.lnT, tcPr?.lnB).firstOrNull()
                                        // srgbClr/@val is a 3-byte RGB triple.
                                        val rgb = ln?.solidFill?.srgbClr?.getVal()
                                        if (rgb != null && rgb.size >= 3) {
                                            val hex = "#%02X%02X%02X".format(
                                                rgb[0].toInt() and 0xFF, rgb[1].toInt() and 0xFF, rgb[2].toInt() and 0xFF
                                            )
                                            val wEmu = ln.w
                                            val dp = if (wEmu > 0) (wEmu / 12700f) else 0.75f
                                            ShapeBorder(hex, dp.coerceIn(0.25f, 4f))
                                        } else null
                                    } catch (_: Throwable) { null }

                                    // Vertical alignment from the cell itself, not a constant.
                                    // (TableCell interface lacks it; the impl carries it.)
                                    val cellAnchor = try {
                                        val vAlign = (cell as? org.apache.poi.xslf.usermodel.XSLFTableCell)
                                            ?.verticalAlignment?.toString() ?: ""
                                        when (vAlign.uppercase()) {
                                            "MIDDLE", "CENTER" -> VerticalAnchor.CENTER
                                            "BOTTOM" -> VerticalAnchor.BOTTOM
                                            else -> VerticalAnchor.TOP
                                        }
                                    } catch (_: Throwable) { VerticalAnchor.TOP }

                                    textShapes.add(
                                        PptxTextShape(
                                            id = "table_cell_${r}_${c}",
                                            isTitle = false,
                                            paragraphs = cellShapeParas,
                                            shapeGeometry = ShapeGeometryType.RECTANGLE,
                                            shapeBorder = cellBorder,
                                            shapeLeft = cellLeft,
                                            shapeTop = cellTop,
                                            shapeWidth = cellW,
                                            shapeHeight = cellH,
                                            zOrder = shapeZOrder,
                                            verticalAnchor = cellAnchor,
                                            insets = Insets(
                                                left = cellMargins.left,
                                                top = cellMargins.top,
                                                right = cellMargins.right,
                                                bottom = cellMargins.bottom
                                            )
                                        )
                                    )
                                    bodyCount++
                                }
                            }
                        }
                    }
                } catch (t: Throwable) {
                    t.printStackTrace()
                }
            }

            val finalTitle = titleShape ?: textShapes.firstOrNull { it.isTitle } ?: PptxTextShape(
                id = "empty_title",
                isTitle = false,
                paragraphs = emptyList(),
                shapeLeft = 0f,
                shapeTop = 0f,
                shapeWidth = 0f,
                shapeHeight = 0f
            )

            slides.add(
                PptxSlide(
                    slideNumber = index + 1,
                    title = finalTitle,
                    textShapes = textShapes,
                    images = images,
                    backgroundImage = backgroundImage,
                    speakerNotes = speakerNotes,
                    bgColorHex = bgColorHex,
                    aspectRatio = slideAspectRatio,
                    slideWidthPt = slideWidthPt,
                    slideHeightPt = slideHeightPt
                )
            )
        }
        return slides
    }

    fun loadPptxFile(filePath: String, originalUri: String? = null) {
        sourceUriString = originalUri ?: if (filePath.startsWith("content://")) filePath else null
        android.util.Log.d("PptxViewModel", "loadPptxFile called with: $filePath, sourceUri: $sourceUriString")
        viewModelScope.launch {
            _loadState.value = PptxLoadState.Loading
            withContext(Dispatchers.IO) {
                try {
                    activePresentation?.close()
                } catch (t: Throwable) {}
                activePresentation = null
                activeFilePath = null
                undoStack.clear()
                redoStack.clear()
                _canUndo.value = false
                _canRedo.value = false

                var fileInputStream: FileInputStream? = null
                var ppt: org.apache.poi.sl.usermodel.SlideShow<*, *>? = null
                try {
                    val file = File(filePath)
                    if (!file.exists() || !file.isFile) {
                        android.util.Log.e("PptxViewModel", "File does not exist: $filePath")
                        _loadState.value = PptxLoadState.Error("Target presentation does not exist or is corrupted.")
                        return@withContext
                    }

                    android.util.Log.d("PptxViewModel", "File exists, size: ${file.length()} bytes")
                    fileInputStream = FileInputStream(file)
                    ppt = if (filePath.endsWith(".ppt", ignoreCase = true)) {
                        org.apache.poi.hslf.usermodel.HSLFSlideShow(fileInputStream)
                    } else {
                        XMLSlideShow(fileInputStream)
                    }

                    android.util.Log.d("PptxViewModel", "Parsed PPTX, slides: ${ppt.slides.size}")
                    val slides = parseAllSlides(ppt)
                    android.util.Log.d("PptxViewModel", "Parsed slides: ${slides.size}")

                    activePresentation = ppt
                    activeFilePath = filePath

                    // Emit Success immediately so presentation opens without waiting for all bitmaps to render
                    _loadState.value = PptxLoadState.Success(
                        presentation = PptxPresentation(slides),
                        fileName = file.name,
                        slideBitmaps = emptyList()
                    )

                    // Render slides to bitmaps progressively in background
                    viewModelScope.launch(Dispatchers.IO) {
                        try {
                            android.util.Log.d("PptxViewModel", "Rendering bitmaps in background...")
                            val result = officeConverter.renderPptxToBitmaps(file)
                            android.util.Log.d("PptxViewModel", "Rendered ${result.size} bitmaps")
                            val cur = _loadState.value
                            if (cur is PptxLoadState.Success) {
                                _loadState.value = cur.copy(slideBitmaps = result)
                            }
                        } catch (e: Throwable) {
                            android.util.Log.e("PptxViewModel", "Bitmap background rendering failed: ${e.message}")
                        }
                    }

                } catch (e: Throwable) {
                    android.util.Log.e("PptxViewerViewModel", "Failed to parse PowerPoint presentation", e)
                    e.printStackTrace()
                    val detail = e.message?.takeIf { it.isNotBlank() } ?: e.localizedMessage ?: e.javaClass.simpleName
                    val errorMsg = if (e.javaClass.simpleName !in detail) "${e.javaClass.simpleName}: $detail" else detail
                    _loadState.value = PptxLoadState.Error("PowerPoint presentation parser failure: $errorMsg")
                } finally {
                    try {
                        fileInputStream?.close()
                    } catch (t: Throwable) {
                        t.printStackTrace()
                    }
                }
            }
        }
    }

    private fun takeSnapshotBytes(ppt: org.apache.poi.sl.usermodel.SlideShow<*, *>): ByteArray? {
        return try {
            val bos = java.io.ByteArrayOutputStream()
            ppt.write(bos)
            bos.toByteArray()
        } catch (t: Throwable) {
            t.printStackTrace()
            null
        }
    }

    private suspend fun pushUndoState() = withContext(Dispatchers.IO) {
        val ppt = activePresentation ?: return@withContext
        val bytes = takeSnapshotBytes(ppt) ?: return@withContext
        if (undoStack.size >= 30) {
            undoStack.removeFirst()
        }
        undoStack.addLast(bytes)
        redoStack.clear()
        _canUndo.value = true
        _canRedo.value = false
    }

    private fun restoreSnapshot(snapshotBytes: ByteArray) {
        viewModelScope.launch(Dispatchers.IO) {
            _loadState.value = PptxLoadState.Loading
            try {
                val bis = java.io.ByteArrayInputStream(snapshotBytes)
                val newPpt = XMLSlideShow(bis)
                try {
                    activePresentation?.close()
                } catch (_: Throwable) {}
                activePresentation = newPpt
                val slides = parseAllSlides(newPpt)
                _loadState.value = PptxLoadState.Success(
                    presentation = PptxPresentation(slides),
                    fileName = activeFilePath?.let { File(it).name } ?: "presentation.pptx"
                )
            } catch (t: Throwable) {
                t.printStackTrace()
                _saveStatus.emit("Failed to restore history snapshot: ${t.localizedMessage}")
            }
        }
    }

    fun undo() {
        if (undoStack.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val ppt = activePresentation ?: return@launch
            val currentBytes = takeSnapshotBytes(ppt) ?: return@launch
            val previousBytes = undoStack.removeLast()
            if (redoStack.size >= 30) {
                redoStack.removeFirst()
            }
            redoStack.addLast(currentBytes)
            _canUndo.value = undoStack.isNotEmpty()
            _canRedo.value = true
            restoreSnapshot(previousBytes)
        }
    }

    fun redo() {
        if (redoStack.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val ppt = activePresentation ?: return@launch
            val currentBytes = takeSnapshotBytes(ppt) ?: return@launch
            val nextBytes = redoStack.removeLast()
            if (undoStack.size >= 30) {
                undoStack.removeFirst()
            }
            undoStack.addLast(currentBytes)
            _canUndo.value = true
            _canRedo.value = redoStack.isNotEmpty()
            restoreSnapshot(nextBytes)
        }
    }

    fun moveSlide(fromIndex: Int, toIndex: Int) {
        if (activePresentation is org.apache.poi.hslf.usermodel.HSLFSlideShow) {
            viewModelScope.launch {
                _saveStatus.emit("Editing is not supported for legacy PowerPoint (.ppt) documents. Please save as .pptx format to edit.")
            }
            return
        }
        val ppt = activePresentation as? XMLSlideShow ?: return
        val slides = ppt.slides
        if (fromIndex !in slides.indices || toIndex !in slides.indices || fromIndex == toIndex) return

        viewModelScope.launch(Dispatchers.IO) {
            pushUndoState()
            try {
                val slide = slides[fromIndex]
                ppt.setSlideOrder(slide, toIndex)
            } catch (t: Throwable) {
                t.printStackTrace()
            }

            _loadState.value = PptxLoadState.Success(
                presentation = PptxPresentation(parseAllSlides(ppt)),
                fileName = File(activeFilePath!!).name
            )
        }
    }

    fun updateSlideTextShape(
        slideIndex: Int,
        isTitle: Boolean,
        blockIndex: Int,
        newText: String,
        isBold: Boolean,
        isItalic: Boolean,
        isUnderline: Boolean,
        textColorHex: String?,
        comment: String? = null,
        fontSizePt: Float = 18f
    ) {
        if (activePresentation is org.apache.poi.hslf.usermodel.HSLFSlideShow) {
            viewModelScope.launch {
                _saveStatus.emit("Editing is not supported for legacy PowerPoint (.ppt) documents. Please save as .pptx format to edit.")
            }
            return
        }
        val ppt = activePresentation as? XMLSlideShow ?: return
        val slides = ppt.slides
        if (slideIndex in slides.indices) {
            viewModelScope.launch(Dispatchers.IO) {
                pushUndoState()
                val slide = slides[slideIndex]
                var blockIdx = 0

                for (shape in slide.shapes) {
                    if (shape is XSLFTextShape) {
                        val isShapeTitle = shape.isPlaceholder && (shape.textType == Placeholder.TITLE || shape.textType == Placeholder.CENTERED_TITLE)
                        val targetMatch = if (isTitle) isShapeTitle else (!isShapeTitle && blockIdx == blockIndex)

                        if (targetMatch) {
                            val lines = newText.split("\n")
                            for (i in lines.indices) {
                                val lineText = lines[i]
                                val p = if (i < shape.textParagraphs.size) {
                                    shape.textParagraphs[i]
                                } else {
                                    val newPara = shape.addNewTextParagraph()
                                    if (i > 0) {
                                        try { newPara.indentLevel = shape.textParagraphs[i - 1].indentLevel } catch (_: Throwable) {}
                                        try { newPara.textAlign = shape.textParagraphs[i - 1].textAlign } catch (_: Throwable) {}
                                    }
                                    newPara
                                }
                                val r = p.textRuns.firstOrNull() ?: p.addNewTextRun()
                                r.setText(lineText)
                                r.isBold = isBold
                                r.isItalic = isItalic
                                r.isUnderlined = isUnderline
                                setRunProperties(r, textColorHex, fontSizePt)
                                while (p.textRuns.size > 1) {
                                    try {
                                        p.removeTextRun(p.textRuns[p.textRuns.size - 1])
                                    } catch (_: Throwable) { break }
                                }
                            }
                            while (shape.textParagraphs.size > lines.size) {
                                try {
                                    shape.removeTextParagraph(shape.textParagraphs[shape.textParagraphs.size - 1])
                                } catch (_: Throwable) { break }
                            }
                            break
                        }
                        if (!isShapeTitle) {
                            blockIdx++
                        }
                    }
                }

                if (comment != null) {
                    try {
                        val notesObj = try {
                            slide.javaClass.getMethod("getNotes").invoke(slide)
                                ?: slide.javaClass.getMethod("createNotes").invoke(slide)
                        } catch (t: Throwable) {
                            try { slide.javaClass.getMethod("createNotes").invoke(slide) } catch (t2: Throwable) { null }
                        }

                        if (notesObj != null) {
                            val shapesList = notesObj.javaClass.getMethod("getShapes").invoke(notesObj) as? List<*>
                            var notesShape = shapesList?.filterIsInstance<XSLFTextShape>()?.firstOrNull {
                                it.placeholder == Placeholder.BODY
                            } ?: shapesList?.filterIsInstance<XSLFTextShape>()?.firstOrNull()

                            if (notesShape == null) {
                                notesShape = notesObj.javaClass.getMethod("createTextBox").invoke(notesObj) as? XSLFTextShape
                                try {
                                    notesShape?.javaClass?.getMethod("setPlaceholder", Placeholder::class.java)?.invoke(notesShape, Placeholder.BODY)
                                } catch (t: Throwable) {}
                            }
                            notesShape?.clearText()
                            notesShape?.setText(comment)
                        }
                    } catch (t: Throwable) {
                        t.printStackTrace()
                    }
                }

                _loadState.value = PptxLoadState.Success(
                    presentation = PptxPresentation(parseAllSlides(ppt)),
                    fileName = File(activeFilePath!!).name
                )
            }
        }
    }

    fun setSlideBackground(slideIndex: Int, colorHex: String) {
        val ppt = activePresentation as? XMLSlideShow ?: return
        val slides = ppt.slides
        if (slideIndex in slides.indices) {
            viewModelScope.launch(Dispatchers.IO) {
                pushUndoState()
                val slide = slides[slideIndex]
                setSlideBgColorHex(slide, colorHex)
                _loadState.value = PptxLoadState.Success(
                    presentation = PptxPresentation(parseAllSlides(ppt)),
                    fileName = File(activeFilePath!!).name
                )
            }
        }
    }

    fun insertImageIntoSlide(
        slideIndex: Int,
        imagePath: String,
        targetShapeId: String? = null,
        onSuccess: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        if (activePresentation is org.apache.poi.hslf.usermodel.HSLFSlideShow || activeFilePath?.endsWith(".ppt", ignoreCase = true) == true) {
            viewModelScope.launch {
                val msg = "Editing is not supported for legacy PowerPoint (.ppt) documents. Please save as .pptx format to edit."
                _saveStatus.emit(msg)
                onError?.invoke(msg)
            }
            return
        }
        val ppt = activePresentation as? XMLSlideShow ?: run {
            onError?.invoke("No active presentation loaded")
            return
        }
        val slides = ppt.slides
        if (slideIndex !in slides.indices) {
            onError?.invoke("Invalid slide index: $slideIndex")
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                pushUndoState()
                val slide = slides[slideIndex]
                val imageFile = File(imagePath)
                if (!imageFile.exists() || imageFile.length() == 0L) {
                    throw IllegalStateException("Image file does not exist or is empty")
                }
                val imageBytes = imageFile.readBytes()

                // Dynamically detect image type from header bytes / file extension
                val picType = when {
                    imageBytes.size >= 8 && imageBytes[0] == 0x89.toByte() && imageBytes[1] == 0x50.toByte() && imageBytes[2] == 0x4E.toByte() && imageBytes[3] == 0x47.toByte() ->
                        org.apache.poi.sl.usermodel.PictureData.PictureType.PNG
                    imageBytes.size >= 3 && imageBytes[0] == 0xFF.toByte() && imageBytes[1] == 0xD8.toByte() && imageBytes[2] == 0xFF.toByte() ->
                        org.apache.poi.sl.usermodel.PictureData.PictureType.JPEG
                    imageBytes.size >= 6 && imageBytes[0] == 'G'.code.toByte() && imageBytes[1] == 'I'.code.toByte() && imageBytes[2] == 'F'.code.toByte() ->
                        org.apache.poi.sl.usermodel.PictureData.PictureType.GIF
                    imageBytes.size >= 2 && imageBytes[0] == 'B'.code.toByte() && imageBytes[1] == 'M'.code.toByte() ->
                        org.apache.poi.sl.usermodel.PictureData.PictureType.BMP
                    else -> {
                        val ext = imageFile.extension.lowercase()
                        when (ext) {
                            "jpg", "jpeg" -> org.apache.poi.sl.usermodel.PictureData.PictureType.JPEG
                            "gif" -> org.apache.poi.sl.usermodel.PictureData.PictureType.GIF
                            "bmp" -> org.apache.poi.sl.usermodel.PictureData.PictureType.BMP
                            else -> org.apache.poi.sl.usermodel.PictureData.PictureType.PNG
                        }
                    }
                }

                val pictureData = ppt.addPicture(imageBytes, picType) as? XSLFPictureData
                    ?: throw IllegalStateException("Could not add picture data to presentation")

                val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size, opts)
                val bmpW = if (opts.outWidth > 0) opts.outWidth else 1
                val bmpH = if (opts.outHeight > 0) opts.outHeight else 1
                val aspect = bmpW.toFloat() / bmpH.toFloat()

                val (slideWidthEmu, slideHeightEmu) = getSlideDimensionsEmu(ppt)
                val targetShape = if (targetShapeId != null) findShapeById(slide, targetShapeId) else null
                val targetBounds = if (targetShape != null) getShapeNormalizedBounds(targetShape, slide, slideWidthEmu, slideHeightEmu) else null

                val (imgLeftEmu, imgTopEmu, imgWidthEmu, imgHeightEmu) = if (targetBounds != null) {
                    val boxLeftEmu = (targetBounds[0] * slideWidthEmu).toLong().coerceAtLeast(0L)
                    val boxTopEmu = (targetBounds[1] * slideHeightEmu).toLong().coerceAtLeast(0L)
                    val boxWidthEmu = (targetBounds[2] * slideWidthEmu).toLong().coerceAtLeast(200000L)
                    val boxHeightEmu = (targetBounds[3] * slideHeightEmu).toLong().coerceAtLeast(200000L)

                    val (w, h) = if (aspect >= (boxWidthEmu.toFloat() / boxHeightEmu.toFloat())) {
                        val fittedW = boxWidthEmu
                        val fittedH = (boxWidthEmu / aspect).toLong().coerceAtLeast(100000L)
                        fittedW to fittedH
                    } else {
                        val fittedH = boxHeightEmu
                        val fittedW = (boxHeightEmu * aspect).toLong().coerceAtLeast(100000L)
                        fittedW to fittedH
                    }
                    val left = boxLeftEmu + ((boxWidthEmu - w) / 2L).coerceAtLeast(0L)
                    val top = boxTopEmu + ((boxHeightEmu - h) / 2L).coerceAtLeast(0L)
                    listOf(left, top, w, h)
                } else {
                    val maxWEmu = (slideWidthEmu * 0.48f).toLong().coerceAtLeast(914400L)
                    val maxHEmu = (slideHeightEmu * 0.48f).toLong().coerceAtLeast(914400L)
                    val (w, h) = if (aspect >= (maxWEmu.toFloat() / maxHEmu.toFloat())) {
                        val fittedW = maxWEmu
                        val fittedH = (maxWEmu / aspect).toLong().coerceAtLeast(457200L)
                        fittedW to fittedH
                    } else {
                        val fittedH = maxHEmu
                        val fittedW = (maxHEmu * aspect).toLong().coerceAtLeast(457200L)
                        fittedW to fittedH
                    }
                    val left = ((slideWidthEmu - w) / 2L).coerceAtLeast(0L)
                    val top = ((slideHeightEmu - h) / 2L).coerceAtLeast(0L)
                    listOf(left, top, w, h)
                }

                val picShape = slide.createPicture(pictureData)
                val newSp = getXmlObjectReflection(picShape)
                val newSpPr = try {
                    newSp?.javaClass?.getMethod("getSpPr")?.invoke(newSp)
                        ?: newSp?.javaClass?.getMethod("addNewSpPr")?.invoke(newSp)
                } catch (_: Throwable) { null }
                val newXfrm = try {
                    newSpPr?.javaClass?.getMethod("getXfrm")?.invoke(newSpPr)
                        ?: newSpPr?.javaClass?.getMethod("addNewXfrm")?.invoke(newSpPr)
                } catch (_: Throwable) { null }
                if (newXfrm != null) {
                    val off = try {
                        newXfrm.javaClass.getMethod("getOff").invoke(newXfrm)
                            ?: newXfrm.javaClass.getMethod("addNewOff").invoke(newXfrm)
                    } catch (_: Throwable) { null }
                    val ext = try {
                        newXfrm.javaClass.getMethod("getExt").invoke(newXfrm)
                            ?: newXfrm.javaClass.getMethod("addNewExt").invoke(newXfrm)
                    } catch (_: Throwable) { null }
                    if (off != null) {
                        off.javaClass.getMethod("setX", Long::class.javaPrimitiveType).invoke(off, imgLeftEmu)
                        off.javaClass.getMethod("setY", Long::class.javaPrimitiveType).invoke(off, imgTopEmu)
                    }
                    if (ext != null) {
                        ext.javaClass.getMethod("setCx", Long::class.javaPrimitiveType).invoke(ext, imgWidthEmu)
                        ext.javaClass.getMethod("setCy", Long::class.javaPrimitiveType).invoke(ext, imgHeightEmu)
                    }
                }

                val refreshedSlides = parseAllSlides(ppt)
                _loadState.value = PptxLoadState.Success(
                    presentation = PptxPresentation(refreshedSlides),
                    fileName = File(activeFilePath ?: "presentation.pptx").name
                )
                withContext(Dispatchers.Main) {
                    onSuccess?.invoke()
                }
            } catch (t: Throwable) {
                t.printStackTrace()
                withContext(Dispatchers.Main) {
                    onError?.invoke(t.localizedMessage ?: "Failed to insert picture")
                }
            }
        }
    }

    fun scaleImage(slideIndex: Int, imageId: String, factor: Float) {
        if (activePresentation is org.apache.poi.hslf.usermodel.HSLFSlideShow) return
        val ppt = activePresentation as? XMLSlideShow ?: return
        val slides = ppt.slides
        if (slideIndex !in slides.indices) return

        viewModelScope.launch(Dispatchers.IO) {
            val imageIndex = imageId.removePrefix("img_${slideIndex}_").toIntOrNull() ?: 0
            pushUndoState()
            val slide = slides[slideIndex]
            val (slideWidthEmu, slideHeightEmu) = getSlideDimensionsEmu(ppt)
            var picIdx = 0
            for (shape in slide.shapes) {
                val picData = extractPictureDataFromShape(shape, slide)
                if (picData != null && picData.first.isNotEmpty()) {
                    val bounds = getShapeNormalizedBounds(shape, slide, slideWidthEmu, slideHeightEmu)
                    val isBg = (bounds?.get(2) ?: 0f) * (bounds?.get(3) ?: 0f) >= 0.85f && (bounds?.get(0) ?: 0f) <= 0.05f && (bounds?.get(1) ?: 0f) <= 0.05f
                    if (!isBg) {
                        if (picIdx == imageIndex) {
                            val xmlObj = (try { shape.javaClass.getMethod("getXmlObject").invoke(shape) } catch (_: Throwable) { null })
                                ?: getXmlObjectReflection(shape)
                            if (xmlObj is org.apache.xmlbeans.XmlObject) {
                                updateShapeExt(xmlObj, factor)
                            }
                            break
                        }
                        picIdx++
                    }
                }
            }

            _loadState.value = PptxLoadState.Success(
                presentation = PptxPresentation(parseAllSlides(ppt)),
                fileName = File(activeFilePath ?: "presentation.pptx").name
            )
        }
    }

    fun deleteImage(slideIndex: Int, imageId: String) {
        if (activePresentation is org.apache.poi.hslf.usermodel.HSLFSlideShow) return
        val ppt = activePresentation as? XMLSlideShow ?: return
        val slides = ppt.slides
        if (slideIndex !in slides.indices) return

        viewModelScope.launch(Dispatchers.IO) {
            val imageIndex = imageId.removePrefix("img_${slideIndex}_").toIntOrNull() ?: 0
            pushUndoState()
            val slide = slides[slideIndex]
            val (slideWidthEmu, slideHeightEmu) = getSlideDimensionsEmu(ppt)
            var picIdx = 0
            for (shape in slide.shapes) {
                val picData = extractPictureDataFromShape(shape, slide)
                if (picData != null && picData.first.isNotEmpty()) {
                    val bounds = getShapeNormalizedBounds(shape, slide, slideWidthEmu, slideHeightEmu)
                    val isBg = (bounds?.get(2) ?: 0f) * (bounds?.get(3) ?: 0f) >= 0.85f && (bounds?.get(0) ?: 0f) <= 0.05f && (bounds?.get(1) ?: 0f) <= 0.05f
                    if (!isBg) {
                        if (picIdx == imageIndex) {
                            try {
                                slide.removeShape(shape as XSLFShape)
                            } catch (t: Throwable) {
                                try {
                                    val m = slide.javaClass.getMethod("removeShape", Shape::class.java)
                                    m.invoke(slide, shape)
                                } catch (t2: Throwable) {
                                    t2.printStackTrace()
                                }
                            }
                            break
                        }
                        picIdx++
                    }
                }
            }

            _loadState.value = PptxLoadState.Success(
                presentation = PptxPresentation(parseAllSlides(ppt)),
                fileName = File(activeFilePath ?: "presentation.pptx").name
            )
        }
    }

    private fun updateShapeExt(xmlObj: org.apache.xmlbeans.XmlObject, factor: Float) {
        try {
            val cursor = xmlObj.newCursor()
            val dmlNs = "http://schemas.openxmlformats.org/drawingml/2006/main"
            val pmlNs = "http://schemas.openxmlformats.org/presentationml/2006/main"
            val foundSpPr = cursor.toChild(javax.xml.namespace.QName(pmlNs, "spPr")) || cursor.toChild(javax.xml.namespace.QName(dmlNs, "spPr"))
            if (foundSpPr && cursor.toChild(javax.xml.namespace.QName(dmlNs, "xfrm"))) {
                var curX = 0L
                var curY = 0L
                var curCx = 0L
                var curCy = 0L
                if (cursor.toChild(javax.xml.namespace.QName(dmlNs, "off"))) {
                    curX = cursor.getAttributeText(javax.xml.namespace.QName("x"))?.toLongOrNull() ?: 0L
                    curY = cursor.getAttributeText(javax.xml.namespace.QName("y"))?.toLongOrNull() ?: 0L
                    cursor.toParent()
                }
                if (cursor.toChild(javax.xml.namespace.QName(dmlNs, "ext"))) {
                    curCx = cursor.getAttributeText(javax.xml.namespace.QName("cx"))?.toLongOrNull() ?: 0L
                    curCy = cursor.getAttributeText(javax.xml.namespace.QName("cy"))?.toLongOrNull() ?: 0L
                    val newCx = (curCx * factor).toLong().coerceAtLeast(100000L)
                    val newCy = (curCy * factor).toLong().coerceAtLeast(100000L)
                    cursor.setAttributeText(javax.xml.namespace.QName("cx"), newCx.toString())
                    cursor.setAttributeText(javax.xml.namespace.QName("cy"), newCy.toString())
                    cursor.toParent()
                    if (cursor.toChild(javax.xml.namespace.QName(dmlNs, "off"))) {
                        val newX = (curX - (newCx - curCx) / 2).coerceAtLeast(0L)
                        val newY = (curY - (newCy - curCy) / 2).coerceAtLeast(0L)
                        cursor.setAttributeText(javax.xml.namespace.QName("x"), newX.toString())
                        cursor.setAttributeText(javax.xml.namespace.QName("y"), newY.toString())
                        cursor.toParent()
                    }
                }
            }
            cursor.dispose()
        } catch (t: Throwable) {
            t.printStackTrace()
        }
    }

    fun moveShape(slideIndex: Int, shapeId: String, deltaXFrac: Float, deltaYFrac: Float) {
        if (activePresentation is org.apache.poi.hslf.usermodel.HSLFSlideShow) return
        val ppt = activePresentation as? XMLSlideShow ?: return
        val slides = ppt.slides
        if (slideIndex !in slides.indices) return

        viewModelScope.launch(Dispatchers.IO) {
            pushUndoState()
            val slide = slides[slideIndex]
            val (slideWidthEmu, slideHeightEmu) = getSlideDimensionsEmu(ppt)
            val deltaXEmu = (deltaXFrac * slideWidthEmu).toLong()
            val deltaYEmu = (deltaYFrac * slideHeightEmu).toLong()

            val shape = findShapeById(slide, shapeId)
            if (shape != null) {
                val xmlObj = (try { shape.javaClass.getMethod("getXmlObject").invoke(shape) } catch (_: Throwable) { null })
                    ?: getXmlObjectReflection(shape)
                if (xmlObj is org.apache.xmlbeans.XmlObject) {
                    updateShapePosition(xmlObj, deltaXEmu, deltaYEmu)
                }
            }

            _loadState.value = PptxLoadState.Success(
                presentation = PptxPresentation(parseAllSlides(ppt)),
                fileName = File(activeFilePath ?: "presentation.pptx").name
            )
        }
    }

    fun resizeShape(slideIndex: Int, shapeId: String, factor: Float) {
        if (activePresentation is org.apache.poi.hslf.usermodel.HSLFSlideShow) return
        val ppt = activePresentation as? XMLSlideShow ?: return
        val slides = ppt.slides
        if (slideIndex !in slides.indices) return

        viewModelScope.launch(Dispatchers.IO) {
            pushUndoState()
            val slide = slides[slideIndex]
            val shape = findShapeById(slide, shapeId)
            if (shape != null) {
                val xmlObj = (try { shape.javaClass.getMethod("getXmlObject").invoke(shape) } catch (_: Throwable) { null })
                    ?: getXmlObjectReflection(shape)
                if (xmlObj is org.apache.xmlbeans.XmlObject) {
                    updateShapeExt(xmlObj, factor)
                }
            }

            _loadState.value = PptxLoadState.Success(
                presentation = PptxPresentation(parseAllSlides(ppt)),
                fileName = File(activeFilePath ?: "presentation.pptx").name
            )
        }
    }

    fun moveImage(slideIndex: Int, imageId: String, deltaXFrac: Float, deltaYFrac: Float) {
        if (activePresentation is org.apache.poi.hslf.usermodel.HSLFSlideShow) return
        val ppt = activePresentation as? XMLSlideShow ?: return
        val slides = ppt.slides
        if (slideIndex !in slides.indices) return

        viewModelScope.launch(Dispatchers.IO) {
            val imageIndex = imageId.removePrefix("img_${slideIndex}_").toIntOrNull() ?: 0
            pushUndoState()
            val slide = slides[slideIndex]
            val (slideWidthEmu, slideHeightEmu) = getSlideDimensionsEmu(ppt)
            val deltaXEmu = (deltaXFrac * slideWidthEmu).toLong()
            val deltaYEmu = (deltaYFrac * slideHeightEmu).toLong()

            var picIdx = 0
            for (shape in slide.shapes) {
                val picData = extractPictureDataFromShape(shape, slide)
                if (picData != null && picData.first.isNotEmpty()) {
                    val bounds = getShapeNormalizedBounds(shape, slide, slideWidthEmu, slideHeightEmu)
                    val isBg = (bounds?.get(2) ?: 0f) * (bounds?.get(3) ?: 0f) >= 0.85f && (bounds?.get(0) ?: 0f) <= 0.05f && (bounds?.get(1) ?: 0f) <= 0.05f
                    if (!isBg) {
                        if (picIdx == imageIndex) {
                            val xmlObj = (try { shape.javaClass.getMethod("getXmlObject").invoke(shape) } catch (_: Throwable) { null })
                                ?: getXmlObjectReflection(shape)
                            if (xmlObj is org.apache.xmlbeans.XmlObject) {
                                updateShapePosition(xmlObj, deltaXEmu, deltaYEmu)
                            }
                            break
                        }
                        picIdx++
                    }
                }
            }

            _loadState.value = PptxLoadState.Success(
                presentation = PptxPresentation(parseAllSlides(ppt)),
                fileName = File(activeFilePath ?: "presentation.pptx").name
            )
        }
    }

    private fun updateShapePosition(xmlObj: org.apache.xmlbeans.XmlObject, deltaXEmu: Long, deltaYEmu: Long) {
        try {
            val cursor = xmlObj.newCursor()
            val dmlNs = "http://schemas.openxmlformats.org/drawingml/2006/main"
            val pmlNs = "http://schemas.openxmlformats.org/presentationml/2006/main"
            val foundSpPr = cursor.toChild(javax.xml.namespace.QName(pmlNs, "spPr")) || cursor.toChild(javax.xml.namespace.QName(dmlNs, "spPr"))
            if (foundSpPr && cursor.toChild(javax.xml.namespace.QName(dmlNs, "xfrm"))) {
                if (cursor.toChild(javax.xml.namespace.QName(dmlNs, "off"))) {
                    val curX = cursor.getAttributeText(javax.xml.namespace.QName("x"))?.toLongOrNull() ?: 0L
                    val curY = cursor.getAttributeText(javax.xml.namespace.QName("y"))?.toLongOrNull() ?: 0L
                    val newX = (curX + deltaXEmu).coerceAtLeast(0L)
                    val newY = (curY + deltaYEmu).coerceAtLeast(0L)
                    cursor.setAttributeText(javax.xml.namespace.QName("x"), newX.toString())
                    cursor.setAttributeText(javax.xml.namespace.QName("y"), newY.toString())
                    cursor.toParent()
                }
            }
            cursor.dispose()
        } catch (t: Throwable) {
            t.printStackTrace()
        }
    }

    fun addSlide(afterIndex: Int, onSlideAdded: ((newIndex: Int) -> Unit)? = null) {
        if (activePresentation is org.apache.poi.hslf.usermodel.HSLFSlideShow) {
            viewModelScope.launch {
                _saveStatus.emit("Editing is not supported for legacy PowerPoint (.ppt) documents. Please save as .pptx format to edit.")
            }
            return
        }
        val ppt = activePresentation as? XMLSlideShow ?: return
        val insertIndex = (afterIndex + 1).coerceIn(0, ppt.slides.size)
        viewModelScope.launch(Dispatchers.IO) {
            pushUndoState()
            try {
                val layout = try {
                    ppt.slides.getOrNull(afterIndex)?.slideLayout
                        ?: ppt.slideMasters.firstOrNull()?.slideLayouts?.firstOrNull()
                } catch (_: Throwable) { null }

                val newSlide = if (layout != null) {
                    try {
                        ppt.javaClass.getMethod("createSlide", layout.javaClass).invoke(ppt, layout) as? XSLFSlide
                    } catch (_: Throwable) {
                        ppt.createSlide()
                    }
                } else {
                    ppt.createSlide()
                }

                if (newSlide != null) {
                    try {
                        ppt.setSlideOrder(newSlide, insertIndex)
                    } catch (t: Throwable) {
                        t.printStackTrace()
                    }

                    // Add standard Title and Content placeholders if the slide has no shapes
                    try {
                        if (newSlide.shapes.isEmpty()) {
                            val (slideW, slideH) = getSlideDimensionsEmu(ppt)

                            // 1. Title box
                            val titleBox = newSlide.createTextBox()
                            val tp = titleBox.addNewTextParagraph()
                            val tr = tp.addNewTextRun()
                            tr.setText("Tap to add title")
                            setRunProperties(tr, "#1E293B", 28f, isBold = true)

                            val titleSp = getXmlObjectReflection(titleBox)
                            val titleSpPr = try {
                                titleSp?.javaClass?.getMethod("getSpPr")?.invoke(titleSp)
                                    ?: titleSp?.javaClass?.getMethod("addNewSpPr")?.invoke(titleSp)
                            } catch (_: Throwable) { null }
                            val titleXfrm = try {
                                titleSpPr?.javaClass?.getMethod("getXfrm")?.invoke(titleSpPr)
                                    ?: titleSpPr?.javaClass?.getMethod("addNewXfrm")?.invoke(titleSpPr)
                            } catch (_: Throwable) { null }
                            if (titleXfrm != null) {
                                val off = try { titleXfrm.javaClass.getMethod("getOff").invoke(titleXfrm) ?: titleXfrm.javaClass.getMethod("addNewOff").invoke(titleXfrm) } catch (_: Throwable) { null }
                                val ext = try { titleXfrm.javaClass.getMethod("getExt").invoke(titleXfrm) ?: titleXfrm.javaClass.getMethod("addNewExt").invoke(titleXfrm) } catch (_: Throwable) { null }
                                off?.javaClass?.getMethod("setX", Long::class.javaPrimitiveType)?.invoke(off, (slideW * 0.08f).toLong())
                                off?.javaClass?.getMethod("setY", Long::class.javaPrimitiveType)?.invoke(off, (slideH * 0.12f).toLong())
                                ext?.javaClass?.getMethod("setCx", Long::class.javaPrimitiveType)?.invoke(ext, (slideW * 0.84f).toLong())
                                ext?.javaClass?.getMethod("setCy", Long::class.javaPrimitiveType)?.invoke(ext, (slideH * 0.18f).toLong())
                            }

                            // 2. Subtitle / body content box
                            val bodyBox = newSlide.createTextBox()
                            val bp = bodyBox.addNewTextParagraph()
                            val br = bp.addNewTextRun()
                            br.setText("Tap to add text")
                            setRunProperties(br, "#64748B", 18f)

                            val bodySp = getXmlObjectReflection(bodyBox)
                            val bodySpPr = try {
                                bodySp?.javaClass?.getMethod("getSpPr")?.invoke(bodySp)
                                    ?: bodySp?.javaClass?.getMethod("addNewSpPr")?.invoke(bodySp)
                            } catch (_: Throwable) { null }
                            val bodyXfrm = try {
                                bodySpPr?.javaClass?.getMethod("getXfrm")?.invoke(bodySpPr)
                                    ?: bodySpPr?.javaClass?.getMethod("addNewXfrm")?.invoke(bodySpPr)
                            } catch (_: Throwable) { null }
                            if (bodyXfrm != null) {
                                val off = try { bodyXfrm.javaClass.getMethod("getOff").invoke(bodyXfrm) ?: bodyXfrm.javaClass.getMethod("addNewOff").invoke(bodyXfrm) } catch (_: Throwable) { null }
                                val ext = try { bodyXfrm.javaClass.getMethod("getExt").invoke(bodyXfrm) ?: bodyXfrm.javaClass.getMethod("addNewExt").invoke(bodyXfrm) } catch (_: Throwable) { null }
                                off?.javaClass?.getMethod("setX", Long::class.javaPrimitiveType)?.invoke(off, (slideW * 0.08f).toLong())
                                off?.javaClass?.getMethod("setY", Long::class.javaPrimitiveType)?.invoke(off, (slideH * 0.36f).toLong())
                                ext?.javaClass?.getMethod("setCx", Long::class.javaPrimitiveType)?.invoke(ext, (slideW * 0.84f).toLong())
                                ext?.javaClass?.getMethod("setCy", Long::class.javaPrimitiveType)?.invoke(ext, (slideH * 0.45f).toLong())
                            }
                        }
                    } catch (t: Throwable) {
                        t.printStackTrace()
                    }
                }
            } catch (t: Throwable) {
                t.printStackTrace()
            }

            _loadState.value = PptxLoadState.Success(
                presentation = PptxPresentation(parseAllSlides(ppt)),
                fileName = File(activeFilePath ?: "presentation.pptx").name
            )
            withContext(Dispatchers.Main) {
                onSlideAdded?.invoke(insertIndex)
            }
        }
    }

    fun deleteSlide(index: Int) {
        if (activePresentation is org.apache.poi.hslf.usermodel.HSLFSlideShow) {
            viewModelScope.launch {
                _saveStatus.emit("Editing is not supported for legacy PowerPoint (.ppt) documents. Please save as .pptx format to edit.")
            }
            return
        }
        val ppt = activePresentation as? XMLSlideShow ?: return
        val slides = ppt.slides
        if (index in slides.indices) {
            viewModelScope.launch(Dispatchers.IO) {
                pushUndoState()
                try {
                    ppt.removeSlide(index)
                } catch (t: Throwable) {
                    t.printStackTrace()
                }
                _loadState.value = PptxLoadState.Success(
                    presentation = PptxPresentation(parseAllSlides(ppt)),
                    fileName = File(activeFilePath!!).name
                )
            }
        }
    }

    fun duplicateSlide(index: Int, onSlideDuplicated: ((Int) -> Unit)? = null) {
        if (activePresentation is org.apache.poi.hslf.usermodel.HSLFSlideShow) {
            viewModelScope.launch {
                _saveStatus.emit("Editing is not supported for legacy PowerPoint (.ppt) documents. Please save as .pptx format to edit.")
            }
            return
        }
        val ppt = activePresentation as? XMLSlideShow ?: return
        val slides = ppt.slides
        if (index in slides.indices) {
            viewModelScope.launch(Dispatchers.IO) {
                pushUndoState()
                try {
                    val originalSlide = slides[index]
                    val layout = originalSlide.slideLayout
                    val newSlide = ppt.javaClass.getMethod("createSlide", layout.javaClass).invoke(ppt, layout) as XSLFSlide

                    val originalBgColor = getSlideBgColorHex(originalSlide)
                    if (originalBgColor != null) {
                        setSlideBgColorHex(newSlide, originalBgColor)
                    }

                originalSlide.shapes.forEach { shape ->
                    try {
                        if (shape is XSLFTextShape) {
                            val newShape = newSlide.createTextBox()
                            newShape.clearText()
                            newShape.setText(shape.text)
                            // Preserve font formatting from original runs
                            val origParas = shape.textParagraphs
                            val newParas = newShape.textParagraphs
                            if (origParas.isNotEmpty() && newParas.isNotEmpty()) {
                                val origRuns = origParas[0].textRuns
                                val newRuns = newParas[0].textRuns
                                if (origRuns.isNotEmpty()) {
                                    newShape.clearText()
                                    val newPara = newShape.addNewTextParagraph()
                                    origRuns.forEach { run ->
                                        val newRun = newPara.addNewTextRun()
                                        newRun.setText(run.rawText)
                                        newRun.isBold = run.isBold
                                        newRun.isItalic = run.isItalic
                                        newRun.isUnderlined = run.isUnderlined
                                        setRunProperties(newRun, extractTextRunColorHex(run), run.fontSize.toFloat())
                                    }
                                }
                            }
                            // Preserve shape position and size
                            val xmlBounds = getXmlShapeBoundsNormalized(
                                shape,
                                getSlideDimensionsEmu(ppt).first,
                                getSlideDimensionsEmu(ppt).second
                            )
                            if (xmlBounds != null) {
                                val newSp = getXmlObjectReflection(newShape)
                                val newSpPr = try {
                                    newSp?.javaClass?.getMethod("getSpPr")?.invoke(newSp)
                                        ?: newSp?.javaClass?.getMethod("addNewSpPr")?.invoke(newSp)
                                } catch (t: Throwable) { null }
                                val newXfrm = try {
                                    newSpPr?.javaClass?.getMethod("getXfrm")?.invoke(newSpPr)
                                        ?: newSpPr?.javaClass?.getMethod("addNewXfrm")?.invoke(newSpPr)
                                } catch (t: Throwable) { null }
                                if (newXfrm != null) {
                                    val (slideW, slideH) = getSlideDimensionsEmu(ppt)
                                    val off = try {
                                        newXfrm.javaClass.getMethod("getOff").invoke(newXfrm)
                                            ?: newXfrm.javaClass.getMethod("addNewOff").invoke(newXfrm)
                                    } catch (t: Throwable) { null }
                                    val ext = try {
                                        newXfrm.javaClass.getMethod("getExt").invoke(newXfrm)
                                            ?: newXfrm.javaClass.getMethod("addNewExt").invoke(newXfrm)
                                    } catch (t: Throwable) { null }
                                    if (off != null) {
                                        off.javaClass.getMethod("setX", Long::class.javaPrimitiveType).invoke(off, (xmlBounds[0] * slideW).toLong())
                                        off.javaClass.getMethod("setY", Long::class.javaPrimitiveType).invoke(off, (xmlBounds[1] * slideH).toLong())
                                    }
                                    if (ext != null) {
                                        ext.javaClass.getMethod("setCx", Long::class.javaPrimitiveType).invoke(ext, (xmlBounds[2] * slideW).toLong())
                                        ext.javaClass.getMethod("setCy", Long::class.javaPrimitiveType).invoke(ext, (xmlBounds[3] * slideH).toLong())
                                    }
                                }
                            }
                        } else if (shape is org.apache.poi.sl.usermodel.PictureShape<*, *>) {
                            try {
                                val picData = shape.pictureData
                                val imageBytes = picData.data
                                if (imageBytes != null && imageBytes.isNotEmpty()) {
                                    val newPicData = ppt.addPicture(imageBytes, picData.type)
                                    val newPicShape = newSlide.createPicture(newPicData)
                                    val xmlBounds = getXmlShapeBoundsNormalized(
                                        shape,
                                        getSlideDimensionsEmu(ppt).first,
                                        getSlideDimensionsEmu(ppt).second
                                    )
                                    if (xmlBounds != null) {
                                        val newSp = getXmlObjectReflection(newPicShape)
                                        val newSpPr = try {
                                            newSp?.javaClass?.getMethod("getSpPr")?.invoke(newSp)
                                                ?: newSp?.javaClass?.getMethod("addNewSpPr")?.invoke(newSp)
                                        } catch (t: Throwable) { null }
                                        val newXfrm = try {
                                            newSpPr?.javaClass?.getMethod("getXfrm")?.invoke(newSpPr)
                                                ?: newSpPr?.javaClass?.getMethod("addNewXfrm")?.invoke(newSpPr)
                                        } catch (t: Throwable) { null }
                                        if (newXfrm != null) {
                                            val (slideW, slideH) = getSlideDimensionsEmu(ppt)
                                            val off = try {
                                                newXfrm.javaClass.getMethod("getOff").invoke(newXfrm)
                                                    ?: newXfrm.javaClass.getMethod("addNewOff").invoke(newXfrm)
                                            } catch (t: Throwable) { null }
                                            val ext = try {
                                                newXfrm.javaClass.getMethod("getExt").invoke(newXfrm)
                                                    ?: newXfrm.javaClass.getMethod("addNewExt").invoke(newXfrm)
                                            } catch (t: Throwable) { null }
                                            if (off != null) {
                                                off.javaClass.getMethod("setX", Long::class.javaPrimitiveType).invoke(off, (xmlBounds[0] * slideW).toLong())
                                                off.javaClass.getMethod("setY", Long::class.javaPrimitiveType).invoke(off, (xmlBounds[1] * slideH).toLong())
                                            }
                                            if (ext != null) {
                                                ext.javaClass.getMethod("setCx", Long::class.javaPrimitiveType).invoke(ext, (xmlBounds[2] * slideW).toLong())
                                                ext.javaClass.getMethod("setCy", Long::class.javaPrimitiveType).invoke(ext, (xmlBounds[3] * slideH).toLong())
                                            }
                                        }
                                    }
                                }
                            } catch (t: Throwable) { t.printStackTrace() }
                        }
                    } catch (t: Throwable) {
                        t.printStackTrace()
                    }
                }
            } catch (t: Throwable) {
                t.printStackTrace()
            }

            _loadState.value = PptxLoadState.Success(
                presentation = PptxPresentation(parseAllSlides(ppt)),
                fileName = File(activeFilePath!!).name
            )
            withContext(Dispatchers.Main) {
                onSlideDuplicated?.invoke(ppt.slides.size - 1)
            }
        }
    }
}

    private fun getAllShapesForSlide(slide: XSLFSlide): List<org.apache.poi.sl.usermodel.Shape<*, *>> {
        val allShapes = mutableListOf<org.apache.poi.sl.usermodel.Shape<*, *>>()
        fun collectShapes(shapeList: List<org.apache.poi.sl.usermodel.Shape<*, *>>, isMasterOrLayout: Boolean = false) {
            for (sh in shapeList) {
                if (isMasterOrLayout && sh is org.apache.poi.sl.usermodel.SimpleShape<*, *> && sh.isPlaceholder) {
                    continue
                }
                if (sh is org.apache.poi.sl.usermodel.GroupShape<*, *>) {
                    val nested = try { sh.shapes } catch (t: Throwable) { emptyList() }
                    collectShapes(nested, isMasterOrLayout)
                } else {
                    allShapes.add(sh)
                }
            }
        }
        val showMaster = try {
            (slide.javaClass.getMethod("getDisplayMasterShapes").invoke(slide) as? Boolean) ?: true
        } catch (_: Throwable) { true }
        if (showMaster) {
            try {
                val masterShapes = slide.slideLayout?.slideMaster?.shapes ?: emptyList()
                collectShapes(masterShapes, isMasterOrLayout = true)
            } catch (_: Throwable) { }
            try {
                val layoutShapes = slide.slideLayout?.shapes ?: emptyList()
                collectShapes(layoutShapes, isMasterOrLayout = true)
            } catch (_: Throwable) { }
        }
        val rootShapes = try { slide.shapes } catch (t: Throwable) { emptyList() }
        collectShapes(rootShapes, isMasterOrLayout = false)
        return allShapes
    }

    private fun findShapeById(slide: XSLFSlide, shapeId: String): org.apache.poi.sl.usermodel.Shape<*, *>? {
        val allShapes = getAllShapesForSlide(slide)
        if (shapeId.startsWith("shape_")) {
            val targetId = shapeId.removePrefix("shape_").toIntOrNull()
            if (targetId != null) {
                for (shape in allShapes) {
                    val sId = try { (shape as? XSLFShape)?.shapeId } catch (_: Throwable) { null }
                    if (sId == targetId) return shape
                }
            }
        }
        if (shapeId == "title") {
            var titleFound = false
            for (shape in allShapes) {
                if (shape is org.apache.poi.sl.usermodel.TextShape<*, *>) {
                    val isTitle = try {
                        shape.placeholder == Placeholder.TITLE || shape.placeholder == Placeholder.CENTERED_TITLE
                    } catch (t: Throwable) {
                        shape.shapeName.lowercase().contains("title")
                    }
                    if (isTitle && !titleFound) {
                        return shape
                    }
                }
            }
        } else if (shapeId.startsWith("body_")) {
            val targetIdx = shapeId.removePrefix("body_").toIntOrNull() ?: -1
            var bodyCount = 0
            var titleFound = false
            for (shape in allShapes) {
                if (shape is org.apache.poi.sl.usermodel.TextShape<*, *>) {
                    val isTitle = try {
                        shape.placeholder == Placeholder.TITLE || shape.placeholder == Placeholder.CENTERED_TITLE
                    } catch (t: Throwable) {
                        shape.shapeName.lowercase().contains("title")
                    }
                    val isDistinctTitle = isTitle && !titleFound
                    if (isDistinctTitle) {
                        titleFound = true
                    } else {
                        val hasText = try { shape.textParagraphs.isNotEmpty() } catch (_: Throwable) { false }
                        if (hasText) {
                            if (bodyCount == targetIdx) return shape
                            bodyCount++
                        }
                    }
                }
            }
        } else if (shapeId.startsWith("table_cell_")) {
            val parts = shapeId.split("_")
            if (parts.size >= 4) {
                val r = parts[2].toIntOrNull() ?: 0
                val c = parts[3].toIntOrNull() ?: 0
                for (shape in allShapes) {
                    if (shape is org.apache.poi.sl.usermodel.TableShape<*, *>) {
                        val cell = try { shape.getCell(r, c) } catch (t: Throwable) { null }
                        if (cell != null) return cell
                    }
                }
            }
        }
        return null
    }

    suspend fun updateShapeTextSync(slideIndex: Int, shapeId: String, newText: String) = withContext(Dispatchers.IO) {
        if (activePresentation is org.apache.poi.hslf.usermodel.HSLFSlideShow) {
            _saveStatus.emit("Editing is not supported for legacy PowerPoint (.ppt) documents. Please save as .pptx format to edit.")
            return@withContext
        }
        val ppt = activePresentation as? XMLSlideShow ?: return@withContext
        val slides = ppt.slides
        if (slideIndex !in slides.indices) return@withContext

        pushUndoState()
        val slide = slides[slideIndex]
        val shape = findShapeById(slide, shapeId)
        if (shape is XSLFTextShape) {
            val lines = newText.split("\n")

            // Look up existing shape from currently rendered UI presentation state to preserve rendered font size & styles
            val currentUiPresentation = (_loadState.value as? PptxLoadState.Success)?.presentation
            val currentSlide = currentUiPresentation?.slides?.getOrNull(slideIndex)
            val currentUiShape = if (shapeId == "title") {
                currentSlide?.title
            } else {
                currentSlide?.textShapes?.firstOrNull { it.id == shapeId }
            }

            val fallbackDefaultSize = if (shapeId == "title" || currentUiShape?.isTitle == true) 28f else 18f
            val uiFontSize = currentUiShape?.fontSizePt?.takeIf { it >= 10f } ?: fallbackDefaultSize
            val uiBold = currentUiShape?.isBold ?: false
            val uiItalic = currentUiShape?.isItalic ?: false
            val uiUnderline = currentUiShape?.isUnderline ?: false
            val uiColorHex = currentUiShape?.textColorHex

            // 1. Update existing paragraphs or add new ones for each line
            for (i in lines.indices) {
                val lineText = lines[i]
                val p = if (i < shape.textParagraphs.size) {
                    shape.textParagraphs[i]
                } else {
                    val newPara = shape.addNewTextParagraph()
                    if (i > 0) {
                        try { newPara.indentLevel = shape.textParagraphs[i - 1].indentLevel } catch (_: Throwable) {}
                        try { newPara.textAlign = shape.textParagraphs[i - 1].textAlign } catch (_: Throwable) {}
                    }
                    newPara
                }

                val existingRun = p.textRuns.firstOrNull()
                val paraFontSize = existingRun?.let {
                    try { it.fontSize?.toFloat()?.takeIf { s -> s >= 10f } } catch (_: Throwable) { null }
                } ?: currentUiShape?.paragraphs?.getOrNull(i)?.fontSizePt?.takeIf { it >= 10f }
                  ?: uiFontSize
                val paraBold = existingRun?.isBold ?: currentUiShape?.paragraphs?.getOrNull(i)?.isBold ?: uiBold
                val paraItalic = existingRun?.isItalic ?: currentUiShape?.paragraphs?.getOrNull(i)?.isItalic ?: uiItalic
                val paraUnderline = existingRun?.isUnderlined ?: currentUiShape?.paragraphs?.getOrNull(i)?.isUnderline ?: uiUnderline
                val paraColorHex = existingRun?.let { extractTextRunColorHex(it) } ?: currentUiShape?.paragraphs?.getOrNull(i)?.textColorHex ?: uiColorHex

                val r = existingRun ?: p.addNewTextRun()
                r.setText(lineText)
                setRunProperties(r, paraColorHex, paraFontSize, paraBold, paraItalic, paraUnderline)

                while (p.textRuns.size > 1) {
                    val prevRunSize = p.textRuns.size
                    try {
                        p.removeTextRun(p.textRuns[p.textRuns.size - 1])
                    } catch (_: Throwable) { break }
                    if (p.textRuns.size >= prevRunSize) break
                }
            }

            // 2. Remove extra paragraphs if newText has fewer lines than shape currently has
            while (shape.textParagraphs.size > lines.size) {
                val prevParaSize = shape.textParagraphs.size
                try {
                    shape.removeTextParagraph(shape.textParagraphs[shape.textParagraphs.size - 1])
                } catch (_: Throwable) { break }
                if (shape.textParagraphs.size >= prevParaSize) break
            }
        }

        _loadState.value = PptxLoadState.Success(
            presentation = PptxPresentation(parseAllSlides(ppt)),
            fileName = File(activeFilePath ?: "presentation.pptx").name
        )
    }

    fun updateShapeText(slideIndex: Int, shapeId: String, newText: String) {
        if (activePresentation is org.apache.poi.hslf.usermodel.HSLFSlideShow) {
            viewModelScope.launch {
                _saveStatus.emit("Editing is not supported for legacy PowerPoint (.ppt) documents. Please save as .pptx format to edit.")
            }
            return
        }
        val ppt = activePresentation as? XMLSlideShow ?: return
        val slides = ppt.slides
        if (slideIndex !in slides.indices) return

        viewModelScope.launch(Dispatchers.IO) {
            updateShapeTextSync(slideIndex, shapeId, newText)
        }
    }

    fun applyShapeFormatting(
        slideIndex: Int,
        shapeId: String,
        isBold: Boolean? = null,
        isItalic: Boolean? = null,
        isUnderline: Boolean? = null,
        fontSizePt: Float? = null,
        textColorHex: String? = null,
        alignment: String? = null
    ) {
        if (activePresentation is org.apache.poi.hslf.usermodel.HSLFSlideShow) {
            viewModelScope.launch {
                _saveStatus.emit("Editing is not supported for legacy PowerPoint (.ppt) documents. Please save as .pptx format to edit.")
            }
            return
        }
        val ppt = activePresentation as? XMLSlideShow ?: return
        val slides = ppt.slides
        if (slideIndex !in slides.indices) return

        viewModelScope.launch(Dispatchers.IO) {
            pushUndoState()
            val slide = slides[slideIndex]
            val shape = findShapeById(slide, shapeId)
            if (shape is XSLFTextShape) {
                for (p in shape.textParagraphs) {
                    if (alignment != null) {
                        p.textAlign = when (alignment.uppercase()) {
                            "CENTER" -> org.apache.poi.sl.usermodel.TextParagraph.TextAlign.CENTER
                            "RIGHT" -> org.apache.poi.sl.usermodel.TextParagraph.TextAlign.RIGHT
                            "JUSTIFY" -> org.apache.poi.sl.usermodel.TextParagraph.TextAlign.JUSTIFY
                            else -> org.apache.poi.sl.usermodel.TextParagraph.TextAlign.LEFT
                        }
                    }
                    for (r in p.textRuns) {
                        if (isBold != null) r.isBold = isBold
                        if (isItalic != null) r.isItalic = isItalic
                        if (isUnderline != null) r.isUnderlined = isUnderline
                        val currentFontSize = fontSizePt ?: (try { r.fontSize?.toFloat() } catch (_: Throwable) { null } ?: 14f)
                        setRunProperties(r, textColorHex, currentFontSize, isBold, isItalic, isUnderline)
                    }
                }
            }

            _loadState.value = PptxLoadState.Success(
                presentation = PptxPresentation(parseAllSlides(ppt)),
                fileName = File(activeFilePath ?: "presentation.pptx").name
            )
        }
    }

    fun insertTextBox(slideIndex: Int, text: String = "Tap to add text") {
        if (activePresentation is org.apache.poi.hslf.usermodel.HSLFSlideShow) {
            viewModelScope.launch {
                _saveStatus.emit("Editing is not supported for legacy PowerPoint (.ppt) documents. Please save as .pptx format to edit.")
            }
            return
        }
        val ppt = activePresentation as? XMLSlideShow ?: return
        val slides = ppt.slides
        if (slideIndex !in slides.indices) return

        viewModelScope.launch(Dispatchers.IO) {
            pushUndoState()
            val slide = slides[slideIndex]
            try {
                val textBox = slide.createTextBox()
                val p = textBox.addNewTextParagraph()
                val r = p.addNewTextRun()
                r.setText(text)
                setRunProperties(r, "#000000", 18f)

                val sp = getXmlObjectReflection(textBox)
                if (sp != null) {
                    val spPr = try {
                        sp.javaClass.getMethod("getSpPr").invoke(sp)
                            ?: sp.javaClass.getMethod("addNewSpPr").invoke(sp)
                    } catch (t: Throwable) {
                        try { sp.javaClass.getMethod("addNewSpPr").invoke(sp) } catch (t2: Throwable) { null }
                    }
                    if (spPr != null) {
                        val xfrm = try {
                            spPr.javaClass.getMethod("getXfrm").invoke(spPr)
                                ?: spPr.javaClass.getMethod("addNewXfrm").invoke(spPr)
                        } catch (t: Throwable) {
                            try { spPr.javaClass.getMethod("addNewXfrm").invoke(spPr) } catch (t2: Throwable) { null }
                        }
                        if (xfrm != null) {
                            val off = try {
                                xfrm.javaClass.getMethod("getOff").invoke(xfrm)
                                    ?: xfrm.javaClass.getMethod("addNewOff").invoke(xfrm)
                        } catch (t: Throwable) {
                            try { xfrm.javaClass.getMethod("addNewOff").invoke(xfrm) } catch (t2: Throwable) { null }
                        }
                        if (off != null) {
                            off.javaClass.getMethod("setX", Long::class.javaPrimitiveType).invoke(off, 914400L * 2)
                            off.javaClass.getMethod("setY", Long::class.javaPrimitiveType).invoke(off, 914400L * 2)
                        }
                        val ext = try {
                            xfrm.javaClass.getMethod("getExt").invoke(xfrm)
                                ?: xfrm.javaClass.getMethod("addNewExt").invoke(xfrm)
                        } catch (t: Throwable) {
                            try { xfrm.javaClass.getMethod("addNewExt").invoke(xfrm) } catch (t2: Throwable) { null }
                        }
                        if (ext != null) {
                            ext.javaClass.getMethod("setCx", Long::class.javaPrimitiveType).invoke(ext, 914400L * 6)
                            ext.javaClass.getMethod("setCy", Long::class.javaPrimitiveType).invoke(ext, 914400L * 1)
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            t.printStackTrace()
        }

            _loadState.value = PptxLoadState.Success(
                presentation = PptxPresentation(parseAllSlides(ppt)),
                fileName = File(activeFilePath ?: "presentation.pptx").name
            )
        }
    }

    fun insertShape(
        slideIndex: Int,
        geometry: ShapeGeometryType = ShapeGeometryType.RECTANGLE,
        fillColorHex: String = "#3B82F6",
        borderColorHex: String = "#1D4ED8"
    ) {
        if (activePresentation is org.apache.poi.hslf.usermodel.HSLFSlideShow) {
            viewModelScope.launch {
                _saveStatus.emit("Editing is not supported for legacy PowerPoint (.ppt) documents. Please save as .pptx format to edit.")
            }
            return
        }
        val ppt = activePresentation as? XMLSlideShow ?: return
        val slides = ppt.slides
        if (slideIndex !in slides.indices) return

        viewModelScope.launch(Dispatchers.IO) {
            pushUndoState()
            val slide = slides[slideIndex]
            try {
                val autoShape = slide.createAutoShape()
                autoShape.shapeType = when (geometry) {
                    ShapeGeometryType.ROUNDED_RECTANGLE -> org.apache.poi.sl.usermodel.ShapeType.ROUND_RECT
                    ShapeGeometryType.ELLIPSE -> org.apache.poi.sl.usermodel.ShapeType.ELLIPSE
                    ShapeGeometryType.TRIANGLE -> org.apache.poi.sl.usermodel.ShapeType.TRIANGLE
                    ShapeGeometryType.RIGHT_ARROW -> org.apache.poi.sl.usermodel.ShapeType.RIGHT_ARROW
                    ShapeGeometryType.STAR -> org.apache.poi.sl.usermodel.ShapeType.STAR_5
                    ShapeGeometryType.LINE -> org.apache.poi.sl.usermodel.ShapeType.LINE
                    else -> org.apache.poi.sl.usermodel.ShapeType.RECT
                }

                val (slideW, slideH) = getSlideDimensionsEmu(ppt)
                val sp = getXmlObjectReflection(autoShape)
                if (sp != null) {
                    val spPr = try {
                        sp.javaClass.getMethod("getSpPr").invoke(sp)
                            ?: sp.javaClass.getMethod("addNewSpPr").invoke(sp)
                    } catch (t: Throwable) {
                        try { sp.javaClass.getMethod("addNewSpPr").invoke(sp) } catch (t2: Throwable) { null }
                    }
                    if (spPr != null) {
                        val xfrm = try {
                            spPr.javaClass.getMethod("getXfrm").invoke(spPr)
                                ?: spPr.javaClass.getMethod("addNewXfrm").invoke(spPr)
                        } catch (t: Throwable) {
                            try { spPr.javaClass.getMethod("addNewXfrm").invoke(spPr) } catch (t2: Throwable) { null }
                        }
                        if (xfrm != null) {
                            val off = try {
                                xfrm.javaClass.getMethod("getOff").invoke(xfrm)
                                    ?: xfrm.javaClass.getMethod("addNewOff").invoke(xfrm)
                            } catch (t: Throwable) {
                                try { xfrm.javaClass.getMethod("addNewOff").invoke(xfrm) } catch (t2: Throwable) { null }
                            }
                            if (off != null) {
                                val shapeW = (slideW * 0.35f).toLong()
                                val shapeH = (slideH * 0.30f).toLong()
                                val shapeX = ((slideW - shapeW) / 2).coerceAtLeast(0L)
                                val shapeY = ((slideH - shapeH) / 2).coerceAtLeast(0L)
                                off.javaClass.getMethod("setX", Long::class.javaPrimitiveType).invoke(off, shapeX)
                                off.javaClass.getMethod("setY", Long::class.javaPrimitiveType).invoke(off, shapeY)

                                val ext = try {
                                    xfrm.javaClass.getMethod("getExt").invoke(xfrm)
                                        ?: xfrm.javaClass.getMethod("addNewExt").invoke(xfrm)
                                } catch (t: Throwable) {
                                    try { xfrm.javaClass.getMethod("addNewExt").invoke(xfrm) } catch (t2: Throwable) { null }
                                }
                                if (ext != null) {
                                    ext.javaClass.getMethod("setCx", Long::class.javaPrimitiveType).invoke(ext, shapeW)
                                    ext.javaClass.getMethod("setCy", Long::class.javaPrimitiveType).invoke(ext, shapeH)
                                }
                            }
                        }

                        // Set solid fill color
                        try {
                            val fillRgb = android.graphics.Color.parseColor(fillColorHex)
                            val rgbBytes = byteArrayOf(
                                ((fillRgb shr 16) and 0xFF).toByte(),
                                ((fillRgb shr 8) and 0xFF).toByte(),
                                (fillRgb and 0xFF).toByte()
                            )
                            val solidFill = spPr.javaClass.getMethod("addNewSolidFill").invoke(spPr)
                            val srgbClr = solidFill.javaClass.getMethod("addNewSrgbClr").invoke(solidFill)
                            srgbClr.javaClass.getMethod("setVal", ByteArray::class.java).invoke(srgbClr, rgbBytes)
                        } catch (t: Throwable) {
                            t.printStackTrace()
                        }

                        // Set border / outline
                        try {
                            val borderRgb = android.graphics.Color.parseColor(borderColorHex)
                            val borderRgbBytes = byteArrayOf(
                                ((borderRgb shr 16) and 0xFF).toByte(),
                                ((borderRgb shr 8) and 0xFF).toByte(),
                                (borderRgb and 0xFF).toByte()
                            )
                            val ln = spPr.javaClass.getMethod("addNewLn").invoke(spPr)
                            ln.javaClass.getMethod("setW", Int::class.javaPrimitiveType).invoke(ln, 19050)
                            val lnSolidFill = ln.javaClass.getMethod("addNewSolidFill").invoke(ln)
                            val lnSrgbClr = lnSolidFill.javaClass.getMethod("addNewSrgbClr").invoke(lnSolidFill)
                            lnSrgbClr.javaClass.getMethod("setVal", ByteArray::class.java).invoke(lnSrgbClr, borderRgbBytes)
                        } catch (t: Throwable) {
                            t.printStackTrace()
                        }
                    }
                }
            } catch (t: Throwable) {
                t.printStackTrace()
            }

            _loadState.value = PptxLoadState.Success(
                presentation = PptxPresentation(parseAllSlides(ppt)),
                fileName = File(activeFilePath ?: "presentation.pptx").name
            )
        }
    }

    fun deleteShape(slideIndex: Int, shapeId: String) {
        if (activePresentation is org.apache.poi.hslf.usermodel.HSLFSlideShow) {
            viewModelScope.launch {
                _saveStatus.emit("Editing is not supported for legacy PowerPoint (.ppt) documents. Please save as .pptx format to edit.")
            }
            return
        }
        val ppt = activePresentation as? XMLSlideShow ?: return
        val slides = ppt.slides
        if (slideIndex !in slides.indices) return

        viewModelScope.launch(Dispatchers.IO) {
            pushUndoState()
            val slide = slides[slideIndex]
            val shape = findShapeById(slide, shapeId)
            if (shape != null) {
                if (shapeId.startsWith("table_cell_")) {
                    if (shape is XSLFTextShape) {
                        shape.clearText()
                    }
                } else {
                    try {
                        slide.removeShape(shape as XSLFShape)
                    } catch (t: Throwable) {
                        try {
                            val method = slide.javaClass.getMethod("removeShape", Shape::class.java)
                            method.invoke(slide, shape)
                        } catch (t2: Throwable) {
                            t2.printStackTrace()
                        }
                    }
                }
            }

            _loadState.value = PptxLoadState.Success(
                presentation = PptxPresentation(parseAllSlides(ppt)),
                fileName = File(activeFilePath ?: "presentation.pptx").name
            )
        }
    }

    fun commitChanges(onSuccess: (() -> Unit)? = null) {
        viewModelScope.launch {
            if (activePresentation is org.apache.poi.hslf.usermodel.HSLFSlideShow) {
                _saveStatus.emit("Editing is not supported for legacy PowerPoint (.ppt) documents. Please save as .pptx format to edit.")
                return@launch
            }
            val ppt = activePresentation
            val filePath = activeFilePath
            if (ppt == null || filePath == null) {
                _saveStatus.emit("No active presentation loaded.")
                return@launch
            }

            _isSaving.value = true
            var savedSuccessfully = false
            withContext(Dispatchers.IO) {
                var tempFile: File? = null
                try {
                    val targetFile = File(filePath)
                    val parentDir = targetFile.parentFile ?: File(System.getProperty("java.io.tmpdir") ?: ".")
                    tempFile = File.createTempFile("pptx_save_", ".pptx", parentDir)
                    FileOutputStream(tempFile).use { fos ->
                        ppt.write(fos)
                        fos.flush()
                    }
                    // Atomic publish: temp file + rename. copyTo(overwrite = true)
                    // truncates the destination before streaming, so a process death or a
                    // full disk mid-write used to leave the user's only presentation
                    // truncated. Mirrors the tmp+rename pattern already used by the DOCX and
                    // XLSX save paths.
                    val staged = File(parentDir, ".${targetFile.name}.save.tmp")
                    tempFile.copyTo(staged, overwrite = true)
                    if (!staged.renameTo(targetFile)) {
                        targetFile.delete()
                        if (!staged.renameTo(targetFile)) {
                            throw java.io.IOException("Atomic save rename failed")
                        }
                    }

                    // Also write back to external SAF URI if present
                    if (sourceUriString != null && sourceUriString!!.startsWith("content://")) {
                        try {
                            context.contentResolver.openOutputStream(Uri.parse(sourceUriString), "wt")?.use { os ->
                                tempFile.inputStream().use { input ->
                                    input.copyTo(os)
                                }
                                os.flush()
                            }
                        } catch (safEx: Exception) {
                            safEx.printStackTrace()
                        }
                    }

                    val effectiveUri = sourceUriString ?: Uri.fromFile(targetFile).toString()
                    recentFileRepository.insertRecentFile(
                        RecentFile(
                            fileUri = effectiveUri,
                            fileName = targetFile.name,
                            mimeType = "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                            fileSize = targetFile.length(),
                            lastOpened = System.currentTimeMillis(),
                            isOperation = true
                        )
                    )
                    _saveStatus.emit("Presentation changes committed successfully!")
                    savedSuccessfully = true
                } catch (t: Throwable) {
                    t.printStackTrace()
                    _saveStatus.emit("Failed to save changes: ${t.localizedMessage}")
                } finally {
                    try {
                        tempFile?.let { if (it.exists()) it.delete() }
                    } catch (_: Throwable) {}
                }
            }
            _isSaving.value = false
            if (savedSuccessfully) {
                withContext(Dispatchers.Main) {
                    onSuccess?.invoke()
                }
            }
        }
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
        searchJob?.cancel()
        if (query.isBlank()) {
            _searchResults.value = emptyList()
            _currentMatchIndex.value = -1
            return
        }
        // Off the main thread + debounced. Previously this scanned synchronously
        // on the caller (main) thread per keystroke, and silently returned empty
        // forever if typed before load finished (the screen re-runs the search
        // after load completes now).
        searchJob = viewModelScope.launch {
            delay(250)
            val presentation = (_loadState.value as? PptxLoadState.Success)?.presentation
                ?: return@launch
            val results = withContext(Dispatchers.Default) {
                PptxSearchEngine.search(presentation, query)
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
            activePresentation?.close()
        } catch (t: Throwable) {
            t.printStackTrace()
        }
        // Clean up temporary image files
        tempImageCache.values.forEach { file ->
            try { if (file.exists()) file.delete() } catch (t: Throwable) {}
        }
        tempImageCache.clear()
    }
}
