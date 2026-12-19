package com.example.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.model.CertificateCheckStatus
import com.example.model.ExpiryCheckStatus
import com.example.model.LicenseFieldItem
import com.example.overlay.FloatingOverlayService
import com.example.overlay.ScreenTextAccessibilityService

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
  viewModel: LicenseScannerViewModel,
) {
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()

  var hasCameraPermission by remember {
    mutableStateOf(
      ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
        PackageManager.PERMISSION_GRANTED
    )
  }
  var isAccessibilityEnabled by remember {
    mutableStateOf(ScreenTextAccessibilityService.isServiceEnabled(context))
  }
  var showPermissionRationaleDialog by remember { mutableStateOf(false) }
  var showRawQr by remember { mutableStateOf(false) }

  // Refresh camera permission and accessibility service status when returning from system settings
  DisposableEffect(lifecycleOwner) {
    val observer = LifecycleEventObserver { _, event ->
      if (event == Lifecycle.Event.ON_RESUME) {
        hasCameraPermission =
          ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        isAccessibilityEnabled = ScreenTextAccessibilityService.isServiceEnabled(context)
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
  }

  LaunchedEffect(viewModel) {
    viewModel.events.collect { event ->
      when (event) {
        is ScannerEvent.ShowToast -> {
          Toast.makeText(context, event.message, Toast.LENGTH_SHORT).show()
        }
      }
    }
  }

  val takePictureLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.TakePicture()
    ) { success ->
      viewModel.onCameraCaptureResult(success)
    }

  val cameraLaunchFailedMessage = stringResource(R.string.error_camera_launch_failed)

  val launchCamera: () -> Unit = {
    runCatching {
        val outputUri = viewModel.prepareCameraCapture()
        takePictureLauncher.launch(outputUri)
      }
      .onFailure {
        viewModel.showMessage(cameraLaunchFailedMessage)
      }
  }

  val cameraPermissionLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
      hasCameraPermission = granted
      if (granted) {
        launchCamera()
      } else {
        showPermissionRationaleDialog = true
      }
    }

  // Zero-permission Android Photo Picker for optional gallery image selection
  val photoPickerLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
      uri?.let { viewModel.onGalleryPhotoSelected(it) }
    }

  val onTakePhotoClick: () -> Unit = {
    val granted =
      ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
        PackageManager.PERMISSION_GRANTED
    hasCameraPermission = granted
    if (granted) {
      launchCamera()
    } else {
      cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
    }
  }

  val overlayPermissionLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.StartActivityForResult()
    ) {
      if (Settings.canDrawOverlays(context)) {
        FloatingOverlayService.start(context)
      }
    }

  val notificationPermissionLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.RequestPermission()
    ) {
      if (Settings.canDrawOverlays(context)) {
        FloatingOverlayService.start(context)
      } else {
        val intent =
          Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}"),
          )
        overlayPermissionLauncher.launch(intent)
      }
    }

  val onToggleOverlayClick: () -> Unit = {
    if (uiState.isOverlayRunning) {
      FloatingOverlayService.stop(context)
    } else if (
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
          PackageManager.PERMISSION_GRANTED
    ) {
      notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    } else if (!Settings.canDrawOverlays(context)) {
      val intent =
        Intent(
          Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
          Uri.parse("package:${context.packageName}"),
        )
      overlayPermissionLauncher.launch(intent)
    } else {
      FloatingOverlayService.start(context)
    }
  }

  Scaffold(
    modifier = Modifier.fillMaxSize(),
    containerColor = MaterialTheme.colorScheme.background,
    contentWindowInsets = WindowInsets.safeDrawing,
    topBar = {
      TopAppBar(
        colors =
          TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.surface,
            titleContentColor = MaterialTheme.colorScheme.onSurface,
          ),
        title = {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(
              shape = RoundedCornerShape(10.dp),
              color = MaterialTheme.colorScheme.primaryContainer,
              modifier = Modifier.size(36.dp),
            ) {
              Box(contentAlignment = Alignment.Center) {
                Icon(
                  imageVector = Icons.Filled.QrCode2,
                  contentDescription = stringResource(R.string.cd_qr_icon),
                  tint = MaterialTheme.colorScheme.primary,
                  modifier = Modifier.size(22.dp),
                )
              }
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column {
              Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
              Text(
                text = stringResource(R.string.app_subtitle),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }
        },
      )
    },
  ) { innerPadding ->
    Box(
      modifier = Modifier.fillMaxSize().padding(innerPadding),
      contentAlignment = Alignment.TopCenter,
    ) {
      Column(
        modifier =
          Modifier.fillMaxWidth()
            .widthIn(max = 600.dp)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        ActionHeaderCard(
          isBusy = uiState.isBusy,
          stage = uiState.stage,
          hasCameraPermission = hasCameraPermission,
          onTakePhotoClick = onTakePhotoClick,
          onPickPhotoClick = {
            photoPickerLauncher.launch(
              PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
          },
          onRequestPermissionClick = {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
          },
        )

        AnimatedVisibility(visible = uiState.warningBanner != null) {
          uiState.warningBanner?.let { warning ->
            WarningBannerCard(
              message = warning,
              onDismiss = { viewModel.dismissWarningBanner() },
            )
          }
        }

        if (uiState.previewBitmap != null || uiState.savedToGallery) {
          PhotoPreviewStatusCard(
            bitmap = uiState.previewBitmap,
            savedToGallery = uiState.savedToGallery,
            sourceType = uiState.sourceType,
          )
        }

        FloatingOverlayControlCard(
          isOverlayRunning = uiState.isOverlayRunning,
          isAccessibilityEnabled = isAccessibilityEnabled,
          isComparing = uiState.isComparing,
          overlayStatus = uiState.overlayStatus,
          hasBaselineFields = uiState.hasResult,
          onToggleOverlay = onToggleOverlayClick,
          onEnableAccessibility = {
            runCatching {
              context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
          },
          onOpenCompare = { viewModel.openCompareSheet() },
          onResetState = { viewModel.resetVerificationState() },
        )

        uiState.comparisonResult?.let { comparison ->
          ComparisonResultCard(
            result = comparison,
            onDismiss = { viewModel.clearComparison() },
          )
        }

        if (uiState.hasResult) {
          ExpiryDateCard(
            expiryDate = uiState.fields.expiryDate,
            status = remember(uiState.fields.expiryDate) { uiState.fields.checkExpiryStatus() },
          )

          CertificateStatusCard(
            certificateStatus = uiState.fields.certificateStatus,
            status =
              remember(uiState.fields.certificateStatus) {
                uiState.fields.checkCertificateStatus()
              },
          )

          if (uiState.fields.hasAnyField) {
            AutoCopyStatusCard(
              isAutoCopying = uiState.isAutoCopying,
              isAutoCopyFinished = uiState.isAutoCopyFinished,
              activeItem = uiState.activeFieldItem,
              currentStep = uiState.currentCopyStep,
              totalSteps = uiState.totalCopySteps,
            )
          }

          Text(
            text = stringResource(R.string.label_results_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(top = 4.dp, start = 4.dp),
          )

          uiState.orderedItems.forEach { item ->
            val isActive = uiState.activeFieldIndex == item.type.order
            FieldItemCard(
              item = item,
              isActive = isActive,
              isCycling = uiState.isAutoCopying && isActive,
              onCopyClick = { viewModel.copySingleField(item) },
            )
          }
        } else if (!uiState.isBusy) {
          EmptyGuideCard()
        }

        if (!uiState.rawQrContent.isNullOrBlank()) {
          RawQrContentCard(
            rawContent = uiState.rawQrContent.orEmpty(),
            sourceType = uiState.sourceType,
            expanded = showRawQr,
            onToggleExpanded = { showRawQr = !showRawQr },
          )
        }

        Spacer(modifier = Modifier.height(16.dp))
      }
    }
  }

  uiState.dialogMessage?.let { message ->
    AlertDialog(
      onDismissRequest = { viewModel.dismissDialog() },
      icon = {
        Icon(
          imageVector = Icons.Filled.ErrorOutline,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.error,
        )
      },
      title = {
        Text(
          text = stringResource(R.string.error_qr_dialog_title),
          fontWeight = FontWeight.SemiBold,
        )
      },
      text = {
        Text(
          text = message,
          style = MaterialTheme.typography.bodyLarge,
          modifier = Modifier.testTag("error_dialog_message"),
        )
      },
      confirmButton = {
        Button(
          onClick = { viewModel.dismissDialog() },
          modifier = Modifier.heightIn(min = 48.dp).testTag("error_dialog_confirm_button"),
        ) {
          Text(stringResource(R.string.action_confirm))
        }
      },
    )
  }

  if (showPermissionRationaleDialog) {
    AlertDialog(
      onDismissRequest = { showPermissionRationaleDialog = false },
      icon = {
        Icon(
          imageVector = Icons.Outlined.Security,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
        )
      },
      title = { Text(stringResource(R.string.label_permission_camera)) },
      text = { Text(stringResource(R.string.error_camera_permission_denied)) },
      dismissButton = {
        TextButton(
          onClick = { showPermissionRationaleDialog = false },
          modifier = Modifier.heightIn(min = 48.dp),
        ) {
          Text(stringResource(R.string.action_cancel))
        }
      },
      confirmButton = {
        Button(
          onClick = {
            showPermissionRationaleDialog = false
            val intent =
              Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
              }
            runCatching { context.startActivity(intent) }
          },
          modifier = Modifier.heightIn(min = 48.dp).testTag("open_settings_button"),
        ) {
          Text(stringResource(R.string.action_open_settings))
        }
      },
    )
  }

  if (uiState.showCompareSheet) {
    val initialUrl =
      uiState.rawQrContent?.takeIf { it.startsWith("http://") || it.startsWith("https://") }.orEmpty()
    CompareSheetDialog(
      initialUrl = initialUrl,
      onDismiss = { viewModel.dismissCompareSheet() },
      onCompareTextOrUrl = { input -> viewModel.compareWithInput(input) },
      onCompareWebView = { webView -> viewModel.compareWithWebView(webView) },
    )
  }
}

@Composable
private fun ActionHeaderCard(
  isBusy: Boolean,
  stage: ProcessingStage,
  hasCameraPermission: Boolean,
  onTakePhotoClick: () -> Unit,
  onPickPhotoClick: () -> Unit,
  onRequestPermissionClick: () -> Unit,
) {
  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = MaterialTheme.shapes.large,
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Button(
          onClick = onTakePhotoClick,
          enabled = !isBusy,
          shape = MaterialTheme.shapes.medium,
          contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
          modifier =
            Modifier.weight(1.35f).heightIn(min = 52.dp).testTag("take_photo_button"),
        ) {
          if (isBusy) {
            CircularProgressIndicator(
              modifier = Modifier.size(20.dp),
              strokeWidth = 2.dp,
              color = MaterialTheme.colorScheme.onPrimary,
            )
          } else {
            Icon(
              imageVector = Icons.Filled.PhotoCamera,
              contentDescription = stringResource(R.string.cd_camera_icon),
              modifier = Modifier.size(20.dp),
            )
          }
          Spacer(modifier = Modifier.width(8.dp))
          Text(
            text = stringResource(R.string.action_take_photo),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
          )
        }

        OutlinedButton(
          onClick = onPickPhotoClick,
          enabled = !isBusy,
          shape = MaterialTheme.shapes.medium,
          contentPadding = PaddingValues(horizontal = 12.dp, vertical = 14.dp),
          modifier =
            Modifier.weight(1f).heightIn(min = 52.dp).testTag("pick_photo_button"),
        ) {
          Icon(
            imageVector = Icons.Outlined.PhotoLibrary,
            contentDescription = stringResource(R.string.cd_gallery_icon),
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(
            text = stringResource(R.string.action_pick_photo),
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }

      AnimatedVisibility(visible = isBusy) {
        val statusText =
          when (stage) {
            ProcessingStage.SavingPhoto -> stringResource(R.string.status_saving_photo)
            ProcessingStage.ScanningQr -> stringResource(R.string.status_scanning_qr)
            ProcessingStage.FetchingUrl -> stringResource(R.string.status_fetching_url)
            ProcessingStage.Idle -> ""
          }
        Row(
          modifier =
            Modifier.fillMaxWidth()
              .clip(MaterialTheme.shapes.small)
              .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f))
              .padding(horizontal = 12.dp, vertical = 10.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          CircularProgressIndicator(
            modifier = Modifier.size(16.dp),
            strokeWidth = 2.dp,
            color = MaterialTheme.colorScheme.primary,
          )
          Text(
            text = statusText,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
          )
        }
      }

      HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            Icon(
              imageVector = if (hasCameraPermission) Icons.Filled.CheckCircle else Icons.Outlined.Info,
              contentDescription = stringResource(R.string.cd_permission_status),
              tint =
                if (hasCameraPermission) MaterialTheme.colorScheme.secondary
                else MaterialTheme.colorScheme.tertiary,
              modifier = Modifier.size(16.dp),
            )
            Text(
              text =
                "${stringResource(R.string.label_permission_camera)}：" +
                  stringResource(
                    if (hasCameraPermission) R.string.label_permission_granted
                    else R.string.label_permission_denied
                  ),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurface,
              fontWeight = FontWeight.Medium,
            )
          }
          Text(
            text = stringResource(R.string.label_storage_scoped),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }

        if (!hasCameraPermission) {
          TextButton(
            onClick = onRequestPermissionClick,
            modifier = Modifier.heightIn(min = 48.dp).testTag("request_camera_permission_button"),
          ) {
            Text(text = stringResource(R.string.action_retry_permission))
          }
        }
      }
    }
  }
}

