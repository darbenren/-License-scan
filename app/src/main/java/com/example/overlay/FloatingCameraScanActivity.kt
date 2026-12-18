package com.example.overlay

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.data.LicenseExtractionHub
import com.example.data.QrCodeScanner
import com.example.ui.theme.MyApplicationTheme
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Compact floating mini-window camera QR scanner opened by long-pressing the overlay top button.
 * Automatically closes the instant a QR code is detected and hands the payload back to
 * FloatingOverlayService via LicenseExtractionHub for extraction, auto-copy, and expiry check.
 */
class FloatingCameraScanActivity : ComponentActivity() {

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val qrScanner = QrCodeScanner()
  private val handled = AtomicBoolean(false)

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContent {
      MyApplicationTheme {
        FloatingCameraScannerContent(
          onClose = { finish() },
          onImagePicked = { uri ->
            if (handled.get()) return@FloatingCameraScannerContent
            scope.launch {
              val qr = qrScanner.scanQrCode(this@FloatingCameraScanActivity, uri)
              if (!qr.isNullOrBlank()) {
                if (handled.compareAndSet(false, true)) {
                  LicenseExtractionHub.dispatchCameraQrResult(qr)
                  Toast.makeText(
                      this@FloatingCameraScanActivity,
                      "已识别图片二维码，正在提取…",
                      Toast.LENGTH_SHORT,
                    )
                    .show()
                  finish()
                }
              } else {
                Toast.makeText(
                    this@FloatingCameraScanActivity,
                    "二维码识别失败",
                    Toast.LENGTH_SHORT,
                  )
                  .show()
              }
            }
          },
          onAnalyzeFrame = { image, onComplete ->
            if (handled.get()) {
              onComplete()
              return@FloatingCameraScannerContent
            }
            scope.launch {
              try {
                val qr = qrScanner.scanInputImage(image)
                if (!qr.isNullOrBlank() && handled.compareAndSet(false, true)) {
                  LicenseExtractionHub.dispatchCameraQrResult(qr)
                  Toast.makeText(
                      this@FloatingCameraScanActivity,
                      "已识别二维码，正在提取…",
                      Toast.LENGTH_SHORT,
                    )
                    .show()
                  finish()
                }
              } finally {
                onComplete()
              }
            }
          },
        )
      }
    }
  }

  override fun onDestroy() {
    super.onDestroy()
    scope.cancel()
    qrScanner.close()
  }
}

@OptIn(ExperimentalGetImage::class)
@Composable
private fun FloatingCameraScannerContent(
  onClose: () -> Unit,
  onImagePicked: (Uri) -> Unit,
  onAnalyzeFrame: (InputImage, onComplete: () -> Unit) -> Unit,
) {
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current
  var hasPermission by remember {
    mutableStateOf(
      ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
        PackageManager.PERMISSION_GRANTED
    )
  }

  val permissionLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
      hasPermission = granted
    }

  val photoPickerLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
      uri?.let(onImagePicked)
    }

  LaunchedEffect(Unit) {
    if (!hasPermission) {
      permissionLauncher.launch(Manifest.permission.CAMERA)
    }
  }

  Surface(
    modifier = Modifier.width(276.dp).height(332.dp).testTag("floating_camera_window"),
    shape = RoundedCornerShape(20.dp),
    color = MaterialTheme.colorScheme.surface,
    shadowElevation = 12.dp,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Column(modifier = Modifier.fillMaxSize()) {
      Row(
        modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(
          text = stringResource(R.string.floating_camera_title),
          style = MaterialTheme.typography.titleSmall,
          fontWeight = FontWeight.Bold,
          color = MaterialTheme.colorScheme.onSurface,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
          // Visually compact 32dp circle (smaller than the 48dp overlay button) with 48dp touch target
          IconButton(
            onClick = {
              photoPickerLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
              )
            },
            modifier = Modifier.testTag("floating_camera_pick_image_button"),
          ) {
            Surface(
              shape = CircleShape,
              color = MaterialTheme.colorScheme.primaryContainer,
              modifier = Modifier.size(32.dp),
            ) {
              Box(contentAlignment = Alignment.Center) {
                Icon(
                  imageVector = Icons.Outlined.PhotoLibrary,
                  contentDescription = stringResource(R.string.cd_floating_camera_pick_image),
                  tint = MaterialTheme.colorScheme.primary,
                  modifier = Modifier.size(18.dp),
                )
              }
            }
          }
          IconButton(
            onClick = onClose,
            modifier = Modifier.testTag("close_floating_camera_button"),
          ) {
            Icon(
              imageVector = Icons.Outlined.Close,
              contentDescription = stringResource(R.string.cd_close_camera),
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }

      Box(
        modifier =
          Modifier.weight(1f)
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color.Black),
        contentAlignment = Alignment.Center,
      ) {
        if (hasPermission) {
          val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
          DisposableEffect(Unit) {
            onDispose { analysisExecutor.shutdown() }
          }

          AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
              val previewView = PreviewView(ctx)
              val providerFuture = ProcessCameraProvider.getInstance(ctx)
              providerFuture.addListener(
                {
                  val cameraProvider = runCatching { providerFuture.get() }.getOrNull() ?: return@addListener
                  val preview =
                    Preview.Builder().build().also {
                      it.surfaceProvider = previewView.surfaceProvider
                    }
                  val imageAnalysis =
                    ImageAnalysis.Builder()
                      .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                      .build()
                      .also { analysis ->
                        analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                          val mediaImage = imageProxy.image
                          if (mediaImage == null) {
                            imageProxy.close()
                            return@setAnalyzer
                          }
                          val inputImage =
                            InputImage.fromMediaImage(
                              mediaImage,
                              imageProxy.imageInfo.rotationDegrees,
                            )
                          onAnalyzeFrame(inputImage) {
                            imageProxy.close()
                          }
                        }
                      }
                  runCatching {
                    cameraProvider.unbindAll()
                    cameraProvider.bindToLifecycle(
                      lifecycleOwner,
                      CameraSelector.DEFAULT_BACK_CAMERA,
                      preview,
                      imageAnalysis,
                    )
                  }
                },
                ContextCompat.getMainExecutor(ctx),
              )
              previewView
            },
          )

          // Crisp scan reticle frame inside the mini camera window
          Box(
            modifier =
              Modifier.size(168.dp)
                .border(2.dp, Color.White.copy(alpha = 0.85f), RoundedCornerShape(12.dp))
          )
        } else {
          Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(16.dp),
          ) {
            Text(
              text = stringResource(R.string.label_permission_camera),
              color = Color.White,
              style = MaterialTheme.typography.bodyMedium,
            )
            Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) {
              Text(stringResource(R.string.action_retry_permission))
            }
          }
        }
      }

      Text(
        text = stringResource(R.string.floating_camera_hint),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier =
          Modifier.align(Alignment.CenterHorizontally)
            .padding(vertical = 8.dp, horizontal = 12.dp),
      )
    }
  }
}
