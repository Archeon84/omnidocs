package com.omnidocs.app.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import com.omnidocs.app.security.IncomingUriValidator
import java.io.ByteArrayOutputStream
import java.io.File

private const val TAG = "VisionImageHelper"
private const val MAX_VLM_IMAGE_PX = 1024
private const val VLM_JPEG_QUALITY = 80

/**
 * Safely loads and downscales local/sandboxed images into compact JPEG byte arrays
 * suitable for on-device LiteRT-LM multimodal vision inference.
 */
object VisionImageHelper {

    fun loadScaledJpegBytes(context: Context, imageUrl: String?, maxDimensionPx: Int = MAX_VLM_IMAGE_PX): ByteArray? {
        if (imageUrl.isNullOrBlank()) return null
        if (!IncomingUriValidator.isSafeInspectorImageUrl(context, imageUrl)) {
            Log.w(TAG, "Blocked unsafe imageUrl for vision inference")
            return null
        }
        return loadScaledJpegBytesFromUri(context, Uri.parse(imageUrl), maxDimensionPx)
    }

    fun loadScaledJpegBytesFromUri(context: Context, uri: Uri, maxDimensionPx: Int = MAX_VLM_IMAGE_PX): ByteArray? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            openStreamForUri(context, uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sampleSize = 1
            val longest = maxOf(bounds.outWidth, bounds.outHeight)
            while (longest / sampleSize > maxDimensionPx * 2) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = openStreamForUri(context, uri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            } ?: return null

            try {
                encodeScaledBitmapToJpeg(decoded, maxDimensionPx)
            } finally {
                if (!decoded.isRecycled) decoded.recycle()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load image bytes for vision inference: ${e.message}")
            null
        }
    }

    fun encodeScaledBitmapToJpeg(bitmap: Bitmap, maxDimensionPx: Int = MAX_VLM_IMAGE_PX): ByteArray {
        val longest = maxOf(bitmap.width, bitmap.height)
        val scaled = if (longest > maxDimensionPx) {
            val scale = maxDimensionPx.toFloat() / longest
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1),
                true
            )
        } else {
            bitmap
        }
        return try {
            ByteArrayOutputStream().use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, VLM_JPEG_QUALITY, out)
                out.toByteArray()
            }
        } finally {
            if (scaled !== bitmap && !scaled.isRecycled) {
                scaled.recycle()
            }
        }
    }

    private fun openStreamForUri(context: Context, uri: Uri): java.io.InputStream? {
        return when (uri.scheme?.lowercase()) {
            "content" -> context.contentResolver.openInputStream(uri)
            "file" -> uri.path?.let { File(it).takeIf { f -> f.isFile }?.inputStream() }
            null -> uri.path?.let { File(it).takeIf { f -> f.isFile }?.inputStream() }
            else -> null
        }
    }
}