@Composable
private fun WarningBannerCard(
  message: String,
  onDismiss: () -> Unit,
) {
  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = MaterialTheme.shapes.medium,
    color = MaterialTheme.colorScheme.errorContainer,
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Icon(
        imageVector = Icons.Filled.ErrorOutline,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onErrorContainer,
        modifier = Modifier.size(20.dp),
      )
      Spacer(modifier = Modifier.width(10.dp))
      Text(
        text = message,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onErrorContainer,
        modifier = Modifier.weight(1f),
      )
      IconButton(onClick = onDismiss) {
        Icon(
          imageVector = Icons.Outlined.Close,
          contentDescription = stringResource(R.string.cd_clear_error),
          tint = MaterialTheme.colorScheme.onErrorContainer,
          modifier = Modifier.size(18.dp),
        )
      }
    }
  }
}

@Composable
private fun PhotoPreviewStatusCard(
  bitmap: android.graphics.Bitmap?,
  savedToGallery: Boolean,
  sourceType: String?,
) {
  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = MaterialTheme.shapes.medium,
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      if (bitmap != null) {
        Image(
          bitmap = bitmap.asImageBitmap(),
          contentDescription = stringResource(R.string.cd_photo_preview),
          contentScale = ContentScale.Crop,
          modifier =
            Modifier.size(64.dp)
              .clip(RoundedCornerShape(10.dp))
              .background(MaterialTheme.colorScheme.surfaceVariant),
        )
      }
      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (savedToGallery) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            Icon(
              imageVector = Icons.Filled.CheckCircle,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.secondary,
              modifier = Modifier.size(16.dp),
            )
            Text(
              text = stringResource(R.string.label_saved_to_gallery),
              style = MaterialTheme.typography.bodyMedium,
              fontWeight = FontWeight.Medium,
              color = MaterialTheme.colorScheme.secondary,
            )
          }
        }
        if (!sourceType.isNullOrBlank()) {
          Surface(
            shape = RoundedCornerShape(6.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
          ) {
            Text(
              text = "数据来源：$sourceType",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onPrimaryContainer,
              modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            )
          }
        }
      }
    }
  }
}

