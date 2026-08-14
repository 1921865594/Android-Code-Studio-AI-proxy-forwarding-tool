package com.aizhuanfa.ai

import android.Manifest
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.aizhuanfa.ai.service.ProxyService
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {
    companion object {
        const val ACTION_LOG_UPDATE = "com.aizhuanfa.ai.LOG_UPDATE"
        private const val REQUEST_CODE_NOTIFICATION = 100
    }

    // 主界面控件
    private lateinit var etTargetApi: TextInputEditText
    private lateinit var etApiKey: TextInputEditText
    private lateinit var etModelName: TextInputEditText
    private lateinit var etRealModel: TextInputEditText
    private lateinit var etProxyAddress: TextInputEditText
    private lateinit var btnExecute: Button
    private lateinit var btnStop: Button
    private lateinit var btnCopyProxyAddress: Button
    private lateinit var btnSettings: ImageButton

    // 对话框中的控件（可空，对话框关闭时置 null）
    private var dialogLog: TextView? = null
    private var tvRootStatus: TextView? = null
    private var tvFileAccessStatus: TextView? = null
    private var tvBackgroundStatus: TextView? = null
    private var tvLockScreenStatus: TextView? = null
    private var tvNotificationStatus: TextView? = null

    private var settingsDialog: AlertDialog? = null
    private var isServiceRunning = false

    // 日志缓存（只保留本次运行日志）
    private val logBuffer = StringBuilder()

    // ---------- 权限检查相关 ----------
    // 阶段索引：0-存储, 1-电池优化, 2-通知, 3-悬浮窗, 4-完成
    private var permissionCheckIndex = 0
    // 是否正在等待用户从设置页返回（防止重复跳转）
    private var isWaitingForPermissionResult = false
    // 记录等待设置页返回的权限索引，-1 表示没有等待中的设置页
    private var pendingSettingsPermissionIndex = -1
    // Activity 是否已进入过后台（用于区分首次启动的 onResume 与从设置页返回的 onResume）
    private var hasStopped = false
    // 刚处理完权限请求结果（通知权限弹窗），让 onResume 跳过本次检查
    private var justHandledPermissionResult = false

    private val logReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_LOG_UPDATE) {
                appendLog(intent.getStringExtra("log") ?: "")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // ====== 修改点 1：清除历史日志文件 ======
        lifecycleScope.launch(Dispatchers.IO) {
            val logFile = File(getExternalFilesDir(null) ?: filesDir, "logs/proxy.log")
            try {
                if (logFile.exists()) {
                    logFile.writeText("") // 清空文件，只保留本次运行日志
                }
            } catch (_: Exception) {
                // 忽略写入异常
            }
        }
        // ====== 修改点 2：清空内存日志缓存 ======
        logBuffer.clear()

        initViews()
        loadConfig()
        registerLogReceiver()
        setupListeners()
        // ====== 修改点 3：启动自动权限检查 ======
        permissionCheckIndex = 0
        continuePermissionCheck()

        // 检查服务状态
        checkServiceState()
    }

    override fun onResume() {
        super.onResume()
        // 刚处理完权限请求结果（通知权限弹窗），已在 onRequestPermissionsResult 中继续检查
        if (justHandledPermissionResult) {
            justHandledPermissionResult = false
            return
        }
        // 首次启动（onCreate 之后）的 onResume，onCreate 已调用过 continuePermissionCheck
        if (!hasStopped) return

        hasStopped = false
        // 从后台返回（可能是从设置页返回）
        if (isWaitingForPermissionResult) {
            isWaitingForPermissionResult = false
            // 跳过当前等待中的权限，避免再次跳转同一设置页形成循环
            if (pendingSettingsPermissionIndex >= 0) {
                permissionCheckIndex = pendingSettingsPermissionIndex + 1
                pendingSettingsPermissionIndex = -1
            }
        }
        continuePermissionCheck()
    }

    override fun onStop() {
        hasStopped = true
        super.onStop()
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(logReceiver)
        } catch (_: Exception) {
        }
        settingsDialog?.dismiss()
        super.onDestroy()
    }

    private fun registerLogReceiver() {
        val filter = IntentFilter(ACTION_LOG_UPDATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(logReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(logReceiver, filter)
        }
    }

    private fun initViews() {
        etTargetApi = findViewById(R.id.etTargetApi)
        etApiKey = findViewById(R.id.etApiKey)
        etModelName = findViewById(R.id.etModelName)
        etRealModel = findViewById(R.id.etRealModel)
        etProxyAddress = findViewById(R.id.etProxyAddress)
        btnExecute = findViewById(R.id.btnExecute)
        btnStop = findViewById(R.id.btnStop)
        btnCopyProxyAddress = findViewById(R.id.btnCopyProxyAddress)
        btnSettings = findViewById(R.id.btnSettings)
    }

    private fun setupListeners() {
        btnExecute.setOnClickListener {
            if (isServiceRunning) {
                Toast.makeText(this, "服务已在运行", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !checkNotifyPerm()) {
                // 如果通知权限未授权，触发权限检查流程
                permissionCheckIndex = 2 // 直接跳到通知权限
                continuePermissionCheck()
                return@setOnClickListener
            }
            startProxyService()
        }

        btnStop.setOnClickListener { stopProxyService() }
        btnCopyProxyAddress.setOnClickListener { copyProxyAddress() }
        btnSettings.setOnClickListener { showSettingsDialog() }
    }

    // ---------- 权限检查核心逻辑 ----------
    private fun continuePermissionCheck() {
        if (isWaitingForPermissionResult) {
            // 正在等待用户从设置返回，避免重复跳转
            return
        }

        // 检查是否所有权限已完成
        if (permissionCheckIndex >= 4) {
            checkRootAndKeepAlive()
            return
        }

        when (permissionCheckIndex) {
            0 -> checkStoragePermission()
            1 -> checkBatteryOptimization()
            2 -> checkNotificationPermission()
            3 -> checkOverlayPermission()
        }
    }

    // 存储权限（Android 11+）
    private fun checkStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (Environment.isExternalStorageManager()) {
                // 已授权，进入下一项
                permissionCheckIndex++
                continuePermissionCheck()
            } else {
                // 未授权，跳转设置
                isWaitingForPermissionResult = true
                pendingSettingsPermissionIndex = permissionCheckIndex
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                intent.data = Uri.parse("package:$packageName")
                startActivity(intent)
            }
        } else {
            // Android 10 以下不需要该权限，直接跳过
            permissionCheckIndex++
            continuePermissionCheck()
        }
    }

    // 电池优化白名单
    private fun checkBatteryOptimization() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || pm.isIgnoringBatteryOptimizations(packageName)) {
            // 已加入白名单
            permissionCheckIndex++
            continuePermissionCheck()
        } else {
            isWaitingForPermissionResult = true
            pendingSettingsPermissionIndex = permissionCheckIndex
            val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            startActivity(intent)
        }
    }

    // 通知权限（Android 13+）
    private fun checkNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
                permissionCheckIndex++
                continuePermissionCheck()
            } else {
                // 请求权限（系统弹窗，不跳转设置页）
                isWaitingForPermissionResult = true
                pendingSettingsPermissionIndex = -1
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_CODE_NOTIFICATION)
            }
        } else {
            // Android 12 及以下，通知权限由系统管理，无需动态申请
            permissionCheckIndex++
            continuePermissionCheck()
        }
    }

    // 悬浮窗权限
    private fun checkOverlayPermission() {
        if (Settings.canDrawOverlays(this)) {
            permissionCheckIndex++
            continuePermissionCheck()
        } else {
            isWaitingForPermissionResult = true
            pendingSettingsPermissionIndex = permissionCheckIndex
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            startActivity(intent)
        }
    }

    // 处理通知权限的请求结果
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE_NOTIFICATION) {
            justHandledPermissionResult = true
            isWaitingForPermissionResult = false
            pendingSettingsPermissionIndex = -1
            // 无论是否授予，继续下一项，避免反复弹窗
            permissionCheckIndex++
            continuePermissionCheck()
        }
    }

    // ---------- Root 检测与保活 ----------
    private fun checkRootAndKeepAlive() {
        lifecycleScope.launch(Dispatchers.IO) {
            val rootOk = checkRootAccess()
            withContext(Dispatchers.Main) {
                updateStatus(tvRootStatus, "Root", rootOk)
                if (rootOk) {
                    enforceBackgroundKeepAlive()
                }
                updateStatus(tvFileAccessStatus, "所有文件访问权限", checkFileAccessPerm())
                updateStatus(tvBackgroundStatus, "电池优化白名单", checkBatteryOptPerm())
                updateStatus(tvLockScreenStatus, "悬浮窗权限", checkOverlayPerm())
                updateStatus(tvNotificationStatus, "通知权限", checkNotifyPerm())
            }
        }
    }

    // 执行系统级后台保活（仅在 Root 开启时调用）
    private fun enforceBackgroundKeepAlive() {
        try {
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", "echo -1000 > /proc/self/oom_score_adj"))
            val exitCode = process.waitFor()
            if (exitCode == 0) {
                // 成功，无需日志
            } else {
                // 失败，无需日志
            }
        } catch (e: Exception) {
            // 异常，无需日志
        }
    }

    // ---------- 权限检测方法 ----------
    private fun checkRootAccess(): Boolean {
        val suCandidates = arrayOf(
            "su",
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/su/bin/su"
        )
        for (su in suCandidates) {
            try {
                val process = Runtime.getRuntime().exec(arrayOf(su, "-c", "id"))
                val output = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                process.waitFor()
                if (output.contains("uid=0")) {
                    return true
                }
            } catch (_: Exception) {
            }
        }
        return false
    }

    private fun checkFileAccessPerm(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }

    private fun checkBatteryOptPerm(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
                pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun checkOverlayPerm(): Boolean = Settings.canDrawOverlays(this)

    private fun checkNotifyPerm(): Boolean {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        if (!manager.areNotificationsEnabled()) return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    // ---------- 对话框及状态更新 ----------
    private fun showSettingsDialog() {
        if (settingsDialog != null) {
            settingsDialog?.show()
            return
        }

        val dialogView = layoutInflater.inflate(R.layout.dialog_settings, null)
        dialogLog = dialogView.findViewById(R.id.dialogLog)
        tvRootStatus = dialogView.findViewById(R.id.dialogRootStatus)
        tvFileAccessStatus = dialogView.findViewById(R.id.dialogFileAccessStatus)
        tvBackgroundStatus = dialogView.findViewById(R.id.dialogBackgroundStatus)
        tvLockScreenStatus = dialogView.findViewById(R.id.dialogLockScreenStatus)
        tvNotificationStatus = dialogView.findViewById(R.id.dialogNotificationStatus)

        dialogLog?.text = logBuffer.toString()
        scrollLogToBottom()

        refreshPermissionStatus()

        settingsDialog = AlertDialog.Builder(this)
            .setTitle("设置")
            .setView(dialogView)
            .setPositiveButton("关闭", null)
            .setOnDismissListener {
                dialogLog = null
                tvRootStatus = null
                tvFileAccessStatus = null
                tvBackgroundStatus = null
                tvLockScreenStatus = null
                tvNotificationStatus = null
                settingsDialog = null
            }
            .create()

        settingsDialog?.show()
    }

    private fun refreshPermissionStatus() {
        lifecycleScope.launch(Dispatchers.IO) {
            val rootOk = checkRootAccess()
            val storageOk = checkFileAccessPerm()
            val batteryOk = checkBatteryOptPerm()
            val overlayOk = checkOverlayPerm()
            val notifyOk = checkNotifyPerm()

            withContext(Dispatchers.Main) {
                updateStatus(tvRootStatus, "Root", rootOk)
                updateStatus(tvFileAccessStatus, "所有文件访问权限", storageOk)
                updateStatus(tvBackgroundStatus, "电池优化白名单", batteryOk)
                updateStatus(tvLockScreenStatus, "悬浮窗权限", overlayOk)
                updateStatus(tvNotificationStatus, "通知权限", notifyOk)
            }
        }
    }

    private fun updateStatus(view: TextView?, label: String, ok: Boolean) {
        view?.apply {
            text = "$label：${if (ok) "已获取 ✓" else "未获取 ✗"}"
            setTextColor(
                ContextCompat.getColor(
                    this@MainActivity,
                    if (ok) android.R.color.holo_green_dark else android.R.color.holo_red_dark
                )
            )
        }
    }

    // ---------- 服务控制 ----------
    private fun startProxyService() {
        val targetApi = etTargetApi.text.toString().trim().ifBlank { ProxyService.DEFAULT_TARGET_API }
        val apiKey = etApiKey.text.toString().trim().ifBlank { ProxyService.DEFAULT_API_KEY }
        val modelName = etModelName.text.toString().trim().ifBlank { ProxyService.DEFAULT_MODEL }
        val realModel = etRealModel.text.toString().trim().ifBlank { ProxyService.DEFAULT_MODEL }
        val proxyAddress = etProxyAddress.text.toString().trim().ifBlank { "http://${ProxyService.DEFAULT_PROXY_HOST}:${ProxyService.DEFAULT_PROXY_PORT}" }
        val proxyHost = proxyAddress.substringAfter("://").substringBefore(":").ifBlank { ProxyService.DEFAULT_PROXY_HOST }
        val proxyPort = proxyAddress.substringAfterLast(":").toIntOrNull()?.takeIf { it in 1..65535 } ?: ProxyService.DEFAULT_PROXY_PORT

        saveConfig(targetApi, apiKey, modelName, realModel, proxyHost, proxyPort)

        val intent = Intent(this, ProxyService::class.java).apply {
            putExtra("targetApi", targetApi)
            putExtra("apiKey", apiKey)
            putExtra("modelName", modelName)
            putExtra("realModel", realModel)
            putExtra("proxyHost", proxyHost)
            putExtra("proxyPort", proxyPort)
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            isServiceRunning = true
            btnExecute.isEnabled = false
            btnStop.isEnabled = true
            appendLog("🚀 正在启动本地 AI 代理…")
            appendLog("目标：$targetApi")
            appendLog("模型：$realModel")
            appendLog("监听：http://$proxyHost:$proxyPort")
        } catch (e: Exception) {
            appendLog("❌ 启动服务异常：${e.javaClass.simpleName}: ${e.message}\n${e.stackTraceToString()}")
            Toast.makeText(this, "启动失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopProxyService() {
        stopService(Intent(this, ProxyService::class.java))
        isServiceRunning = false
        btnExecute.isEnabled = true
        btnStop.isEnabled = false
        appendLog("🛑 已停止转发服务")
        getSystemService(Context.NOTIFICATION_SERVICE)?.let {
            (it as? android.app.NotificationManager)?.cancel(ProxyService.NOTIFICATION_ID)
        }
    }

    private fun checkServiceState() {
        btnExecute.isEnabled = true
        btnStop.isEnabled = isServiceRunning
    }

    private fun saveConfig(targetApi: String, apiKey: String, modelName: String, realModel: String, proxyHost: String, proxyPort: Int) {
        getSharedPreferences("proxy_config", Context.MODE_PRIVATE).edit()
            .putString("targetApi", targetApi)
            .putString("apiKey", apiKey)
            .putString("modelName", modelName)
            .putString("realModel", realModel)
            .putString("proxyHost", proxyHost)
            .putInt("proxyPort", proxyPort)
            .apply()
    }

    private fun loadConfig() {
        val prefs = getSharedPreferences("proxy_config", Context.MODE_PRIVATE)
        etTargetApi.setText(prefs.getString("targetApi", ProxyService.DEFAULT_TARGET_API))
        etApiKey.setText(prefs.getString("apiKey", ProxyService.DEFAULT_API_KEY))
        etModelName.setText(prefs.getString("modelName", ProxyService.DEFAULT_MODEL))
        etRealModel.setText(prefs.getString("realModel", ProxyService.DEFAULT_MODEL))
        val host = prefs.getString("proxyHost", ProxyService.DEFAULT_PROXY_HOST) ?: ProxyService.DEFAULT_PROXY_HOST
        val port = prefs.getInt("proxyPort", ProxyService.DEFAULT_PROXY_PORT)
        etProxyAddress.setText("http://$host:$port")
    }

    private fun copyProxyAddress() {
        val address = etProxyAddress.text.toString().trim().ifBlank { "http://${ProxyService.DEFAULT_PROXY_HOST}:${ProxyService.DEFAULT_PROXY_PORT}" }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("AI Proxy", address))
        Toast.makeText(this, "已复制：$address", Toast.LENGTH_SHORT).show()
    }

    // 日志追加
    fun appendLog(message: String) {
        if (message.isBlank()) return
        runOnUiThread {
            val timestamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
                .format(java.util.Date())
            val newLine = "[$timestamp] $message"
            if (logBuffer.isEmpty()) {
                logBuffer.append(newLine)
            } else {
                logBuffer.append("\n").append(newLine)
            }
            dialogLog?.let {
                it.text = logBuffer.toString()
                scrollLogToBottom()
            }
        }
    }

    private fun scrollLogToBottom() {
        dialogLog?.let { tv ->
            (tv.parent as? android.widget.ScrollView)?.post {
                (tv.parent as? android.widget.ScrollView)?.fullScroll(android.view.View.FOCUS_DOWN)
            }
        }
    }
}