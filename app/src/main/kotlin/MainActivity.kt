package com.wuwa.helper

import android.Manifest
import android.content.ContentValues
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.wuwa.helper.ui.theme.ComposeEmptyActivityTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {

    private val requestStorage = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(this, "未授予存储权限，导出可能失败", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Android 9 及以下写公共存储需要运行时权限；更高版本用 MediaStore 无需权限
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            requestStorage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

        setContent {
            ComposeEmptyActivityTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    CaptureScreen(
                        modifier = Modifier.padding(innerPadding),
                        onCapture = { captureAndSave() }
                    )
                }
            }
        }
    }

    /** 抓取语义树并通过 MediaStore 写入公共 Downloads/WuwaHelper 目录。 */
    private fun captureAndSave() {
        val service = WuwaAccessibilityService.instance
        if (service == null) {
            Toast.makeText(this, "无障碍服务未启用，请先在系统设置中开启", Toast.LENGTH_SHORT).show()
            return
        }

        val text = service.captureTreeText()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val fileName = "wuwa_a11y_tree_$stamp.txt"
        val subDir = "${Environment.DIRECTORY_DOWNLOADS}/WuwaHelper"

        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Downloads.RELATIVE_PATH, subDir)
            }
        }

        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        if (uri == null) {
            Toast.makeText(this, "导出失败：无法创建文件", Toast.LENGTH_SHORT).show()
            return
        }

        val ok = try {
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
            } != null
        } catch (e: Exception) {
            false
        }

        val msg = if (ok) "已导出到 Download/WuwaHelper/$fileName" else "导出失败：无法写入文件"
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }
}

@Composable
fun CaptureScreen(modifier: Modifier = Modifier, onCapture: () -> Unit) {
    Column(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Button(onClick = onCapture) {
            Text("抓取语义树并导出到内部存储")
        }
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "需先启用无障碍服务，导出文件位于 Download/WuwaHelper",
            modifier = Modifier.padding(horizontal = 24.dp)
        )
    }
}