@Composable
private fun AutoCopyStatusCard(
  isAutoCopying: Boolean,
  isAutoCopyFinished: Boolean,
  activeItem: LicenseFieldItem?,
  currentStep: Int,
  totalSteps: Int,
) {
  Card(
    modifier = Modifier.fillMaxWidth().testTag("auto_copy_status_card"),
    shape = MaterialTheme.shapes.medium,
    colors =
      CardDefaults.cardColors(
        containerColor =
          when {
            isAutoCopying -> MaterialTheme.colorScheme.secondaryContainer
            isAutoCopyFinished -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
            else -> MaterialTheme.colorScheme.surface
          }
      ),
    border =
      BorderStroke(
        width = 1.dp,
        color =
          when {
            isAutoCopying -> MaterialTheme.colorScheme.secondary
            isAutoCopyFinished -> MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
            else -> MaterialTheme.colorScheme.outlineVariant
          },
      ),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      if (isAutoCopyFinished && !isAutoCopying) {
        Icon(
          imageVector = Icons.Filled.CheckCircle,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(18.dp),
        )
      }
      Column {
        Text(
          text =
            when {
              isAutoCopying -> stringResource(R.string.label_auto_copy_running)
              isAutoCopyFinished -> stringResource(R.string.label_auto_copy_finished, totalSteps)
              else -> stringResource(R.string.label_auto_copy_manual_hint)
            },
          style = MaterialTheme.typography.titleSmall,
          fontWeight = FontWeight.Bold,
          color =
            if (isAutoCopying) MaterialTheme.colorScheme.onSecondaryContainer
            else MaterialTheme.colorScheme.onSurface,
        )
        if (activeItem != null && isAutoCopying && totalSteps > 0) {
          Text(
            text =
              stringResource(
                R.string.label_auto_copy_step,
                currentStep,
                totalSteps,
                activeItem.label,
              ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.9f),
          )
        }
      }
    }
  }
}

