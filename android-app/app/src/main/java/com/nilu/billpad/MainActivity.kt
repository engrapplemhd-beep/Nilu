package com.nilu.billpad

import android.app.AlertDialog
import android.app.Activity
import android.app.Dialog
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.graphics.pdf.PdfRenderer
import android.print.PrintAttributes
import android.print.PrintManager
import android.text.InputType
import android.text.Editable
import android.text.TextWatcher
import android.widget.ImageView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.app.DatePickerDialog
import android.widget.FrameLayout
import android.view.Gravity
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.text.SimpleDateFormat
import java.text.ParsePosition
import java.util.Calendar
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {
    private lateinit var store: DocumentStore
    private val brandPurple = Color.rgb(64, 51, 149)
    private val brandOrange = Color.rgb(21, 156, 147)
    private val unitOptions = arrayOf("Pcs", "Set", "Ltr", "Dzn", "Kg", "Pkt", "Yds")
    private val session by lazy { getSharedPreferences(ProjectBillFormat.sessionName, Context.MODE_PRIVATE) }
    private var pendingDownload: Pair<BillDocument, Boolean>? = null
    private var pendingDownloadNotification: PdfGenerator.SavedPdf? = null
    private var navigationDrawer: View? = null
    private var navigationScrim: View? = null
    private var screenBackAction: (() -> Unit)? = null
    private val downloadNotificationChannelId = "pdf_downloads"
    private val requestBackupExport = 701
    private val requestBackupRestore = 702
    private val requestItemImport = 703
    private var itemImportHandler: ((List<BillItem>) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = DocumentStore(this)
        applySystemBarInsets()
        window.statusBarColor = Color.WHITE
        window.navigationBarColor = Color.rgb(32, 63, 86)
        window.decorView.systemUiVisibility =
            window.decorView.systemUiVisibility or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        if (!store.accountExists()) showSetup()
        else if (!session.getBoolean("authenticated", false)) showLogin()
        else showHome("bill")
    }

    private fun applySystemBarInsets() {
        val content = findViewById<View>(android.R.id.content)
        val left = content.paddingLeft
        val top = content.paddingTop
        val right = content.paddingRight
        val bottom = content.paddingBottom
        content.setOnApplyWindowInsetsListener { view, insets ->
            val systemInsets = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or
                        WindowInsets.Type.displayCutout()
                )
                intArrayOf(bars.left, bars.top, bars.right, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                intArrayOf(
                    insets.systemWindowInsetLeft,
                    insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight,
                    insets.systemWindowInsetBottom
                )
            }
            view.setPadding(
                left + systemInsets[0],
                top + systemInsets[1],
                right + systemInsets[2],
                bottom + systemInsets[3]
            )
            insets
        }
    }

    private fun showScreen(view: View) {
        setContentView(view)
        findViewById<View>(android.R.id.content).requestApplyInsets()
    }

    @Deprecated("Use the OnBackPressedDispatcher API when migrating to AndroidX")
    override fun onBackPressed() {
        if (navigationDrawer?.visibility == View.VISIBLE) {
            closeNavigationDrawer()
            return
        }
        val backAction = screenBackAction
        if (backAction != null) backAction() else super.onBackPressed()
    }

    @Deprecated("Use Activity Result APIs when migrating to AndroidX")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == requestItemImport) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) {
                importItems(uri)
            } else {
                itemImportHandler = null
            }
            return
        }
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        try {
            when (requestCode) {
                requestBackupExport -> {
                    store.exportTo(uri)
                    showToast("SQLite backup saved successfully.")
                }
                requestBackupRestore -> {
                    store.restoreFrom(uri)
                    session.edit().putBoolean("authenticated", false).apply()
                    showLogin()
                    showToast("Backup restored. Sign in with the restored account.")
                }
            }
        } catch (error: Exception) {
            showToast(error.localizedMessage ?: "The SQLite backup operation failed.", true)
        }
    }

    private fun startItemImport(onItemsReady: (List<BillItem>) -> Unit) {
        itemImportHandler = onItemsReady
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "application/pdf"))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(intent, requestItemImport)
    }

    private fun importItems(uri: android.net.Uri) {
        val mimeType = contentResolver.getType(uri)?.lowercase(Locale.US).orEmpty()
        if (mimeType == "application/pdf" || uri.toString().lowercase(Locale.US).endsWith(".pdf")) {
            showPdfPreview(uri)
            return
        }
        val bitmap = try {
            decodeImportBitmap(uri)
        } catch (error: Exception) {
            itemImportHandler = null
            showToast(error.localizedMessage ?: "The selected image could not be opened.", true)
            return
        }
        if (bitmap == null) {
            itemImportHandler = null
            showToast("The selected file is not a readable image.", true)
            return
        }
        ImageCropDialog(
            this,
            bitmap,
            onCrop = { cropped -> recognizeBitmaps(listOf(cropped)) },
            onCancel = { itemImportHandler = null }
        ).show()
    }

    private fun showPdfPreview(uri: android.net.Uri) {
        val pageCount = try {
            openPdfRenderer(uri) { it.pageCount }
        } catch (error: Exception) {
            itemImportHandler = null
            showToast(error.localizedMessage ?: "The PDF could not be opened.", true)
            return
        }
        if (pageCount <= 0 || pageCount > 5) {
            itemImportHandler = null
            showToast(
                if (pageCount > 5) "This PDF has more than 5 pages. Split it into smaller files and try again."
                else "The selected PDF has no pages.",
                true
            )
            return
        }

        var pageIndex = 0
        val selectedPages = MutableList(pageCount) { true }
        var pageBitmap = try {
            renderPdfPreviewPage(uri, pageIndex)
        } catch (error: Exception) {
            itemImportHandler = null
            showToast(error.localizedMessage ?: "A PDF page could not be previewed.", true)
            return
        }
        val dialog = Dialog(this)
        var continueToOcr = false
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setBackgroundColor(Color.WHITE)
        }
        content.addView(TextView(this).apply {
            text = "Preview PDF"
            textSize = 18f
            setTextColor(Color.rgb(32, 63, 86))
            setPadding(0, 0, 0, dp(4))
        })
        val pageLabel = TextView(this).apply {
            text = "Page 1 of $pageCount - Pinch or double-tap to zoom"
            textSize = 13f
            setTextColor(Color.rgb(113, 129, 141))
            setPadding(0, 0, 0, dp(8))
        }
        content.addView(pageLabel)
        val preview = ZoomableBitmapView(this).apply {
            setBitmap(pageBitmap)
            contentDescription = "PDF page preview. Pinch or double-tap to zoom."
        }
        content.addView(preview, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            minOf(dp(500), (resources.displayMetrics.heightPixels * .55f).toInt())
        ))
        val zoomActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        zoomActions.addView(secondaryButton("Zoom out") { preview.zoomOut() }, LinearLayout.LayoutParams(0, dp(42), 1f).apply {
            marginEnd = dp(5)
        })
        zoomActions.addView(secondaryButton("Zoom in") { preview.zoomIn() }, LinearLayout.LayoutParams(0, dp(42), 1f).apply {
            marginStart = dp(5)
            marginEnd = dp(5)
        })
        zoomActions.addView(secondaryButton("Fit page") { preview.resetZoom() }, LinearLayout.LayoutParams(0, dp(42), 1f).apply {
            marginStart = dp(5)
        })
        content.addView(zoomActions)
        val pageActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val pageNumber = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.rgb(54, 75, 91))
            gravity = Gravity.CENTER
        }
        val previousPage = secondaryButton("Previous") {}
        val nextPage = secondaryButton("Next") {}
        val includePage = CheckBox(this).apply {
            textSize = 13f
            setTextColor(Color.rgb(54, 75, 91))
        }
        val recognizePages = primaryButton("Recognize selected pages") {}
        fun updateSelectionAction() {
            val selectedCount = selectedPages.count { it }
            recognizePages.text = "Recognize $selectedCount selected page${if (selectedCount == 1) "" else "s"}"
            recognizePages.isEnabled = selectedCount > 0
            recognizePages.alpha = if (recognizePages.isEnabled) 1f else .5f
        }
        fun updatePageControls() {
            pageNumber.text = "${pageIndex + 1} / $pageCount"
            pageLabel.text = "Page ${pageIndex + 1} of $pageCount - Pinch or double-tap to zoom"
            includePage.setOnCheckedChangeListener(null)
            includePage.text = "Include page ${pageIndex + 1}"
            includePage.isChecked = selectedPages[pageIndex]
            includePage.setOnCheckedChangeListener { _, checked ->
                selectedPages[pageIndex] = checked
                updateSelectionAction()
            }
            previousPage.isEnabled = pageIndex > 0
            nextPage.isEnabled = pageIndex < pageCount - 1
            updateSelectionAction()
        }
        fun showPage(index: Int) {
            val nextBitmap = try {
                renderPdfPreviewPage(uri, index)
            } catch (error: Exception) {
                showToast(error.localizedMessage ?: "The PDF page could not be previewed.", true)
                return
            }
            val oldBitmap = pageBitmap
            pageBitmap = nextBitmap
            pageIndex = index
            preview.setBitmap(nextBitmap)
            if (!oldBitmap.isRecycled) oldBitmap.recycle()
            updatePageControls()
        }
        previousPage.setOnClickListener { if (pageIndex > 0) showPage(pageIndex - 1) }
        nextPage.setOnClickListener { if (pageIndex < pageCount - 1) showPage(pageIndex + 1) }
        pageActions.addView(previousPage, LinearLayout.LayoutParams(0, dp(42), 1f))
        pageActions.addView(pageNumber, LinearLayout.LayoutParams(0, dp(42), 1f))
        pageActions.addView(nextPage, LinearLayout.LayoutParams(0, dp(42), 1f))
        content.addView(pageActions)
        includePage.setOnCheckedChangeListener { _, checked ->
            selectedPages[pageIndex] = checked
            updateSelectionAction()
        }
        content.addView(includePage)

        val bottomActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        bottomActions.addView(secondaryButton("Cancel") {
            dialog.dismiss()
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply {
            marginEnd = dp(8)
        })
        recognizePages.setOnClickListener {
            val pagesToRecognize = selectedPages.indices.filter { selectedPages[it] }
            if (pagesToRecognize.isEmpty()) {
                pageLabel.text = "Select at least one page to scan."
                return@setOnClickListener
            }
            continueToOcr = true
            dialog.dismiss()
            try {
                recognizePdf(uri, pagesToRecognize)
            } catch (error: Exception) {
                itemImportHandler = null
                showToast(error.localizedMessage ?: "The PDF could not be read.", true)
            }
        }
        bottomActions.addView(recognizePages, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)))
        content.addView(bottomActions)
        updatePageControls()

        dialog.setContentView(content)
        dialog.setOnDismissListener {
            if (!pageBitmap.isRecycled) pageBitmap.recycle()
            if (!continueToOcr) itemImportHandler = null
        }
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setLayout(
            minOf(resources.displayMetrics.widthPixels - dp(24), dp(620)),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun <T> openPdfRenderer(uri: android.net.Uri, action: (PdfRenderer) -> T): T {
        val descriptor = contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalStateException("Could not read the selected PDF.")
        return try {
            PdfRenderer(descriptor).use(action)
        } finally {
            descriptor.close()
        }
    }

    private fun renderPdfPreviewPage(uri: android.net.Uri, pageIndex: Int): Bitmap =
        openPdfRenderer(uri) { renderer ->
            if (pageIndex !in 0 until renderer.pageCount) {
                throw IllegalArgumentException("The selected PDF page is unavailable.")
            }
            renderer.openPage(pageIndex).use { page ->
                val scale = minOf(1.8f, 1800f / maxOf(page.width, page.height))
                val bitmap = Bitmap.createBitmap(
                    maxOf(1, (page.width * scale).toInt()),
                    maxOf(1, (page.height * scale).toInt()),
                    Bitmap.Config.ARGB_8888
                )
                try {
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bitmap
                } catch (error: Exception) {
                    bitmap.recycle()
                    throw error
                }
            }
        }

    private fun decodeImportBitmap(uri: android.net.Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsStream = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Could not read the selected image.")
        boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sampleSize = 1
        while (maxOf(bounds.outWidth / sampleSize, bounds.outHeight / sampleSize) > 2400 ||
            (bounds.outWidth / sampleSize.toLong()) * (bounds.outHeight / sampleSize.toLong()) > 8_000_000L
        ) {
            sampleSize *= 2
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            ?: throw IllegalStateException("Could not decode the selected image.")
    }

    private fun recognizePdf(uri: android.net.Uri, selectedPages: List<Int>) {
        val descriptor = contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalStateException("Could not read the selected PDF.")
        val renderer = try {
            PdfRenderer(descriptor)
        } catch (error: Exception) {
            descriptor.close()
            throw error
        }
        if (renderer.pageCount > 5) {
            renderer.close()
            descriptor.close()
            throw IllegalArgumentException("This PDF has more than 5 pages. Split it into smaller files and try again.")
        }
        if (renderer.pageCount == 0) {
            renderer.close()
            descriptor.close()
            throw IllegalArgumentException("The selected PDF has no pages.")
        }
        val pagesToProcess = selectedPages.distinct().sorted()
        if (pagesToProcess.isEmpty() || pagesToProcess.any { it !in 0 until renderer.pageCount }) {
            renderer.close()
            descriptor.close()
            throw IllegalArgumentException("Select at least one valid PDF page to scan.")
        }
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val importedItems = mutableListOf<BillItem>()
        lateinit var processPage: (Int) -> Unit
        processPage = { selectedIndex ->
            if (selectedIndex >= pagesToProcess.size) {
                recognizer.close()
                renderer.close()
                descriptor.close()
                finishItemImport(importedItems)
            } else {
                val pageIndex = pagesToProcess[selectedIndex]
                val bitmap: Bitmap? = try {
                    renderer.openPage(pageIndex).use { page ->
                        val scale = minOf(2.2f, 2200f / maxOf(page.width, page.height))
                        val pageBitmap = Bitmap.createBitmap(
                            maxOf(1, (page.width * scale).toInt()),
                            maxOf(1, (page.height * scale).toInt()),
                            Bitmap.Config.ARGB_8888
                        )
                        try {
                            page.render(pageBitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            pageBitmap
                        } catch (error: Exception) {
                            pageBitmap.recycle()
                            throw error
                        }
                    }
                } catch (error: Exception) {
                    recognizer.close()
                    renderer.close()
                    descriptor.close()
                    itemImportHandler = null
                    showToast(error.localizedMessage ?: "A PDF page could not be rendered.", true)
                    null
                }
                if (bitmap != null) {
                    recognizer.process(InputImage.fromBitmap(bitmap, 0))
                        .addOnSuccessListener { result ->
                            importedItems += groupRecognizedItems(bitmap, result.textBlocks.flatMap { it.lines })
                            bitmap.recycle()
                            processPage(selectedIndex + 1)
                        }
                        .addOnFailureListener { error ->
                            bitmap.recycle()
                            recognizer.close()
                            renderer.close()
                            descriptor.close()
                            itemImportHandler = null
                            showToast(error.localizedMessage ?: "Text recognition failed for the PDF.", true)
                        }
                }
            }
        }
        processPage(0)
    }

    private fun recognizeBitmaps(bitmaps: List<Bitmap>) {
        if (bitmaps.isEmpty()) {
            finishItemImport(emptyList())
            return
        }
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val importedItems = mutableListOf<BillItem>()
        lateinit var processBitmap: (Int) -> Unit
        processBitmap = { index ->
            if (index >= bitmaps.size) {
                recognizer.close()
                finishItemImport(importedItems)
            } else {
                val bitmap = bitmaps[index]
                recognizer.process(InputImage.fromBitmap(bitmap, 0))
                    .addOnSuccessListener { result ->
                        importedItems += groupRecognizedItems(bitmap, result.textBlocks.flatMap { it.lines })
                        bitmap.recycle()
                        processBitmap(index + 1)
                    }
                    .addOnFailureListener { error ->
                        bitmaps.drop(index).forEach { if (!it.isRecycled) it.recycle() }
                        recognizer.close()
                        itemImportHandler = null
                        showToast(error.localizedMessage ?: "Text recognition failed for the selected image.", true)
                    }
            }
        }
        processBitmap(0)
    }

    private fun groupRecognizedItems(bitmap: Bitmap, lines: List<Text.Line>): List<BillItem> {
        val rowBounds = detectImageRows(bitmap)
        val rowLines = if (rowBounds.size >= 3) {
            rowBounds.map { (top, bottom) ->
                lines.filter { line ->
                    val box = line.boundingBox ?: return@filter false
                    val centerY = (box.top + box.bottom) / 2f
                    centerY >= top && centerY < bottom
                }.sortedWith(compareBy<Text.Line>({ it.boundingBox?.top ?: 0 }, { it.boundingBox?.left ?: 0 }))
            }
        } else {
            lines.sortedWith(compareBy<Text.Line>({ it.boundingBox?.top ?: 0 }, { it.boundingBox?.left ?: 0 }))
                .map { listOf(it) }
        }
        val normalize = { value: String -> value.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "") }
        val headerLines = lines.filter { line ->
            val words = line.elements.map { normalize(it.text) }.toSet()
            words.any { it in setOf("qty", "quantity", "qnt") } &&
                words.any { it in setOf("rate", "price", "unitprice") }
        }
        val headerElements = headerLines.flatMap { it.elements }
        fun headerCenter(pattern: Regex): Float? = headerElements
            .firstOrNull { pattern.matches(normalize(it.text)) }
            ?.boundingBox
            ?.centerX()
            ?.toFloat()

        val quantityCenter = headerCenter(Regex("qty|quantity|qnt"))
        val rateCenter = headerCenter(Regex("rate|price|unitprice"))
        val hasNumericHeaders = quantityCenter != null && rateCenter != null
        data class NumberObservation(val row: Int, val x: Float, val value: Double)
        fun parseNumber(text: String): Double? {
            val cleaned = text.trim().replace(",", "").trimEnd('.', ':', ';')
            if (!Regex("\\d+(?:\\.\\d+)?").matches(cleaned)) return null
            return cleaned.toDoubleOrNull()?.takeIf { it.isFinite() }
        }
        val numberObservations = rowLines.flatMapIndexed { rowIndex, row ->
            row.flatMap { line ->
                line.elements.mapNotNull { element ->
                    val box = element.boundingBox ?: return@mapNotNull null
                    val value = parseNumber(element.text) ?: return@mapNotNull null
                    NumberObservation(rowIndex, box.centerX().toFloat(), value)
                }
            }
        }
        val columnTolerance = maxOf(24f, bitmap.width * .012f)
        val numericColumnClusters = mutableListOf<MutableList<NumberObservation>>()
        numberObservations.sortedBy { it.x }.forEach { observation ->
            val cluster = numericColumnClusters.minByOrNull { values ->
                kotlin.math.abs(values.map { it.x }.average().toFloat() - observation.x)
            }?.takeIf { values ->
                kotlin.math.abs(values.map { it.x }.average().toFloat() - observation.x) <= columnTolerance
            }
            if (cluster == null) numericColumnClusters.add(mutableListOf(observation))
            else cluster += observation
        }
        val minimumColumnRows = maxOf(2, (rowLines.size * .5f).toInt())
        val inferredColumns = numericColumnClusters
            .filter { cluster -> cluster.map { it.row }.distinct().size >= minimumColumnRows }
            .map { cluster -> cluster.map { it.x }.average().toFloat() }
            .sorted()
        val hasInferredNumericColumns = !hasNumericHeaders && inferredColumns.size >= 2
        fun inferredValue(rowIndex: Int, center: Float): Double? = numberObservations
            .filter { it.row == rowIndex }
            .minByOrNull { kotlin.math.abs(it.x - center) }
            ?.takeIf { kotlin.math.abs(it.x - center) <= columnTolerance }
            ?.value
        var inferredQuantityIndex = if (hasInferredNumericColumns) inferredColumns.lastIndex - 1 else -1
        if (hasInferredNumericColumns && inferredColumns.size >= 3) {
            val consistentProductColumns = (0 until inferredColumns.size - 2).mapNotNull { index ->
                val matches = rowLines.indices.count { rowIndex ->
                    val quantity = inferredValue(rowIndex, inferredColumns[index])
                    val rate = inferredValue(rowIndex, inferredColumns[index + 1])
                    val amount = inferredValue(rowIndex, inferredColumns[index + 2])
                    quantity != null && rate != null && amount != null &&
                        kotlin.math.abs(quantity * rate - amount) <= maxOf(1.0, amount * .02)
                }
                if (matches >= maxOf(2, (rowLines.size * .5f).toInt())) index else null
            }.firstOrNull()
            if (consistentProductColumns != null) inferredQuantityIndex = consistentProductColumns
        }
        val inferredQuantityCenter = inferredColumns.getOrNull(inferredQuantityIndex)
        val inferredRateCenter = inferredColumns.getOrNull(inferredQuantityIndex + 1)
        val headings = setOf("description", "item", "itemname", "product", "particulars", "quantity", "qty", "rate", "price", "amount", "total")
        val rowHeaderIndexes = rowLines.indices.filter { index ->
            rowLines[index].flatMap { it.elements }.any { header -> headerLines.any { headerLine -> headerLine.elements.contains(header) } }
        }.toSet()

        return rowLines.mapIndexedNotNull { rowIndex, row ->
            if (rowIndex in rowHeaderIndexes) return@mapIndexedNotNull null
            val rowElements = row.flatMap { it.elements }.filter { it.boundingBox != null }
                .sortedWith(compareBy<Text.Element>({ it.boundingBox?.top ?: 0 }, { it.boundingBox?.left ?: 0 }))
            val numericCenter = quantityCenter ?: inferredQuantityCenter
            val priceCenter = rateCenter ?: inferredRateCenter
            val descriptionLimit = numericCenter ?: Float.POSITIVE_INFINITY
            val description = rowElements
                .filter { (it.boundingBox?.centerX()?.toFloat() ?: Float.MAX_VALUE) < descriptionLimit }
                .joinToString(" ") { it.text.trim() }
                .replace(Regex("^\\s*(?:[-*•]\\s*|\\d{1,3}[.)]?\\s+|sl\\.?\\s*\\d{1,3}[.)]?\\s+|item\\s*:\\s*)", RegexOption.IGNORE_CASE), "")
                .trim()
            val normalized = normalize(description)
            if (description.isBlank() || description.none { it.isLetter() } || normalized in headings) {
                return@mapIndexedNotNull null
            }
            fun valueAt(center: Float?): Double? {
                if (center == null) return null
                return rowElements.mapNotNull { element ->
                    val box = element.boundingBox ?: return@mapNotNull null
                    val value = parseNumber(element.text) ?: return@mapNotNull null
                    (kotlin.math.abs(box.centerX() - center).toFloat() to value)
                }.filter { it.first <= maxOf(columnTolerance, bitmap.width * .06f) }
                    .minByOrNull { it.first }?.second
            }
            val quantity = valueAt(numericCenter) ?: 1.0
            val rate = valueAt(priceCenter) ?: 0.0
            val unit = if (numericCenter != null && priceCenter != null) {
                val left = minOf(numericCenter, priceCenter)
                val right = maxOf(numericCenter, priceCenter)
                rowElements.firstOrNull { element ->
                    val x = element.boundingBox?.centerX()?.toFloat() ?: return@firstOrNull false
                    x in left..right && normalize(element.text) in setOf(
                        "pc", "pcs", "piece", "pieces", "set", "sets", "ltr", "liter", "litre",
                        "kg", "kgs", "dzn", "dozen", "pkt", "packet", "packets", "yd", "yds", "yard", "yards"
                    )
                }?.text?.let { text ->
                    when (normalize(text)) {
                        "set", "sets" -> "Set"
                        "ltr", "liter", "litre" -> "Ltr"
                        "kg", "kgs" -> "Kg"
                        "dzn", "dozen" -> "Dzn"
                        "pkt", "packet", "packets" -> "Pkt"
                        "yd", "yds", "yard", "yards" -> "Yds"
                        else -> "Pcs"
                    }
                } ?: "Pcs"
            } else "Pcs"
            BillItem(description = description, quantity = quantity, unit = unit, unitPrice = rate)
        }
    }

    private fun detectImageRows(bitmap: Bitmap): List<Pair<Float, Float>> {
        val width = bitmap.width
        val height = bitmap.height
        if (width < 2 || height < 2) return emptyList()
        val sampleStep = maxOf(1, width / 1400)
        val sampleCount = (width + sampleStep - 1) / sampleStep
        val ruleRows = mutableListOf<Int>()
        for (y in 0 until height) {
            var darkPixels = 0
            var x = 0
            while (x < width) {
                val color = bitmap.getPixel(x, y)
                val brightness = (Color.red(color) * 299 + Color.green(color) * 587 + Color.blue(color) * 114) / 1000
                if (brightness < 120) darkPixels++
                x += sampleStep
            }
            if (darkPixels > sampleCount * .52f) ruleRows += y
        }
        val bands = mutableListOf<IntRange>()
        ruleRows.forEach { y ->
            val last = bands.lastOrNull()
            if (last == null || y > last.last + 1) bands += y..y
            else bands[bands.lastIndex] = last.first..y
        }
        if (bands.size < 2) return emptyList()
        val edges = (listOf(0f) + bands.map { (it.first + it.last) / 2f } + height.toFloat()).sorted()
        return edges.zipWithNext().filter { it.second - it.first >= 12f }
    }

    private fun finishItemImport(items: List<BillItem>) {
        if (items.isEmpty()) {
            itemImportHandler = null
            showToast("No items detected. On first OCR use, wait for the model download and retry; otherwise try a clearer crop.", true)
            return
        }
        showImportedItemsReview(items)
    }

    private fun showImportedItemsReview(items: List<BillItem>) {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(8))
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TextView(this).apply {
            text = "Review extracted items"
            textSize = 16f
            setTextColor(Color.rgb(32, 63, 86))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val countLabel = TextView(this).apply {
            text = "${items.size} detected. Check every value; OCR may misread scans."
            textSize = 12f
            setTextColor(Color.rgb(82, 109, 130))
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            maxLines = 2
        }
        titleRow.addView(countLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(12)
        })
        content.addView(titleRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(34)))

        val rowsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val columnWidths = intArrayOf(dp(236), dp(190), dp(170), dp(100), dp(180), dp(48))
        val tableWidth = columnWidths.sum()
        val table = HorizontalScrollView(this).apply {
            isFillViewport = true
            isHorizontalScrollBarEnabled = true
            addView(rowsContainer, FrameLayout.LayoutParams(tableWidth, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val verticalScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(table)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(0xffedf4f8.toInt(), 0xffdce7ef.toInt(), 8)
        }
        listOf("Description / item", "Brand / origin", "Quantity", "Unit", "Rate (৳)", "").forEachIndexed { index, text ->
            val label = TextView(this).apply {
                this.text = text
                textSize = 11f
                setTextColor(Color.rgb(82, 109, 130))
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), 0, dp(4), 0)
            }
            header.addView(label, LinearLayout.LayoutParams(columnWidths[index], dp(38)))
        }
        rowsContainer.addView(header)
        content.addView(verticalScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            minOf(dp(520), (resources.displayMetrics.heightPixels * .58f).toInt())
        ))
        val reviewRows = mutableListOf<ImportReviewFields>()
        items.forEachIndexed { index, item ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val cells = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val description = field("Item description").apply {
                setText(item.description)
                filters = arrayOf(android.text.InputFilter.LengthFilter(180))
            }
            val brand = field("Brand / Origin").apply {
                setText(item.brandOrigin)
                filters = arrayOf(android.text.InputFilter.LengthFilter(120))
            }
            val quantity = field("Quantity").apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                setText(formatAmount(item.quantity))
            }
            val unit = Spinner(this).apply {
                adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, unitOptions)
                setSelection(unitOptions.indexOf(item.unit).coerceAtLeast(0))
                background = rounded(Color.WHITE, 0xffcfdbe4.toInt(), 8)
            }
            val price = field("Rate").apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                setText(formatAmount(item.unitPrice))
            }
            listOf(description, brand, quantity, price).forEach { input ->
                input.addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                        input.error = null
                    }
                    override fun afterTextChanged(s: Editable?) = Unit
                })
            }
            fun addCell(view: View, index: Int) {
                cells.addView(view, LinearLayout.LayoutParams(
                    columnWidths[index] - dp(8),
                    dp(42)
                ).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                })
            }
            addCell(description, 0)
            addCell(brand, 1)
            addCell(quantity, 2)
            addCell(unit, 3)
            addCell(price, 4)
            val delete = TextView(this).apply {
                text = "×"
                textSize = 20f
                gravity = Gravity.CENTER
                setTextColor(Color.rgb(184, 61, 49))
                background = rounded(0xfffff1ef.toInt(), 0xffffe0db.toInt(), 24)
                contentDescription = "Delete extracted item ${index + 1}"
                setOnClickListener {
                    rowsContainer.removeView(row)
                    reviewRows.removeAll { it.row === row }
                    countLabel.text = "${reviewRows.size} detected. Check every value; OCR may misread scans."
                }
            }
            cells.addView(delete, LinearLayout.LayoutParams(columnWidths[5], dp(42)))
            row.addView(cells, LinearLayout.LayoutParams(tableWidth, dp(50)))
            row.addView(View(this).apply {
                setBackgroundColor(Color.rgb(225, 233, 239))
            }, LinearLayout.LayoutParams(tableWidth, dp(1)))
            rowsContainer.addView(row)
            reviewRows += ImportReviewFields(row, description, brand, quantity, unit, price)
        }
        countLabel.text = "${reviewRows.size} detected. Check every value; OCR may misread scans."

        var confirmed = false
        val dialog = AlertDialog.Builder(this)
            .setView(content)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Confirm selection", null)
            .create()
        dialog.setOnDismissListener {
            if (!confirmed) itemImportHandler = null
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val reviewedItems = mutableListOf<BillItem>()
                var invalid = false
                for (row in reviewRows) {
                    val description = row.description.text.toString().trim()
                    val brand = row.brand.text.toString().trim()
                    val quantity = parseAmountInput(row.quantity.text.toString())
                    val price = parseAmountInput(row.price.text.toString())
                    when {
                        description.isEmpty() || description.length > 180 -> {
                            row.description.error = "Enter an item description (180 characters maximum)"
                            invalid = true
                            break
                        }
                        brand.length > 120 -> {
                            row.brand.error = "Brand / origin must be 120 characters or fewer"
                            invalid = true
                            break
                        }
                        quantity == null || quantity <= 0 || quantity > 99999999 -> {
                            row.quantity.error = "Enter a valid positive quantity"
                            invalid = true
                            break
                        }
                        price == null || price < 0 || price > 9999999999 -> {
                            row.price.error = "Enter a valid rate"
                            invalid = true
                            break
                        }
                    }
                    reviewedItems += BillItem(
                        description,
                        brand,
                        quantity,
                        unitOptions[row.unit.selectedItemPosition],
                        price
                    )
                }
                if (invalid) return@setOnClickListener
                if (reviewedItems.isEmpty()) {
                    showToast("Keep at least one item, or cancel the import.", true)
                    return@setOnClickListener
                }
                val handler = itemImportHandler
                if (handler == null) {
                    showToast("The item import session has ended. Please import the file again.", true)
                    dialog.dismiss()
                    return@setOnClickListener
                }
                itemImportHandler = null
                confirmed = true
                dialog.dismiss()
                handler(reviewedItems)
                showToast("${reviewedItems.size} item${if (reviewedItems.size == 1) "" else "s"} added to the bill.")
            }
        }
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setLayout(
            minOf(resources.displayMetrics.widthPixels - dp(24), dp(980)),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun showToast(message: String, isError: Boolean = false) {
        val container = findViewById<ViewGroup>(android.R.id.content) ?: return
        val toast = TextView(this).apply {
            text = message
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = rounded(if (isError) 0xff9a4037.toInt() else 0xff176b58.toInt(), Color.TRANSPARENT, 12)
            elevation = dp(8).toFloat()
            alpha = 0f
            maxWidth = dp(340)
        }
        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        ).apply {
            setMargins(dp(16), dp(22), dp(16), dp(16))
        }
        container.addView(toast, params)
        toast.animate().alpha(1f).setDuration(180).start()
        toast.postDelayed({
            toast.animate().alpha(0f).setDuration(180).withEndAction {
                (toast.parent as? ViewGroup)?.removeView(toast)
            }.start()
        }, 3200)
    }

    private fun iconImage(context: Context, resource: Int, tint: Int): ImageView =
        ImageView(context).apply {
            setImageResource(resource)
            setColorFilter(tint, android.graphics.PorterDuff.Mode.SRC_IN)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
        }

    private fun setButtonIcon(button: Button, resource: Int, tint: Int) {
        val icon = resources.getDrawable(resource, theme).mutate()
        icon.setTint(tint)
        val iconSize = dp(18)
        icon.setBounds(0, 0, iconSize, iconSize)
        button.setCompoundDrawables(icon, null, null, null)
        button.compoundDrawablePadding = dp(8)
    }

    private fun header(title: String, backAction: (() -> Unit)? = null): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(10), dp(12), dp(10))
        setBackgroundColor(Color.WHITE)
        addView(iconImage(
            context,
            if (backAction == null) R.drawable.ic_menu else R.drawable.ic_back,
            Color.rgb(32, 63, 86)
        ).apply {
            background = rounded(Color.rgb(243, 247, 252), Color.rgb(220, 230, 238), 22)
            contentDescription = if (backAction == null) "Open navigation menu" else "Go back"
            setOnClickListener {
                if (backAction == null) openNavigationDrawer() else backAction.invoke()
            }
        }, LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(8) })
        addView(ImageView(context).apply {
            setImageResource(R.drawable.nilu_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "${ProjectBillFormat.projectCode} logo"
        }, LinearLayout.LayoutParams(dp(82), dp(27)).apply {
            marginEnd = dp(8)
        })
        val titleGroup = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply {
                text = title
                textSize = 15f
                setTextColor(Color.rgb(32, 63, 86))
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            addView(TextView(context).apply {
                text = "Bill & quotation manager"
                textSize = 10f
                setTextColor(Color.rgb(113, 129, 141))
                setPadding(0, dp(2), 0, 0)
            })
        }
        addView(titleGroup, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(TextView(context).apply {
            text = "৳ BDT"
            textSize = 11f
            setTextColor(Color.rgb(32, 63, 86))
            setPadding(dp(7), dp(6), dp(7), dp(6))
            background = rounded(Color.rgb(243, 247, 252), Color.rgb(220, 230, 238), 6)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(6)
        })
    }

    private fun page(content: View): ScrollView {
        val pageContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            minimumHeight = resources.displayMetrics.heightPixels
            setBackgroundColor(Color.rgb(243, 247, 252))
            addView(content, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            ))
            addView(TextView(this@MainActivity).apply {
                text = "© APPLE MAHMUD"
                textSize = 11f
                letterSpacing = .04f
                gravity = Gravity.CENTER
                setTextColor(Color.rgb(113, 129, 141))
                setPadding(dp(16), dp(14), dp(16), dp(18))
                contentDescription = "App developer: Apple Mahmud"
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        return ScrollView(this).apply {
            setBackgroundColor(Color.rgb(243, 247, 252))
            isFillViewport = true
            addView(pageContent)
        }
    }

    private fun openNavigationDrawer() {
        val drawer = navigationDrawer ?: return
        val scrim = navigationScrim ?: return
        drawer.visibility = View.VISIBLE
        scrim.visibility = View.VISIBLE
        drawer.translationX = -drawer.width.toFloat()
        scrim.alpha = 0f
        drawer.animate().translationX(0f).setDuration(220).start()
        scrim.animate().alpha(.48f).setDuration(220).start()
    }

    private fun closeNavigationDrawer() {
        val drawer = navigationDrawer ?: return
        val scrim = navigationScrim ?: return
        drawer.animate().translationX(-drawer.width.toFloat()).setDuration(180).withEndAction {
            drawer.visibility = View.GONE
        }.start()
        scrim.animate().alpha(0f).setDuration(180).withEndAction {
            scrim.visibility = View.GONE
        }.start()
    }

    private fun withNavigationDrawer(content: View, selectedType: String): FrameLayout {
        val frame = FrameLayout(this)
        frame.addView(content, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        val scrim = View(this).apply {
            setBackgroundColor(Color.BLACK)
            alpha = 0f
            visibility = View.GONE
            setOnClickListener { closeNavigationDrawer() }
        }
        frame.addView(scrim, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        val drawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(28), dp(18), dp(18))
            background = rounded(Color.WHITE, 0xffe5eaf0.toInt(), 0)
            elevation = dp(12).toFloat()
        }
        val brand = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(18))
        }
        brand.addView(ImageView(this).apply {
            setImageResource(R.drawable.nilu_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "${ProjectBillFormat.projectCode} logo"
        }, LinearLayout.LayoutParams(dp(82), dp(27)).apply { marginEnd = dp(12) })
        val brandText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        brandText.addView(TextView(this).apply {
            text = "Bill"
            textSize = 18f
            setTextColor(Color.rgb(24, 53, 88))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        brandText.addView(TextView(this).apply {
            text = ProjectBillFormat.companyName
            textSize = 12f
            setTextColor(Color.rgb(113, 129, 141))
        })
        brand.addView(brandText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        brand.addView(iconImage(this, R.drawable.ic_close, brandPurple).apply {
            contentDescription = "Close navigation menu"
            setOnClickListener { closeNavigationDrawer() }
        }, LinearLayout.LayoutParams(dp(40), dp(40)))
        drawer.addView(brand)
        drawer.addView(View(this).apply {
            setBackgroundColor(Color.rgb(231, 235, 239))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
        drawer.addView(TextView(this).apply {
            text = "SALES & DOCUMENTS"
            textSize = 10f
            letterSpacing = .12f
            setTextColor(Color.rgb(113, 129, 141))
            setPadding(dp(8), dp(20), 0, dp(8))
        })

        fun item(title: String, iconResource: Int, active: Boolean = false, action: () -> Unit) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), 0, dp(10), 0)
                background = rounded(
                    if (active) 0xfffff0e3.toInt() else Color.WHITE,
                    if (active) 0xffefc39f.toInt() else Color.TRANSPARENT,
                    10
                )
                setOnClickListener {
                    closeNavigationDrawer()
                    action()
                }
            }
            row.addView(
                iconImage(this, iconResource, if (active) brandOrange else brandPurple),
                LinearLayout.LayoutParams(dp(34), ViewGroup.LayoutParams.MATCH_PARENT)
            )
            row.addView(TextView(this).apply {
                text = title
                textSize = 14f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(if (active) brandPurple else Color.rgb(45, 65, 81))
                setTypeface(typeface, if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            drawer.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                bottomMargin = dp(5)
            })
        }

        item("Bills & Challans", R.drawable.ic_document, selectedType == "bill") { showHome("bill") }
        item("Price Quotations", R.drawable.ic_list, selectedType == "quotation") { showHome("quotation") }
        drawer.addView(View(this).apply {
            setBackgroundColor(Color.rgb(231, 235, 239))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(14)
            bottomMargin = dp(14)
        })
        item("New Bill / Challan", R.drawable.ic_add) { showEditor("bill", null) }
        item("New Price Quotation", R.drawable.ic_add) { showEditor("quotation", null) }
        drawer.addView(TextView(this).apply {
            text = "MANAGEMENT"
            textSize = 10f
            letterSpacing = .12f
            setTextColor(Color.rgb(113, 129, 141))
            setPadding(dp(8), dp(18), 0, dp(8))
        })
        item("Customers & Addresses", R.drawable.ic_people) { showCustomers() }
        item("Change Password", R.drawable.ic_lock) { showPasswordPage() }
        item("SQLite Backup / Restore", R.drawable.ic_database) { showBackupPage() }
        drawer.addView(TextView(this).apply {
            text = "RECENT DOCUMENTS"
            textSize = 10f
            letterSpacing = .12f
            setTextColor(Color.rgb(113, 129, 141))
            setPadding(dp(8), dp(18), 0, dp(8))
        })
        val recentDocuments = store.recentDocuments()
        if (recentDocuments.isEmpty()) {
            drawer.addView(TextView(this).apply {
                text = "Saved bills and quotations will appear here."
                textSize = 12f
                setTextColor(Color.rgb(113, 129, 141))
                setPadding(dp(8), dp(4), dp(8), dp(12))
            })
        } else {
            recentDocuments.forEach { document ->
                val typeLabel = if (document.documentType == "quotation") "Quote" else "Bill"
                val number = document.billNumber.takeIf { it.isNotBlank() }?.let { "#$it" } ?: "No number"
                val icon = if (document.documentType == "quotation") R.drawable.ic_list else R.drawable.ic_document
                item("$typeLabel $number · ${document.customerName}", icon) {
                    showDetail(document.id)
                }
            }
        }
        val spacer = View(this)
        drawer.addView(spacer, LinearLayout.LayoutParams(1, 0, 1f))
        drawer.addView(TextView(this).apply {
            text = "Your account and documents are stored securely on this device."
            textSize = 11f
            setTextColor(Color.rgb(113, 129, 141))
            setPadding(dp(8), dp(10), 0, dp(10))
        })
        item("Log out", R.drawable.ic_logout) {
            session.edit().putBoolean("authenticated", false).apply()
            showLogin()
        }

        val drawerWidth = minOf(dp(320), resources.displayMetrics.widthPixels - dp(56))
        val drawerScroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            background = rounded(Color.WHITE, 0xffe5eaf0.toInt(), 0)
            elevation = dp(12).toFloat()
            visibility = View.INVISIBLE
            addView(drawer, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        frame.addView(drawerScroll, FrameLayout.LayoutParams(drawerWidth, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START))
        navigationDrawer = drawerScroll
        navigationScrim = scrim
        return frame
    }

    private fun showSetup() {
        screenBackAction = null
        navigationDrawer = null
        navigationScrim = null
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            minimumHeight = resources.displayMetrics.heightPixels
        }
        val card = panel().apply { setPadding(dp(24), dp(25), dp(24), dp(24)) }
        card.addView(ImageView(this).apply {
            setImageResource(R.drawable.nilu_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "${ProjectBillFormat.projectCode} logo"
        }, LinearLayout.LayoutParams(dp(144), dp(45)).apply { bottomMargin = dp(15) })
        card.addView(TextView(this).apply {
            text = "Set up your account"
            textSize = 25f
            setTextColor(Color.rgb(24, 53, 88))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(7), 0, 0)
        })
        card.addView(TextView(this).apply {
            text = "Create the owner login for this bill and quotation project."
            textSize = 13f
            setTextColor(Color.rgb(113, 129, 141))
            setPadding(0, dp(8), 0, dp(15))
        })
        val username = field("Username")
        val password = field("Six-digit password", true)
        val confirm = field("Confirm password", true)
        username.filters = arrayOf(android.text.InputFilter.LengthFilter(50))
        password.filters = arrayOf(android.text.InputFilter.LengthFilter(6))
        confirm.filters = arrayOf(android.text.InputFilter.LengthFilter(6))
        card.addView(fieldGroup("Username", username))
        card.addView(fieldGroup("Password (6 digits)", password))
        card.addView(fieldGroup("Confirm password", confirm))
        card.addView(primaryButton("Create account") {
            val name = username.text.toString().trim()
            val pass = password.text.toString()
            if (!Regex("[A-Za-z0-9._-]{3,50}").matches(name)) {
                username.error = "Use 3-50 letters, numbers, dots, underscores or hyphens."
                return@primaryButton
            }
            if (!Regex("[0-9]{6}").matches(pass)) {
                password.error = "Password must contain exactly six digits."
                return@primaryButton
            }
            if (pass != confirm.text.toString()) {
                confirm.error = "Passwords do not match."
                return@primaryButton
            }
            if (store.createAccount(name, pass)) {
                session.edit().putBoolean("authenticated", true).apply()
                showHome("bill")
            } else {
                showToast("The account could not be created.", true)
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply {
            topMargin = dp(3)
        })
        card.addView(TextView(this).apply {
            text = "This account is stored locally in the app database and works offline."
            textSize = 11f
            setTextColor(Color.rgb(117, 131, 141))
            setPadding(0, dp(14), 0, 0)
        })
        content.addView(card, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        showScreen(page(content))
    }

    private fun showLogin() {
        screenBackAction = null
        navigationDrawer = null
        navigationScrim = null
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            minimumHeight = resources.displayMetrics.heightPixels
        }
        val card = panel().apply { setPadding(dp(24), dp(25), dp(24), dp(24)) }
        card.addView(ImageView(this).apply {
            setImageResource(R.drawable.nilu_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "${ProjectBillFormat.projectCode} logo"
        }, LinearLayout.LayoutParams(dp(144), dp(45)).apply { bottomMargin = dp(15) })
        card.addView(TextView(this).apply {
            text = "Sign in"
            textSize = 25f
            setTextColor(Color.rgb(32, 63, 86))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(7), 0, 0)
        })
        card.addView(TextView(this).apply {
            text = "Sign in to manage bills and price quotations."
            textSize = 13f
            setTextColor(Color.rgb(113, 129, 141))
            setPadding(0, dp(8), 0, dp(15))
        })
        val username = field("Username")
        val password = field("Six-digit password", true)
        username.filters = arrayOf(android.text.InputFilter.LengthFilter(50))
        password.filters = arrayOf(android.text.InputFilter.LengthFilter(6))
        card.addView(fieldGroup("Username", username))
        card.addView(fieldGroup("Password (6 digits)", password))
        card.addView(primaryButton("Sign in") {
            when (store.authenticate(username.text.toString(), password.text.toString())) {
                "success" -> {
                    session.edit().putBoolean("authenticated", true).apply()
                    showHome("bill")
                }
                "locked" -> showToast("Too many attempts. Try again in five minutes.", true)
                else -> showToast("Incorrect username or password.", true)
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply {
            topMargin = dp(3)
        })
        content.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        showScreen(page(content))
    }

    private fun showHome(
        selectedType: String,
        search: String = "",
        fromDate: String = "",
        toDate: String = ""
    ) {
        screenBackAction = null
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(243, 247, 252))
        }
        root.addView(header(ProjectBillFormat.companyName))

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(24))
        }
        val typeName = if (selectedType == "quotation") "quotation" else "bill"
        val pageHeading = TextView(this).apply {
            text = if (selectedType == "quotation") "Manual Sales Price Quotations" else "Bills & Challans"
            textSize = 22f
            setTextColor(Color.rgb(24, 53, 88))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(3), dp(3), 0, dp(4))
        }
        content.addView(TextView(this).apply {
            text = "SALES & ACCOUNTS"
            textSize = 10f
            letterSpacing = .12f
            setTextColor(Color.rgb(8, 127, 194))
            setPadding(dp(3), 0, 0, dp(12))
        })
        content.addView(pageHeading)
        content.addView(primaryButton("New ${if (selectedType == "quotation") "price quotation" else "bill / challan"}") {
            showEditor(typeName, null)
        }.apply { setButtonIcon(this, R.drawable.ic_add, Color.WHITE) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
            bottomMargin = dp(18)
        })

        val summary = store.summaryByType(typeName)
        val summaryCards = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        summaryCards.addView(summaryCard(R.drawable.ic_document, summary.first.toString(), if (typeName == "quotation") "Saved quotations" else "Saved bills", 0xfff0eafa.toInt(), brandPurple))
        summaryCards.addView(summaryCard(R.drawable.ic_money, "৳ ${String.format(Locale.US, "%,.2f", summary.second)}", "Total document value", 0xfffff0e3.toInt(), brandOrange))
        summaryCards.addView(summaryCard(R.drawable.ic_box, "No stock impact", if (typeName == "quotation") "Quotations are non-transactional" else "Bills stored for printing and records", 0xfff0eafa.toInt(), brandPurple))
        content.addView(summaryCards, panelLayout(dp(12)))

        val filterCard = panel().apply { setPadding(dp(15), dp(15), dp(15), dp(15)) }
        val searchInput = field("Search customer or document number").apply { setText(search) }
        filterCard.addView(fieldGroup("Search", searchInput))
        val dateFilters = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        dateFilters.addView(dateFilterButton("From", fromDate) { chosen ->
            showHome(typeName, searchInput.text.toString().trim(), chosen, toDate)
        }, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(6) })
        dateFilters.addView(dateFilterButton("To", toDate) { chosen ->
            showHome(typeName, searchInput.text.toString().trim(), fromDate, chosen)
        }, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginStart = dp(6) })
        filterCard.addView(dateFilters)
        val filterActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        filterActions.addView(primaryButton("Filter") {
            showHome(typeName, searchInput.text.toString().trim(), fromDate, toDate)
        }.apply { setButtonIcon(this, R.drawable.ic_search, Color.WHITE) }, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(6); topMargin = dp(8) })
        filterActions.addView(secondaryButton("Reset") {
            showHome(typeName)
        }, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginStart = dp(6); topMargin = dp(8) })
        filterCard.addView(filterActions)
        content.addView(filterCard, panelLayout(dp(14)))

        content.addView(sectionTitle(if (selectedType == "quotation") "Saved quotations" else "Saved bills"))
        if (fromDate.isNotBlank() && toDate.isNotBlank() && fromDate > toDate) {
            content.addView(alertPanel("The start date must be on or before the end date."), panelLayout(dp(10)))
        }
        val documents = if (fromDate.isNotBlank() && toDate.isNotBlank() && fromDate > toDate) {
            emptyList()
        } else store.listDocuments(typeName, search, fromDate, toDate)
        content.addView(TextView(this).apply {
            text = "${documents.size} shown"
            textSize = 11f
            setTextColor(Color.rgb(125, 139, 150))
            setPadding(dp(3), 0, 0, dp(8))
        })
        if (documents.isEmpty()) {
            content.addView(panel().apply {
                addView(TextView(this@MainActivity).apply {
                    text = "No matching ${if (typeName == "quotation") "quotations" else "bills"} found."
                    gravity = android.view.Gravity.CENTER
                    setTextColor(Color.rgb(133, 147, 157))
                    setPadding(dp(16), dp(24), dp(16), dp(24))
                })
            })
        } else {
            documents.forEach { document ->
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(15), dp(14), dp(15), dp(12))
                    background = rounded(Color.WHITE, 0xffe5eaf0.toInt(), 14)
                    elevation = dp(1).toFloat()
                }
                val topLine = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
                topLine.addView(TextView(this).apply {
                    text = "${if (document.documentType == "quotation") "Quote" else "Bill"} #${document.billNumber}"
                    setTextColor(Color.rgb(24, 53, 88))
                    textSize = 14f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                topLine.addView(TextView(this).apply {
                    text = document.date
                    textSize = 11f
                    setTextColor(Color.rgb(125, 139, 150))
                })
                card.addView(topLine)
                card.addView(TextView(this).apply {
                    text = document.customerName
                    textSize = 13f
                    setTextColor(Color.rgb(38, 61, 77))
                    setPadding(0, dp(7), 0, dp(3))
                })
                val reference = listOfNotNull(
                    document.indentNo.takeIf { it.isNotBlank() }?.let { "Indent: $it" },
                    document.poNo.takeIf { it.isNotBlank() }?.let { "PO: $it" }
                ).joinToString("  ·  ").ifBlank { "—" }
                val infoLine = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
                infoLine.addView(TextView(this).apply {
                    text = reference
                    textSize = 11f
                    setTextColor(Color.rgb(113, 129, 141))
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                infoLine.addView(TextView(this).apply {
                    text = "৳ ${String.format(Locale.US, "%,.2f", document.total)}"
                    textSize = 13f
                    setTextColor(Color.rgb(20, 44, 60))
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                })
                card.addView(infoLine)
                val actions = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(9), 0, 0)
                }
                actions.addView(smallActionButton("View", R.drawable.ic_view, 0xfff0eafa.toInt(), brandPurple) { showDetail(document.id) }, actionButtonLayout())
                actions.addView(smallActionButton("Edit", R.drawable.ic_edit, 0xfffff3d9.toInt(), 0xff996500.toInt()) {
                    val fullDocument = store.getDocument(document.id)
                    if (fullDocument == null) {
                        showToast("That document no longer exists.", true)
                    } else showEditor(fullDocument.documentType, fullDocument)
                }, actionButtonLayout())
                actions.addView(smallActionButton("Print", R.drawable.ic_print, 0xfff0eafa.toInt(), brandPurple) {
                    val fullDocument = store.getDocument(document.id)
                    if (fullDocument == null) {
                        showToast("That document no longer exists.", true)
                    } else printDocument(fullDocument, false)
                }, actionButtonLayout())
                actions.addView(smallActionButton("PDF", R.drawable.ic_download, 0xfffff0e3.toInt(), brandOrange) {
                    val fullDocument = store.getDocument(document.id)
                    if (fullDocument == null) {
                        showToast("That document no longer exists.", true)
                    } else downloadPdf(fullDocument, false)
                }, actionButtonLayout())
                card.addView(actions)
                content.addView(card)
                content.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8)) })
            }
        }
        root.addView(page(content), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        showScreen(withNavigationDrawer(root, typeName))
    }

    private fun showEditor(documentType: String, existing: BillDocument?) {
        screenBackAction = {
            if (existing != null) showDetail(existing.id) else showHome(documentType)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val title = if (documentType == "quotation") "Price Quotation" else "Bill / Challan"
        root.addView(header(ProjectBillFormat.companyName) {
            if (existing != null) showDetail(existing.id) else showHome(documentType)
        })
        val pageHeading = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(6), dp(24), dp(6))
            setBackgroundColor(Color.rgb(243, 247, 252))
        }
        pageHeading.addView(TextView(this).apply {
            text = "${if (existing == null) "New" else "Edit"} $title"
            textSize = 18f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(Color.rgb(35, 79, 110))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(pageHeading)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(24))
        }
        val document = existing ?: BillDocument(
            documentType = documentType,
            billNumber = store.nextDocumentNumber(documentType),
            date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        )

        val customer = AutoCompleteTextView(this).apply {
            hint = "Enter or select customer name"
            setText(document.customerName)
            filters = arrayOf(android.text.InputFilter.LengthFilter(150))
            setAdapter(autocompleteAdapter(store.customers()))
            setDropDownBackgroundDrawable(rounded(0xff202a49.toInt(), 0xff53618f.toInt(), 10))
            dropDownVerticalOffset = dp(10)
            setSingleLine(true)
            textSize = 14f
            setTextColor(Color.rgb(37, 62, 80))
            setHintTextColor(Color.rgb(142, 155, 164))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = rounded(Color.WHITE, 0xffcfdbe4.toInt(), 8)
            setOnFocusChangeListener { _, hasFocus ->
                background = rounded(Color.WHITE, if (hasFocus) 0xff858dff.toInt() else 0xffcfdbe4.toInt(), 8)
                if (hasFocus && adapter.count > 0) post { showDropDown() }
            }
        }
        val address = field("Address").apply { setText(document.customerAddress); filters = arrayOf(android.text.InputFilter.LengthFilter(255)) }
        customer.setOnItemClickListener { parent, _, position, _ ->
            val selectedName = parent.getItemAtPosition(position).toString()
            address.setText(store.addressForCustomer(selectedName).orEmpty())
        }
        val indent = field("Indent number").apply { setText(document.indentNo); filters = arrayOf(android.text.InputFilter.LengthFilter(80)) }
        val po = field("PO number").apply { setText(document.poNo); filters = arrayOf(android.text.InputFilter.LengthFilter(80)) }
        val date = field("Select date").apply {
            setText(document.date)
            isFocusable = false
            isFocusableInTouchMode = false
            setOnClickListener {
                showDatePicker(text.toString()) { selectedDate -> setText(selectedDate) }
            }
        }
        val number = field("Document number is assigned automatically").apply {
            setText(document.billNumber)
            filters = arrayOf(android.text.InputFilter.LengthFilter(20))
            setTextColor(Color.rgb(11, 155, 148))
            isFocusable = false
            isFocusableInTouchMode = false
            isClickable = false
        }
        val remarks = field("Optional notes for this document").apply {
            setText(document.remarks)
            setSingleLine(false)
            minLines = 2
            maxLines = 4
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            filters = arrayOf(android.text.InputFilter.LengthFilter(1000))
        }
        val customerCard = panel().apply {
            setPadding(dp(17), dp(17), dp(17), dp(18))
        }
        customerCard.addView(sectionTitle("Customer details"))
        customerCard.addView(fieldGroup("Customer / business name *", customer))
        customerCard.addView(fieldGroup("$title number (automatic)", number))
        customerCard.addView(fieldGroup("$title date *", date))
        customerCard.addView(fieldGroup("Indent number", indent))
        customerCard.addView(fieldGroup("PO number", po))
        customerCard.addView(fieldGroup("Address", address))
        customerCard.addView(fieldGroup("Remarks", remarks))
        content.addView(customerCard, panelLayout(dp(14)))
        lateinit var addRowAction: () -> Unit
        lateinit var addImportedRows: (List<BillItem>) -> Unit
        val itemSectionHeading = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(sectionTitle(if (documentType == "quotation") "Quotation Lines" else "Bill Items"),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        val addProductButton = primaryButton("Add Product") {
            addRowAction()
        }.apply {
            setButtonIcon(this, R.drawable.ic_add, Color.WHITE)
            textSize = 12f
            minHeight = dp(40)
            minimumHeight = dp(40)
        }
        itemSectionHeading.addView(addProductButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)
        ).apply { marginStart = dp(8) })
        content.addView(itemSectionHeading)
        content.addView(secondaryButton("Import item names from image / PDF") {
            startItemImport { importedItems ->
                addImportedRows(importedItems)
            }
        }.apply { setButtonIcon(this, R.drawable.ic_import, brandPurple) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)).apply {
            bottomMargin = dp(10)
        })
        content.addView(TextView(this).apply {
            text = "Add products or services. Printed documents continue on another page when needed."
            textSize = 12f
            setTextColor(Color.rgb(117, 130, 140))
            setPadding(dp(2), 0, 0, dp(10))
        })

        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(rows)
        val productSuggestions = store.productSuggestions()
        val descriptionSuggestions = productSuggestions.map { it.first }.distinct()
        val brandSuggestions = productSuggestions.map { it.second }.filter { it.isNotBlank() }.distinct()
        val rowInputs = mutableListOf<ItemInputs>()
        val subtotalValue = TextView(this).apply {
            text = "৳ 0.00"
            textSize = 14f
            setTextColor(Color.rgb(83, 111, 140))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val grandTotalValue = TextView(this).apply {
            text = "৳ 0.00"
            textSize = 18f
            setTextColor(Color.rgb(83, 111, 140))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val wordsValue = TextView(this).apply {
            text = "Zero Taka Only"
            textSize = 12f
            setTextColor(Color.rgb(67, 91, 109))
            setPadding(0, dp(5), 0, 0)
        }
        val discountInput = field("Discount in taka").apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(formatMoney(document.discountAmount))
        }
        val amountErrorValue = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.rgb(154, 64, 55))
            setPadding(0, dp(6), 0, 0)
            visibility = View.GONE
        }
        lateinit var updateSummary: () -> Unit
        updateSummary = {
            var hasInvalidAmount = false
            val subtotal = rowInputs.sumOf {
                val quantityText = it.quantity.text.toString().trim()
                val priceText = it.price.text.toString().trim()
                val hasItemData = it.description.text.isNotBlank() || quantityText.isNotEmpty() || priceText.isNotEmpty()
                val quantity = parseAmountInput(quantityText)
                val price = parseAmountInput(priceText)
                if (hasItemData && (quantity == null || price == null)) hasInvalidAmount = true
                roundMoney(
                    (quantity ?: 0.0) * (price ?: 0.0)
                )
            }
            val discountText = if (documentType == "quotation") "" else discountInput.text.toString().trim()
            val discount = if (discountText.isEmpty()) 0.0 else parseAmountInput(discountText)
            val invalidDiscount = discount == null || !discount.isFinite() || discount < 0 || discount > subtotal
            val total = roundMoney((subtotal - (if (invalidDiscount) 0.0 else discount!!)).coerceAtLeast(0.0))
            rowInputs.forEach { inputs ->
                val quantityText = inputs.quantity.text.toString().trim()
                val priceText = inputs.price.text.toString().trim()
                val quantity = parseAmountInput(quantityText)
                val price = parseAmountInput(priceText)
                val hasItemData = inputs.description.text.isNotBlank() || quantityText.isNotEmpty() || priceText.isNotEmpty()
                inputs.lineTotal.text = if (hasItemData && (quantity == null || price == null)) {
                    "Check values"
                } else {
                    "৳ ${formatMoney(roundMoney((quantity ?: 0.0) * (price ?: 0.0)))}"
                }
            }
            subtotalValue.text = if (hasInvalidAmount) "Check items" else "৳ ${formatMoney(subtotal)}"
            grandTotalValue.text = if (hasInvalidAmount) "Check items" else if (invalidDiscount) "Check discount" else "৳ ${formatMoney(total)}"
            wordsValue.text = if (hasInvalidAmount) {
                "Correct the quantity and rate values to calculate the total."
            } else if (invalidDiscount) {
                "Discount must be between 0 and the subtotal."
            } else {
                PdfGenerator.numberToWords(total)
            }
            amountErrorValue.text = when {
                hasInvalidAmount -> "Enter valid quantities and rates. Commas are allowed in numbers."
                invalidDiscount -> "Enter a discount between ৳0 and the subtotal."
                else -> ""
            }
            amountErrorValue.visibility = if (hasInvalidAmount || invalidDiscount) View.VISIBLE else View.GONE
        }

        fun summaryRow(labelText: String, value: TextView): LinearLayout =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(TextView(this@MainActivity).apply {
                    text = labelText
                    textSize = 13f
                    setTextColor(Color.rgb(82, 109, 130))
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(value)
                setPadding(0, dp(5), 0, dp(5))
            }

        fun updateItemSerials() {
            rowInputs.forEachIndexed { index, inputs ->
                val heading = inputs.row.getChildAt(0) as LinearLayout
                (heading.getChildAt(0) as TextView).text =
                    "SL. ${String.format(Locale.US, "%02d", rowInputs.size - index)}"
            }
        }

        fun addRow(item: BillItem?) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(13), dp(12), dp(13), dp(12))
                background = rounded(Color.WHITE, 0xffe6ebf0.toInt(), 14)
                elevation = dp(1).toFloat()
            }
            val description = autocompleteField("Item description", descriptionSuggestions).apply {
                setText(item?.description ?: "")
                filters = arrayOf(android.text.InputFilter.LengthFilter(180))
            }
            val brand = autocompleteField("Brand / Origin", brandSuggestions).apply {
                setText(item?.brandOrigin ?: "")
                filters = arrayOf(android.text.InputFilter.LengthFilter(120))
            }
            val quantity = field("Quantity").apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                setText(item?.let { formatAmount(it.quantity) } ?: "")
            }
            val unit = Spinner(this).apply {
                adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, unitOptions)
                val unitValue = item?.unit?.takeIf { it.isNotBlank() } ?: "Pcs"
                setSelection(unitOptions.indexOf(unitValue).coerceAtLeast(0))
            }
            val price = field("Enter rate").apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                setText(item?.let { formatAmount(it.unitPrice) } ?: "")
            }
            val lineTotal = TextView(this).apply {
                text = "৳ 0.00"
                textSize = 13f
                setTextColor(Color.rgb(52, 74, 90))
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(12), 0, dp(12), 0)
                background = rounded(0xffe1f4f1.toInt(), 0xffc7e5df.toInt(), 8)
            }
            val remove = android.widget.ImageButton(this).apply {
                setImageResource(R.drawable.ic_delete)
                setColorFilter(Color.WHITE, android.graphics.PorterDuff.Mode.SRC_IN)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(9), dp(9), dp(9), dp(9))
                contentDescription = "Remove item"
                background = rounded(Color.rgb(232, 63, 91), Color.rgb(232, 63, 91), 20)
                setOnClickListener {
                    if (rowInputs.size > 1) {
                        rows.removeView(row)
                        rowInputs.removeAll { it.row === row }
                        updateItemSerials()
                        updateSummary()
                    } else showToast("Keep at least one item.", true)
                }
            }
            val itemHeading = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            itemHeading.addView(TextView(this).apply {
                text = "SL. 01"
                textSize = 11f
                setTextColor(Color.rgb(11, 155, 148))
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }, LinearLayout.LayoutParams(0, dp(38), 1f))
            itemHeading.addView(remove, LinearLayout.LayoutParams(dp(34), dp(34)))
            row.addView(itemHeading)
            row.addView(fieldGroup("Description *", description))
            row.addView(fieldGroup("Brand / Origin", brand))
            val quantityAndUnit = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            quantityAndUnit.addView(fieldGroup("Quantity", quantity), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            })
            quantityAndUnit.addView(fieldGroup("Unit", unit), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
            })
            row.addView(quantityAndUnit)
            val rateAndTaka = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(fieldGroup("Rate (৳)", price), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                })
                addView(fieldGroup("Taka (৳)", lineTotal), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(8)
                })
            }
            row.addView(rateAndTaka)
            rows.addView(row, 0)
            rows.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8))
            }, 1)
            rowInputs.add(0, ItemInputs(row, description, brand, quantity, unit, price, lineTotal))
            updateItemSerials()
            listOf(quantity, price).forEach { input ->
                input.addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                        if (parseAmountInput(s?.toString().orEmpty()) != null) input.error = null
                        updateSummary()
                    }
                    override fun afterTextChanged(s: Editable?) = Unit
                })
            }
            updateSummary()
        }
        addImportedRows = { importedItems ->
            val hasBlankPlaceholder = rowInputs.size == 1 &&
                rowInputs[0].description.text.isBlank() &&
                rowInputs[0].brand.text.isBlank() &&
                rowInputs[0].quantity.text.isBlank() &&
                rowInputs[0].price.text.isBlank()
            if (hasBlankPlaceholder) {
                val placeholderIndex = rows.indexOfChild(rowInputs[0].row)
                if (placeholderIndex >= 0) {
                    rows.removeViewAt(placeholderIndex)
                    if (placeholderIndex < rows.childCount) rows.removeViewAt(placeholderIndex)
                }
                rowInputs.removeAt(0)
            }
            val capacity = (255 - rowInputs.size).coerceAtLeast(0)
            val itemsToImport = importedItems.take(capacity)
            if (itemsToImport.isEmpty()) {
                showToast("This document already has the maximum of 255 item rows.", true)
            } else {
                itemsToImport.asReversed().forEach { addRow(it) }
                if (itemsToImport.size < importedItems.size) {
                    showToast("The remaining items exceeded the 255-row limit.", true)
                }
            }
        }
        addRowAction = { addRow(null) }
        if (existing?.items?.isNotEmpty() == true) existing.items.asReversed().forEach { addRow(it) } else addRow(null)
        val summaryCard = panel().apply { setPadding(dp(17), dp(15), dp(17), dp(16)) }
        summaryCard.addView(sectionTitle("Summary"))
        summaryCard.addView(summaryRow("Subtotal", subtotalValue))
        if (documentType == "bill") {
            summaryCard.addView(fieldGroup("Discount (৳)", discountInput))
        }
        summaryCard.addView(View(this).apply {
            setBackgroundColor(Color.rgb(223, 230, 235))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(8)
            bottomMargin = dp(8)
        })
        summaryCard.addView(summaryRow("Grand Total", grandTotalValue))
        summaryCard.addView(TextView(this).apply {
            text = "AMOUNT IN WORDS"
            textSize = 10f
            setTextColor(Color.rgb(115, 131, 146))
            setPadding(0, dp(10), 0, 0)
        })
        summaryCard.addView(wordsValue)
        summaryCard.addView(amountErrorValue)
        content.addView(summaryCard, panelLayout(dp(14)))
        updateSummary()
        discountInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                updateSummary()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        pageHeading.addView(primaryButton(if (existing == null) "Save" else "Update") {
            val name = customer.text.toString().trim()
            if (name.isEmpty() || name.length > 150) {
                customer.error = "Customer name is required (150 characters maximum)"
                return@primaryButton
            }
            val documentNumber = number.text.toString().trim()
            if (remarks.text.length > 1000) {
                remarks.error = "Remarks must be 1,000 characters or fewer"
                return@primaryButton
            }
            if (address.text.length > 255 || indent.text.length > 80 || po.text.length > 80) {
                showToast("Address, indent number, PO number, or remarks is too long.", true)
                return@primaryButton
            }
            val dateValue = date.text.toString().trim()
            val dateParser = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }
            val parsedDate = if (Regex("\\d{4}-\\d{2}-\\d{2}").matches(dateValue)) {
                dateParser.parse(dateValue, ParsePosition(0))
            } else null
            if (parsedDate == null || dateParser.format(parsedDate) != dateValue) {
                date.error = "Use YYYY-MM-DD"
                return@primaryButton
            }
            val items = mutableListOf<BillItem>()
            for (inputs in rowInputs) {
                val description = inputs.description.text.toString().trim()
                val brandOrigin = inputs.brand.text.toString().trim()
                val quantityText = inputs.quantity.text.toString().trim()
                val priceText = inputs.price.text.toString().trim()
                if (description.isEmpty() && brandOrigin.isEmpty() && quantityText.isEmpty() && priceText.isEmpty()) continue
                if (description.isEmpty() || description.length > 180 || brandOrigin.length > 120) {
                    inputs.description.error = "Enter an item description (180 characters maximum)"
                    return@primaryButton
                }
                val quantity = parseAmountInput(quantityText)
                val price = parseAmountInput(priceText)
                if (quantity == null || price == null ||
                    !quantity.isFinite() || !price.isFinite() ||
                    quantity <= 0 || quantity > 99999999 ||
                    price < 0 || price > 9999999999
                ) {
                    if (quantity == null || !quantity.isFinite() || quantity <= 0 || quantity > 99999999) {
                        inputs.quantity.error = "Enter a valid positive quantity"
                    }
                    if (price == null || !price.isFinite() || price < 0 || price > 9999999999) {
                        inputs.price.error = "Enter a valid rate"
                    }
                    showToast("Fix the highlighted quantity or rate. Commas are allowed.", true)
                    return@primaryButton
                }
                items += BillItem(
                    description,
                    brandOrigin,
                    quantity,
                    unitOptions[inputs.unit.selectedItemPosition],
                    price
                )
            }
            if (items.isEmpty()) {
                showToast("Add at least one item.", true)
                return@primaryButton
            }
            val subtotal = items.sumOf { it.total }
            if (!subtotal.isFinite() || subtotal > 9999999999.99) {
                showToast("The document total is above the supported limit.", true)
                return@primaryButton
            }
            val discountText = if (documentType == "quotation") "" else discountInput.text.toString().trim()
            val discountAmount = if (discountText.isEmpty()) 0.0 else parseAmountInput(discountText)
            if (discountAmount == null || !discountAmount.isFinite() || discountAmount < 0 || discountAmount > subtotal) {
                discountInput.error = "Enter a discount between 0 and the subtotal"
                showToast("Discount must be between ৳0 and the subtotal.", true)
                return@primaryButton
            }
            document.customerName = name
            document.customerAddress = address.text.toString().trim()
            document.billNumber = if (existing == null) "" else documentNumber
            document.indentNo = indent.text.toString().trim()
            document.poNo = po.text.toString().trim()
            document.remarks = remarks.text.toString().trim()
            document.date = dateValue
            document.discountAmount = roundMoney(discountAmount)
            document.items = items
            try {
                val savedId = if (existing == null) store.createDocument(document) else {
                    store.updateDocument(document)
                    existing.id
                }
                showDetail(savedId)
                showToast(if (existing == null) "Document saved successfully." else "Document updated successfully.")
            } catch (error: Exception) {
                showToast("The document could not be saved: ${error.localizedMessage ?: "database error"}", true)
            }
        }.apply {
            minWidth = dp(92)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)).apply {
            marginStart = dp(8)
        })
        pageHeading.addView(secondaryButton("Cancel") {
            if (existing != null) showDetail(existing.id) else showHome(documentType)
        }.apply {
            minWidth = dp(76)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)).apply {
            marginStart = dp(6)
        })

        root.addView(page(content), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        showScreen(withNavigationDrawer(root, documentType))
    }

    private fun showCustomers(editingCustomerId: Long? = null) {
        screenBackAction = { showHome("bill") }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(243, 247, 252))
        }
        root.addView(header("Customers & Addresses") { showHome("bill") })
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
        }
        val editingCustomer = editingCustomerId?.let { id ->
            store.customerRecords().firstOrNull { it.id == id }
        }
        val name = field("Customer / business name").apply {
            setText(editingCustomer?.name.orEmpty())
            filters = arrayOf(android.text.InputFilter.LengthFilter(150))
        }
        val address = field("Address").apply {
            setText(editingCustomer?.address.orEmpty())
            filters = arrayOf(android.text.InputFilter.LengthFilter(255))
        }
        content.addView(panel().apply {
            setPadding(dp(16), dp(16), dp(16), dp(16))
            addView(sectionTitle(if (editingCustomer == null) "Add customer" else "Edit customer details"))
            addView(fieldGroup("Customer / business name *", name))
            addView(fieldGroup("Address", address))
            addView(primaryButton("Save customer") {
                val customerName = name.text.toString().trim()
                val customerAddress = address.text.toString().trim()
                if (customerName.isEmpty() || customerName.length > 150 || customerAddress.length > 255) {
                    showToast("Enter a customer name (150 characters maximum) and a valid address.", true)
                    return@primaryButton
                }
                try {
                    if (editingCustomer == null) {
                        store.saveCustomerRecord(customerName, customerAddress)
                    } else if (!store.updateCustomer(editingCustomer.id, customerName, customerAddress)) {
                        showToast("The customer no longer exists.", true)
                        return@primaryButton
                    }
                    showCustomers()
                    showToast(if (editingCustomer == null) "Customer saved successfully." else "Customer details updated.")
                } catch (error: Exception) {
                    showToast(error.localizedMessage ?: "Customer details could not be saved. Check that the name is not already in use.", true)
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply {
                topMargin = dp(12)
            })
            if (editingCustomer != null) {
                addView(secondaryButton("Cancel edit") { showCustomers() },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)).apply {
                        topMargin = dp(8)
                    })
            }
        }, panelLayout(dp(14)))
        content.addView(sectionTitle("Saved customers"))
        val customers = store.customerRecords()
        if (customers.isEmpty()) {
            content.addView(TextView(this).apply {
                text = "Customers saved with a document will appear here."
                textSize = 13f
                setTextColor(Color.rgb(113, 129, 141))
            })
        }
        customers.forEach { customer ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(12), dp(12))
                background = rounded(Color.WHITE, 0xffe6ebf0.toInt(), 10)
            }
            val details = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            details.addView(TextView(this).apply {
                text = customer.name
                textSize = 14f
                setTextColor(Color.rgb(32, 63, 86))
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            details.addView(TextView(this).apply {
                text = customer.address.ifBlank { "No address saved" }
                textSize = 12f
                setTextColor(Color.rgb(113, 129, 141))
                setPadding(0, dp(4), 0, 0)
            })
            row.addView(details, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(customerActionIcon("Edit ${customer.name}", R.drawable.ic_edit, false) {
                showCustomers(customer.id)
            }, LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginStart = dp(6) })
            row.addView(customerActionIcon("Delete ${customer.name}", R.drawable.ic_delete, true) {
                AlertDialog.Builder(this)
                    .setTitle("Delete customer?")
                    .setMessage("Saved bills and quotations will not be changed.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Delete") { _, _ ->
                        if (store.deleteCustomer(customer.id)) {
                            showCustomers()
                            showToast("Customer deleted successfully.")
                        } else showToast("The customer no longer exists.", true)
                    }
                    .show()
            }, LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginStart = dp(6) })
            content.addView(row, panelLayout(dp(8)))
        }
        root.addView(page(content), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        showScreen(withNavigationDrawer(root, ""))
    }

    private fun showPasswordPage() {
        screenBackAction = { showHome("bill") }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(243, 247, 252))
        }
        root.addView(header("Change Password") { showHome("bill") })
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(24))
        }
        val current = field("Current six-digit password", true)
        val next = field("New six-digit password", true)
        val confirmation = field("Confirm new password", true)
        content.addView(panel().apply {
            setPadding(dp(16), dp(16), dp(16), dp(16))
            addView(sectionTitle("Update owner password"))
            addView(fieldGroup("Current password", current))
            addView(fieldGroup("New password", next))
            addView(fieldGroup("Confirm new password", confirmation))
            addView(primaryButton("Change password") {
                if (!current.text.toString().matches(Regex("[0-9]{6}"))) {
                    current.error = "Enter the current six-digit password."
                    return@primaryButton
                }
                val newPassword = next.text.toString()
                if (!newPassword.matches(Regex("[0-9]{6}"))) {
                    next.error = "Use exactly six digits."
                    return@primaryButton
                }
                if (newPassword != confirmation.text.toString()) {
                    confirmation.error = "Passwords do not match."
                    return@primaryButton
                }
                if (store.changePassword(current.text.toString(), newPassword)) {
                    showToast("Password changed successfully.")
                    current.text.clear()
                    next.text.clear()
                    confirmation.text.clear()
                } else {
                    current.error = "Current password is incorrect."
                    showToast("The current password is incorrect.", true)
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply {
                topMargin = dp(12)
            })
        })
        root.addView(page(content), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        showScreen(withNavigationDrawer(root, ""))
    }

    private fun showBackupPage() {
        screenBackAction = { showHome("bill") }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(243, 247, 252))
        }
        root.addView(header("SQLite Backup / Restore") { showHome("bill") })
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(24))
        }
        content.addView(panel().apply {
            setPadding(dp(16), dp(16), dp(16), dp(16))
            addView(sectionTitle("Download a backup"))
            addView(TextView(this@MainActivity).apply {
                text = "Save a consistent SQLite snapshot of this device's bills, quotations, and customers. The shared web account is not part of this backup."
                textSize = 13f
                setTextColor(Color.rgb(113, 129, 141))
                setPadding(0, 0, 0, dp(12))
            })
            addView(primaryButton("Download SQLite backup") {
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/vnd.sqlite3"
                    putExtra(Intent.EXTRA_TITLE, "${ProjectBillFormat.projectCode.lowercase()}-pad-backup-${SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())}.sqlite")
                }
                startActivityForResult(intent, requestBackupExport)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)))
            addView(sectionTitle("Restore a backup"))
            addView(TextView(this@MainActivity).apply {
                text = "Restoring replaces all data on this device. Choose a compatible backup; you will sign in again afterward."
                textSize = 13f
                setTextColor(Color.rgb(154, 64, 55))
                setPadding(0, 0, 0, dp(12))
            })
            addView(secondaryButton("Choose backup file") {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/vnd.sqlite3", "application/x-sqlite3", "application/octet-stream"))
                }
                startActivityForResult(intent, requestBackupRestore)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)))
        })
        root.addView(page(content), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        showScreen(withNavigationDrawer(root, ""))
    }

    private fun showDetail(id: Long) {
        val document = store.getDocument(id)
        if (document == null) {
            showToast("That document no longer exists.", true)
            showHome("bill")
            return
        }
        screenBackAction = { showHome(document.documentType) }
        val typeName = document.documentType
        val title = if (typeName == "quotation") "Price quotation" else "Bill"
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(243, 247, 252))
        }
        root.addView(header(ProjectBillFormat.companyName) { showHome(typeName) })
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setBackgroundColor(Color.rgb(243, 247, 252))
        }
        toolbar.addView(TextView(this).apply {
            text = "$title #${document.billNumber}"
            textSize = 21f
            setTextColor(Color.rgb(35, 79, 110))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        val primaryActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(9), 0, 0)
        }
        primaryActions.addView(secondaryButton("Edit") { showEditor(typeName, document) }, actionButtonLayout())
        primaryActions.addView(secondaryButton("New") { showEditor(typeName, null) }.apply {
            setButtonIcon(this, R.drawable.ic_add, brandPurple)
        }, actionButtonLayout())
        toolbar.addView(primaryActions)
        root.addView(toolbar)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(2), dp(16), dp(24))
        }
        var previewChallan = false
        val preview = object : View(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val width = MeasureSpec.getSize(widthMeasureSpec)
                setMeasuredDimension(
                    width,
                    (width * ProjectBillFormat.pageHeight.toFloat() / ProjectBillFormat.pageWidth).toInt()
                )
            }

            override fun onDraw(canvas: android.graphics.Canvas) {
                super.onDraw(canvas)
                PdfGenerator.drawPreview(this@MainActivity, canvas, document, previewChallan, width.toFloat(), height.toFloat())
            }
        }.apply {
            setBackgroundColor(Color.WHITE)
            elevation = dp(3).toFloat()
            contentDescription = "Letter ${if (typeName == "quotation") "quotation" else "bill"} preview"
        }
        content.addView(sectionTitle("Document preview"))
        content.addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (typeName == "bill") {
            val previewMode = secondaryButton("Preview delivery challan") {}
            previewMode.setOnClickListener {
                previewChallan = !previewChallan
                previewMode.text = if (previewChallan) "Show bill preview" else "Preview delivery challan"
                preview.contentDescription = if (previewChallan) "Letter delivery challan preview" else "Letter bill preview"
                preview.invalidate()
            }
            content.addView(previewMode, actionLayout())
        }
        content.addView(sectionTitle("Document actions"))
        content.addView(primaryButton("Download ${if (typeName == "quotation") "quotation" else "bill"} PDF") { downloadPdf(document, false) }, actionLayout())
        content.addView(secondaryButton("Print ${if (typeName == "quotation") "quotation" else "bill"}") { printDocument(document, false) }, actionLayout())
        if (typeName == "bill") {
            content.addView(primaryButton("Download challan PDF") { downloadPdf(document, true) }, actionLayout())
            content.addView(secondaryButton("Print challan") { printDocument(document, true) }, actionLayout())
        }
        content.addView(dangerButton("Delete $title") {
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Delete $title")
                .setMessage("Delete this document permanently? This cannot be undone.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete") { _, _ ->
                    store.deleteDocument(document.id)
                    showHome(typeName)
                    showToast("Document deleted successfully.")
                }.show()
        }, actionLayout())
        root.addView(page(content), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        showScreen(withNavigationDrawer(root, typeName))
    }

    private fun downloadPdf(document: BillDocument, challan: Boolean) {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingDownload = document to challan
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 500)
            return
        }
        val savedPdf = try {
            PdfGenerator.create(this, document, challan)
        } catch (error: Exception) {
            showToast("PDF could not be saved: ${error.localizedMessage ?: "storage error"}", true)
            return
        }
        if (savedPdf == null) showToast("PDF could not be created.", true)
        else {
            showToast("Saved to Downloads: ${savedPdf.fileName}")
            showDownloadNotification(savedPdf)
        }
    }

    @Deprecated("Use the Activity Result API when migrating to AndroidX")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            500 -> {
                val pending = pendingDownload
                pendingDownload = null
                if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED && pending != null) {
                    downloadPdf(pending.first, pending.second)
                } else {
                    showToast("Storage permission is required to save the PDF.", true)
                }
            }
            501 -> {
                val savedPdf = pendingDownloadNotification
                pendingDownloadNotification = null
                if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED && savedPdf != null) {
                    postDownloadNotification(savedPdf)
                } else if (savedPdf != null) {
                    showToast("Enable notifications to see PDF download alerts.", true)
                }
            }
        }
    }

    private fun showDownloadNotification(savedPdf: PdfGenerator.SavedPdf) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingDownloadNotification = savedPdf
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 501)
            return
        }
        postDownloadNotification(savedPdf)
    }

    @Suppress("DEPRECATION")
    private fun postDownloadNotification(savedPdf: PdfGenerator.SavedPdf) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    downloadNotificationChannelId,
                    "PDF downloads",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Alerts when a PDF is saved to Downloads"
                }
            )
        }
        val message = "${savedPdf.fileName} saved to Downloads"
        val openPdfIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(savedPdf.uri, "application/pdf")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val openPdfPendingIntent = PendingIntent.getActivity(
            this,
            savedPdf.uri.hashCode(),
            openPdfIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, downloadNotificationChannelId)
        } else {
            Notification.Builder(this)
        }
        val notification = builder
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Download complete")
            .setContentText(message)
            .setStyle(Notification.BigTextStyle().bigText(message))
            .setContentIntent(openPdfPendingIntent)
            .setCategory(Notification.CATEGORY_STATUS)
            .setAutoCancel(true)
            .build()
        manager.notify((System.currentTimeMillis() % Int.MAX_VALUE).toInt(), notification)
    }

    private fun printDocument(document: BillDocument, challan: Boolean) {
        val manager = getSystemService(Context.PRINT_SERVICE) as PrintManager
        val title = "${ProjectBillFormat.projectCode} ${if (challan) "challan" else document.documentType} ${document.billNumber}"
        manager.print(title, PdfGenerator.PdfPrintAdapter(this, document, challan), PrintAttributes.Builder()
            .setMediaSize(PrintAttributes.MediaSize.NA_LETTER)
            .setColorMode(PrintAttributes.COLOR_MODE_COLOR)
            .build())
    }

    private fun summaryCard(
        iconResource: Int,
        value: String,
        caption: String,
        backgroundColor: Int,
        foregroundColor: Int
    ): LinearLayout = panel().apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
        addView(iconImage(this@MainActivity, iconResource, foregroundColor).apply {
            setPadding(dp(9), dp(9), dp(9), dp(9))
            background = rounded(backgroundColor, backgroundColor, 11)
        }, LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(13) })
        val textGroup = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@MainActivity).apply {
                text = value
                textSize = 17f
                setTextColor(Color.rgb(24, 53, 88))
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            addView(TextView(this@MainActivity).apply {
                text = caption
                textSize = 12f
                setTextColor(Color.rgb(104, 119, 131))
                setPadding(0, dp(3), 0, 0)
            })
        }
        addView(textGroup)
    }.apply {
        elevation = dp(1).toFloat()
        layoutParams = panelLayout(dp(8))
    }

    private fun showDatePicker(value: String, onSelected: (String) -> Unit) {
        val current = Calendar.getInstance()
        val parts = value.split("-")
        val year = parts.getOrNull(0)?.toIntOrNull() ?: current.get(Calendar.YEAR)
        val month = (parts.getOrNull(1)?.toIntOrNull()?.minus(1)) ?: current.get(Calendar.MONTH)
        val day = parts.getOrNull(2)?.toIntOrNull() ?: current.get(Calendar.DAY_OF_MONTH)
        DatePickerDialog(this, { _, chosenYear, chosenMonth, chosenDay ->
            onSelected(String.format(Locale.US, "%04d-%02d-%02d", chosenYear, chosenMonth + 1, chosenDay))
        }, year, month.coerceIn(0, 11), day).apply {
            setButton(android.content.DialogInterface.BUTTON_NEUTRAL, "Clear") { _, _ -> onSelected("") }
        }.show()
    }

    private fun dateFilterButton(label: String, value: String, onSelected: (String) -> Unit): Button =
        secondaryButton("$label: ${value.ifBlank { "Any date" }}") {
            showDatePicker(value, onSelected)
        }.apply {
            textSize = 11f
            maxLines = 1
        }

    private fun alertPanel(message: String): TextView = TextView(this).apply {
        text = message
        textSize = 13f
        setTextColor(Color.rgb(154, 64, 55))
        setPadding(dp(13), dp(12), dp(13), dp(12))
        background = rounded(Color.rgb(255, 244, 242), 0xfff2d5d0.toInt(), 8)
    }

    private fun smallActionButton(
        text: String,
        iconResource: Int,
        backgroundColor: Int,
        foregroundColor: Int,
        action: () -> Unit
    ): Button =
        secondaryButton(text, action).apply {
            textSize = 11f
            minHeight = dp(36)
            minimumHeight = dp(36)
            setPadding(dp(2), 0, dp(2), 0)
            setTextColor(foregroundColor)
            background = rounded(backgroundColor, foregroundColor, 8)
            val icon = resources.getDrawable(iconResource, theme).mutate().apply {
                setTint(foregroundColor)
            }
            setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null)
            compoundDrawablePadding = dp(4)
        }

    private fun actionButtonLayout(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, dp(40), 1f).apply {
            marginEnd = dp(5)
        }

    private data class ItemInputs(
        val row: LinearLayout,
        val description: EditText,
        val brand: EditText,
        val quantity: EditText,
        val unit: Spinner,
        val price: EditText,
        val lineTotal: TextView
    )

    private data class ImportReviewFields(
        val row: View,
        val description: EditText,
        val brand: EditText,
        val quantity: EditText,
        val unit: Spinner,
        val price: EditText
    )

    private fun field(hint: String, password: Boolean = false): EditText = EditText(this).apply {
        setHint(hint)
        setSingleLine(true)
        if (password) inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        textSize = 14f
        setTextColor(Color.rgb(37, 62, 80))
        setHintTextColor(Color.rgb(142, 155, 164))
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = rounded(Color.WHITE, 0xffcfdbe4.toInt(), 8)
    }

    private fun autocompleteField(hint: String, suggestions: List<String>): AutoCompleteTextView =
        AutoCompleteTextView(this).apply {
            setHint(hint)
            setSingleLine(true)
            threshold = 1
            setAdapter(autocompleteAdapter(suggestions))
            setDropDownBackgroundDrawable(rounded(0xff202a49.toInt(), 0xff53618f.toInt(), 10))
            dropDownVerticalOffset = dp(10)
            textSize = 14f
            setTextColor(Color.rgb(37, 62, 80))
            setHintTextColor(Color.rgb(142, 155, 164))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = rounded(Color.WHITE, 0xffcfdbe4.toInt(), 8)
            setOnFocusChangeListener { view, hasFocus ->
                view.background = rounded(Color.WHITE, if (hasFocus) 0xff858dff.toInt() else 0xffcfdbe4.toInt(), 8)
                if (hasFocus && adapter.count > 0) post { showDropDown() }
            }
        }

    private fun autocompleteAdapter(values: List<String>): ArrayAdapter<String> =
        object : ArrayAdapter<String>(this, android.R.layout.simple_dropdown_item_1line, values) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val option = (convertView as? TextView) ?: TextView(this@MainActivity)
                option.text = getItem(position) ?: ""
                option.textSize = 13f
                option.setTextColor(Color.WHITE)
                option.setPadding(dp(14), dp(14), dp(14), dp(14))
                return option
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val option = (convertView as? TextView) ?: TextView(this@MainActivity)
                option.text = getItem(position) ?: ""
                option.textSize = 13f
                option.setTextColor(Color.WHITE)
                option.setPadding(dp(14), dp(14), dp(14), dp(14))
                option.background = rounded(0xff202a49.toInt(), Color.TRANSPARENT, 8)
                return option
            }
        }

    private fun customerActionIcon(
        description: String,
        iconResource: Int,
        destructive: Boolean,
        action: () -> Unit
    ): ImageView = iconImage(
        this,
        iconResource,
        if (destructive) Color.rgb(166, 75, 69) else brandPurple
    ).apply {
        contentDescription = description
        background = rounded(Color.WHITE, if (destructive) 0xffefd0cc.toInt() else 0xffdfe7ed.toInt(), 8)
        setOnClickListener { action() }
    }

    private fun label(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(Color.rgb(82, 109, 130))
        setPadding(0, dp(4), 0, dp(5))
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 17f
        setTextColor(Color.rgb(32, 63, 86))
        setPadding(dp(2), dp(17), 0, dp(9))
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun primaryButton(text: String, action: () -> Unit): Button = Button(this).apply {
        this.text = text
        setAllCaps(false)
        textSize = 14f
        setTextColor(Color.WHITE)
        background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(0xff087fc2.toInt(), 0xff16a7d6.toInt())
        ).apply {
            cornerRadius = dp(10).toFloat()
        }
        setOnClickListener { action() }
        setPadding(dp(12), 0, dp(12), 0)
    }

    private fun secondaryButton(text: String, action: () -> Unit): Button = Button(this).apply {
        this.text = text
        setAllCaps(false)
        textSize = 13f
        setTextColor(Color.rgb(35, 71, 108))
        background = rounded(Color.WHITE, 0xffd6e3ef.toInt(), 10)
        setOnClickListener { action() }
        setPadding(dp(10), 0, dp(10), 0)
    }

    private fun dangerButton(text: String, action: () -> Unit): Button = Button(this).apply {
        this.text = text
        setAllCaps(false)
        textSize = 13f
        setTextColor(Color.rgb(154, 64, 55))
        background = rounded(Color.rgb(255, 244, 242), 0xffefd0cc.toInt(), 8)
        setOnClickListener { action() }
        setPadding(dp(10), 0, dp(10), 0)
    }

    private fun panel(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(Color.WHITE, 0xffe0e9f2.toInt(), 16)
        elevation = dp(3).toFloat()
    }

    private fun fieldGroup(title: String, input: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(label(title))
        addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)))
        setPadding(0, 0, 0, dp(10))
    }

    private fun rounded(color: Int, stroke: Int, radius: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            setCornerRadius(dp(radius).toFloat())
            setStroke(dp(1), stroke)
        }

    private fun panelLayout(bottom: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = bottom
        }

    private fun actionLayout(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply {
            bottomMargin = dp(9)
        }

    private fun parseAmountInput(value: String): Double? {
        val input = value.trim()
        if (input.isEmpty() || !Regex("(?:\\d{1,3}(?:,\\d{3})+|\\d+)(?:\\.\\d+)?|\\.\\d+").matches(input)) {
            return null
        }
        return input.replace(",", "").toDoubleOrNull()?.takeIf { it.isFinite() }
    }

    private fun formatAmount(value: Double): String = String.format(Locale.US, "%,.2f", value).trimEnd('0').trimEnd('.')

    private fun formatMoney(value: Double): String = String.format(Locale.US, "%,.2f", value)

    private fun roundMoney(value: Double): Double = kotlin.math.floor(value * 100.0 + 0.5) / 100.0

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
