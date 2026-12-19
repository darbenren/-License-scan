package com.example.ui

import android.annotation.SuppressLint
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CompareArrows
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.R
import com.example.model.LicenseComparisonResult

@Composable
fun FloatingOverlayControlCard(
  isOverlayRunning: Boolean,
  isAccessibilityEnabled: Boolean,
  isComparing: Boolean,
  overlayStatus: String?,
  hasBaselineFields: Boolean,
  onToggleOverlay: () -> Unit,
  onEnableAccessibility: () -> Unit,
  onOpenCompare: () -> Unit,
  onResetState: () -> Unit,
) {
  Card(
    modifier = Modifier.fillMaxWidth().testTag("floating_overlay_card"),
    shape = MaterialTheme.shapes.large,
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    border =
      BorderStroke(
        width = 1.dp,
        color =
          if (isOverlayRunning) MaterialTheme.colorScheme.secondary
          else MaterialTheme.colorScheme.outlineVariant,
      ),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          modifier = Modifier.weight(1f),
        ) {
          Surface(
            shape = CircleShape,
            color =
              if (isOverlayRunning) MaterialTheme.colorScheme.secondaryContainer
              else MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier.size(32.dp),
          ) {
            Box(contentAlignment = Alignment.Center) {
              Icon(
                imageVector = Icons.Filled.Layers,
                contentDescription = null,
                tint =
                  if (isOverlayRunning) MaterialTheme.colorScheme.secondary
                  else MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
              )
            }
          }
          Text(
            text = stringResource(R.string.overlay_card_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
          )
        }
        Surface(
          shape = RoundedCornerShape(6.dp),
          color =
            if (isOverlayRunning) MaterialTheme.colorScheme.secondaryContainer
            else MaterialTheme.colorScheme.surfaceVariant,
        ) {
          Text(
            text =
              stringResource(
                if (isOverlayRunning) R.string.overlay_card_running
                else R.string.overlay_card_stopped
              ),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color =
              if (isOverlayRunning) MaterialTheme.colorScheme.onSecondaryContainer
              else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
          )
        }
      }

      Text(
        text = stringResource(R.string.overlay_card_desc),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )

      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          modifier = Modifier.weight(1f),
        ) {
          Icon(
            imageVector =
              if (isAccessibilityEnabled) Icons.Filled.CheckCircle
              else Icons.Filled.ErrorOutline,
            contentDescription = null,
            tint =
              if (isAccessibilityEnabled) MaterialTheme.colorScheme.secondary
              else MaterialTheme.colorScheme.tertiary,
            modifier = Modifier.size(16.dp),
          )
          Text(
            text =
              stringResource(
                if (isAccessibilityEnabled) R.string.overlay_accessibility_enabled
                else R.string.overlay_accessibility_disabled
              ),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
            fontWeight = FontWeight.Medium,
          )
        }
        if (!isAccessibilityEnabled) {
          TextButton(
            onClick = onEnableAccessibility,
            modifier =
              Modifier.heightIn(min = 48.dp).testTag("enable_accessibility_button"),
          ) {
            Text(
              text = stringResource(R.string.action_enable_accessibility),
              style = MaterialTheme.typography.labelMedium,
            )
          }
        }
      }

      if (!overlayStatus.isNullOrBlank()) {
        Text(
          text = overlayStatus,
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.primary,
          modifier =
            Modifier.fillMaxWidth()
              .clip(RoundedCornerShape(6.dp))
              .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f))
              .padding(horizontal = 10.dp, vertical = 6.dp),
        )
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Button(
          onClick = onToggleOverlay,
          colors =
            if (isOverlayRunning) {
              ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
              )
            } else {
              ButtonDefaults.buttonColors()
            },
          contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
          modifier = Modifier.weight(1.1f).heightIn(min = 48.dp).testTag("toggle_overlay_button"),
        ) {
          Text(
            text =
              stringResource(
                if (isOverlayRunning) R.string.action_stop_overlay
                else R.string.action_start_overlay
              ),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
          )
        }

        OutlinedButton(
          onClick = onOpenCompare,
          enabled = hasBaselineFields && !isComparing,
          contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
          modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("open_compare_sheet_button"),
        ) {
          if (isComparing) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
          } else {
            Icon(
              imageVector = Icons.Filled.CompareArrows,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
            )
          }
          Spacer(modifier = Modifier.width(4.dp))
          Text(
            text = stringResource(R.string.action_open_compare),
            style = MaterialTheme.typography.labelLarge,
          )
        }
      }

      TextButton(
        onClick = onResetState,
        enabled = hasBaselineFields || !overlayStatus.isNullOrBlank(),
        modifier =
          Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("reset_overlay_state_button"),
      ) {
        Text(
          text = stringResource(R.string.action_reset_overlay_state),
          style = MaterialTheme.typography.labelLarge,
        )
      }
    }
  }
}