@Composable
private fun FieldItemCard(
  item: LicenseFieldItem,
  isActive: Boolean,
  isCycling: Boolean,
  onCopyClick: () -> Unit,
) {
  Card(
    modifier =
      Modifier.fillMaxWidth()
        .testTag("field_card_${item.orderNumber}")
        .clickable(enabled = !item.isBlank, onClick = onCopyClick),
    shape = MaterialTheme.shapes.medium,
    colors =
      CardDefaults.cardColors(
        containerColor =
          if (isActive) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
          else MaterialTheme.colorScheme.surface
      ),
    border =
      BorderStroke(
        width = if (isActive) 1.5.dp else 1.dp,
        color =
          when {
            isCycling -> MaterialTheme.colorScheme.secondary
            isActive -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.outlineVariant
          },
      ),
  ) {
    Row(
      modifier =
        Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 12.dp, bottom = 12.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Surface(
        shape = CircleShape,
        color =
          when {
            isCycling -> MaterialTheme.colorScheme.secondary
            isActive -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.surfaceVariant
          },
        modifier = Modifier.size(28.dp),
      ) {
        Box(contentAlignment = Alignment.Center) {
          Text(
            text = item.orderNumber.toString(),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            color =
              when {
                isCycling -> MaterialTheme.colorScheme.onSecondary
                isActive -> MaterialTheme.colorScheme.onPrimary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
              },
          )
        }
      }

      Spacer(modifier = Modifier.width(12.dp))

      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Text(
            text = item.label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.Medium,
          )
          if (isActive) {
            Surface(
              shape = RoundedCornerShape(6.dp),
              color =
                if (isCycling) MaterialTheme.colorScheme.secondary
                else MaterialTheme.colorScheme.primary,
            ) {
              Text(
                text = stringResource(R.string.label_active_clipboard),
                style = MaterialTheme.typography.labelSmall,
                color =
                  if (isCycling) MaterialTheme.colorScheme.onSecondary
                  else MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
              )
            }
          }
        }
        Text(
          text = if (item.isBlank) stringResource(R.string.field_empty_value) else item.value,
          style = MaterialTheme.typography.bodyLarge,
          fontWeight = if (item.isBlank) FontWeight.Normal else FontWeight.SemiBold,
          color =
            if (item.isBlank) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
            else MaterialTheme.colorScheme.onSurface,
        )
      }

      IconButton(
        onClick = onCopyClick,
        enabled = !item.isBlank,
        modifier = Modifier.testTag("copy_field_button_${item.orderNumber}"),
      ) {
        Icon(
          imageVector = Icons.Filled.ContentCopy,
          contentDescription = stringResource(R.string.cd_copy_icon),
          tint =
            when {
              item.isBlank -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
              isActive -> MaterialTheme.colorScheme.primary
              else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
          modifier = Modifier.size(20.dp),
        )
      }
    }
  }
}

