package com.example.data

import android.content.Context
import android.net.Uri
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Offline QR code scanner backed exclusively by ML Kit Barcode Scanning (no OCR fallback).
 * Safely handles GBK/GB2312/GB18030-encoded Chinese QR codes when rawValue contains replacement chars.
 */
class QrCodeScanner {

  private val scanner =
    BarcodeScanning.getClient(
      BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
    )

  suspend fun scanQrCode(
    context: Context,
    imageUri: Uri,
    fileHint: File? = null,
  ): String? =
    withContext(Dispatchers.IO) {
      // Fast path: 1280px downsampled bitmap without EXIF rotation copy (ML Kit handles any angle)
      val scaledBitmap = PhotoStorageHelper.decodeForQrScan(context, imageUri, fileHint, 1280)
      if (scaledBitmap != null) {
        try {
          val fastImage = InputImage.fromBitmap(scaledBitmap, 0)
          val fastResult = processImage(fastImage)
          if (!fastResult.isNullOrBlank()) {
            return@withContext fastResult.trim()
          }
        } finally {
          scaledBitmap.recycle()
        }
      }

      // Fallback: full-resolution image for very small or distant QR codes
      val fullResult =
        runCatching {
            val inputImage = InputImage.fromFilePath(context, imageUri)
            processImage(inputImage)
          }
          .getOrNull()

      fullResult?.trim()?.takeIf(String::isNotBlank)
    }

  /** Scans a QR code directly from an in-memory Bitmap (used by one-shot screenshot scan). */
  suspend fun scanBitmap(bitmap: android.graphics.Bitmap): String? =
    withContext(Dispatchers.IO) {
      if (bitmap.isRecycled) return@withContext null
      runCatching {
          val inputImage = InputImage.fromBitmap(bitmap, 0)
          processImage(inputImage)?.trim()?.takeIf(String::isNotBlank)
        }
        .getOrNull()
    }

  /** Scans a QR code directly from a CameraX InputImage frame (zero bitmap copy). */
  suspend fun scanInputImage(image: InputImage): String? =
    runCatching { processImage(image)?.trim()?.takeIf(String::isNotBlank) }.getOrNull()

  private suspend fun processImage(image: InputImage): String? =
    suspendCancellableCoroutine { continuation ->
      scanner
        .process(image)
        .addOnSuccessListener { barcodes ->
          val value = barcodes.firstNotNullOfOrNull { decodeBarcodeText(it) }
          if (continuation.isActive) {
            continuation.resume(value)
          }
        }
        .addOnFailureListener {
          if (continuation.isActive) {
            continuation.resume(null)
          }
        }
    }

  private fun decodeBarcodeText(barcode: Barcode): String? {
    val rawValue = barcode.rawValue?.takeIf(String::isNotBlank)
    val rawBytes = barcode.rawBytes

    // If rawValue already looks clean (no UTF-8 replacement character), use it directly
    if (rawValue != null && !rawValue.contains('\uFFFD')) {
      return rawValue
    }

    // For legacy Chinese QR codes encoded in GBK/GB2312/GB18030 without ECI headers
    if (rawBytes != null && rawBytes.isNotEmpty()) {
      val utf8 = decodeStrict(rawBytes, StandardCharsets.UTF_8)
      if (!utf8.isNullOrBlank()) return utf8
      val gb18030 = runCatching { Charset.forName("GB18030") }.getOrNull()
      if (gb18030 != null) {
        val gbkText = decodeStrict(rawBytes, gb18030)
        if (!gbkText.isNullOrBlank()) return gbkText
      }
    }

    return rawValue
  }

  private fun decodeStrict(bytes: ByteArray, charset: Charset): String? {
    return try {
      charset
        .newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
    } catch (_: Exception) {
      null
    }
  }

  fun close() {
    runCatching { scanner.close() }
  }
}
