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
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w360dp-h800dp")
class LayoutTest {
    @org.junit.Before fun useLocalServer() {
        Store(RuntimeEnvironment.getApplication()).setPrinter("Samsung M2020", PrinterAddress("127.0.0.1:631"))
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
        Robolectric.buildActivity(MainActivity::class.java).setup().use {
            val activity = it.get()
            val root = activity.findViewById<View>(android.R.id.content)
            activity.findViewById<TextView>(R.id.tvServerAddress).text = PrinterAddress(DEFAULT_QUEUE).http.authority
            val width = (360 * activity.resources.displayMetrics.density).toInt()
            val height = (800 * activity.resources.displayMetrics.density).toInt()
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
            assertTrue(activity.findViewById<View>(R.id.cardWebPrint).width > width / 5)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            root.draw(Canvas(bitmap))
            File("build/home.png").outputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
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
            val width = (360 * activity.resources.displayMetrics.density).toInt()
            val height = (800 * activity.resources.displayMetrics.density).toInt()
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
            assertTrue(form.submit.height > 0 && (form.submit.parent as View).bottom <= height)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            root.draw(Canvas(bitmap))
            File("build/preview.png").outputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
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