@Composable
private fun ExpiryDateCard(
  expiryDate: String,
  status: ExpiryCheckStatus,
) {
  val isExpired = status is ExpiryCheckStatus.Expired
  val isValidOrLongTerm =
    status is ExpiryCheckStatus.Valid || status is ExpiryCheckStatus.LongTerm
  val valueText =
    expiryDate.trim().ifBlank { stringResource(R.string.field_empty_value) }

  val statusLabel =
    when (status) {
      is ExpiryCheckStatus.Expired -> stringResource(R.string.field_expiry_expired)
      is ExpiryCheckStatus.Valid -> stringResource(R.string.field_expiry_valid)
      ExpiryCheckStatus.LongTerm -> stringResource(R.string.field_expiry_long_term)
      ExpiryCheckStatus.Unknown,
      ExpiryCheckStatus.Missing -> null
    }

  Card(
    modifier = Modifier.fillMaxWidth().testTag("expiry_date_card"),
    shape = MaterialTheme.shapes.medium,
    colors =
      CardDefaults.cardColors(
        containerColor =
          if (isExpired) MaterialTheme.colorScheme.errorContainer
          else MaterialTheme.colorScheme.surface
      ),
    border =
      BorderStroke(
        width = if (isExpired) 1.5.dp else 1.dp,
        color =
          if (isExpired) MaterialTheme.colorScheme.error
          else MaterialTheme.colorScheme.outlineVariant,
      ),
  ) {
    Row(
      modifier =
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Surface(
        shape = CircleShape,
        color =
          when {
            isExpired -> MaterialTheme.colorScheme.error
            isValidOrLongTerm -> MaterialTheme.colorScheme.secondaryContainer
            else -> MaterialTheme.colorScheme.surfaceVariant
          },
        modifier = Modifier.size(28.dp),
      ) {
        Box(contentAlignment = Alignment.Center) {
          Icon(
            imageVector =
              when {
                isExpired -> Icons.Filled.ErrorOutline
                isValidOrLongTerm -> Icons.Filled.CheckCircle
                else -> Icons.Outlined.Info
              },
            contentDescription = null,
            tint =
              when {
                isExpired -> MaterialTheme.colorScheme.onError
                isValidOrLongTerm -> MaterialTheme.colorScheme.secondary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
              },
            modifier = Modifier.size(16.dp),
          )
        }
      }

      Spacer(modifier = Modifier.width(12.dp))

      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Text(
            text = stringResource(R.string.field_expiry_date),
            style = MaterialTheme.typography.labelMedium,
            color =
              if (isExpired) MaterialTheme.colorScheme.error
              else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.Medium,
          )
          Surface(
            shape = RoundedCornerShape(6.dp),
            color =
              if (isExpired) MaterialTheme.colorScheme.error.copy(alpha = 0.14f)
              else MaterialTheme.colorScheme.surfaceVariant,
          ) {
            Text(
              text = stringResource(R.string.field_expiry_no_copy),
              style = MaterialTheme.typography.labelSmall,
              color =
                if (isExpired) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            )
          }
        }
        Text(
          text = valueText,
          style = MaterialTheme.typography.bodyLarge,
          fontWeight =
            when {
              isExpired -> FontWeight.Bold
              expiryDate.isNotBlank() -> FontWeight.SemiBold
              else -> FontWeight.Normal
            },
          color =
            when {
              isExpired -> MaterialTheme.colorScheme.error
              expiryDate.isBlank() -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
              else -> MaterialTheme.colorScheme.onSurface
            },
        )
      }

      if (statusLabel != null) {
        Spacer(modifier = Modifier.width(8.dp))
        Surface(
          shape = RoundedCornerShape(8.dp),
          color =
            when {
              isExpired -> MaterialTheme.colorScheme.error
              isValidOrLongTerm -> MaterialTheme.colorScheme.secondaryContainer
              else -> MaterialTheme.colorScheme.surfaceVariant
            },
          modifier = Modifier.testTag("expiry_date_status"),
        ) {
          Text(
            text = statusLabel,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            color =
              when {
                isExpired -> MaterialTheme.colorScheme.onError
                isValidOrLongTerm -> MaterialTheme.colorScheme.onSecondaryContainer
                else -> MaterialTheme.colorScheme.onSurfaceVariant
              },
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
          )
        }
      }
    }
  }
}

