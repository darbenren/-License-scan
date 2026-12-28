package com.example.overlay

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * Transparent helper activity launched strictly on Android 10 (API 29) when the user taps
 * the floating overlay's top button without an active reusable MediaProjection session.
 */
class MediaProjectionPermissionActivity : ComponentActivity() {

  private val captureLauncher =
    registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
      val data = result.data
      if (result.resultCode == Activity.RESULT_OK && data != null) {
        FloatingOverlayService.deliverMediaProjectionPermission(this, result.resultCode, data)
      } else {
        Toast.makeText(this, "已取消单次截屏授权", Toast.LENGTH_SHORT).show()
      }
      finish()
      overridePendingTransition(0, 0)
    }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    runCatching { captureLauncher.launch(manager.createScreenCaptureIntent()) }
      .onFailure {
        Toast.makeText(this, "无法发起屏幕截取授权，请长按上按钮开摄像头", Toast.LENGTH_SHORT).show()
        finish()
        overridePendingTransition(0, 0)
      }
  }

  companion object {
    fun launch(context: Context) {
      val intent =
        Intent(context, MediaProjectionPermissionActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
      context.startActivity(intent)
    }
  }
}
