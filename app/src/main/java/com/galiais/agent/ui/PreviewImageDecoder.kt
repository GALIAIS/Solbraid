package com.galiais.agent.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory

/** Read bounds first so a small compressed image cannot allocate its full camera resolution. */
internal fun decodePreviewBitmap(bytes: ByteArray, maxDimension: Int = 2048): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val sample = previewSampleSize(bounds.outWidth, bounds.outHeight, maxDimension)
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
}

internal fun previewSampleSize(width: Int, height: Int, maxDimension: Int): Int {
    val limit = maxDimension.coerceAtLeast(1)
    val edge = maxOf(width, height).toLong()
    var sample = 1
    while (sample < (1 shl 30) && edge > limit.toLong() * sample) sample *= 2
    return sample
}
