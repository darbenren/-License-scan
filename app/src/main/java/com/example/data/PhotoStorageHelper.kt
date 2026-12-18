package com.example.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class TempPhotoHandle(
  val file: File,
  val uri: Uri,
)

object PhotoStorageHelper {

  private const val CACHE_DIR_NAME = "camera_photos"
  private const val GALLERY_FOLDER = "LicenseQR"
  private const val COPY_BUFFER_SIZE = 64 * 1024

  fun createTempPhotoHandle(context: Context): TempPhotoHandle {
    val dir = File(context.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
    val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
    val file = File(dir, "LICENSE_$timestamp.jpg")
    val authority = "${context.packageName}.fileprovider"
    val uri = FileProvider.getUriForFile(context, authority, file)
    return TempPhotoHandle(file = file, uri = uri)
  }

  /**
   * Saves the exact original image bytes into the system gallery via MediaStore (Android 10+
   * scoped storage — requires zero storage permissions) using a 64KB buffered stream.
   */
  suspend fun saveOriginalToGallery(context: Context, sourceFile: File): Result<Uri> =
    withContext(Dispatchers.IO) {
      runCatching {
        if (!sourceFile.exists() || sourceFile.length() == 0L) {
          throw IOException("拍摄文件为空")
        }
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val displayName = "LICENSE_$timestamp.jpg"
        val resolver = context.contentResolver
        val values =
          ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(
              MediaStore.Images.Media.RELATIVE_PATH,
              "${Environment.DIRECTORY_PICTURES}/$GALLERY_FOLDER",
            )
            put(MediaStore.Images.Media.IS_PENDING, 1)
          }

        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val itemUri =
          resolver.insert(collection, values) ?: throw IOException("无法创建相册媒体记录")

        try {
          resolver.openOutputStream(itemUri)?.let { rawOut ->
            BufferedOutputStream(rawOut, COPY_BUFFER_SIZE).use { output ->
              BufferedInputStream(sourceFile.inputStream(), COPY_BUFFER_SIZE).use { input ->
                input.copyTo(output, COPY_BUFFER_SIZE)
              }
            }
          } ?: throw IOException("无法写入相册输出流")

          val readyValues = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
          resolver.update(itemUri, readyValues, null, null)
          itemUri
        } catch (e: Exception) {
          resolver.delete(itemUri, null, null)
          throw e
        }
      }
    }

  /**
   * Fast downsampled decoder for ML Kit QR scanning. Skips EXIF parsing and matrix rotation
   * because ML Kit detects QR codes natively at any orientation.
   */
  suspend fun decodeForQrScan(
    context: Context,
    uri: Uri,
    fileHint: File? = null,
    maxDimension: Int = 1280,
  ): Bitmap? =
    withContext(Dispatchers.IO) {
      try {
        val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        if (fileHint != null && fileHint.exists()) {
          BitmapFactory.decodeFile(fileHint.absolutePath, boundsOptions)
        } else {
          context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, boundsOptions)
          }
        }
        if (boundsOptions.outWidth <= 0 || boundsOptions.outHeight <= 0) {
          return@withContext null
        }

        val sampleSize =
          calculateInSampleSize(boundsOptions.outWidth, boundsOptions.outHeight, maxDimension)
        val decodeOptions =
          BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
          }
        if (fileHint != null && fileHint.exists()) {
          BitmapFactory.decodeFile(fileHint.absolutePath, decodeOptions)
        } else {
          context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOptions)
          }
        }
      } catch (_: Exception) {
        null
      }
    }

  /**
   * Loads a small EXIF-oriented thumbnail bitmap for UI preview.
   */
  suspend fun decodeOrientedThumbnail(
    context: Context,
    uri: Uri,
    fileHint: File? = null,
    maxDimension: Int = 256,
  ): Bitmap? =
    withContext(Dispatchers.IO) {
      try {
        val decoded = decodeForQrScan(context, uri, fileHint, maxDimension) ?: return@withContext null
        val orientation =
          if (fileHint != null && fileHint.exists()) {
            ExifInterface(fileHint.absolutePath).getAttributeInt(
              ExifInterface.TAG_ORIENTATION,
              ExifInterface.ORIENTATION_NORMAL,
            )
          } else {
            context.contentResolver.openInputStream(uri)?.use { stream ->
              ExifInterface(stream).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
              )
            } ?: ExifInterface.ORIENTATION_NORMAL
          }
        rotateIfNeeded(decoded, orientation)
      } catch (_: Exception) {
        null
      }
    }

  private fun calculateInSampleSize(width: Int, height: Int, maxDimension: Int): Int {
    var sample = 1
    val longest = maxOf(width, height)
    while (longest / sample > maxDimension) {
      sample *= 2
    }
    return sample
  }

  private fun rotateIfNeeded(bitmap: Bitmap, orientation: Int): Bitmap {
    val degrees =
      when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> 0f
      }
    if (degrees == 0f) return bitmap
    val matrix = Matrix().apply { postRotate(degrees) }
    val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    if (rotated !== bitmap) {
      bitmap.recycle()
    }
    return rotated
  }

  fun deleteQuietly(file: File?) {
    if (file != null && file.exists()) {
      runCatching { file.delete() }
    }
  }
}
