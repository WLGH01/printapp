package com.home.wirelessprint

import android.content.Intent
import android.widget.TextView
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import org.robolectric.RuntimeEnvironment
import android.graphics.Bitmap
import android.graphics.Canvas
import java.io.File
import android.view.View
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import com.home.wirelessprint.databinding.*
import com.home.wirelessprint.print.*
import com.home.wirelessprint.scan.DocumentScanActivity
import androidx.core.view.allViews
import com.home.wirelessprint.scan.CropOverlayView
import com.home.wirelessprint.scan.detectPaper
import com.home.wirelessprint.scan.validCrop
import android.graphics.Color
import android.graphics.PointF
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation

// AndroidX 1.15 compares against a literal "/" even when Robolectric uses Windows paths.
@Implements(className = "androidx.core.content.FileProvider\$SimplePathStrategy", isInAndroidSdk = false)
class HostPathStrategy {
    @Implementation
    fun belongsToRoot(path: String, root: String): Boolean =
        path.startsWith(root.trimEnd(File.separatorChar) + File.separator)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w360dp-h800dp")
class LayoutTest {
    @org.junit.Before fun useLocalServer() {
        Store(RuntimeEnvironment.getApplication()).setPrinter("Samsung M2020", PrinterAddress("127.0.0.1:631"))
        // Each test has a new cache directory but AndroidX caches roots by authority.
        org.robolectric.util.ReflectionHelpers.getStaticField<MutableMap<*, *>>(
            androidx.core.content.FileProvider::class.java, "sCache"
        ).clear()
    }

    @Test fun photoSheetsKeepOrderAndFitPaper() {
        val items = List(11) { Photo(android.net.Uri.parse("content://sample/$it")) }
        for (n in PhotoLayout.sizes) {
            val layout = PhotoLayout(items, n)
            assertEquals((11 + n - 1) / n, layout.sheets.size)
            assertEquals(items, layout.sheets.flatten())
            for ((w, h) in listOf(595 to 842, 842 to 595)) {
                val boxes = layout.boxes(w, h)
                assertEquals(n, boxes.size)
                boxes.forEachIndexed { i, box ->
                    assertTrue(box.width() > 0 && box.height() > 0)
                    assertTrue(box.left >= 17 && box.top >= 17 && box.right <= w - 17 && box.bottom <= h - 17)
                    assertTrue(boxes.take(i).none { android.graphics.RectF.intersects(it, box) })
                }
            }
        }
        val photo = items.first()
        assertEquals(photo, photo.rotated().rotated().rotated().rotated())
    }

    @Test fun printersAreUniqueAndPersistAcrossSwitches() {
        val context = RuntimeEnvironment.getApplication()
        val store = Store(context)
        val old = store.address!!
        val next = PrinterAddress("ipp://office:631/ipp/print")
        store.setPrinter("office", next)
        store.setPrinter("renamed", next)
        assertEquals(1, store.printers().count { it.address == next.ipp })
        assertEquals("renamed", Store(context).printer)
        store.removePrinter(next.ipp)
        assertEquals(old.ipp, Store(context).address!!.ipp)
    }

    @Test fun matchingJobOnOtherQueueIsNotChanged() {
        val store = Store(RuntimeEnvironment.getApplication())
        store.record("file A", "ipp://printer-a/ipp/print", 7)
        store.record("file B", "ipp://printer-b/ipp/print", 7)
        val current = store.history().first()
        assertTrue(store.update(current, 5))
        assertTrue(store.update(current, 9))
        assertFalse(store.update(current, 3))
        assertTrue(store.history()[0].finished)
        assertFalse(store.history()[1].finished)
        store.clear()
        assertFalse(store.update(current, 5))
        assertTrue(store.history().isEmpty())
    }

