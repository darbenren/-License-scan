package com.example.data

import android.content.Context
import android.net.Uri
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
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

  suspend fun scanQrCode(context: Context, imageUri: Uri): String? =
    withContext(Dispatchers.IO) {
      val directResult =
        runCatching {
            val inputImage = InputImage.fromFilePath(context, imageUri)
            processImage(inputImage)
          }
          .getOrNull()

      if (!directResult.isNullOrBlank()) {
        return@withContext directResult.trim()
      }

      // Retry once with a downsampled oriented bitmap for ultra-high-resolution camera images
      val scaledBitmap = PhotoStorageHelper.decodeOrientedBitmap(context, imageUri, 1800)
      if (scaledBitmap != null) {
        try {
          val fallbackImage = InputImage.fromBitmap(scaledBitmap, 0)
          val fallbackResult = processImage(fallbackImage)
          if (!fallbackResult.isNullOrBlank()) {
            return@withContext fallbackResult.trim()
          }
        } finally {
          scaledBitmap.recycle()
        }
      }

      null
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
