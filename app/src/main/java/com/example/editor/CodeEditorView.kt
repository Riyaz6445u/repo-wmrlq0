package com.example.editor

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.Spanned
import android.text.TextWatcher
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.appcompat.widget.AppCompatEditText
import androidx.core.content.ContextCompat
import com.example.R
import com.example.model.EditorLanguage
import com.example.ui.common.VerticalFastScrollbarView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

interface EditorStateListener {
    fun onCursorChanged(line: Int, column: Int)
    fun onTextModified(isDirty: Boolean, canUndo: Boolean, canRedo: Boolean)
    fun onFindStateChanged(matchCount: Int, currentIndex: Int)
    fun onFontSizeChanged(sizeSp: Float) {}
}

class CodeEditorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private val gutterView: LineNumberGutterView
    private val codeEditText: InnerCodeEditText
    private val verticalScrollbar: VerticalFastScrollbarView
    private val undoRedoManager = UndoRedoManager()
    private val findReplaceEngine = FindReplaceEngine()
    private val highlighter = SyntaxHighlighter(SyntaxPalette.fromContext(context))

    private var listener: EditorStateListener? = null
    private var language: EditorLanguage = EditorLanguage.PLAIN_TEXT
    private var isProgrammaticChange = false
    private var isReadOnlyMode = false
    private var isAutoIndentEnabled = true
    private var isWordWrapEnabled = false
    private var isLineNumbersVisible = true
    private var currentFontSizeSp = 14f
    private var isPinchZooming = false
    private var savedTextHash: Int = 0

    private var lineStartOffsets: IntArray = intArrayOf(0)
    private var findQuery: String = ""
    private var findOptions: FindOptions = FindOptions()

    private val highlightRunnable = Runnable { applyViewportHighlight() }

    init {
        orientation = HORIZONTAL
        setBackgroundColor(ContextCompat.getColor(context, R.color.editor_bg))

        gutterView = LineNumberGutterView(context).apply {
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT)
        }
        val editorContainer = FrameLayout(context).apply {
            layoutParams = LayoutParams(0, LayoutParams.MATCH_PARENT, 1f)
        }
        codeEditText = InnerCodeEditText(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val scrollbarWidth = (24 * resources.displayMetrics.density).toInt()
        verticalScrollbar = VerticalFastScrollbarView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                scrollbarWidth,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.END
            )
        }

        editorContainer.addView(codeEditText)
        editorContainer.addView(verticalScrollbar)

        addView(gutterView)
        addView(editorContainer)

        gutterView.attachEditor(codeEditText) { lineStartOffsets }
        verticalScrollbar.attachToEditText(codeEditText)

        codeEditText.setOnScrollChangeListener { _, _, _, _, _ ->
            gutterView.invalidate()
            verticalScrollbar.notifyScrollChanged()
            scheduleHighlight()
        }

        codeEditText.onSelectionListener = { selStart ->
            updateCursorPosition(selStart)
            gutterView.invalidate()
        }

        codeEditText.attachPinchZoom(
            getFontSize = { currentFontSizeSp },
            onZoomStart = { isPinchZooming = true },
            onZoomStep = { liveSize -> setFontSizeSp(liveSize, fromPinch = true) },
            onZoomFinished = { finalSize ->
                isPinchZooming = false
                val rounded = finalSize.roundToInt().toFloat().coerceIn(8f, 32f)
                setFontSizeSp(rounded, fromPinch = true)
                listener?.onFontSizeChanged(rounded)
            }
        )

        setupTextWatcherAndFilters()
        setFontSizeSp(14f)
        setWordWrap(false)
    }

    fun setEditorStateListener(stateListener: EditorStateListener?) {
        listener = stateListener
    }

    fun setDocumentContent(
        content: String,
        editorLanguage: EditorLanguage,
        readOnly: Boolean,
        cursorOffset: Int = 0,
        savedDirtyOverride: Boolean? = null
    ) {
        language = editorLanguage
        isProgrammaticChange = true
        undoRedoManager.clear()
        findReplaceEngine.findAll("", "", FindOptions())
        findQuery = ""

        codeEditText.setText(content)
        savedTextHash = if (savedDirtyOverride == true) {
            content.hashCode() xor 0x1337
        } else {
            content.hashCode()
        }
        rebuildLineOffsets(content)
        setReadOnly(readOnly)
        val safeCursor = cursorOffset.coerceIn(0, content.length)
        codeEditText.setSelection(safeCursor)
        isProgrammaticChange = false

        gutterView.updateGutterWidth(lineStartOffsets.size)
        gutterView.invalidate()
        verticalScrollbar.notifyContentChanged()
        applyViewportHighlight()
        updateCursorPosition(safeCursor)
        notifyModified()
    }

    fun getCursorOffset(): Int = codeEditText.selectionStart.coerceAtLeast(0)

    fun markSaved() {
        savedTextHash = getTextString().hashCode()
        notifyModified()
    }

    fun hasUnsavedChanges(): Boolean = getTextString().hashCode() != savedTextHash

    fun getTextString(): String = codeEditText.text?.toString() ?: ""

    fun getLineCountTotal(): Int = lineStartOffsets.size

    fun setLanguage(editorLanguage: EditorLanguage) {
        language = editorLanguage
        applyViewportHighlight()
    }

    fun setReadOnly(readOnly: Boolean) {
        isReadOnlyMode = readOnly
        codeEditText.showSoftInputOnFocus = !readOnly
        codeEditText.isCursorVisible = !readOnly
        if (readOnly) {
            codeEditText.clearFocus()
        }
    }

    fun isReadOnly(): Boolean = isReadOnlyMode

    fun setWordWrap(enabled: Boolean) {
        isWordWrapEnabled = enabled
        codeEditText.setHorizontallyScrolling(!enabled)
        if (enabled) {
            codeEditText.scrollTo(0, codeEditText.scrollY)
        }
        codeEditText.requestLayout()
        gutterView.post {
            gutterView.invalidate()
            verticalScrollbar.notifyContentChanged()
            applyViewportHighlight()
        }
    }

    fun setFontSizeSp(sizeSp: Float, fromPinch: Boolean = false) {
        if (!fromPinch && isPinchZooming) return
        val clamped = sizeSp.coerceIn(8f, 32f)
        if (abs(currentFontSizeSp - clamped) < 0.05f && codeEditText.textSize > 0f) {
            return
        }
        currentFontSizeSp = clamped
        codeEditText.setTextSize(TypedValue.COMPLEX_UNIT_SP, clamped)
        gutterView.setFontSizeSp(clamped)
        gutterView.updateGutterWidth(lineStartOffsets.size)
        gutterView.invalidate()
        verticalScrollbar.notifyContentChanged()
        scheduleHighlight()
    }

    fun setShowLineNumbers(show: Boolean) {
        isLineNumbersVisible = show
        gutterView.visibility = if (show) View.VISIBLE else View.GONE
    }

    fun setAutoIndent(enabled: Boolean) {
        isAutoIndentEnabled = enabled
    }

    fun canUndo(): Boolean = !isReadOnlyMode && undoRedoManager.canUndo
    fun canRedo(): Boolean = !isReadOnlyMode && undoRedoManager.canRedo

    fun undo() {
        if (isReadOnlyMode) return
        val editable = codeEditText.text ?: return
        isProgrammaticChange = true
        val newCursor = undoRedoManager.undo(editable)
        isProgrammaticChange = false
        if (newCursor != null) {
            codeEditText.setSelection(newCursor)
            onContentStructureChanged(editable)
        }
    }

    fun redo() {
        if (isReadOnlyMode) return
        val editable = codeEditText.text ?: return
        isProgrammaticChange = true
        val newCursor = undoRedoManager.redo(editable)
        isProgrammaticChange = false
        if (newCursor != null) {
            codeEditText.setSelection(newCursor)
            onContentStructureChanged(editable)
        }
    }

    fun selectAllText() {
        codeEditText.requestFocus()
        codeEditText.selectAll()
    }

    fun copySelection(): Boolean {
        val text = codeEditText.text ?: return false
        val start = codeEditText.selectionStart.coerceAtLeast(0)
        val end = codeEditText.selectionEnd.coerceAtLeast(0)
        val selected = if (start != end) {
            text.subSequence(minOf(start, end), maxOf(start, end)).toString()
        } else {
            text.toString()
        }
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("TextPad", selected))
        return true
    }

    fun cutSelection(): Boolean {
        if (isReadOnlyMode) return false
        val editable = codeEditText.text ?: return false
        val start = minOf(codeEditText.selectionStart, codeEditText.selectionEnd).coerceAtLeast(0)
        val end = maxOf(codeEditText.selectionStart, codeEditText.selectionEnd).coerceAtLeast(0)
        if (start == end) return false
        copySelection()
        editable.delete(start, end)
        return true
    }

    fun pasteFromClipboard(): Boolean {
        if (isReadOnlyMode) return false
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip ?: return false
        if (clip.itemCount == 0) return false
        val pasteText = clip.getItemAt(0).coerceToText(context)?.toString() ?: return false
        val editable = codeEditText.text ?: return false
        val start = minOf(codeEditText.selectionStart, codeEditText.selectionEnd).coerceAtLeast(0)
        val end = maxOf(codeEditText.selectionStart, codeEditText.selectionEnd).coerceAtLeast(0)
        editable.replace(start, end, pasteText)
        return true
    }

    fun find(query: String, options: FindOptions) {
        findQuery = query
        findOptions = options
        val matches = findReplaceEngine.findAll(getTextString(), query, options)
        if (matches.isNotEmpty()) {
            val match = findReplaceEngine.jumpToNearestFromCursor(codeEditText.selectionStart.coerceAtLeast(0))
            if (match != null) {
                revealRange(match)
            }
        }
        applyViewportHighlight()
        listener?.onFindStateChanged(matches.size, findReplaceEngine.currentIndex)
    }

    fun nextMatch() {
        val match = findReplaceEngine.nextMatch() ?: return
        revealRange(match)
        applyViewportHighlight()
        listener?.onFindStateChanged(findReplaceEngine.matches.size, findReplaceEngine.currentIndex)
    }

    fun prevMatch() {
        val match = findReplaceEngine.prevMatch() ?: return
        revealRange(match)
        applyViewportHighlight()
        listener?.onFindStateChanged(findReplaceEngine.matches.size, findReplaceEngine.currentIndex)
    }

    fun clearFind() {
        findQuery = ""
        findReplaceEngine.findAll("", "", FindOptions())
        applyViewportHighlight()
        listener?.onFindStateChanged(0, -1)
    }

    fun replaceCurrent(replacement: String): Boolean {
        if (isReadOnlyMode) return false
        val editable = codeEditText.text ?: return false
        val match = findReplaceEngine.currentMatch() ?: return false
        val start = match.first.coerceIn(0, editable.length)
        val end = (match.last + 1).coerceIn(start, editable.length)
        editable.replace(start, end, replacement)
        codeEditText.setSelection((start + replacement.length).coerceIn(0, editable.length))
        find(findQuery, findOptions)
        return true
    }

    fun replaceAll(query: String, replacement: String, options: FindOptions): Int {
        if (isReadOnlyMode || query.isEmpty()) return 0
        val editable = codeEditText.text ?: return 0
        val matches = findReplaceEngine.findAll(editable, query, options)
        if (matches.isEmpty()) return 0

        val builder = StringBuilder(editable.length)
        var lastEnd = 0
        for (range in matches) {
            builder.append(editable, lastEnd, range.first)
            builder.append(replacement)
            lastEnd = range.last + 1
        }
        builder.append(editable, lastEnd, editable.length)

        val previousText = editable.toString()
        val replacedText = builder.toString()
        isProgrammaticChange = true
        undoRedoManager.recordEdit(0, previousText, replacedText)
        editable.replace(0, editable.length, replacedText)
        isProgrammaticChange = false

        onContentStructureChanged(editable)
        find(query, options)
        return matches.size
    }

    private fun revealRange(range: IntRange) {
        val len = codeEditText.text?.length ?: 0
        val start = range.first.coerceIn(0, len)
        val end = (range.last + 1).coerceIn(start, len)
        codeEditText.setSelection(start, end)
        val layout = codeEditText.layout ?: return
        val line = layout.getLineForOffset(start)
        val y = layout.getLineTop(line) - codeEditText.height / 3
        codeEditText.scrollTo(codeEditText.scrollX, max(0, y))
        codeEditText.invalidate()
    }

    private fun setupTextWatcherAndFilters() {
        // Block edits when Read-Only without breaking text selection
        val readOnlyFilter = InputFilter { _, _, _, dest, dstart, dend ->
            if (isReadOnlyMode && !isProgrammaticChange) {
                dest.subSequence(dstart, dend)
            } else {
                null
            }
        }
        codeEditText.filters = arrayOf(readOnlyFilter)

        var deletedBeforeChange = ""
        var changeStartOffset = 0
        var pendingAutoIndentPos = -1
        var pendingAutoIndentText = ""

        codeEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                if (isProgrammaticChange || undoRedoManager.isApplyingHistory || s == null) return
                changeStartOffset = start
                deletedBeforeChange = if (count > 0) {
                    s.subSequence(start, (start + count).coerceAtMost(s.length)).toString()
                } else {
                    ""
                }
            }

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (isProgrammaticChange || undoRedoManager.isApplyingHistory || s == null) return
                val inserted = if (count > 0) {
                    s.subSequence(start, (start + count).coerceAtMost(s.length)).toString()
                } else {
                    ""
                }
                undoRedoManager.recordEdit(changeStartOffset, deletedBeforeChange, inserted)

                if (isAutoIndentEnabled && inserted == "\n") {
                    val indent = computeAutoIndent(s, start)
                    if (indent.isNotEmpty()) {
                        pendingAutoIndentPos = start + 1
                        pendingAutoIndentText = indent
                    }
                }
            }

            override fun afterTextChanged(s: Editable?) {
                if (s == null) return
                if (pendingAutoIndentPos >= 0 && pendingAutoIndentText.isNotEmpty()) {
                    val pos = pendingAutoIndentPos.coerceIn(0, s.length)
                    val indent = pendingAutoIndentText
                    pendingAutoIndentPos = -1
                    pendingAutoIndentText = ""
                    isProgrammaticChange = true
                    undoRedoManager.recordEdit(pos, "", indent)
                    s.insert(pos, indent)
                    isProgrammaticChange = false
                }
                if (!isProgrammaticChange && !undoRedoManager.isApplyingHistory) {
                    onContentStructureChanged(s)
                }
            }
        })
    }

    private fun computeAutoIndent(text: CharSequence, newlineIndex: Int): String {
        val lineStart = text.lastIndexOf('\n', (newlineIndex - 1).coerceAtLeast(0))
            .let { if (it < 0) 0 else it + 1 }
        if (newlineIndex <= lineStart) return ""
        val prevLine = text.subSequence(lineStart, newlineIndex).toString()
        val leading = buildString {
            for (ch in prevLine) {
                if (ch == ' ' || ch == '\t') append(ch) else break
            }
        }
        val trimmed = prevLine.trimEnd()
        val needsExtra = trimmed.endsWith("{") || trimmed.endsWith(":") ||
            trimmed.endsWith("[") || trimmed.endsWith("(")
        return if (needsExtra) "$leading    " else leading
    }

    private fun onContentStructureChanged(editable: Editable) {
        rebuildLineOffsets(editable)
        gutterView.updateGutterWidth(lineStartOffsets.size)
        gutterView.invalidate()
        verticalScrollbar.notifyContentChanged()
        updateCursorPosition(codeEditText.selectionStart.coerceAtLeast(0))
        notifyModified()
        scheduleHighlight()
        if (findQuery.isNotEmpty()) {
            findReplaceEngine.findAll(editable, findQuery, findOptions)
            listener?.onFindStateChanged(findReplaceEngine.matches.size, findReplaceEngine.currentIndex)
        }
    }

    private fun notifyModified() {
        listener?.onTextModified(
            isDirty = hasUnsavedChanges(),
            canUndo = canUndo(),
            canRedo = canRedo()
        )
    }

    private fun rebuildLineOffsets(text: CharSequence) {
        var capacity = max(64, lineStartOffsets.size)
        var offsets = IntArray(capacity)
        var count = 0
        offsets[count++] = 0
        for (i in 0 until text.length) {
            if (text[i] == '\n') {
                if (count == capacity) {
                    capacity *= 2
                    offsets = offsets.copyOf(capacity)
                }
                offsets[count++] = i + 1
            }
        }
        lineStartOffsets = offsets.copyOf(count)
    }

    private fun updateCursorPosition(offset: Int) {
        val safeOffset = offset.coerceIn(0, codeEditText.text?.length ?: 0)
        val lineIdx = findLineIndexForOffset(safeOffset)
        val lineStart = lineStartOffsets[lineIdx]
        val col = (safeOffset - lineStart) + 1
        listener?.onCursorChanged(lineIdx + 1, col)
    }

    private fun findLineIndexForOffset(offset: Int): Int {
        var low = 0
        var high = lineStartOffsets.lastIndex
        while (low <= high) {
            val mid = (low + high) ushr 1
            val start = lineStartOffsets[mid]
            if (start <= offset) {
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return high.coerceAtLeast(0)
    }

    private fun scheduleHighlight() {
        removeCallbacks(highlightRunnable)
        postDelayed(highlightRunnable, 24L)
    }

    private fun applyViewportHighlight() {
        val editable = codeEditText.text ?: return
        val layout = codeEditText.layout
        val startOffset: Int
        val endOffset: Int
        if (layout != null && codeEditText.height > 0) {
            val scrollY = codeEditText.scrollY
            val firstVisLine = layout.getLineForVertical(max(0, scrollY - 200))
            val lastVisLine = layout.getLineForVertical(scrollY + codeEditText.height + 200)
            startOffset = (layout.getLineStart(firstVisLine) - 600).coerceAtLeast(0)
            endOffset = (layout.getLineEnd(lastVisLine) + 600).coerceAtMost(editable.length)
        } else {
            startOffset = 0
            endOffset = editable.length.coerceAtMost(4000)
        }

        // Expand slightly to whole lines so tokens aren't split mid-line
        val lineAlignedStart = editable.lastIndexOf('\n', (startOffset - 1).coerceAtLeast(0))
            .let { if (it < 0) 0 else it + 1 }
        val lineAlignedEnd = editable.indexOf('\n', endOffset)
            .let { if (it < 0) editable.length else it }

        highlighter.highlightEditableRange(
            editable = editable,
            language = language,
            startOffset = lineAlignedStart,
            endOffset = lineAlignedEnd,
            findMatches = findReplaceEngine.matches,
            currentMatchIndex = findReplaceEngine.currentIndex
        )
    }

    private class InnerCodeEditText(context: Context) : AppCompatEditText(context) {

        var onSelectionListener: ((Int) -> Unit)? = null
        private var scaleGestureDetector: ScaleGestureDetector? = null
        private var cancelledSingleTouchForPinch = false

        private val activeLinePaint = Paint().apply {
            color = ContextCompat.getColor(context, R.color.editor_active_line)
            style = Paint.Style.FILL
        }

        init {
            background = null
            typeface = Typeface.MONOSPACE
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setTextColor(ContextCompat.getColor(context, R.color.editor_text))
            highlightColor = ContextCompat.getColor(context, R.color.editor_selection)
            val padH = (12 * resources.displayMetrics.density).toInt()
            val padEnd = (18 * resources.displayMetrics.density).toInt()
            val padV = (10 * resources.displayMetrics.density).toInt()
            setPadding(padH, padV, padEnd, padV * 3)
            isVerticalScrollBarEnabled = true
            isHorizontalScrollBarEnabled = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
            }
        }

        fun attachPinchZoom(
            getFontSize: () -> Float,
            onZoomStart: () -> Unit,
            onZoomStep: (Float) -> Unit,
            onZoomFinished: (Float) -> Unit
        ) {
            var workingSize = getFontSize()
            scaleGestureDetector = ScaleGestureDetector(
                context,
                object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                        workingSize = getFontSize()
                        onZoomStart()
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }

                    override fun onScale(detector: ScaleGestureDetector): Boolean {
                        val nextSize = (workingSize * detector.scaleFactor).coerceIn(8f, 32f)
                        workingSize = nextSize
                        onZoomStep(nextSize)
                        return true
                    }

                    override fun onScaleEnd(detector: ScaleGestureDetector) {
                        parent?.requestDisallowInterceptTouchEvent(false)
                        onZoomFinished(workingSize)
                    }
                }
            )
        }

        @Suppress("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val detector = scaleGestureDetector
            detector?.onTouchEvent(event)
            if (event.pointerCount >= 2 || detector?.isInProgress == true) {
                if (!cancelledSingleTouchForPinch) {
                    cancelledSingleTouchForPinch = true
                    val cancel = MotionEvent.obtain(event).apply {
                        action = MotionEvent.ACTION_CANCEL
                    }
                    super.onTouchEvent(cancel)
                    cancel.recycle()
                }
                return true
            }
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                cancelledSingleTouchForPinch = false
            }
            return super.onTouchEvent(event)
        }

        override fun onSelectionChanged(selStart: Int, selEnd: Int) {
            super.onSelectionChanged(selStart, selEnd)
            onSelectionListener?.invoke(selStart)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val layout = layout
            if (layout != null && selectionStart >= 0) {
                val activeVisualLine = layout.getLineForOffset(selectionStart.coerceAtMost(length()))
                val top = layout.getLineTop(activeVisualLine) + totalPaddingTop.toFloat()
                val bottom = layout.getLineBottom(activeVisualLine) + totalPaddingTop.toFloat()
                val left = scrollX.toFloat()
                val right = (scrollX + width).toFloat()
                canvas.drawRect(left, top, right, bottom, activeLinePaint)
            }
            super.onDraw(canvas)
        }
    }

    private class LineNumberGutterView(context: Context) : View(context) {

        private var editor: InnerCodeEditText? = null
        private var lineOffsetsProvider: () -> IntArray = { intArrayOf(0) }
        private var digitCount: Int = 3

        private val bgPaint = Paint().apply {
            color = ContextCompat.getColor(context, R.color.editor_gutter_bg)
            style = Paint.Style.FILL
        }

        private val dividerPaint = Paint().apply {
            color = ContextCompat.getColor(context, R.color.editor_gutter_divider)
            strokeWidth = resources.displayMetrics.density
        }

        private val activeBgPaint = Paint().apply {
            color = ContextCompat.getColor(context, R.color.editor_active_line)
            style = Paint.Style.FILL
        }

        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ContextCompat.getColor(context, R.color.editor_line_number)
            typeface = Typeface.MONOSPACE
            textAlign = Paint.Align.RIGHT
        }

        private val activeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ContextCompat.getColor(context, R.color.editor_line_number_active)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textAlign = Paint.Align.RIGHT
        }

        fun attachEditor(editText: InnerCodeEditText, provider: () -> IntArray) {
            editor = editText
            lineOffsetsProvider = provider
        }

        fun setFontSizeSp(sizeSp: Float) {
            val px = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                (sizeSp * 0.88f).coerceAtLeast(9f),
                resources.displayMetrics
            )
            textPaint.textSize = px
            activeTextPaint.textSize = px
        }

        fun updateGutterWidth(totalLines: Int) {
            val newDigits = totalLines.toString().length.coerceAtLeast(3)
            if (newDigits != digitCount || layoutParams.width == ViewGroup.LayoutParams.WRAP_CONTENT) {
                digitCount = newDigits
                val sample = "9".repeat(digitCount)
                val pad = (16 * resources.displayMetrics.density).toInt()
                val desiredWidth = (textPaint.measureText(sample) + pad).toInt()
                layoutParams = layoutParams.apply { width = desiredWidth }
                requestLayout()
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val sample = "9".repeat(digitCount)
            val pad = (16 * resources.displayMetrics.density).toInt()
            val desiredWidth = (textPaint.measureText(sample) + pad).toInt()
            val height = MeasureSpec.getSize(heightMeasureSpec)
            setMeasuredDimension(desiredWidth, height)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

            val editText = editor ?: return
            val layout = editText.layout ?: return
            val text = editText.text ?: return
            val scrollY = editText.scrollY
            val padTop = editText.totalPaddingTop
            val lineOffsets = lineOffsetsProvider()

            val firstVis = layout.getLineForVertical(max(0, scrollY - padTop))
            val lastVis = layout.getLineForVertical(max(0, scrollY + height - padTop))
            val cursorPos = editText.selectionStart.coerceIn(0, text.length)
            val activeLogicalLine = binarySearchLine(lineOffsets, cursorPos)
            val rightX = width - (8 * resources.displayMetrics.density)

            for (visLine in firstVis..lastVis) {
                val lineStart = layout.getLineStart(visLine)
                val isLogicalStart = visLine == 0 || (lineStart > 0 && text[lineStart - 1] == '\n')
                val top = (layout.getLineTop(visLine) + padTop - scrollY).toFloat()
                val bottom = (layout.getLineBottom(visLine) + padTop - scrollY).toFloat()
                val baseline = (layout.getLineBaseline(visLine) + padTop - scrollY).toFloat()

                val logicalLine = binarySearchLine(lineOffsets, lineStart)
                val isActive = logicalLine == activeLogicalLine
                if (isActive) {
                    canvas.drawRect(0f, top, width.toFloat(), bottom, activeBgPaint)
                }

                if (isLogicalStart) {
                    val paint = if (isActive) activeTextPaint else textPaint
                    canvas.drawText((logicalLine + 1).toString(), rightX, baseline, paint)
                }
            }

            canvas.drawLine(
                width - dividerPaint.strokeWidth / 2f,
                0f,
                width - dividerPaint.strokeWidth / 2f,
                height.toFloat(),
                dividerPaint
            )
        }

        private fun binarySearchLine(offsets: IntArray, charOffset: Int): Int {
            var low = 0
            var high = offsets.lastIndex
            while (low <= high) {
                val mid = (low + high) ushr 1
                if (offsets[mid] <= charOffset) {
                    low = mid + 1
                } else {
                    high = mid - 1
                }
            }
            return high.coerceAtLeast(0)
        }
    }
}
