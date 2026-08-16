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
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Spinner
import android.widget.Switch
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.aizhuanfa.ai.service.ProxyService
import com.aizhuanfa.ai.service.ThinkingConfigManager
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
class MainActivity : AppCompatActivity() {
    /**
     * 从 2 项目的 ProviderTypePreset / PROVIDER_TYPES 迁移过来的服务商类型预设。
     *
     * 这里保留 2 项目的显示名称、类型标识、默认地址、默认端口和 API Key 示例。
     * 1 项目当前仍使用 OpenAI-compatible 的转发请求逻辑，因此这里的选择主要
     * 用于快速填充上游连接配置，并由 ProxyService 决定真正的上游请求/响应协议。
     */
    private data class ProviderTypePreset(
        val displayName: String,
        val defaultType: String,
        val defaultBaseUrl: String,
        val defaultPort: String,
        val exampleApiKey: String,
        val defaultChatPath: String = "/v1/chat/completions",
        val defaultApiPath: String = "/v1/models"
    )
    companion object {
        const val ACTION_LOG_UPDATE = "com.aizhuanfa.ai.LOG_UPDATE"
        private const val REQUEST_CODE_NOTIFICATION = 100
        private const val PREF_PROVIDER_TYPE = "providerType"
        private const val PREF_OUTPUT_PROTOCOL = "outputProtocol"
        private const val PREF_SAVED_CONFIGS = "saved_configs"
        private val OUTPUT_PROTOCOLS = listOf(
            "OpenAI-compatible",
            "Anthropic",
            "Google Gemini",
            "Ollama"
        )
        private val PROVIDER_TYPES = listOf(
            ProviderTypePreset(
                displayName = "OpenAI",
                defaultType = "OpenAI Compatible",
                defaultBaseUrl = "https://api.openai.com",
                defaultPort = "443",
                exampleApiKey = "sk-..."
            ),
            ProviderTypePreset(
                displayName = "Anthropic (Claude)",
                defaultType = "Anthropic",
                defaultBaseUrl = "https://api.anthropic.com",
                defaultPort = "443",
                exampleApiKey = "sk-ant-...",
                defaultChatPath = "/v1/messages",
                defaultApiPath = "/v1/models"
            ),
            ProviderTypePreset(
                displayName = "Google (Gemini)",
                defaultType = "Google Gemini",
                defaultBaseUrl = "https://generativelanguage.googleapis.com",
                defaultPort = "443",
                exampleApiKey = "AIza..."
            ),
            ProviderTypePreset(
                displayName = "DeepSeek",
                defaultType = "OpenAI Compatible",
                defaultBaseUrl = "https://api.deepseek.com",
                defaultPort = "443",
                exampleApiKey = "sk-..."
            ),
            ProviderTypePreset(
                displayName = "Qwen (通义千问)",
                defaultType = "OpenAI Compatible",
                defaultBaseUrl = "https://dashscope.aliyuncs.com/compatible-mode",
                defaultPort = "443",
                exampleApiKey = "sk-..."
            ),
            ProviderTypePreset(
                displayName = "Groq",
                defaultType = "OpenAI Compatible",
                defaultBaseUrl = "https://api.groq.com/openai",
                defaultPort = "443",
                exampleApiKey = "gsk-..."
            ),
            ProviderTypePreset(
                displayName = "OpenRouter",
                defaultType = "OpenAI Compatible",
                defaultBaseUrl = "https://openrouter.ai/api",
                defaultPort = "443",
                exampleApiKey = "sk-or-..."
            ),
            ProviderTypePreset(
                displayName = "Together",
                defaultType = "OpenAI Compatible",
                defaultBaseUrl = "https://api.together.xyz",
                defaultPort = "443",
                exampleApiKey = "api-..."
            ),
            ProviderTypePreset(
                displayName = "AI.JILI5",
                defaultType = "OpenAI Compatible",
                defaultBaseUrl = "https://ai.jili5.cn",
                defaultPort = "443",
                exampleApiKey = ""
            ),
            ProviderTypePreset(
                displayName = "Ollama (本地)",
                defaultType = "Ollama",
                defaultBaseUrl = "http://localhost",
                defaultPort = "11434",
                exampleApiKey = ""
            ),
            ProviderTypePreset(
                displayName = "Custom (自定义)",
                defaultType = "Custom",
                defaultBaseUrl = "",
                defaultPort = "",
                exampleApiKey = ""
            )
        )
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
    private lateinit var btnCopyRouteListenAddress: Button
    private lateinit var btnSettings: ImageButton
    private lateinit var btnLoadModels: Button
    private lateinit var btnSaveConfig: Button
    private lateinit var switchRouteListen: Switch
    private lateinit var etRouteListenPort: TextInputEditText
    private lateinit var thinkingModeSpinner: Spinner
    private lateinit var providerTypeSelector: MaterialAutoCompleteTextView
    private lateinit var outputProtocolSpinner: Spinner
    private lateinit var thinkingModeAdapter: ArrayAdapter<String>
    private lateinit var providerTypeAdapter: ArrayAdapter<String>
    private lateinit var outputProtocolAdapter: ArrayAdapter<String>
    private val modelListClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
    // 对话框中的控件（可空，对话框关闭时置 null）
    private var dialogLog: TextView? = null
    private var tvRootStatus: TextView? = null
    private var tvFileAccessStatus: TextView? = null
    private var tvBackgroundStatus: TextView? = null
    private var tvLockScreenStatus: TextView? = null
    private var tvNotificationStatus: TextView? = null
    private var savedConfigContainer: LinearLayout? = null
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
        ThinkingConfigManager.init(this)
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
        setupThinkingMode()
        setupOutputProtocol()
        loadConfig()
        setupProviderType()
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
        if (::switchRouteListen.isInitialized && switchRouteListen.isChecked) {
            refreshRouteListenAddress()
        }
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
        btnCopyRouteListenAddress = findViewById(R.id.btnCopyRouteListenAddress)
        btnSettings = findViewById(R.id.btnSettings)
        btnLoadModels = findViewById(R.id.btnLoadModels)
        btnSaveConfig = findViewById(R.id.btnSaveConfig)
        switchRouteListen = findViewById(R.id.switchRouteListen)
        etRouteListenPort = findViewById(R.id.etRouteListenPort)
        thinkingModeSpinner = findViewById(R.id.spinnerThinkingMode)
        providerTypeSelector = findViewById(R.id.spinnerProviderType)
        outputProtocolSpinner = findViewById(R.id.spinnerOutputProtocol)
    }
    private fun setupThinkingMode() {
        val labels = ThinkingConfigManager.ThinkingDepth.entries.map { it.localizedLabel() }
        thinkingModeAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        thinkingModeSpinner.adapter = thinkingModeAdapter
        thinkingModeSpinner.setSelection(ThinkingConfigManager.getDepth().ordinal)
        thinkingModeSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                ThinkingConfigManager.setDepth(ThinkingConfigManager.ThinkingDepth.entries[position])
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
    }
    private fun setupOutputProtocol() {
        outputProtocolAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            OUTPUT_PROTOCOLS
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        outputProtocolSpinner.adapter = outputProtocolAdapter
        val prefs = getSharedPreferences("proxy_config", Context.MODE_PRIVATE)
        val saved = prefs.getString(PREF_OUTPUT_PROTOCOL, "OpenAI-compatible")
        val index = OUTPUT_PROTOCOLS.indexOf(saved).takeIf { it >= 0 } ?: 0
        outputProtocolSpinner.setSelection(index, false)
        outputProtocolSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                prefs.edit().putString(PREF_OUTPUT_PROTOCOL, OUTPUT_PROTOCOLS[position]).apply()
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
    }
    /**
     * 初始化服务商类型展开框。
     * 选择项沿用 2 项目的 PROVIDER_TYPES，并把用户选择持久化到 proxy_config。
     */
    private fun setupProviderType() {
        val labels = PROVIDER_TYPES.map { it.displayName }
        providerTypeAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_dropdown_item_1line,
            labels
        )
        providerTypeSelector.setAdapter(providerTypeAdapter)
        val prefs = getSharedPreferences("proxy_config", Context.MODE_PRIVATE)
        val savedType = prefs.getString(PREF_PROVIDER_TYPE, null)
        val selectedIndex = PROVIDER_TYPES.indexOfFirst {
            it.defaultType.equals(savedType, ignoreCase = true) ||
                it.displayName.equals(savedType, ignoreCase = true)
        }
            .takeIf { it >= 0 }
            ?: PROVIDER_TYPES.indexOfFirst { it.displayName == "OpenAI" }
        providerTypeSelector.setText(labels[selectedIndex], false)
        providerTypeSelector.setOnItemClickListener { _, _, position, _ ->
            applyProviderTypePreset(position)
        }
    }
    /**
     * 应用 2 项目的服务商类型预设。
     *
     * 只在用户主动选择时覆盖上游地址/API Key，避免首次启动时把 1 项目的
     * 现有本地上游配置直接改掉。
     */
    private fun applyProviderTypePreset(index: Int) {
        if (index !in PROVIDER_TYPES.indices) return
        val preset = PROVIDER_TYPES[index]
        val targetBaseUrl = buildPresetBaseUrl(preset)
        getSharedPreferences("proxy_config", Context.MODE_PRIVATE)
            .edit()
             .putString(PREF_PROVIDER_TYPE, preset.defaultType)
            .apply()
        if (targetBaseUrl.isNotBlank()) {
            etTargetApi.setText(targetBaseUrl)
        }
        // 2 项目的预设中，空 API Key 就代表该类型默认不预填 Key。
        etApiKey.setText(preset.exampleApiKey)
        appendLog(
            "✅ 已选择服务商类型：${preset.displayName} " +
                "(${preset.defaultType})"
        )
        if (targetBaseUrl.isNotBlank()) {
            appendLog("🌐 已填充上游地址：$targetBaseUrl")
        }
        if (preset.defaultApiPath != "/v1/models") {
            appendLog("ℹ️ 模型列表默认路径：${preset.defaultApiPath}")
        }
        if (preset.defaultChatPath != "/v1/chat/completions") {
            appendLog("ℹ️ 对话接口默认路径：${preset.defaultChatPath}")
        }
    }
    /**
     * 按 2 项目的 baseUrl + port 逻辑生成 1 项目的上游地址。
     * 443 不额外写入 URL；Ollama 等非 443 端口会直接拼到 host 后面。
     */
    private fun buildPresetBaseUrl(preset: ProviderTypePreset): String {
        val base = preset.defaultBaseUrl.trimEnd('/')
        if (base.isBlank()) return ""
        if (preset.defaultPort.isBlank() || preset.defaultPort == "443") return base
        val hasExplicitPort = Regex("^https?://[^/]+:[0-9]+(?:/.*)?$")
            .containsMatchIn(base)
        return if (hasExplicitPort) base else "$base:${preset.defaultPort}"
    }
    private fun selectedProviderTypeCode(): String {
        val selected = providerTypeSelector.text.toString().trim()
        return PROVIDER_TYPES.firstOrNull { it.displayName.equals(selected, ignoreCase = true) }?.defaultType
            ?: "OpenAI Compatible"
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
        btnCopyRouteListenAddress.setOnClickListener { copyRouteListenAddress() }
        btnSettings.setOnClickListener { showSettingsDialog() }
        btnLoadModels.setOnClickListener { loadUpstreamModels() }
        btnSaveConfig.setOnClickListener { showSaveConfigDialog() }
        switchRouteListen.setOnCheckedChangeListener(this@MainActivity::onRouteSwitchChanged)
    }
    private fun onRouteSwitchChanged(button: android.widget.CompoundButton, enabled: Boolean) {
        val port = extractRouteListenPort(etRouteListenPort.text.toString())
            ?: ProxyService.DEFAULT_ROUTE_LISTEN_PORT
        if (enabled) {
            refreshRouteListenAddress(port)
            etRouteListenPort.isEnabled = false
        } else {
            etRouteListenPort.isEnabled = true
            refreshRouteListenAddress(port)
        }
        persistRouteListenConfig(enabled, port)
        if (isServiceRunning) {
            val routeIntent = Intent(this, ProxyService::class.java).apply {
                action = ProxyService.ACTION_SET_ROUTE_MODE
                putExtra("routeListenEnabled", enabled)
                putExtra("routeListenPort", port)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(routeIntent)
                } else {
                    startService(routeIntent)
                }
                appendLog("🛣️ 路由监听模式已${if (enabled) "开启" else "关闭"}")
            } catch (e: Exception) {
                appendLog("❌ 更新路由监听模式失败：${e.message}")
            }
        }
    }
    private fun persistRouteListenConfig(enabled: Boolean, port: Int) {
        getSharedPreferences("proxy_config", Context.MODE_PRIVATE).edit()
            .putBoolean("routeListenEnabled", enabled)
            .putInt("routeListenPort", port)
            .apply()
    }
    /**
     * 路由监听模式开启时，把展示框刷新为本机真实局域网 IPv4 + 端口。
     * 优先取当前 Wi-Fi/以太网活动网络，找不到时再从网卡中寻找私有 IPv4。
     */
    private fun refreshRouteListenAddress(portOverride: Int? = null) {
        val port = portOverride ?: extractRouteListenPort(etRouteListenPort.text.toString())
            ?: ProxyService.DEFAULT_ROUTE_LISTEN_PORT
        val address = getLocalRouteIpv4Address()
        etRouteListenPort.setText("http://$address:$port")
    }
    private fun extractRouteListenPort(value: String): Int? {
        val text = value.trim()
            .removePrefix("http://")
            .removePrefix("https://")
        val port = when {
            text.matches(Regex("\\d+")) -> text.toIntOrNull()
            text.count { it == ':' } == 1 -> text.substringAfterLast(':').toIntOrNull()
            text.startsWith("[") && text.contains("]:") -> text.substringAfterLast(':').toIntOrNull()
            else -> null
        }
        return port?.takeIf { it in 1..65535 }
    }
    private fun getLocalRouteIpv4Address(): String {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork
            if (network != null) {
                val capabilities = cm.getNetworkCapabilities(network)
                val linkProperties = cm.getLinkProperties(network)
                val preferredTransport = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ||
                    capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
                if (preferredTransport) {
                    linkProperties?.linkAddresses?.forEach { linkAddress ->
                        val address = linkAddress.address
                        if (address is Inet4Address && !address.isLoopbackAddress && !address.isLinkLocalAddress) {
                            return address.hostAddress ?: address.hostAddress
                        }
                    }
                }
            }
        } catch (e: Exception) {
            appendLog("⚠️ 获取当前路由地址失败，尝试扫描网卡：${e.message}")
        }
        return try {
            val candidates = mutableListOf<String>()
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val networkInterface = interfaces.nextElement()
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                val addresses = networkInterface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (address is Inet4Address &&
                        !address.isLoopbackAddress &&
                        !address.isLinkLocalAddress &&
                        address.isSiteLocalAddress
                    ) {
                        candidates.add(address.hostAddress ?: continue)
                    }
                }
            }
            candidates.firstOrNull() ?: "127.0.0.1"
        } catch (_: Exception) {
            "127.0.0.1"
        }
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
                updateStatus(tvRootStatus, "Root(可选)", rootOk)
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
            refreshSavedConfigList()
            refreshPermissionStatus()
            return
        }
        val dialogView = layoutInflater.inflate(R.layout.dialog_settings, null)
        dialogLog = dialogView.findViewById(R.id.dialogLog)
        tvRootStatus = dialogView.findViewById(R.id.dialogRootStatus)
        tvFileAccessStatus = dialogView.findViewById(R.id.dialogFileAccessStatus)
        tvBackgroundStatus = dialogView.findViewById(R.id.dialogBackgroundStatus)
        tvLockScreenStatus = dialogView.findViewById(R.id.dialogLockScreenStatus)
        tvNotificationStatus = dialogView.findViewById(R.id.dialogNotificationStatus)
        savedConfigContainer = dialogView.findViewById(R.id.savedConfigContainer)

        dialogLog?.text = logBuffer.toString()
        dialogLog?.setOnLongClickListener {
            val text = it as TextView
            val content = text.text?.toString().orEmpty()
            if (content.isBlank()) {
                Toast.makeText(this, "暂无可复制日志", Toast.LENGTH_SHORT).show()
            } else {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("运行日志", content))
                Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show()
            }
            true
        }
        refreshSavedConfigList()
        scrollLogToBottom()
        refreshPermissionStatus()

        settingsDialog = AlertDialog.Builder(this)
            .setView(dialogView)
            .setPositiveButton("关闭", null)
            .setOnDismissListener {
                dialogLog = null
                tvRootStatus = null
                tvFileAccessStatus = null
                tvBackgroundStatus = null
                tvLockScreenStatus = null
                tvNotificationStatus = null
                savedConfigContainer = null
                settingsDialog = null
            }
            .create()

        settingsDialog?.show()
        settingsDialog?.window?.let { window ->
            val metrics = resources.displayMetrics
            val width = (metrics.widthPixels * 0.96f).toInt()
            window.setLayout(width, android.view.WindowManager.LayoutParams.WRAP_CONTENT)
        }
        refreshSavedConfigList()
        refreshPermissionStatus()
    }

    private fun showSaveConfigDialog() {
        val input = EditText(this).apply {
            hint = "例如：DeepSeek 官方"
            setSingleLine(true)
            setText("")
            setSelection(length())
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 0, 48, 0)
            addView(
                input,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("保存配置")
            .setMessage("请输入配置名称")
            .setView(container)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = input.text.toString().trim()
                if (name.isBlank()) {
                    input.error = "配置名称不能为空"
                    return@setOnClickListener
                }
                saveNamedConfig(name)
                dialog.dismiss()
                Toast.makeText(this, "已保存配置模型", Toast.LENGTH_SHORT).show()
            }
        }
        dialog.show()
    }

    private fun currentNamedConfigJson(name: String): JSONObject {
        val routePort = extractRouteListenPort(etRouteListenPort.text.toString())
            ?: ProxyService.DEFAULT_ROUTE_LISTEN_PORT
        val proxyAddress = etProxyAddress.text.toString().trim()
            .ifBlank { "http://${ProxyService.DEFAULT_PROXY_HOST}:${ProxyService.DEFAULT_PROXY_PORT}" }
        val proxyHost = proxyAddress
            .removePrefix("http://")
            .removePrefix("https://")
            .substringBefore(":")
            .ifBlank { ProxyService.DEFAULT_PROXY_HOST }
        val proxyPort = proxyAddress.substringAfterLast(":")
            .toIntOrNull()
            ?.takeIf { it in 1..65535 }
            ?: ProxyService.DEFAULT_PROXY_PORT

        return JSONObject().apply {
            put("name", name)
            put("targetApi", etTargetApi.text.toString().trim().ifBlank { ProxyService.DEFAULT_TARGET_API })
            put("apiKey", etApiKey.text.toString().trim())
            put("modelName", etModelName.text.toString().trim().ifBlank { ProxyService.DEFAULT_MODEL })
            put("realModel", etRealModel.text.toString().trim().ifBlank { ProxyService.DEFAULT_MODEL })
            put("providerType", selectedProviderTypeCode())
            put("providerDisplayName", providerTypeSelector.text.toString().trim())
            put("outputProtocol", outputProtocolSpinner.selectedItem?.toString() ?: "OpenAI-compatible")
            put("proxyHost", proxyHost)
            put("proxyPort", proxyPort)
            put("routeListenEnabled", switchRouteListen.isChecked)
            put("routeListenPort", routePort)
            put("thinkingDepth", ThinkingConfigManager.getDepth().value)
            put("savedAt", System.currentTimeMillis())
        }
    }

    private fun saveNamedConfig(name: String) {
        val prefs = getSharedPreferences("proxy_config", Context.MODE_PRIVATE)
        val configs = readSavedConfigs().toMutableList()

        val newConfig = currentNamedConfigJson(name)
        val existingIndex = configs.indexOfFirst {
            it.optString("name").equals(name, ignoreCase = true)
        }
        if (existingIndex >= 0) {
            configs.removeAt(existingIndex)
        }
        configs.add(0, newConfig)

        prefs.edit()
            .putString(PREF_SAVED_CONFIGS, JSONArray(configs).toString())
            .apply()

        // 顺便把当前配置作为默认配置保存，保证重启后仍是刚保存的内容。
        persistCurrentConfigToDefaults()
        refreshSavedConfigList()
    }

    private fun readSavedConfigs(): List<JSONObject> {
        val raw = getSharedPreferences("proxy_config", Context.MODE_PRIVATE)
            .getString(PREF_SAVED_CONFIGS, null)
            ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    array.optJSONObject(i)?.let { add(JSONObject(it.toString())) }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun refreshSavedConfigList() {
        val container = savedConfigContainer ?: return
        container.removeAllViews()

        val configs = readSavedConfigs()
        if (configs.isEmpty()) {
            val empty = TextView(this).apply {
                text = "暂无保存配置"
                textSize = 14f
                setPadding(0, 8, 0, 8)
            }
            container.addView(empty)
            return
        }

        configs.forEach { config ->
            val name = config.optString("name", "未命名配置")
            val providerName = config.optString(
                "providerDisplayName",
                config.optString("providerType", "OpenAI Compatible")
            )
            val model = config.optString(
                "modelName",
                config.optString("realModel", ProxyService.DEFAULT_MODEL)
            )

            val item = Button(this).apply {
                text = "$name\n$providerName · $model"
                textAlignment = android.view.View.TEXT_ALIGNMENT_VIEW_START
                gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
                isAllCaps = false
                setPadding(24, 12, 24, 12)
                setOnClickListener {
                    loadNamedConfig(config)
                    settingsDialog?.dismiss()
                    Toast.makeText(this@MainActivity, "已加载配置模型", Toast.LENGTH_SHORT).show()
                }
                setOnLongClickListener {
                    showDeleteConfigDialog(name)
                    true
                }
            }

            container.addView(
                item,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = 6
                }
            )
        }
    }

    private fun showDeleteConfigDialog(configName: String) {
        val dialog = AlertDialog.Builder(this)
            .setTitle("删除配置")
            .setMessage("确定删除配置“$configName”吗？")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                deleteNamedConfig(configName)
                dialog.dismiss()
                Toast.makeText(this, "已删除配置", Toast.LENGTH_SHORT).show()
            }
        }
        dialog.show()
    }

    private fun deleteNamedConfig(configName: String) {
        val prefs = getSharedPreferences("proxy_config", Context.MODE_PRIVATE)
        val configs = readSavedConfigs().filterNot {
            it.optString("name").equals(configName, ignoreCase = true)
        }
        prefs.edit()
            .putString(PREF_SAVED_CONFIGS, JSONArray(configs).toString())
            .apply()
        refreshSavedConfigList()
    }

    private fun loadNamedConfig(config: JSONObject) {
        etTargetApi.setText(config.optString("targetApi", ProxyService.DEFAULT_TARGET_API))
        etApiKey.setText(config.optString("apiKey", ProxyService.DEFAULT_API_KEY))
        etModelName.setText(config.optString("modelName", ProxyService.DEFAULT_MODEL))
        etRealModel.setText(config.optString("realModel", ProxyService.DEFAULT_MODEL))

        setProviderTypeByCode(
            config.optString("providerType", "OpenAI Compatible"),
            config.optString("providerDisplayName", "")
        )

        val outputProtocol = config.optString("outputProtocol", "OpenAI-compatible")
        val outputIndex = OUTPUT_PROTOCOLS.indexOf(outputProtocol).takeIf { it >= 0 } ?: 0
        outputProtocolSpinner.setSelection(outputIndex, false)

        val host = config.optString("proxyHost", ProxyService.DEFAULT_PROXY_HOST)
            .ifBlank { ProxyService.DEFAULT_PROXY_HOST }
        val port = config.optInt("proxyPort", ProxyService.DEFAULT_PROXY_PORT)
            .takeIf { it in 1..65535 } ?: ProxyService.DEFAULT_PROXY_PORT
        etProxyAddress.setText("http://$host:$port")

        val routeEnabled = config.optBoolean("routeListenEnabled", false)
        val routePort = config.optInt("routeListenPort", ProxyService.DEFAULT_ROUTE_LISTEN_PORT)
            .takeIf { it in 1..65535 } ?: ProxyService.DEFAULT_ROUTE_LISTEN_PORT

        switchRouteListen.setOnCheckedChangeListener(null)
        switchRouteListen.isChecked = routeEnabled
        etRouteListenPort.setText(routePort.toString())
        etRouteListenPort.isEnabled = !routeEnabled
        if (routeEnabled) {
            refreshRouteListenAddress(routePort)
        } else {
            refreshRouteListenAddress(routePort)
            etRouteListenPort.isEnabled = true
        }
        switchRouteListen.setOnCheckedChangeListener(this@MainActivity::onRouteSwitchChanged)

        val depth = ThinkingConfigManager.ThinkingDepth.fromString(
            config.optString("thinkingDepth", ThinkingConfigManager.ThinkingDepth.OFF.value)
        )
        ThinkingConfigManager.setDepth(depth)
        thinkingModeSpinner.setSelection(depth.ordinal, false)

        persistCurrentConfigToDefaults()
    }

    private fun setProviderTypeByCode(code: String, displayName: String = "") {
        val index = PROVIDER_TYPES.indexOfFirst {
            it.defaultType.equals(code, ignoreCase = true) &&
                (displayName.isBlank() || it.displayName.equals(displayName, ignoreCase = true))
        }.takeIf { it >= 0 }
            ?: PROVIDER_TYPES.indexOfFirst { it.defaultType.equals(code, ignoreCase = true) }
                .takeIf { it >= 0 }
            ?: PROVIDER_TYPES.indexOfFirst { it.displayName == "OpenAI" }

        if (index >= 0) {
            providerTypeSelector.setText(PROVIDER_TYPES[index].displayName, false)
            getSharedPreferences("proxy_config", Context.MODE_PRIVATE)
                .edit()
                .putString(PREF_PROVIDER_TYPE, PROVIDER_TYPES[index].defaultType)
                .apply()
        }
    }

    private fun persistCurrentConfigToDefaults() {
        val routePort = extractRouteListenPort(etRouteListenPort.text.toString())
            ?: ProxyService.DEFAULT_ROUTE_LISTEN_PORT
        val proxyAddress = etProxyAddress.text.toString().trim()
            .removePrefix("http://")
            .removePrefix("https://")
        val host = proxyAddress.substringBefore(":")
            .ifBlank { ProxyService.DEFAULT_PROXY_HOST }
        val port = proxyAddress.substringAfterLast(":").toIntOrNull()
            ?.takeIf { it in 1..65535 }
            ?: ProxyService.DEFAULT_PROXY_PORT

        getSharedPreferences("proxy_config", Context.MODE_PRIVATE).edit()
            .putString("targetApi", etTargetApi.text.toString().trim().ifBlank { ProxyService.DEFAULT_TARGET_API })
            .putString("apiKey", etApiKey.text.toString().trim())
            .putString("modelName", etModelName.text.toString().trim().ifBlank { ProxyService.DEFAULT_MODEL })
            .putString("realModel", etRealModel.text.toString().trim().ifBlank { ProxyService.DEFAULT_MODEL })
            .putString(PREF_PROVIDER_TYPE, selectedProviderTypeCode())
            .putString(PREF_OUTPUT_PROTOCOL, outputProtocolSpinner.selectedItem?.toString() ?: "OpenAI-compatible")
            .putString("proxyHost", host)
            .putInt("proxyPort", port)
            .putBoolean("routeListenEnabled", switchRouteListen.isChecked)
            .putInt("routeListenPort", routePort)
            .apply()
    }
    private fun refreshPermissionStatus() {
        lifecycleScope.launch(Dispatchers.IO) {
            val rootOk = checkRootAccess()
            val storageOk = checkFileAccessPerm()
            val batteryOk = checkBatteryOptPerm()
            val overlayOk = checkOverlayPerm()
            val notifyOk = checkNotifyPerm()
            withContext(Dispatchers.Main) {
                updateStatus(tvRootStatus, "Root(可选)", rootOk)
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
    // ---------- 上游模型加载 ----------
    /**
     * 根据当前“上游 API 基地址”自动获取模型列表，并让用户选择。
     * 兼容 OpenAI /v1/models，也兼容 Ollama /api/tags 风格的 models 数组。
     */
    private fun loadUpstreamModels() {
        val baseUrl = etTargetApi.text.toString().trim()
        val apiKey = etApiKey.text.toString().trim()
        val provider = currentProviderPreset()
        if (baseUrl.isBlank()) {
            Toast.makeText(this, "请先填写上游 API 基地址", Toast.LENGTH_SHORT).show()
            return
        }
        btnLoadModels.isEnabled = false
        btnLoadModels.text = "加载中…"
        appendLog("🔄 正在加载 ${provider.displayName} 模型列表…")
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val modelsUrl = buildProviderModelsUrl(baseUrl, apiKey, provider.defaultType)
                val requestBuilder = Request.Builder()
                    .url(modelsUrl)
                    .get()
                    .header("Accept", "application/json")
                    .header("User-Agent", "aizhuanfa-android/1.0")
                when (provider.defaultType) {
                    "Anthropic" -> {
                        if (apiKey.isNotBlank()) requestBuilder.header("x-api-key", apiKey)
                        requestBuilder.header("anthropic-version", "2023-06-01")
                    }
                    "Google Gemini" -> Unit // API key 已放入 query 参数
                    "Ollama" -> Unit
                    else -> if (apiKey.isNotBlank()) requestBuilder.header("Authorization", "Bearer $apiKey")
                }
                modelListClient.newCall(requestBuilder.build()).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        throw IllegalStateException("HTTP ${response.code}: ${body.take(500)}")
                    }
                    val models = parseProviderModelNames(body, provider.defaultType)
                        .distinct()
                        .filter { it.isNotBlank() }
                    if (models.isEmpty()) throw IllegalStateException("接口返回成功，但未找到模型列表")
                    withContext(Dispatchers.Main) { showModelSelectionDialog(models) }
                    appendLog("✅ ${provider.displayName} 成功加载 ${models.size} 个模型")
                }
            } catch (e: Exception) {
                appendLog("❌ 加载模型失败：${e.message ?: e.javaClass.simpleName}")
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "加载模型失败：${e.message ?: "未知错误"}", Toast.LENGTH_LONG).show()
                }
            } finally {
                withContext(Dispatchers.Main) {
                    btnLoadModels.isEnabled = true
                    btnLoadModels.text = "加载模型"
                }
            }
        }
    }
    private fun currentProviderPreset(): ProviderTypePreset {
        val selected = providerTypeSelector.text.toString().trim()
        return PROVIDER_TYPES.firstOrNull { it.displayName == selected } ?: PROVIDER_TYPES.first()
    }
    private fun buildProviderModelsUrl(baseUrl: String, apiKey: String, type: String): String {
        val normalized = baseUrl.trimEnd('/')
        return when (type) {
            "Anthropic" -> when {
                normalized.endsWith("/v1/models", true) -> normalized
                normalized.endsWith("/v1", true) -> "$normalized/models"
                else -> "$normalized/v1/models"
            }
            "Google Gemini" -> {
                val root = when {
                    normalized.endsWith("/v1beta", true) -> normalized
                    normalized.endsWith("/v1beta/models", true) -> normalized.substringBeforeLast("/models")
                    else -> "$normalized/v1beta"
                }
                val url = "$root/models"
                if (apiKey.isBlank()) url else "$url?key=${Uri.encode(apiKey)}"
            }
            "Ollama" -> when {
                normalized.endsWith("/api/tags", true) -> normalized
                normalized.endsWith("/api", true) -> "$normalized/tags"
                else -> "$normalized/api/tags"
            }
            else -> buildModelsUrl(normalized)
        }
    }
    private fun parseProviderModelNames(responseBody: String, type: String): List<String> {
        if (type == "Google Gemini") {
            val result = mutableListOf<String>()
            val root = JSONObject(responseBody)
            root.optJSONArray("models")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val name = arr.optJSONObject(i)?.optString("name").orEmpty()
                        .removePrefix("models/")
                    if (name.isNotBlank()) result += name
                }
            }
            return result
        }
        return parseModelNames(responseBody)
    }
    /** OpenAI Compatible / Ollama / Anthropic 的通用模型列表地址推导。 */
    private fun buildModelsUrl(baseUrl: String): String {
        val normalized = baseUrl.trimEnd('/')
        return when {
            normalized.endsWith("/models", ignoreCase = true) || normalized.endsWith("/api/tags", ignoreCase = true) -> normalized
            normalized.endsWith("/chat/completions", ignoreCase = true) -> normalized.substringBeforeLast("/chat/completions") + "/models"
            normalized.endsWith("/v1", ignoreCase = true) -> "$normalized/models"
            normalized.endsWith("/api", ignoreCase = true) -> "$normalized/tags"
            else -> "$normalized/v1/models"
        }
    }
    /** 兼容 OpenAI data、Ollama models、直接数组等返回格式。 */
    private fun parseModelNames(responseBody: String): List<String> {
        val result = mutableListOf<String>()
        val trimmed = responseBody.trim()
        if (trimmed.startsWith("{")) {
            val root = JSONObject(trimmed)
            root.optJSONArray("data")?.let { array ->
                for (i in 0 until array.length()) {
                    when (val item = array.opt(i)) {
                        is JSONObject -> {
                            val name = item.optString("id").ifBlank { item.optString("name") }
                            if (name.isNotBlank()) result += name
                        }
                        is String -> if (item.isNotBlank()) result += item
                    }
                }
            }
            root.optJSONArray("models")?.let { array ->
                for (i in 0 until array.length()) {
                    when (val item = array.opt(i)) {
                        is JSONObject -> {
                            val name = item.optString("name").ifBlank { item.optString("model") }.ifBlank { item.optString("id") }
                            if (name.isNotBlank()) result += name
                        }
                        is String -> if (item.isNotBlank()) result += item
                    }
                }
            }
        } else if (trimmed.startsWith("[")) {
            val array = JSONArray(trimmed)
            for (i in 0 until array.length()) {
                when (val item = array.opt(i)) {
                    is JSONObject -> {
                        val name = item.optString("id").ifBlank { item.optString("name") }.ifBlank { item.optString("model") }
                        if (name.isNotBlank()) result += name
                    }
                    is String -> if (item.isNotBlank()) result += item
                }
            }
        }
        return result
    }
    private fun showModelSelectionDialog(models: List<String>) {
        val currentModel = etRealModel.text.toString().trim()
        var selectedIndex = models.indexOf(currentModel).takeIf { it >= 0 } ?: 0
        val dialog = AlertDialog.Builder(this)
            .setTitle("选择上游模型（${models.size} 个）")
            .setSingleChoiceItems(models.toTypedArray(), selectedIndex) { dlg, which ->
                selectedIndex = which
                val selectedModel = models[which]
                // 文件2目前真正用于上游请求的是 realModel，因此这里同步两个模型字段。
                etModelName.setText(selectedModel)
                etRealModel.setText(selectedModel)
                persistSelectedModel(selectedModel)
                appendLog("✅ 已选择上游模型：$selectedModel")
                dlg.dismiss()
            }
            .setNegativeButton("取消", null)
            .create()
        dialog.show()
    }
    private fun persistSelectedModel(model: String) {
        getSharedPreferences("proxy_config", Context.MODE_PRIVATE)
            .edit()
            .putString("modelName", model)
            .putString("realModel", model)
            .apply()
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
        val routeListenEnabled = switchRouteListen.isChecked
        val routeListenPort = extractRouteListenPort(etRouteListenPort.text.toString())
            ?: ProxyService.DEFAULT_ROUTE_LISTEN_PORT
        persistRouteListenConfig(routeListenEnabled, routeListenPort)
        saveConfig(targetApi, apiKey, modelName, realModel, proxyHost, proxyPort, routeListenEnabled, routeListenPort)
        val intent = Intent(this, ProxyService::class.java).apply {
            putExtra("targetApi", targetApi)
            putExtra("apiKey", apiKey)
            putExtra("providerType", selectedProviderTypeCode())
            putExtra("outputProtocol", outputProtocolSpinner.selectedItem?.toString() ?: "OpenAI-compatible")
            putExtra("modelName", modelName)
            putExtra("realModel", realModel)
            putExtra("proxyHost", proxyHost)
            putExtra("proxyPort", proxyPort)
            putExtra("routeListenEnabled", routeListenEnabled)
            putExtra("routeListenPort", routeListenPort)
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
            appendLog("输出协议：${outputProtocolSpinner.selectedItem?.toString() ?: "OpenAI-compatible"}")
            appendLog("监听：http://$proxyHost:$proxyPort")
            appendLog(
                if (routeListenEnabled) {
                    "路由监听：${getLocalRouteIpv4Address()}:$routeListenPort → targetApi 上游"
                } else {
                    "路由监听：关闭"
                }
            )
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
    private fun saveConfig(
        targetApi: String,
        apiKey: String,
        modelName: String,
        realModel: String,
        proxyHost: String,
        proxyPort: Int,
        routeListenEnabled: Boolean,
        routeListenPort: Int
    ) {
        getSharedPreferences("proxy_config", Context.MODE_PRIVATE).edit()
            .putString("targetApi", targetApi)
            .putString("apiKey", apiKey)
            .putString("modelName", modelName)
            .putString("realModel", realModel)
            .putString(PREF_PROVIDER_TYPE, selectedProviderTypeCode())
            .putString(PREF_OUTPUT_PROTOCOL, outputProtocolSpinner.selectedItem?.toString() ?: "OpenAI-compatible")
            .putString("proxyHost", proxyHost)
            .putInt("proxyPort", proxyPort)
            .putBoolean("routeListenEnabled", routeListenEnabled)
            .putInt("routeListenPort", routeListenPort)
            .apply()
    }
    private fun loadConfig() {
        val prefs = getSharedPreferences("proxy_config", Context.MODE_PRIVATE)
        etTargetApi.setText(prefs.getString("targetApi", ProxyService.DEFAULT_TARGET_API))
        etApiKey.setText(prefs.getString("apiKey", ProxyService.DEFAULT_API_KEY))
        etModelName.setText(prefs.getString("modelName", ProxyService.DEFAULT_MODEL))
        etRealModel.setText(prefs.getString("realModel", ProxyService.DEFAULT_MODEL))
        thinkingModeSpinner.setSelection(ThinkingConfigManager.getDepth().ordinal)
        val host = prefs.getString("proxyHost", ProxyService.DEFAULT_PROXY_HOST) ?: ProxyService.DEFAULT_PROXY_HOST
        val port = prefs.getInt("proxyPort", ProxyService.DEFAULT_PROXY_PORT)
        etProxyAddress.setText("http://$host:$port")
        val routeEnabled = prefs.getBoolean("routeListenEnabled", false)
        val routePort = prefs.getInt("routeListenPort", ProxyService.DEFAULT_ROUTE_LISTEN_PORT)
            .takeIf { it in 1..65535 } ?: ProxyService.DEFAULT_ROUTE_LISTEN_PORT
        switchRouteListen.setOnCheckedChangeListener(null)
        switchRouteListen.isChecked = routeEnabled
        etRouteListenPort.setText(routePort.toString())
        etRouteListenPort.isEnabled = !routeEnabled
        refreshRouteListenAddress(routePort)
        if (!routeEnabled) {
            etRouteListenPort.isEnabled = true
        }
        switchRouteListen.setOnCheckedChangeListener(this@MainActivity::onRouteSwitchChanged)
    }
    private fun copyProxyAddress() {
        val address = etProxyAddress.text.toString().trim().ifBlank {
            "http://${ProxyService.DEFAULT_PROXY_HOST}:${ProxyService.DEFAULT_PROXY_PORT}"
        }
        copyAddressToClipboard("AI Proxy", address)
    }

    private fun copyRouteListenAddress() {
        val raw = etRouteListenPort.text.toString().trim()
        val address = if (raw.startsWith("http://") || raw.startsWith("https://")) {
            raw
        } else if (raw.contains(":")) {
            "http://$raw"
        } else {
            val port = extractRouteListenPort(raw) ?: ProxyService.DEFAULT_ROUTE_LISTEN_PORT
            "http://${getLocalRouteIpv4Address()}:$port"
        }
        copyAddressToClipboard("Route Listen", address)
    }

    private fun copyAddressToClipboard(label: String, address: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, address))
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
