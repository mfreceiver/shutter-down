// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.unit.dp
import cn.vectory.shutterdown.core.Asset
import cn.vectory.shutterdown.core.Fingerprint
import cn.vectory.shutterdown.core.LibraryState
import cn.vectory.shutterdown.core.Photo
import cn.vectory.shutterdown.core.SourceDeleteState
import cn.vectory.shutterdown.core.SourceEvidence
import coil3.Image
import coil3.ImageLoader
import coil3.Uri
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import java.io.File
import java.time.Instant
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoGridAlignmentUiTest {
    private val compose = createComposeRule()

    @get:Rule
    val rule = withComposeTestActivity(compose)

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test fun `mixed orientation photos in the same row share 9 to 16 vertical cell height and vertical center`() {
        val context = RuntimeEnvironment.getApplication()
        val loader = Thumbnails.imageLoader(context)
        val gridState = LazyGridState()
        val photos = listOf(
            testPhoto("wide", "wide.png", width = 4000, height = 2000, orientation = 1),
            testPhoto("tall", "tall.png", width = 2000, height = 4000, orientation = 1),
            testPhoto("square", "square.png", width = 1000, height = 1000, orientation = 1),
            testPhoto("pano", "pano.png", width = 10000, height = 500, orientation = 1),
            testPhoto("rot", "rot.png", width = 4000, height = 3000, orientation = 6),
            testPhoto("missing", "missing.png", width = 0, height = 0, orientation = 1),
        )

        compose.setContent {
            ShutterDownTheme {
                Box(Modifier.size(width = 360.dp, height = 800.dp)) {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(104.dp),
                        state = gridState,
                        contentPadding = PaddingValues(horizontal = Dimens.GridEdge, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(Dimens.GridGutter),
                        horizontalArrangement = Arrangement.spacedBy(Dimens.GridGutter),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(photos, key = { it.id }) { photo ->
                            PhotoCell(
                                photo = photo,
                                loader = loader,
                                selectionMode = false,
                                checked = false,
                                onClick = {},
                                onLongClick = {},
                            )
                        }
                    }
                }
            }
        }
        compose.waitForIdle()

        val items = gridState.layoutInfo.visibleItemsInfo
        assertEquals("all 6 test cells should be laid out in two 3-column rows", 6, items.size)

        // 第一行（wide / tall / square）与第二行（pano / rot / missing）必须严格等高且宽:高 = 9:16。
        val expectedRatio = 9f / 16f
        for (item in items) {
            assertTrue("width must be positive", item.size.width > 0)
            assertTrue("height must exceed width for vertical 16:9", item.size.height > item.size.width)
            val actualRatio = item.size.width.toFloat() / item.size.height.toFloat()
            assertEquals("cell ${item.key} ratio", expectedRatio, actualRatio, 0.02f)
        }

        val firstRow = items.take(3)
        val firstRowTops = firstRow.map { it.offset.y }.toSet()
        assertEquals("all cells in row 1 must share top y", 1, firstRowTops.size)
        val firstRowHeightSpread = firstRow.maxOf { it.size.height } - firstRow.minOf { it.size.height }
        assertTrue(
            "row 1 cell heights should only differ by <=2px from 1px column width remainder (actual=$firstRowHeightSpread)",
            firstRowHeightSpread <= 2,
        )

        val secondRow = items.drop(3)
        assertEquals("all cells in row 2 must share top y", 1, secondRow.map { it.offset.y }.toSet().size)
        val secondRowHeightSpread = secondRow.maxOf { it.size.height } - secondRow.minOf { it.size.height }
        assertTrue(
            "row 2 cell heights should only differ by <=2px from 1px column width remainder (actual=$secondRowHeightSpread)",
            secondRowHeightSpread <= 2,
        )
        // 同列跨行（宽图 vs 全景、竖图 vs 旋转图、方图 vs 缺尺寸图）列宽完全一致，因此高度必须逐像素相等。
        for (col in 0 until 3) {
            assertEquals(
                "row 1 and row 2 column $col must have exact same height regardless of photo aspect ratio",
                firstRow[col].size.height,
                secondRow[col].size.height,
            )
        }

        // 同行中横图/竖图/方图的根格和内部 AsyncImage 节点都应共享垂直中心线（容差覆盖 1px 列宽余数换算）。
        val row1CellCenters = listOf("wide.png", "tall.png", "square.png").map { name ->
            val cellBounds = compose.onNodeWithContentDescription(name, useUnmergedTree = false).getUnclippedBoundsInRoot()
            val imageBounds = compose.onNodeWithContentDescription(name, useUnmergedTree = true).getUnclippedBoundsInRoot()
            val cellCenterY = (cellBounds.top.value + cellBounds.bottom.value) / 2f
            val imageCenterY = (imageBounds.top.value + imageBounds.bottom.value) / 2f
            val cellCenterX = (cellBounds.left.value + cellBounds.right.value) / 2f
            val imageCenterX = (imageBounds.left.value + imageBounds.right.value) / 2f
            assertEquals("$name image vertical center should match cell center", cellCenterY, imageCenterY, 0.5f)
            assertEquals("$name image horizontal center should match cell center", cellCenterX, imageCenterX, 0.5f)
            cellCenterY
        }
        assertEquals("wide and tall cells must share vertical center", row1CellCenters[0], row1CellCenters[1], 1.5f)
        assertEquals("tall and square cells must share vertical center", row1CellCenters[1], row1CellCenters[2], 1.5f)
    }

    @Test fun `rendered landscape bitmap pixels are vertically centered inside its 9 to 16 cell`() {
        val context = RuntimeEnvironment.getApplication()
        val landscapeFile = File(tempDir.root, "landscape_green.png")
        val portraitFile = File(tempDir.root, "portrait_blue.png")
        val imagesByPath = mapOf(
            landscapeFile.path to SolidColorImage(160, 40, AndroidColor.rgb(0, 200, 0)),
            portraitFile.path to SolidColorImage(40, 160, AndroidColor.rgb(0, 80, 220)),
        )
        val loader = ImageLoader.Builder(context)
            .components {
                add(Fetcher.Factory<Uri> { data, _, _ ->
                    val path = data.path ?: return@Factory null
                    val image = imagesByPath[path] ?: return@Factory null
                    Fetcher { ImageFetchResult(image = image, isSampled = false, dataSource = DataSource.MEMORY) }
                })
            }
            .build()
        val photos = listOf(
            testPhoto("land", "land.png", width = 160, height = 40, orientation = 1, file = landscapeFile),
            testPhoto("port", "port.png", width = 40, height = 160, orientation = 1, file = portraitFile),
        )

        compose.setContent {
            ShutterDownTheme {
                Box(Modifier.size(width = 360.dp, height = 400.dp)) {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(104.dp),
                        contentPadding = PaddingValues(horizontal = Dimens.GridEdge, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(Dimens.GridGutter),
                        horizontalArrangement = Arrangement.spacedBy(Dimens.GridGutter),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(photos, key = { it.id }) { photo ->
                            PhotoCell(
                                photo = photo,
                                loader = loader,
                                selectionMode = false,
                                checked = false,
                                onClick = {},
                                onLongClick = {},
                            )
                        }
                    }
                }
            }
        }

        // 等待 Coil 异步解码并完成淡入，像素中出现明显绿色横条与蓝色竖条。
        fun findColorBounds(bitmap: Bitmap, match: (Int) -> Boolean): IntArray? {
            var minX = Int.MAX_VALUE
            var maxX = Int.MIN_VALUE
            var minY = Int.MAX_VALUE
            var maxY = Int.MIN_VALUE
            for (y in 0 until bitmap.height) {
                for (x in 0 until bitmap.width) {
                    if (match(bitmap.getPixel(x, y))) {
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
            return if (maxX >= minX) intArrayOf(minX, minY, maxX, maxY) else null
        }

        val isGreen: (Int) -> Boolean = { c ->
            AndroidColor.green(c) > 150 && AndroidColor.red(c) < 60 && AndroidColor.blue(c) < 60
        }
        val isBlue: (Int) -> Boolean = { c ->
            AndroidColor.blue(c) > 160 && AndroidColor.red(c) < 60
        }

        var landBitmap: Bitmap? = null
        var landRect: IntArray? = null
        var portBitmap: Bitmap? = null
        var portRect: IntArray? = null
        compose.waitUntil(timeoutMillis = 5_000) {
            val lb = compose.onNodeWithContentDescription("land.png", useUnmergedTree = false)
                .captureToImage().asAndroidBitmap()
            val pb = compose.onNodeWithContentDescription("port.png", useUnmergedTree = false)
                .captureToImage().asAndroidBitmap()
            val lr = findColorBounds(lb, isGreen)
            val pr = findColorBounds(pb, isBlue)
            if (lr != null && pr != null) {
                landBitmap = lb
                landRect = lr
                portBitmap = pb
                portRect = pr
                true
            } else {
                false
            }
        }

        val lb = landBitmap!!
        val lr = landRect!!
        val pb = portBitmap!!
        val pr = portRect!!

        assertEquals("landscape and portrait cells must render at identical height", pb.height, lb.height)
        val topMargin = lr[1]
        val bottomMargin = (lb.height - 1) - lr[3]
        assertTrue("landscape image must leave vertical letterboxing inside 9:16 cell", topMargin > lb.height / 4)
        assertTrue(
            "landscape pixels must be vertically centered (topMargin=$topMargin, bottomMargin=$bottomMargin, height=${lb.height})",
            abs(topMargin - bottomMargin) <= 2,
        )
        val landRenderedW = (lr[2] - lr[0] + 1).toFloat()
        val landRenderedH = (lr[3] - lr[1] + 1).toFloat()
        assertEquals(
            "landscape pixels must preserve 4:1 Fit ratio without crop or stretch",
            4f,
            landRenderedW / landRenderedH,
            0.3f,
        )

        val leftMargin = pr[0]
        val rightMargin = (pb.width - 1) - pr[2]
        assertTrue(
            "portrait pixels must be horizontally centered (leftMargin=$leftMargin, rightMargin=$rightMargin, width=${pb.width})",
            abs(leftMargin - rightMargin) <= 2,
        )
        val portRenderedW = (pr[2] - pr[0] + 1).toFloat()
        val portRenderedH = (pr[3] - pr[1] + 1).toFloat()
        assertEquals(
            "portrait pixels must preserve 1:4 Fit ratio without crop or stretch",
            0.25f,
            portRenderedW / portRenderedH,
            0.05f,
        )
    }

    @Test fun `library skeleton cells match the 9 to 16 vertical aspect ratio`() {
        val gridState = LazyGridState()
        compose.setContent {
            ShutterDownTheme {
                Box(Modifier.size(width = 360.dp, height = 800.dp)) {
                    LibrarySkeleton(gridTopInset = 0.dp, gridState = gridState)
                }
            }
        }
        compose.waitForIdle()

        val items = gridState.layoutInfo.visibleItemsInfo
        assertTrue("skeleton should render placeholder cells", items.isNotEmpty())
        val expectedRatio = 9f / 16f
        for (item in items) {
            val actualRatio = item.size.width.toFloat() / item.size.height.toFloat()
            assertEquals("skeleton cell ${item.index} ratio", expectedRatio, actualRatio, 0.02f)
        }
    }

    private class SolidColorImage(
        override val width: Int,
        override val height: Int,
        private val color: Int,
    ) : Image {
        override val size: Long = width.toLong() * height.toLong() * 4L
        override val shareable: Boolean = true

        override fun draw(canvas: Canvas) {
            val paint = Paint().apply { this.color = this@SolidColorImage.color }
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        }
    }

    private fun testPhoto(
        id: String,
        name: String,
        width: Int,
        height: Int,
        orientation: Int,
        file: File = File(tempDir.root, "$id.png"),
    ): Photo = Photo(
        id = id,
        revision = 0,
        original = Asset(id, file, "image/png", width, height, orientation, Fingerprint("sha-$id", 1)),
        processed = null,
        originalName = name,
        sourceIdentity = "identity-$id",
        captureTime = null,
        needsUserTime = false,
        plannedUploadName = "$id.jpg",
        libraryState = LibraryState.ACTIVE,
        sourceEvidence = SourceEvidence.UNVERIFIED,
        sourceDeleteState = SourceDeleteState.NOT_ELIGIBLE,
        importedAt = Instant.EPOCH,
        uploadedAt = null,
    )
}
