package com.nilu.billpad

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.provider.MediaStore
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.roundToLong

object PdfGenerator {
    private const val PAGE_WIDTH = ProjectBillFormat.pageWidth
    private const val PAGE_HEIGHT = ProjectBillFormat.pageHeight
    private val amountFormat = DecimalFormat("#,##0.##", DecimalFormatSymbols(Locale("en", "US")))
    @Volatile private var cachedPreviewArtwork: Artwork? = null

    data class SavedPdf(val fileName: String, val uri: Uri)

    private data class Artwork(
        val logo: Bitmap,
        val watermark: Bitmap,
        val signature: Bitmap
    ) {
        fun recycle() {
            logo.recycle()
            watermark.recycle()
            signature.recycle()
        }
    }

    fun create(context: Context, document: BillDocument, challan: Boolean = false): SavedPdf? {
        val pdf = buildDocument(context, document, challan)
        val type = if (document.documentType == "quotation") "quotation" else if (challan) "challan" else "bill"
        val fileName = "${ProjectBillFormat.projectCode.lowercase(Locale.US)}-$type-${document.billNumber}.pdf"
        return try {
            save(context, pdf, fileName)?.let { SavedPdf(fileName, it) }
        } finally {
            pdf.close()
        }
    }

    class PdfPrintAdapter(
        private val context: Context,
        private val document: BillDocument,
        private val challan: Boolean
    ) : PrintDocumentAdapter() {
        private var pdf: PdfDocument? = null

        override fun onLayout(
            oldAttributes: PrintAttributes?,
            newAttributes: PrintAttributes?,
            cancellationSignal: android.os.CancellationSignal?,
            callback: LayoutResultCallback?,
            extras: android.os.Bundle?
        ) {
            pdf?.close()
            pdf = PdfGenerator.buildDocument(context, document, challan)
            val info = PrintDocumentInfo.Builder("${ProjectBillFormat.projectCode}-${document.billNumber}.pdf")
                .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                .setPageCount(PdfGenerator.pageCount(document))
                .build()
            callback?.onLayoutFinished(info, true)
        }

        override fun onWrite(
            pages: Array<out PageRange>?,
            destination: ParcelFileDescriptor?,
            cancellationSignal: android.os.CancellationSignal?,
            callback: WriteResultCallback?
        ) {
            try {
                val fileDescriptor = destination ?: throw IllegalStateException("Print destination is missing.")
                FileOutputStream(fileDescriptor.fileDescriptor).use { output ->
                    pdf?.writeTo(output)
                }
                callback?.onWriteFinished(arrayOf(PageRange(0, PdfGenerator.pageCount(document) - 1)))
            } catch (_: Exception) {
                callback?.onWriteFailed("Could not create printable PDF.")
            }
        }

        override fun onFinish() {
            pdf?.close()
            pdf = null
        }
    }