@Composable
private fun CertificateStatusCard(
  certificateStatus: String,
  status: CertificateCheckStatus,
) {
  val isAbnormal = status is CertificateCheckStatus.Abnormal
  val isNormal = status is CertificateCheckStatus.Normal
  val valueText =
    certificateStatus.trim().ifBlank { stringResource(R.string.field_empty_value) }

  val statusLabel =
    when (status) {
      is CertificateCheckStatus.Abnormal -> stringResource(R.string.field_cert_status_abnormal)
      is CertificateCheckStatus.Normal -> stringResource(R.string.field_cert_status_normal)
      is CertificateCheckStatus.Other,
      CertificateCheckStatus.Missing -> null
    }

  Card(
    modifier = Modifier.fillMaxWidth().testTag("certificate_status_card"),
    shape = MaterialTheme.shapes.medium,
    colors =
      CardDefaults.cardColors(
        containerColor =
          if (isAbnormal) MaterialTheme.colorScheme.errorContainer
          else MaterialTheme.colorScheme.surface
      ),
    border =
      BorderStroke(
        width = if (isAbnormal) 1.5.dp else 1.dp,
        color =
          if (isAbnormal) MaterialTheme.colorScheme.error
          else MaterialTheme.colorScheme.outlineVariant,
      ),
  ) {
    Row(
      modifier =
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Surface(
        shape = CircleShape,
        color =
          when {
            isAbnormal -> MaterialTheme.colorScheme.error
            isNormal -> MaterialTheme.colorScheme.secondaryContainer
            else -> MaterialTheme.colorScheme.surfaceVariant
          },
        modifier = Modifier.size(28.dp),
      ) {
        Box(contentAlignment = Alignment.Center) {
          Icon(
            imageVector =
              when {
                isAbnormal -> Icons.Filled.ErrorOutline
                isNormal -> Icons.Filled.CheckCircle
                else -> Icons.Outlined.Info
              },
            contentDescription = null,
            tint =
              when {
                isAbnormal -> MaterialTheme.colorScheme.onError
                isNormal -> MaterialTheme.colorScheme.secondary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
              },
            modifier = Modifier.size(16.dp),
          )
        }
      }

      Spacer(modifier = Modifier.width(12.dp))

      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Text(
            text = stringResource(R.string.field_certificate_status),
            style = MaterialTheme.typography.labelMedium,
            color =
              if (isAbnormal) MaterialTheme.colorScheme.error
              else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.Medium,
          )
          Surface(
            shape = RoundedCornerShape(6.dp),
            color =
              if (isAbnormal) MaterialTheme.colorScheme.error.copy(alpha = 0.14f)
              else MaterialTheme.colorScheme.surfaceVariant,
          ) {
            Text(
              text = stringResource(R.string.field_expiry_no_copy),
              style = MaterialTheme.typography.labelSmall,
              color =
                if (isAbnormal) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            )
          }
        }
        Text(
          text = valueText,
          style = MaterialTheme.typography.bodyLarge,
          fontWeight =
            when {
              isAbnormal -> FontWeight.Bold
              certificateStatus.isNotBlank() -> FontWeight.SemiBold
              else -> FontWeight.Normal
            },
          color =
            when {
              isAbnormal -> MaterialTheme.colorScheme.error
              certificateStatus.isBlank() ->
                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
              else -> MaterialTheme.colorScheme.onSurface
            },
        )
      }

      if (statusLabel != null) {
        Spacer(modifier = Modifier.width(8.dp))
        Surface(
          shape = RoundedCornerShape(8.dp),
          color =
            when {
              isAbnormal -> MaterialTheme.colorScheme.error
              isNormal -> MaterialTheme.colorScheme.secondaryContainer
              else -> MaterialTheme.colorScheme.surfaceVariant
            },
          modifier = Modifier.testTag("certificate_status_badge"),
        ) {
          Text(
            text = statusLabel,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            color =
              when {
                isAbnormal -> MaterialTheme.colorScheme.onError
                isNormal -> MaterialTheme.colorScheme.onSecondaryContainer
                else -> MaterialTheme.colorScheme.onSurfaceVariant
              },
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
          )
        }
      }
    }
  }
}