    @Test fun previewLayoutAndForms() {
        Robolectric.buildActivity(AppCompatActivity::class.java).setup().use {
            val activity = it.get()
            val inflater = activity.layoutInflater
            val preview = ActivityPreviewBinding.inflate(inflater)
            assertEquals(LinearLayout.VERTICAL, preview.root.orientation)
            assertNotNull(DialogServerConfigBinding.inflate(inflater).findQueues)
            assertNotNull(DialogTextPrintBinding.inflate(inflater).etPrintContent)
            assertNotNull(DialogIdCardBinding.inflate(inflater).btnPickIdFront)
            assertNotNull(DialogWebPrintBinding.inflate(inflater).etWebUrl)
            assertNotNull(ActivityDocumentScanBinding.inflate(inflater).btnPrintScanned)
        }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun compactPhoneLayout() {
        val store = Store(RuntimeEnvironment.getApplication())
        store.record("无线打印测试页", store.address!!.ipp, 12)
        store.update(store.history().first(), 9)
        Robolectric.buildActivity(MainActivity::class.java).setup().use {
            val activity = it.get()
            val root = activity.findViewById<View>(android.R.id.content)
            activity.findViewById<TextView>(R.id.tvServerAddress).text = PrinterAddress(DEFAULT_QUEUE).http.authority
            activity.findViewById<TextView>(R.id.tvServerStatus).text = "队列就绪 · 18 ms"
            activity.findViewById<View>(R.id.viewStatusDot).setBackgroundResource(R.drawable.dot_status_online)
            capture(root, "home")
            assertTrue(activity.findViewById<View>(R.id.cardWebPrint).width > root.width / 5)
        }
    }

    private fun capture(root: View, name: String) {
        val width = (360 * root.resources.displayMetrics.density).toInt()
        val height = (800 * root.resources.displayMetrics.density).toInt()
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, width, height)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        File("build/$name.png").outputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun paperEdgesAndFullFrame() {
        val image = Bitmap.createBitmap(900, 1200, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.DKGRAY)
        assertNull(detectPaper(image))
        val paper = listOf(PointF(.2f, .1f), PointF(.8f, .15f), PointF(.9f, .9f), PointF(.1f, .85f))
        val outline = android.graphics.Path().apply {
            moveTo(180f, 120f)
            paper.drop(1).forEach { lineTo(it.x * image.width, it.y * image.height) }
            close()
        }
        val canvas = Canvas(image)
        canvas.drawPath(outline, android.graphics.Paint().apply { color = Color.WHITE })
        canvas.drawRect(240f, 360f, 660f, 390f, android.graphics.Paint())
        val detected = requireNotNull(detectPaper(image))
        paper.zip(detected).forEach { (expected, actual) ->
            assertEquals(expected.x, actual.x, .01f)
            assertEquals(expected.y, actual.y, .01f)
        }
        assertFalse(validCrop(listOf(paper[0], paper[2], paper[1], paper[3])))
        val overlay = CropOverlayView(RuntimeEnvironment.getApplication())
        overlay.setCropCorners(detected)
        overlay.resetCropCorners()
        assertEquals(listOf(PointF(0f, 0f), PointF(1f, 0f), PointF(1f, 1f), PointF(0f, 1f)), overlay.getNormalizedCorners())
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Config(shadows = [HostPathStrategy::class])
    @Test fun pngRespectsPreviewAndPdfShareIsReadOnlySnapshot() {
        val page = Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888)
        page.eraseColor(Color.RED)
        val data = ByteArrayOutputStream()
        writePreviewPng(page, true, data)
        val pixel = BitmapFactory.decodeStream(data.toByteArray().inputStream()).getPixel(0, 0)
        assertEquals(Color.red(pixel), Color.green(pixel))
        assertEquals(Color.green(pixel), Color.blue(pixel))
        assertEquals(Color.RED, page.getPixel(0, 0))
        val context = RuntimeEnvironment.getApplication()
        val file = File(context.cacheDir, "origin.pdf").apply { writeText("%PDF-original") }
        val share = sharePdf(context, file, "测试")
        file.writeText("changed")
        assertEquals("application/pdf", share.type)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, share.flags)
        val uri = share.clipData!!.getItemAt(0).uri
        assertEquals("content", uri.scheme)
        assertEquals("%PDF-original", context.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() })
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Config(shadows = [HostPathStrategy::class])
    @Test fun scanOpensSharedDocumentInCropMode() {
        val context = RuntimeEnvironment.getApplication()
        val input = File(context.cacheDir, "sample.png")
        val page = Bitmap.createBitmap(595, 842, Bitmap.Config.ARGB_8888)
        page.eraseColor(android.graphics.Color.WHITE)
        Documents(context).diagnostic(Canvas(page), DEFAULT_QUEUE)
        input.outputStream().use { page.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val intent = Intent(context, DocumentScanActivity::class.java).setData(android.net.Uri.fromFile(input))
        Robolectric.buildActivity(DocumentScanActivity::class.java, intent).setup().use {
            val activity = it.get()
            val controls = activity.findViewById<View>(R.id.panelControls)
            val deadline = System.currentTimeMillis() + 5000
            while (controls.visibility != View.VISIBLE && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
            }
            assertEquals(View.VISIBLE, controls.visibility)
            capture(activity.findViewById(android.R.id.content), "scan")
            assertTrue(activity.findViewById<View>(R.id.btnConfirmCrop).isShown)
            activity.findViewById<View>(R.id.btnRetake).performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val camera = Shadows.shadowOf(activity).nextStartedActivityForResult
            assertNotNull(org.robolectric.shadows.ShadowToast.getTextOfLatestToast(), camera)
            assertEquals(android.provider.MediaStore.ACTION_IMAGE_CAPTURE, camera.intent.action)
            Shadows.shadowOf(activity).receiveResult(camera.intent, android.app.Activity.RESULT_CANCELED, null)
            assertEquals("1 页", activity.findViewById<TextView>(R.id.tvPageCounter).text)
            assertTrue(activity.findViewById<View>(R.id.btnConfirmCrop).isShown)

            fun waitForScan() {
                val limit = System.currentTimeMillis() + 5000
                val busy = activity.findViewById<View>(R.id.layoutProcessing)
                while (busy.isShown && System.currentTimeMillis() < limit) {
                    Thread.sleep(10)
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                }
                assertFalse(busy.isShown)
            }
            activity.findViewById<View>(R.id.btnConfirmCrop).performClick()
            waitForScan()
            activity.findViewById<View>(R.id.btnAddMorePage).performClick()
            val picker = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            picker.listView.performItemClick(null, 1, 1L)
            waitForScan()
            val gallery = Shadows.shadowOf(activity).nextStartedActivityForResult
            Shadows.shadowOf(activity).receiveResult(gallery.intent, android.app.Activity.RESULT_OK,
                Intent().setData(android.net.Uri.fromFile(input)))
            waitForScan()
            assertEquals("2 页", activity.findViewById<TextView>(R.id.tvPageCounter).text)
            assertTrue(activity.findViewById<View>(R.id.btnRetake).isShown)
        }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun previewPageAndCopyControls() {
        val intent = Intent(RuntimeEnvironment.getApplication(), PreviewActivity::class.java)
            .putExtra("kind", "PDF")
        Robolectric.buildActivity(PreviewActivity::class.java, intent).setup().use {
            val activity = it.get()
            val model = ViewModelProvider(activity)[PreviewModel::class.java]
            val main = Shadows.shadowOf(Looper.getMainLooper())
            val deadline = System.currentTimeMillis() + 3000
            while (model.state.value.loading && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
                main.idle()
            }
            assertNotNull(model.state.value.error)
            val page = Bitmap.createBitmap(595, 842, Bitmap.Config.ARGB_8888)
            page.eraseColor(android.graphics.Color.WHITE)
            Documents(activity).diagnostic(Canvas(page), DEFAULT_QUEUE)
            model.state.value = PreviewState(page = page, total = 6, index = 2)
            main.idle()
            val form = ActivityPreviewBinding.bind(activity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0))
            form.onlyPage.performClick()
            assertEquals("3", form.ranges.text.toString())
            form.more.performClick()
            main.idle()
            assertTrue(form.submit.text.contains("1 页 × 2 份"))
            form.oddPages.performClick()
            assertEquals("奇数页", form.ranges.text.toString())
            assertTrue(form.submit.text.contains("3 页 × 2 份"))
            form.evenPages.performClick()
            assertEquals("偶数页", form.ranges.text.toString())
            form.allPages.performClick()
            assertTrue(form.submit.text.contains("6 页 × 2 份"))
            val root = form.root
            capture(root, "preview")
            assertTrue(form.submit.height > 0 && (form.submit.parent as View).bottom <= root.height)
            form.copies.performClick()
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            val field = dialog.window!!.decorView.allViews.filterIsInstance<android.widget.EditText>().single()
            field.setText("100")
            dialog.getButton(-1).performClick()
            assertNotNull(field.error)
            field.setText("4")
            dialog.getButton(-1).performClick()
            main.idle()
            assertTrue(form.submit.text.contains("6 页 × 4 份"))
            form.submit.performClick()
            val confirm = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            assertTrue(confirm.isShowing)
            assertFalse(model.state.value.sending)
            confirm.getButton(-2).performClick()
        }
    }

    @Test fun testPageOpensPrivatePreview() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use {
            val activity = it.get()
            activity.findViewById<View>(R.id.cardTestPage).performClick()
            val intent = Shadows.shadowOf(activity).nextStartedActivity
            assertEquals(PreviewActivity::class.java.name, intent.component!!.className)
            assertEquals(Kind.TEST, Source.from(intent).kind)
        }
    }
}
