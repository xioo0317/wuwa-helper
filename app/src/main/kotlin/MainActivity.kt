package com.wuwa.helper

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ResultReceiver
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.NonNull
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.wuwa.helper.core.IPinCryptoService
import com.wuwa.helper.ui.theme.ComposeEmptyActivityTheme
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : ComponentActivity() {

    // 与 WuwaCryptoModule 保持一致
    private val actionBindCrypto = "com.wuwa.helper.ACTION_BIND_CRYPTO"
    private val extraToken = "token"
    private val extraReceiver = "receiver"
    private val extraBinder = "binder"
    private val prefControlToken = "control_token"
    private val prefGroup = "wuwa_secure"
    private val systemUiPackage = "com.android.systemui"
    private val cryptoTimeoutMs = 5000L

    private val mainHandler = Handler(Looper.getMainLooper())

    private var xposedService: XposedService? = null
    private var cryptoService: IPinCryptoService? = null
    private var controlToken: String? = null

    // Compose 状态：由 Activity 持有，通过 mutableStateOf 驱动 UI
    private val frameworkReady = mutableStateOf(false)
    private val strengthLabel = mutableStateOf("未知")
    private val hasCipher = mutableStateOf(false)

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

        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            requestStorage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

        XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
            override fun onServiceBind(@NonNull service: XposedService) {
                xposedService = service
                runOnUiThread {
                    frameworkReady.value = true
                    ensureControlToken()
                    refreshCipherState()
                    requestCryptoService()
                }
            }

            override fun onServiceDied(@NonNull service: XposedService) {
                if (xposedService === service) {
                    xposedService = null
                    cryptoService = null
                    runOnUiThread { frameworkReady.value = false }
                }
            }
        })

        setContent {
            ComposeEmptyActivityTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    MainScreen(
                        modifier = Modifier.padding(innerPadding),
                        frameworkReady = frameworkReady.value,
                        strengthLabel = strengthLabel.value,
                        hasCipher = hasCipher.value,
                        onEncrypt = { pin -> encryptPin(pin) },
                        onDecrypt = { decryptPin() },
                        onClear = { clearSavedPin() },
                        onCapture = { captureAndSave() }
                    )
                }
            }
        }
    }

    private fun securePrefs() = xposedService?.getRemotePreferences(prefGroup)

    /** 生成/读取 control_token，存入与 SystemUI 共享的 RemotePreferences。 */
    private fun ensureControlToken(): String? {
        val prefs = securePrefs() ?: return null
        var token = prefs.getString(prefControlToken, null)
        if (token.isNullOrEmpty()) {
            token = UUID.randomUUID().toString()
            prefs.edit().putString(prefControlToken, token).commit()
        }
        controlToken = token
        return token
    }

    /** 通过握手广播获取 SystemUI 注入进程的 AIDL Binder。 */
    private fun requestCryptoService() {
        val token = controlToken ?: return
        val done = AtomicBoolean(false)
        val receiver = object : ResultReceiver(mainHandler) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                if (!done.compareAndSet(false, true)) return
                val binder: IBinder? = resultData?.getBinder(extraBinder)
                cryptoService = binder?.let { IPinCryptoService.Stub.asInterface(it) }
                if (cryptoService != null) {
                    queryStrength()
                }
            }
        }
        val intent = Intent(actionBindCrypto).apply {
            `package` = systemUiPackage
            putExtra(extraToken, token)
            putExtra(extraReceiver, receiver)
        }
        sendBroadcast(intent)
        mainHandler.postDelayed({
            if (done.compareAndSet(false, true)) {
                cryptoService = null
            }
        }, cryptoTimeoutMs)
    }

    /** 查询当前密钥实际安全级别（TEE / StrongBox），更新 UI。 */
    private fun queryStrength() {
        val svc = cryptoService ?: return
        val token = controlToken ?: return
        Thread {
            try {
                val label = svc.keyStrength(token)
                runOnUiThread { strengthLabel.value = label ?: "未知" }
            } catch (e: Exception) {
                runOnUiThread { strengthLabel.value = "查询失败" }
            }
        }.start()
    }

    private fun refreshCipherState() {
        hasCipher.value = securePrefs()?.getString("pin_cipher", null)?.isNotEmpty() == true
    }

    /**
     * 删除本机保存的密码密文。
     *
     * 密文存在 LSPosed 的 RemotePreferences（"wuwa_secure"），不在应用自身数据目录，
     * 卸载 APK 不会清除；control_token 保留以维持 AIDL 握手鉴权。
     * AndroidKeyStore 中的密钥归属 SystemUI UID，本进程无权限删除，故只清密文——
     * 密文删除后原密码即不可恢复。
     */
    private fun clearSavedPin(): String {
        val prefs = securePrefs() ?: return "删除失败：LSPosed 模块未就绪"
        return try {
            val existed = prefs.getString("pin_cipher", null)?.isNotEmpty() == true
            prefs.edit().remove("pin_cipher").commit()
            refreshCipherState()
            if (existed) {
                "已删除本机保存的密文，原密码不可恢复。\n" +
                        "注：SystemUI Keystore 中的密钥不会删除（应用无权限），但已无密文可解。"
            } else {
                "本机没有保存的密文。"
            }
        } catch (e: Exception) {
            "删除失败：${e.message ?: "未知错误"}"
        }
    }

    /** 加密：明文经 AIDL 传到 SystemUI 加密，密文存 RemotePreferences。返回（安全级别, 密文或错误）。 */
    private fun encryptPin(pin: String): Pair<String, String> {
        if (pin.isEmpty()) return "错误" to "密码不能为空"
        val svc = cryptoService ?: return "未就绪" to "LSPosed 模块未激活或 SystemUI 未注入，请检查模块作用域"
        val token = controlToken ?: return "未就绪" to "控制令牌未初始化"
        return try {
            val cipher = svc.encryptPin(token, pin)
            if (cipher.isNullOrEmpty()) return "加密失败" to "加密返回为空"
            securePrefs()?.edit()?.putString("pin_cipher", cipher)?.commit()
            hasCipher.value = true
            val label = try { svc.keyStrength(token) } catch (e: Exception) { strengthLabel.value }
            val safeLabel: String = label ?: "未知"
            strengthLabel.value = safeLabel
            Pair(safeLabel, cipher)
        } catch (e: Exception) {
            "加密失败" to (e.message ?: "未知错误")
        }
    }

    /** 解密：密文经 AIDL 传到 SystemUI 解密，明文仅内存返回用于弹窗。 */
    private fun decryptPin(): String {
        val cipher = securePrefs()?.getString("pin_cipher", null)
        if (cipher.isNullOrEmpty()) return "尚未保存加密密码，请先输入数字并加密"
        val svc = cryptoService ?: return "LSPosed 模块未就绪，无法解密"
        val token = controlToken ?: return "控制令牌未初始化"
        return try {
            val plain = svc.decryptPin(token, cipher)
            if (plain.isNullOrEmpty()) "解密失败：密文无效或密钥已变更" else plain
        } catch (e: Exception) {
            "解密失败：${e.message}"
        }
    }

    /** 抓取语义树并导出（调试用，保持不动）。 */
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
fun MainScreen(
    modifier: Modifier = Modifier,
    frameworkReady: Boolean,
    strengthLabel: String,
    hasCipher: Boolean,
    onEncrypt: (String) -> Pair<String, String>,
    onDecrypt: () -> String,
    onClear: () -> String,
    onCapture: () -> Unit
) {
    var pin by remember { mutableStateOf("") }
    var dialogTitle by remember { mutableStateOf("") }
    var dialogBody by remember { mutableStateOf("") }
    var showDialog by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }

    Column(
        modifier = modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("本地密码加密（AES-256-GCM / SystemUI Keystore）")
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = if (frameworkReady) "模块已激活" else "模块未激活：请在 LSPosed 中启用并勾选「系统界面」后重启",
            color = if (frameworkReady) androidx.compose.ui.graphics.Color(0xFF2E7D32)
                    else androidx.compose.ui.graphics.Color(0xFFC62828)
        )

        Spacer(modifier = Modifier.height(12.dp))

        OutlinedTextField(
            value = pin,
            onValueChange = { pin = it },
            label = { Text("输入数字密码") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(modifier = Modifier.height(12.dp))

        Button(
            onClick = {
                val (label, detail) = onEncrypt(pin)
                dialogTitle = label
                dialogBody = when (label) {
                    "错误", "加密失败", "未就绪" -> detail
                    else -> "加密方式：$label\n密文已保存到本地（密钥归属 SystemUI）。"
                }
                showDialog = true
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = frameworkReady
        ) {
            Text("加密保存")
        }

        Spacer(modifier = Modifier.height(8.dp))

        Button(
            onClick = {
                dialogTitle = "解密结果"
                dialogBody = onDecrypt()
                showDialog = true
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = frameworkReady && hasCipher
        ) {
            Text("解密查看密码")
        }

        Spacer(modifier = Modifier.height(8.dp))

        Button(
            onClick = { confirmClear = true },
            modifier = Modifier.fillMaxWidth(),
            enabled = frameworkReady && hasCipher
        ) {
            Text("删除本机保存")
        }

        Spacer(modifier = Modifier.height(8.dp))

        Text(text = "当前加密方式：$strengthLabel")

        Spacer(modifier = Modifier.height(24.dp))
        HorizontalDivider()
        Spacer(modifier = Modifier.height(24.dp))

        Button(onClick = onCapture, modifier = Modifier.fillMaxWidth()) {
            Text("抓取语义树并导出到内部存储")
        }
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "需先启用无障碍服务，导出文件位于 Download/WuwaHelper",
            modifier = Modifier.padding(horizontal = 24.dp)
        )
    }

    if (showDialog) {
        AlertDialog(
            onDismissRequest = { showDialog = false },
            title = { Text(dialogTitle) },
            text = { Text(dialogBody) },
            confirmButton = {
                TextButton(onClick = { showDialog = false }) { Text("确定") }
            }
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("删除本机保存的密码？") },
            text = { Text("将删除本地保存的密文，删除后无法恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    dialogTitle = "删除本机保存"
                    dialogBody = onClear()
                    pin = ""
                    showDialog = true
                }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("取消") }
            }
        )
    }
}
