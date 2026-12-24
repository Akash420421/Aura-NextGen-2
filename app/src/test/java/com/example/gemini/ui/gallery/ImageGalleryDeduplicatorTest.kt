package com.example.gemini.ui.gallery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageGalleryDeduplicatorTest {

    @Test
    fun excludesExtractedVideoFramesAndScratchPaths() {
        val blocked = listOf(
            "/data/user/0/com.aura.ai/files/home/.gemini/antigravity-cli/brain/abc/scratch/video/f_001.jpg",
            "/data/user/0/com.aura.ai/files/home/.gemini/antigravity-cli/brain/abc/scratch/video/sheet_01.jpg",
            "/storage/emulated/0/Download/frames/frame_042.png",
            "/storage/emulated/0/Download/video_frames/kf.jpg",
            "/storage/emulated/0/Download/contact_sheet_1.jpg",
            "/storage/emulated/0/Download/test_frame_02.png",
            "/data/user/0/com.aura.ai/files/home/.auraai/uploads/abc/photo.png",
            "/tmp/thumb_123.webp",
            "/storage/emulated/0/cache/favicon.png",
            "file:///data/user/0/com.aura.ai/files/x/.system_generated/preview.png"
        )
        blocked.forEach { path ->
            assertTrue("Expected excluded: $path", ImageGalleryDeduplicator.isExcludedSource(path))
            assertFalse("Expected unsupported: $path", ImageGalleryDeduplicator.isSupportedImageUri(path))
        }
    }

    @Test
    fun allowsGeneratedImagesAndDataUris() {
        val allowed = listOf(
            "/data/user/0/com.aura.ai/files/home/generated_images/aura_1735000000.png",
            "file:///data/user/0/com.aura.ai/files/home/.gemini/antigravity-cli/brain/abc/sunset_render.png",
            "https://picsum.photos/800/600.jpg",
            "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJ"
        )
        allowed.forEach { path ->
            assertFalse("Expected allowed: $path", ImageGalleryDeduplicator.isExcludedSource(path))
            assertTrue("Expected supported: $path", ImageGalleryDeduplicator.isSupportedImageUri(path))
        }
    }

    @Test
    fun dedupeKeyCollapsesIdenticalBase64AndSameFileSize() {
        val k1 = ImageGalleryDeduplicator.dedupeKey("/a/aura_cat.png", 4096L)
        val k2 = ImageGalleryDeduplicator.dedupeKey("file:///b/aura_cat.png", 4096L)
        assertEquals(k1, k2)
    }
}