    fun buildDocument(context: Context, document: BillDocument, challan: Boolean = false): PdfDocument {
        val pdf = PdfDocument()
        val artwork = loadArtwork(context)
        try {
            val orderedItems = document.items.asReversed()
            val pages = if (orderedItems.isEmpty()) listOf(emptyList()) else orderedItems.chunked(ProjectBillFormat.rowsPerPage)
            pages.forEachIndexed { index, pageItems ->
                val pageInfo = PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, index + 1).create()
                val page = pdf.startPage(pageInfo)
                drawPage(page.canvas, document, pageItems, index, pages.size, challan, artwork)
                pdf.finishPage(page)
            }
            return pdf
        } catch (error: Exception) {
            pdf.close()
            throw error
        } finally {
            artwork.recycle()
        }
    }

    fun drawPreview(
        context: Context,
        canvas: Canvas,
        document: BillDocument,
        challan: Boolean,
        width: Float,
        height: Float
    ) {
        val orderedItems = document.items.asReversed()
        val pages = if (orderedItems.isEmpty()) listOf(emptyList()) else orderedItems.chunked(ProjectBillFormat.rowsPerPage)
        val artwork = synchronized(this) {
            cachedPreviewArtwork ?: loadArtwork(context).also { cachedPreviewArtwork = it }
        }
        canvas.save()
        try {
            canvas.scale(width / PAGE_WIDTH, height / PAGE_HEIGHT)
            drawPage(canvas, document, pages.first(), 0, pages.size, challan, artwork)
        } finally {
            canvas.restore()
        }
    }

    private fun loadArtwork(context: Context): Artwork = Artwork(
        logo = loadBitmap(context, R.drawable.nilu_logo),
        watermark = loadBitmap(context, R.drawable.nilu_logo),
        signature = loadBitmap(context, R.drawable.owner_signature)
    )

    private fun loadBitmap(context: Context, resource: Int): Bitmap =
        BitmapFactory.decodeResource(context.resources, resource)
            ?: throw IllegalStateException("A bill artwork image could not be loaded.")

    private fun save(context: Context, pdf: PdfDocument, fileName: String): Uri? {
        val directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/pdf")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            } else {
                if (!directory.exists() && !directory.mkdirs()) return null
                put(MediaStore.MediaColumns.DATA, File(directory, fileName).absolutePath)
            }
        }
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Downloads.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Files.getContentUri("external")
        }
        val uri = context.contentResolver.insert(collection, values) ?: return null
        return try {
            val output = context.contentResolver.openOutputStream(uri)
                ?: throw IllegalStateException("Could not open the downloaded PDF.")
            output.use { pdf.writeTo(it) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                if (context.contentResolver.update(uri, values, null, null) == 0) {
                    throw IllegalStateException("The downloaded PDF could not be made available.")
                }
            }
            uri
        } catch (error: Exception) {
            context.contentResolver.delete(uri, null, null)
            throw error
        }
    }

    private fun drawPage(
        canvas: Canvas,
        document: BillDocument,
        items: List<BillItem>,
        pageIndex: Int,
        pageCount: Int,
        challan: Boolean,
        artwork: Artwork
    ) {
        canvas.drawColor(Color.WHITE)
        drawWatermark(canvas, artwork.watermark)
        val headerSave = canvas.save()
        try {
            canvas.translate(0f, 2f)
            drawHeader(canvas, document, challan, artwork)
        } finally {
            canvas.restoreToCount(headerSave)
        }
        drawCustomer(canvas, document)
        val isLastPage = pageIndex == pageCount - 1
        val contentBottom = drawItemsTable(canvas, items, isLastPage, document, challan)
        if (isLastPage) {
            drawSignatures(canvas, artwork.signature, minOf(722f, maxOf(700f, contentBottom + 36f)))
        }
        drawFooter(canvas)
    }

    private fun pageCount(document: BillDocument): Int =
        if (document.items.isEmpty()) 1 else (document.items.size + ProjectBillFormat.rowsPerPage - 1) / ProjectBillFormat.rowsPerPage

    private fun drawWatermark(canvas: Canvas, bitmap: Bitmap) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { alpha = 24 }
        drawImageContained(canvas, bitmap, RectF(156f, 350f, 456f, 650f), paint)
    }

    private fun drawHeader(canvas: Canvas, document: BillDocument, challan: Boolean, artwork: Artwork) {
        val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        drawImageContained(canvas, artwork.logo, RectF(20f, 10f, 82f, 70f), bitmapPaint)
        drawTextInRect(
            canvas,
            ProjectBillFormat.companyBanglaName,
            RectF(24f, 8f, 588f, 37f),
            25f,
            Color.rgb(64, 51, 149),
            bold = true,
            family = "sans-serif",
            alignment = Paint.Align.CENTER,
            minimumSize = 18f
        )
        drawTextInRect(
            canvas,
            ProjectBillFormat.companyName,
            RectF(24f, 38f, 588f, 65f),
            21f,
            Color.rgb(21, 121, 110),
            bold = true,
            alignment = Paint.Align.CENTER
        )
        drawTextInRect(
            canvas,
            "(Sewing Centre)",
            RectF(24f, 63f, 588f, 77f),
            10f,
            Color.rgb(53, 48, 68),
            bold = true,
            alignment = Paint.Align.CENTER,
            minimumSize = 8f
        )
        fillRect(canvas, RectF(24f, 82f, 588f, 99f), Color.rgb(64, 51, 149))
        drawTextInRect(
            canvas,
            ProjectBillFormat.companyTagline,
            RectF(29f, 83f, 583f, 98f),
            9f,
            Color.WHITE,
            bold = true,
            alignment = Paint.Align.CENTER,
            minimumSize = 6f
        )
        drawDocumentMeta(canvas, document, challan)
    }

    private fun drawDocumentMeta(canvas: Canvas, document: BillDocument, challan: Boolean) {
        val top = 110f
        val bottom = 135f
        val documentTitle = when {
            document.documentType == "quotation" -> "QUOTATION"
            challan -> "DELIVERY CHALLAN"
            else -> "BILL / MEMO"
        }
        fillRect(canvas, RectF(24f, top, 588f, bottom), Color.rgb(231, 242, 239))
        drawTextInRect(canvas, "No.", RectF(30f, top, 54f, bottom), 12f, Color.rgb(21, 140, 131), bold = true)
        drawTextInRect(
            canvas,
            document.billNumber.ifBlank { "—" },
            RectF(54f, top, 150f, bottom),
            11f,
            Color.rgb(41, 35, 61),
            bold = true,
            minimumSize = 8f
        )
        drawTextInRect(
            canvas, documentTitle, RectF(170f, top, 420f, bottom), 15f,
            Color.rgb(64, 51, 149), bold = true, alignment = Paint.Align.CENTER
        )

        val dateX = 435f
        val dateLabel = RectF(dateX, 111f, dateX + 70f, 134f)
        fillRect(canvas, dateLabel, Color.rgb(182, 45, 131))
        drawTextInRect(
            canvas,
            "Date:",
            dateLabel,
            10f,
            Color.WHITE,
            bold = true,
            alignment = Paint.Align.CENTER
        )
        val dateValue = RectF(dateLabel.right, 111f, 592f, 134f)
        fillRect(canvas, dateValue, Color.WHITE)
        strokeRect(canvas, dateValue, Color.rgb(131, 121, 140), 1f)
        drawTextInRect(
            canvas,
            formatDate(document.date),
            dateValue,
            9f,
            Color.rgb(41, 35, 61),
            alignment = Paint.Align.CENTER
        )
    }

    private fun drawCustomer(canvas: Canvas, document: BillDocument) {
        val left = 24f
        val labelRight = 93f
        val nameTop = 137f
        val rowHeight = 22f
        val addressTop = nameTop + rowHeight
        val boxBottom = addressTop + rowHeight
        val lineColor = Color.rgb(101, 81, 141)

        fillRect(canvas, RectF(left, nameTop, labelRight, addressTop), Color.rgb(73, 53, 157))
        fillRect(canvas, RectF(labelRight, nameTop, 588f, addressTop), Color.WHITE)
        fillRect(canvas, RectF(left, addressTop, labelRight, boxBottom), Color.rgb(73, 53, 157))
        fillRect(canvas, RectF(labelRight, addressTop, 588f, boxBottom), Color.WHITE)

        drawTextInRect(canvas, "Name", RectF(left + 7f, nameTop, labelRight - 4f, addressTop), 10.75f, Color.WHITE, bold = true)
        drawTextInRect(
            canvas,
            document.customerName.uppercase(Locale.getDefault()),
            RectF(labelRight + 8f, nameTop, 584f, addressTop),
            11.75f,
            Color.rgb(41, 35, 61),
            bold = true,
            minimumSize = 7f
        )
        drawTextInRect(canvas, "Address", RectF(left + 7f, addressTop, labelRight - 4f, boxBottom), 10f, Color.WHITE, bold = true)
        drawTextInRect(
            canvas,
            customerAddress(document).ifBlank { "—" },
            RectF(labelRight + 8f, addressTop, 584f, boxBottom),
            11f,
            Color.rgb(41, 35, 61),
            minimumSize = 7f
        )

        strokeRect(canvas, RectF(left, nameTop, 588f, boxBottom), lineColor, 1f)
        drawLine(canvas, left, addressTop, 588f, addressTop, lineColor, 1f)
        drawLine(canvas, labelRight, nameTop, labelRight, boxBottom, lineColor, 1f)
    }

    private fun drawItemsTable(
        canvas: Canvas,
        items: List<BillItem>,
        isLastPage: Boolean,
        document: BillDocument,
        challan: Boolean
    ): Float {
        val left = 24f
        val tableTop = 181f
        val headerHeight = 20f
        val rowHeight = when {
            isLastPage && document.remarks.length > 500 -> 15f
            isLastPage && document.remarks.length > 200 -> 16f
            else -> 18f
        }
        val widths = floatArrayOf(39.48f, 315.84f, 67.68f, 67.68f, 73.32f)
        val x = FloatArray(widths.size + 1)
        x[0] = left
        widths.forEachIndexed { index, width -> x[index + 1] = x[index] + width }
        val lineColor = Color.rgb(118, 107, 152)
        val headers = arrayOf("Sl. No.", "Description", "Quantity", "Unit Price", "Taka")
        val headerRect = RectF(left, tableTop, x.last(), tableTop + headerHeight)
        fillRect(canvas, headerRect, Color.rgb(64, 51, 149))
        headers.forEachIndexed { index, label ->
            val cell = RectF(x[index], tableTop, x[index + 1], tableTop + headerHeight)
            drawTextInRect(
                canvas,
                label,
                cell,
                if (index == 0) 8f else 10f,
                Color.WHITE,
                bold = true,
                minimumSize = 7f,
                alignment = Paint.Align.CENTER
            )
        }
        strokeRect(canvas, headerRect, lineColor, 1f)
        for (index in 1 until x.lastIndex) drawLine(canvas, x[index], tableTop, x[index], tableTop + headerHeight, lineColor, 1f)

        val rowColors = IntArray(5) { Color.argb(0xdb, 255, 255, 255) }
        repeat(ProjectBillFormat.rowsPerPage) { index ->
            val rowTop = tableTop + headerHeight + rowHeight * index
            val rowBottom = rowTop + rowHeight
            for (column in rowColors.indices) {
                fillRect(canvas, RectF(x[column], rowTop, x[column + 1], rowBottom), rowColors[column])
            }
            val item = items.getOrNull(index)
            val values = arrayOf(
                "%02d".format(Locale.US, index + 1),
                item?.let { it.description + if (it.brandOrigin.isNotEmpty()) " - ${it.brandOrigin}" else "" }.orEmpty(),
                item?.let {
                    DecimalFormat("0.##", DecimalFormatSymbols(Locale.US)).format(it.quantity) +
                        if (it.unit.isNotEmpty()) " ${it.unit}" else ""
                }.orEmpty(),
                if (item != null && !challan) amountFormat.format(item.unitPrice) else "",
                if (item != null && !challan) amountFormat.format(item.total) else ""
            )
            values.forEachIndexed { column, value ->
                if (value.isNotEmpty()) {
                    val cell = RectF(x[column] + 3f, rowTop + 1f, x[column + 1] - 3f, rowBottom - 1f)
                    drawTextInRect(
                        canvas,
                        value,
                        cell,
                        11f,
                        Color.BLACK,
                        minimumSize = if (column == 1) 3f else 7f,
                        alignment = if (column == 1) Paint.Align.LEFT else Paint.Align.CENTER
                    )
                }
            }
            strokeRect(canvas, RectF(left, rowTop, x.last(), rowBottom), lineColor, 1f)
            for (column in 1 until x.lastIndex) drawLine(canvas, x[column], rowTop, x[column], rowBottom, lineColor, 1f)
        }

        var contentBottom = tableTop + headerHeight + rowHeight * ProjectBillFormat.rowsPerPage
        if (isLastPage) {
            val discount = document.discountAmount.takeIf { document.documentType == "bill" } ?: 0.0
            if (!challan && discount > 0) {
                drawTotalRow(
                    canvas,
                    x,
                    contentBottom,
                    "Subtotal",
                    amountFormat.format(document.items.sumOf { it.total }),
                    isDiscount = false,
                    isSubtotal = true
                )
                contentBottom += 14f
                drawTotalRow(canvas, x, contentBottom, "Discount", amountFormat.format(discount), isDiscount = true)
                contentBottom += 12f
            }
            if (!challan) {
                drawTotalRow(
                    canvas,
                    x,
                    contentBottom,
                    if (discount > 0) "Grand Total" else "Total",
                    amountFormat.format(document.total),
                    isDiscount = false
                )
                contentBottom += 16f
                contentBottom = drawWordsBox(canvas, contentBottom, numberToWords(document.total))
            }
            if (document.remarks.isNotBlank()) {
                contentBottom = drawRemarksBox(canvas, contentBottom, document.remarks)
            }
        }
        return contentBottom
    }

    private fun drawTotalRow(
        canvas: Canvas,
        x: FloatArray,
        top: Float,
        label: String,
        amount: String,
        isDiscount: Boolean,
        isSubtotal: Boolean = false,
        words: String? = null
    ) {
        val rowHeight = when {
            isDiscount -> 12f
            isSubtotal -> 14f
            else -> 16f
        }
        val bottom = top + rowHeight
        val lineColor = Color.rgb(118, 107, 152)
        val labelBackground = when {
            isDiscount -> Color.rgb(245, 248, 247)
            isSubtotal -> Color.rgb(64, 51, 149)
            else -> Color.rgb(21, 156, 147)
        }
        fillRect(canvas, RectF(x[0], top, x[4], bottom), labelBackground)
        fillRect(canvas, RectF(x[4], top, x[5], bottom), Color.argb(0xe8, 0xed, 0xf0, 0xe3))
        if (words != null) {
            drawTextInRect(
                canvas,
                words,
                RectF(x[0] + 4f, top, x[3] - 4f, bottom),
                7.5f,
                Color.rgb(75, 145, 182),
                minimumSize = 5f
            )
        }
        strokeRect(canvas, RectF(x[0], top, x[5], bottom), lineColor, 1f)
        drawLine(canvas, x[4], top, x[4], bottom, lineColor, 1f)
        drawTextInRect(
            canvas,
            label,
            RectF(x[0] + 6f, top, x[4] - 6f, bottom),
            if (isDiscount || isSubtotal) 8f else 10f,
            if (isDiscount) Color.rgb(162, 79, 68) else Color.WHITE,
            bold = !isDiscount,
            alignment = Paint.Align.RIGHT,
            minimumSize = 7f
        )
        drawTextInRect(
            canvas,
            amount,
            RectF(x[4] + 3f, top, x[5] - 3f, bottom),
            10f,
            Color.BLACK,
            bold = !isDiscount,
            alignment = Paint.Align.CENTER
        )
    }

    private fun drawWordsBox(canvas: Canvas, top: Float, words: String): Float {
        val bottom = top + 23f
        val bounds = RectF(24f, top, 588f, bottom)
        fillRect(canvas, bounds, Color.rgb(233, 244, 241))
        strokeRect(canvas, bounds, Color.rgb(118, 107, 152), 1f)
        drawTextInRect(
            canvas,
            "In Words: $words",
            RectF(32f, top + 2f, 580f, bottom - 2f),
            9f,
            Color.rgb(41, 35, 61),
            minimumSize = 7f
        )
        return bottom
    }

    private fun drawRemarksBox(canvas: Canvas, top: Float, remarks: String): Float {
        val labelWidth = 56f
        val bodyLeft = 24f + labelWidth
        val bodyWidth = 588f - bodyLeft - 8f
        val fontSize = 7f
        val lines = wrapText(remarks, textPaint(fontSize, Color.rgb(41, 35, 61)), bodyWidth)
        val lineHeight = 8f
        val boxHeight = maxOf(24f, lines.size * lineHeight + 8f)
        val bounds = RectF(24f, top, 588f, top + boxHeight)
        fillRect(canvas, bounds, Color.WHITE)
        strokeRect(canvas, bounds, Color.rgb(118, 107, 152), 1f)
        drawTextInRect(
            canvas,
            "Remarks:",
            RectF(31f, top + 3f, bodyLeft - 4f, top + 20f),
            8f,
            Color.rgb(64, 51, 149),
            bold = true,
            minimumSize = 7f
        )
        lines.forEachIndexed { index, line ->
            val lineTop = top + 3f + index * lineHeight
            drawTextInRect(
                canvas,
                line,
                RectF(bodyLeft, lineTop, 580f, lineTop + lineHeight),
                fontSize,
                Color.rgb(41, 35, 61),
                minimumSize = 6f
            )
        }
        return bounds.bottom
    }

    private fun wrapText(value: String, paint: Paint, maxWidth: Float): List<String> {
        val result = mutableListOf<String>()
        value.replace("\r", "").lines().forEach { paragraph ->
            if (paragraph.isBlank()) {
                result += ""
            } else {
                var line = ""
                paragraph.trim().split(Regex("\\s+")).forEach { word ->
                    if (paint.measureText(word) > maxWidth) {
                        if (line.isNotEmpty()) {
                            result += line
                            line = ""
                        }
                        var fragment = ""
                        word.forEach { character ->
                            if (fragment.isNotEmpty() && paint.measureText(fragment + character) > maxWidth) {
                                result += fragment
                                fragment = ""
                            }
                            fragment += character
                        }
                        line = fragment
                    } else {
                        val candidate = if (line.isEmpty()) word else "$line $word"
                        if (paint.measureText(candidate) <= maxWidth || line.isEmpty()) {
                            line = candidate
                        } else {
                            result += line
                            line = word
                        }
                    }
                }
                if (line.isNotEmpty()) result += line
            }
        }
        return result.ifEmpty { listOf("") }
    }

    private fun drawSignatures(canvas: Canvas, signature: Bitmap, lineY: Float) {
        val left = 24f
        val right = 588f
        val blockWidth = 225.6f
        val leftBlockRight = left + blockWidth
        val rightBlockLeft = right - blockWidth
        drawLine(canvas, left, lineY, leftBlockRight, lineY, Color.rgb(87, 81, 95), 1f)
        drawLine(canvas, rightBlockLeft, lineY, right, lineY, Color.rgb(87, 81, 95), 1f)
        drawTextInRect(
            canvas,
            "Receiver Signature",
            RectF(left, lineY + 4f, leftBlockRight, lineY + 16f),
            9f,
            Color.rgb(58, 53, 65),
            alignment = Paint.Align.CENTER
        )
        drawTextInRect(
            canvas,
            "For: ${ProjectBillFormat.companyName}",
            RectF(rightBlockLeft, lineY + 4f, right, lineY + 16f),
            9f,
            Color.rgb(58, 53, 65),
            bold = true,
            alignment = Paint.Align.CENTER
        )
        drawImageContained(
            canvas,
            signature,
            RectF(452.5f, lineY - 30f, 497.5f, lineY),
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        )
    }

    private fun drawFooter(canvas: Canvas) {
        fillRect(canvas, RectF(0f, 746f, PAGE_WIDTH.toFloat(), PAGE_HEIGHT.toFloat()), Color.rgb(21, 156, 147))
        drawTextInRect(
            canvas,
            ProjectBillFormat.companyAddress,
            RectF(20f, 751f, 592f, 768f),
            8.5f,
            Color.WHITE,
            alignment = Paint.Align.CENTER,
            minimumSize = 7f
        )
        drawTextInRect(
            canvas,
            "${ProjectBillFormat.companyPhone}    E-mail: ${ProjectBillFormat.companyEmail}",
            RectF(20f, 769f, 592f, 787f),
            8f,
            Color.WHITE,
            bold = true,
            alignment = Paint.Align.CENTER,
            minimumSize = 6f
        )
    }

    private fun drawImageContained(canvas: Canvas, bitmap: Bitmap, bounds: RectF, paint: Paint) {
        val scale = minOf(bounds.width() / bitmap.width, bounds.height() / bitmap.height)
        val width = bitmap.width * scale
        val height = bitmap.height * scale
        val destination = RectF(
            bounds.centerX() - width / 2f,
            bounds.centerY() - height / 2f,
            bounds.centerX() + width / 2f,
            bounds.centerY() + height / 2f
        )
        canvas.drawBitmap(bitmap, null, destination, paint)
    }

    private fun fillRect(canvas: Canvas, rect: RectF, color: Int) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
        canvas.drawRect(rect, paint)
    }

    private fun fillRoundedRect(canvas: Canvas, rect: RectF, radius: Float, color: Int) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
        canvas.drawRoundRect(rect, radius, radius, paint)
    }

    private fun strokeRect(canvas: Canvas, rect: RectF, color: Int, width: Float) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            strokeWidth = width
            style = Paint.Style.STROKE
        }
        canvas.drawRect(rect, paint)
    }

    private fun drawLine(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, color: Int, width: Float) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            strokeWidth = width
        }
        canvas.drawLine(x1, y1, x2, y2, paint)
    }

    private fun textPaint(
        size: Float,
        color: Int,
        bold: Boolean = false,
        family: String = "sans-serif"
    ) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        textSize = size
        typeface = Typeface.create(family, if (bold) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun drawTextInRect(
        canvas: Canvas,
        value: String,
        rect: RectF,
        size: Float,
        color: Int,
        bold: Boolean = false,
        family: String = "sans-serif",
        alignment: Paint.Align = Paint.Align.LEFT,
        minimumSize: Float = size,
        textScaleX: Float = 1f
    ) {
        if (value.isEmpty() || rect.width() <= 0f || rect.height() <= 0f) return
        val paint = textPaint(size, color, bold, family).apply {
            textAlign = alignment
            this.textScaleX = textScaleX
        }
        val measuredWidth = paint.measureText(value)
        if (measuredWidth > rect.width() && measuredWidth > 0f) {
            paint.textSize = (paint.textSize * rect.width() / measuredWidth).coerceAtLeast(minimumSize)
        }
        val baseline = rect.centerY() - (paint.fontMetrics.ascent + paint.fontMetrics.descent) / 2f
        val anchorX = when (alignment) {
            Paint.Align.CENTER -> rect.centerX()
            Paint.Align.RIGHT -> rect.right
            else -> rect.left
        }
        canvas.save()
        canvas.clipRect(rect)
        canvas.drawText(value, anchorX, baseline, paint)
        canvas.restore()
    }

    private fun customerAddress(document: BillDocument): String {
        val address = document.customerAddress
        val orderDetails = buildList {
            if (document.indentNo.isNotEmpty()) add("Indent No : ${document.indentNo}")
            if (document.poNo.isNotEmpty()) add("PO: ${document.poNo}")
        }
        return address + if (orderDetails.isEmpty()) "" else (if (address.isNotEmpty()) ", " else "") + orderDetails.joinToString(", ")
    }

    private fun formatDate(value: String): String {
        val parts = value.split("-")
        return if (parts.size == 3) "${parts[2]}/${parts[1]}/${parts[0]}" else value
    }

    fun numberToWords(value: Double): String {
        if (value < 0 || value > 999999999.99) {
            return "${amountFormat.format(value)} Taka Only"
        }
        val paisaTotal = (value * 100).roundToLong()
        val taka = (paisaTotal / 100).toInt()
        val paisa = (paisaTotal % 100).toInt()
        if (taka == 0 && paisa == 0) return "Zero Taka Only"
        val crore = taka / 10000000
        var remainder = taka % 10000000
        val lac = remainder / 100000
        remainder %= 100000
        val thousand = remainder / 1000
        remainder %= 1000
        val hundred = remainder / 100
        remainder %= 100
        val parts = mutableListOf<String>()
        if (crore > 0) parts += "${small(crore)} Crore"
        if (lac > 0) parts += "${small(lac)} Lac"
        if (thousand > 0) parts += "${small(thousand)} Thousand"
        var words = parts.joinToString(" ")
        val lastGroup = hundred * 100 + remainder
        if (lastGroup > 0) {
            words += (if (words.isEmpty()) "" else " & ") + small(lastGroup)
        }
        if (words.isEmpty()) words = "Zero"
        words += " Taka"
        if (paisa > 0) words += " & ${small(paisa)} Paisa"
        return "$words Only"
    }

    private fun small(value: Int): String {
        val ones = arrayOf("Zero","One","Two","Three","Four","Five","Six","Seven","Eight","Nine","Ten","Eleven","Twelve","Thirteen","Fourteen","Fifteen","Sixteen","Seventeen","Eighteen","Nineteen")
        val tens = arrayOf("", "", "Twenty","Thirty","Forty","Fifty","Sixty","Seventy","Eighty","Ninety")
        var n = value
        val result = StringBuilder()
        if (n >= 100) {
            result.append(ones[n / 100]).append(" Hundred")
            n %= 100
            if (n > 0) result.append(" & ")
        }
        if (n >= 20) {
            result.append(tens[n / 10])
            n %= 10
            if (n > 0) result.append(" ").append(ones[n])
        } else if (n > 0) {
            result.append(ones[n])
        }
        return result.toString()
    }
}