@Composable
fun ComparisonResultCard(
  result: LicenseComparisonResult,
  onDismiss: () -> Unit,
) {
  val hasDiff = !result.isConsistent
  Card(
    modifier = Modifier.fillMaxWidth().testTag("comparison_result_card"),
    shape = MaterialTheme.shapes.medium,
    colors =
      CardDefaults.cardColors(
        containerColor =
          if (hasDiff) MaterialTheme.colorScheme.errorContainer
          else MaterialTheme.colorScheme.secondaryContainer
      ),
    border =
      BorderStroke(
        width = if (hasDiff) 1.5.dp else 1.dp,
        color =
          if (hasDiff) MaterialTheme.colorScheme.error
          else MaterialTheme.colorScheme.secondary,
      ),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 12.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Icon(
          imageVector = if (hasDiff) Icons.Filled.ErrorOutline else Icons.Filled.CheckCircle,
          contentDescription = null,
          tint =
            if (hasDiff) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.secondary,
          modifier = Modifier.size(20.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text =
              if (hasDiff) stringResource(R.string.compare_diff_title, result.diffs.size)
              else stringResource(R.string.compare_consistent_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            color =
              if (hasDiff) MaterialTheme.colorScheme.error
              else MaterialTheme.colorScheme.onSecondaryContainer,
          )
          Text(
            text = "对比来源：${result.sourceLabel}",
            style = MaterialTheme.typography.labelSmall,
            color =
              if (hasDiff) MaterialTheme.colorScheme.onErrorContainer
              else MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f),
          )
        }
        IconButton(onClick = onDismiss) {
          Icon(
            imageVector = Icons.Outlined.Close,
            contentDescription = stringResource(R.string.cd_clear_error),
            tint =
              if (hasDiff) MaterialTheme.colorScheme.onErrorContainer
              else MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.size(18.dp),
          )
        }
      }

      if (!hasDiff) {
        Text(
          text = stringResource(R.string.compare_consistent_desc),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSecondaryContainer,
          modifier = Modifier.padding(end = 8.dp),
        )
      } else {
        Text(
          text = stringResource(R.string.compare_diff_copied_hint),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onErrorContainer,
          modifier = Modifier.padding(end = 8.dp),
        )
        HorizontalDivider(
          color = MaterialTheme.colorScheme.error.copy(alpha = 0.25f),
          modifier = Modifier.padding(end = 8.dp, top = 2.dp, bottom = 2.dp),
        )
        result.diffs.forEach { diff ->
          Column(
            modifier =
              Modifier.fillMaxWidth()
                .padding(end = 8.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.72f))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
          ) {
            Text(
              text =
                if (diff.isVerificationOnly) "${diff.label}（仅核验不复制）"
                else diff.label,
              style = MaterialTheme.typography.labelMedium,
              fontWeight = FontWeight.Bold,
              color = MaterialTheme.colorScheme.error,
            )
            Text(
              text = "上按钮：${diff.topValue.ifBlank { "无" }}",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
              text = "下按钮：${diff.bottomValue.ifBlank { "无" }}",
              style = MaterialTheme.typography.bodySmall,
              fontWeight = FontWeight.SemiBold,
              color = MaterialTheme.colorScheme.error,
            )
          }
        }
      }
    }
  }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun CompareSheetDialog(
  initialUrl: String,
  onDismiss: () -> Unit,
  onCompareTextOrUrl: (String) -> Unit,
  onCompareWebView: (WebView) -> Unit,
) {
  var selectedTab by remember { mutableIntStateOf(0) }
  var pasteInput by remember { mutableStateOf("") }
  var browserUrl by remember { mutableStateOf(initialUrl) }
  val context = LocalContext.current

  val webView = remember {
    WebView(context).apply {
      settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        defaultTextEncodingName = "UTF-8"
        allowFileAccess = false
        allowContentAccess = false
      }
      webViewClient =
        object : WebViewClient() {
          override fun shouldOverrideUrlLoading(
            view: WebView?,
            request: WebResourceRequest?,
          ): Boolean {
            val scheme = request?.url?.scheme?.lowercase()
            return scheme != "http" && scheme != "https"
          }
        }
      if (initialUrl.startsWith("http://") || initialUrl.startsWith("https://")) {
        loadUrl(initialUrl)
      }
    }
  }

  DisposableEffect(webView) {
    onDispose {
      runCatching {
        webView.stopLoading()
        webView.loadUrl("about:blank")
        webView.destroy()
      }
    }
  }

  AlertDialog(
    onDismissRequest = onDismiss,
    title = {
      Text(
        text = stringResource(R.string.compare_dialog_title),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Bold,
      )
    },
    text = {
      Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        PrimaryTabRow(selectedTabIndex = selectedTab) {
          Tab(
            selected = selectedTab == 0,
            onClick = { selectedTab = 0 },
            text = {
              Text(
                text = stringResource(R.string.compare_tab_paste),
                style = MaterialTheme.typography.labelMedium,
              )
            },
          )
          Tab(
            selected = selectedTab == 1,
            onClick = { selectedTab = 1 },
            text = {
              Text(
                text = stringResource(R.string.compare_tab_browser),
                style = MaterialTheme.typography.labelMedium,
              )
            },
          )
        }

        if (selectedTab == 0) {
          OutlinedTextField(
            value = pasteInput,
            onValueChange = { pasteInput = it },
            placeholder = { Text(stringResource(R.string.compare_paste_hint)) },
            minLines = 4,
            maxLines = 8,
            modifier = Modifier.fillMaxWidth().testTag("compare_paste_input"),
          )
        } else {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            OutlinedTextField(
              value = browserUrl,
              onValueChange = { browserUrl = it },
              placeholder = { Text(stringResource(R.string.compare_url_hint)) },
              singleLine = true,
              modifier = Modifier.weight(1f).testTag("compare_browser_url_input"),
            )
            OutlinedButton(
              onClick = {
                val target = browserUrl.trim()
                if (target.startsWith("http://") || target.startsWith("https://")) {
                  webView.loadUrl(target)
                }
              },
              contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
              modifier = Modifier.heightIn(min = 48.dp),
            ) {
              Text(
                text = stringResource(R.string.action_load_url),
                style = MaterialTheme.typography.labelSmall,
              )
            }
          }
          Surface(
            modifier = Modifier.fillMaxWidth().height(260.dp),
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
          ) {
            AndroidView(factory = { webView }, modifier = Modifier.fillMaxWidth().height(260.dp))
          }
        }
      }
    },
    dismissButton = {
      TextButton(
        onClick = onDismiss,
        modifier = Modifier.heightIn(min = 48.dp),
      ) {
        Text(stringResource(R.string.action_cancel))
      }
    },
    confirmButton = {
      Button(
        onClick = {
          if (selectedTab == 0) {
            if (pasteInput.isNotBlank()) {
              onCompareTextOrUrl(pasteInput.trim())
            }
          } else {
            onCompareWebView(webView)
          }
        },
        enabled = if (selectedTab == 0) pasteInput.isNotBlank() else true,
        modifier = Modifier.heightIn(min = 48.dp).testTag("confirm_compare_button"),
      ) {
        Text(stringResource(R.string.action_extract_compare))
      }
    },
  )
}
