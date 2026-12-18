package com.example.data

import android.content.Context
import android.net.Uri
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.io.File
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Offline QR code scanner backed exclusively by ML Kit Barcode Scanning (no OCR fallback).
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

  private suspend fun processImage(image: InputImage): String? =
    suspendCancellableCoroutine { continuation ->
      scanner
        .process(image)
        .addOnSuccessListener { barcodes ->
          val value = barcodes.firstNotNullOfOrNull { it.rawValue?.takeIf(String::isNotBlank) }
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

  fun close() {
    runCatching { scanner.close() }
  }
}