@Composable
private fun EmptyGuideCard() {
  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = MaterialTheme.shapes.large,
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 32.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = Modifier.size(64.dp),
      ) {
        Box(contentAlignment = Alignment.Center) {
          Icon(
            imageVector = Icons.Filled.QrCode2,
            contentDescription = stringResource(R.string.cd_qr_icon),
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(34.dp),
          )
        }
      }
      Text(
        text = stringResource(R.string.label_empty_state_title),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface,
      )
      Text(
        text = stringResource(R.string.label_empty_state_desc),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@Composable
private fun RawQrContentCard(
  rawContent: String,
  sourceType: String?,
  expanded: Boolean,
  onToggleExpanded: () -> Unit,
) {
  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = MaterialTheme.shapes.medium,
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Column(modifier = Modifier.fillMaxWidth()) {
      Row(
        modifier =
          Modifier.fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(onClick = onToggleExpanded)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(
          text =
            if (!sourceType.isNullOrBlank()) {
              "${stringResource(R.string.label_qr_raw_title)}（$sourceType）"
            } else {
              stringResource(R.string.label_qr_raw_title)
            },
          style = MaterialTheme.typography.labelLarge,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Icon(
          imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      AnimatedVisibility(visible = expanded) {
        Column {
          HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
          Text(
            text = rawContent,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.fillMaxWidth().padding(14.dp),
          )
        }
      }
    }
  }
}
