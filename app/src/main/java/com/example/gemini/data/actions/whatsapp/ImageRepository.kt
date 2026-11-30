package com.example.gemini.data.actions.whatsapp

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore

/**
 * Queries recent gallery photos via Android [MediaStore.Images.Media] sorted newest-first
 * so 1-based voice ordinals ("1st/pehli" -> index 0, ..., "10th/dasvi" -> index 9) resolve
 * deterministically to safe `content://` URIs.
 */
object ImageRepository {

    data class MediaImageItem(
        val oneBasedIndex: Int,
        val mediaId: Long,
        val uri: Uri,
        val displayName: String,
        val dateAddedSeconds: Long,
        val sizeBytes: Long,
        val bucketName: String
    )

    sealed class SelectionResult {
        data class Success(
            val items: List<MediaImageItem>,
            val totalRecentCount: Int
        ) : SelectionResult()

        data class OutOfRange(
            val invalidIndexes: List<Int>,
            val totalAvailable: Int
        ) : SelectionResult()

        object EmptyGallery : SelectionResult()
    }

    fun fetchRecentImages(context: Context, limit: Int = 10): List<MediaImageItem> {
        val safeLimit = limit.coerceIn(1, 20)
        val resolver = context.applicationContext.contentResolver
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME
        )
        val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media._ID} DESC"

        val items = mutableListOf<MediaImageItem>()
        runCatching {
            resolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Images.Media.SIZE} > 0",
                null,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
                val bucketCol = cursor.getColumnIndex(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)

                while (cursor.moveToNext() && items.size < safeLimit) {
                    val id = cursor.getLong(idCol)
                    val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    val displayName = cursor.getString(nameCol)?.trim().orEmpty().ifBlank { "Image_${items.size + 1}" }
                    val dateAdded = cursor.getLong(dateCol)
                    val size = cursor.getLong(sizeCol)
                    val bucket = if (bucketCol >= 0) cursor.getString(bucketCol)?.trim().orEmpty() else ""

                    items.add(
                        MediaImageItem(
                            oneBasedIndex = items.size + 1,
                            mediaId = id,
                            uri = uri,
                            displayName = displayName,
                            dateAddedSeconds = dateAdded,
                            sizeBytes = size,
                            bucketName = bucket
                        )
                    )
                }
            }
        }
        return items
    }

    fun selectByOneBasedIndexes(context: Context, requestedIndexes: List<Int>): SelectionResult {
        val recent = fetchRecentImages(context, limit = 10)
        if (recent.isEmpty()) return SelectionResult.EmptyGallery

        val cleanIndexes = requestedIndexes.ifEmpty { listOf(1) }
            .filter { it in 1..10 }
            .distinct()

        val outOfRange = cleanIndexes.filter { it > recent.size }
        if (outOfRange.isNotEmpty()) {
            return SelectionResult.OutOfRange(
                invalidIndexes = outOfRange,
                totalAvailable = recent.size
            )
        }

        val selected = cleanIndexes.map { idx -> recent[idx - 1] }
        return SelectionResult.Success(items = selected, totalRecentCount = recent.size)
    }
}
