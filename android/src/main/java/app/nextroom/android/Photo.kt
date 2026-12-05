package app.nextroom.android

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Log
import java.io.ByteArrayOutputStream

/** Profile photos, like the Mac's Avatar: a small square JPEG that fits one control frame (16 KiB) after base64. */
object Photo {
    const val MAX_BYTES = 10_000

    /** A peer's photo is accepted only if it is small and decodes as an image no larger than 256 px. */
    fun checked(data: ByteArray): ByteArray? {
        if (data.isEmpty() || data.size > MAX_BYTES) return null
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, o)
        return data.takeIf { o.outWidth in 1..256 && o.outHeight in 1..256 }
    }

    /** Centre square of the picked image, 96 px, JPEG at the best quality that fits. Off the main thread. */
    fun make(resolver: ContentResolver, uri: Uri): ByteArray? = runCatching {
        val image = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { d, info, _ ->
            val scale = 512f / maxOf(info.size.width, info.size.height)
            if (scale < 1) d.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        val side = minOf(image.width, image.height)
        val square = Bitmap.createBitmap(image, (image.width - side) / 2, (image.height - side) / 2, side, side)
        val small = Bitmap.createScaledBitmap(square, 96, 96, true)
        listOf(85, 70, 50, 30).firstNotNullOfOrNull { q ->
            ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, q, it) }.toByteArray().takeIf { it.size <= MAX_BYTES }
        }
    }.onFailure { Log.i(TAG, "photo failed: $it") }.getOrNull()
}
