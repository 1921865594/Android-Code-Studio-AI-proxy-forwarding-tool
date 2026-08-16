package com.aizhuanfa.ai.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.aizhuanfa.ai.MainActivity
import fi.iki.elonen.NanoHTTPD
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.util.Locale
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ProxyService : Service() {
    companion object {
        const val DEFAULT_TARGET_API = "http://127.0.0.1:8765/v1"
        const val DEFAULT_API_KEY = "sk-deekseep-WZIRQks0Xz8ol54FXUj_DsXLfDvDTcyJ0iXtWskdEjA"
        const val DEFAULT_MODEL = "deepseek-reasoner"
        const val DEFAULT_PROXY_HOST = "127.0.0.1"
        const val DEFAULT_PROXY_PORT = 11434
        const val DEFAULT_ROUTE_LISTEN_HOST = "0.0.0.0"
        const val DEFAULT_ROUTE_LISTEN_PORT = 11435
        const val ACTION_SET_ROUTE_MODE = "com.aizhuanfa.ai.SET_ROUTE_MODE"

        private const val CHANNEL_ID = "proxy_channel"
        // 改为 public，供 MainActivity 取消通知使用
        const val NOTIFICATION_ID = 1001
        private const val TAG = "ProxyService"
    }

    private var httpServer: ProxyServer? = null
    private var isRunning = false

    private var targetApi: String = DEFAULT_TARGET_API
    private var apiKey: String = DEFAULT_API_KEY
    private var providerType: String = "OpenAI Compatible"
    private var outputProtocol: String = "OpenAI-compatible"
    private var realModel: String = DEFAULT_MODEL
    private var proxyHost: String = DEFAULT_PROXY_HOST
    private var proxyPort: Int = DEFAULT_PROXY_PORT

    // 路由监听模式：默认关闭。开启后在局域网监听独立 TCP 端口，
    // 将下游与 targetApi 对应的上游建立透明双向字节流转发。
    private var routeListenEnabled: Boolean = false
    private var routeListenPort: Int = DEFAULT_ROUTE_LISTEN_PORT
    @Volatile private var routeRunning: Boolean = false
    private var routeServerSocket: ServerSocket? = null
    private var routeAcceptThread: Thread? = null
    private val routeClientExecutor: ExecutorService = Executors.newCachedThreadPool()
    private val activeRouteSockets = Collections.synchronizedSet(
        Collections.newSetFromMap(
            java.util.IdentityHashMap<Socket, Boolean>()
        )
    )

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.MINUTES)
        .writeTimeout(2, TimeUnit.MINUTES)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val logDir: File by lazy {
        File(getExternalFilesDir(null) ?: filesDir, "logs").apply { mkdirs() }
    }

    override fun onCreate() {
        super.onCreate()
        ThinkingConfigManager.init(this)
        loadPersistedConfig()
        createNotificationChannel()
        log("ℹ️ ProxyService onCreate")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null) {
            targetApi = intent.getStringExtra("targetApi")?.trim()?.ifBlank { DEFAULT_TARGET_API } ?: targetApi
            apiKey = intent.getStringExtra("apiKey")?.trim()?.ifBlank { DEFAULT_API_KEY } ?: apiKey
            providerType = intent.getStringExtra("providerType")?.trim()?.ifBlank { "OpenAI Compatible" } ?: providerType
            outputProtocol = intent.getStringExtra("outputProtocol")?.trim()?.ifBlank { "OpenAI-compatible" } ?: outputProtocol
            realModel = intent.getStringExtra("realModel")?.trim()?.ifBlank { DEFAULT_MODEL } ?: realModel
            proxyHost = intent.getStringExtra("proxyHost")?.trim()?.ifBlank { DEFAULT_PROXY_HOST } ?: proxyHost
            proxyPort = intent.getIntExtra("proxyPort", proxyPort).takeIf { it in 1..65535 } ?: DEFAULT_PROXY_PORT
            if (intent.hasExtra("routeListenEnabled")) {
                routeListenEnabled = intent.getBooleanExtra("routeListenEnabled", routeListenEnabled)
            }
            if (intent.hasExtra("routeListenPort")) {
                routeListenPort = intent.getIntExtra("routeListenPort", routeListenPort)
                    .takeIf { it in 1..65535 } ?: DEFAULT_ROUTE_LISTEN_PORT
            }

            if (intent.action == ACTION_SET_ROUTE_MODE) {
                savePersistedConfig()
                if (isRunning) {
                    if (routeListenEnabled) startRouteListener() else stopRouteListener()
                }
                return START_STICKY
            }

            savePersistedConfig()
        }

        if (!isRunning) {
            startForeground(NOTIFICATION_ID, buildNotification("启动中…"))
            startProxyServer()
        }
        return START_STICKY
    }

    private fun loadPersistedConfig() {
        val prefs = getSharedPreferences("proxy_config", Context.MODE_PRIVATE)
        targetApi = prefs.getString("targetApi", DEFAULT_TARGET_API)?.trim().ifNullOrBlank(DEFAULT_TARGET_API)
        apiKey = prefs.getString("apiKey", DEFAULT_API_KEY)?.trim().ifNullOrBlank(DEFAULT_API_KEY)
        providerType = prefs.getString("providerType", "OpenAI Compatible")?.trim().ifNullOrBlank("OpenAI Compatible")
        outputProtocol = prefs.getString("outputProtocol", "OpenAI-compatible")?.trim().ifNullOrBlank("OpenAI-compatible")
        realModel = prefs.getString("realModel", DEFAULT_MODEL)?.trim().ifNullOrBlank(DEFAULT_MODEL)
        proxyHost = prefs.getString("proxyHost", DEFAULT_PROXY_HOST)?.trim().ifNullOrBlank(DEFAULT_PROXY_HOST)
        proxyPort = prefs.getInt("proxyPort", DEFAULT_PROXY_PORT).takeIf { it in 1..65535 } ?: DEFAULT_PROXY_PORT
        routeListenEnabled = prefs.getBoolean("routeListenEnabled", false)
        routeListenPort = prefs.getInt("routeListenPort", DEFAULT_ROUTE_LISTEN_PORT)
            .takeIf { it in 1..65535 } ?: DEFAULT_ROUTE_LISTEN_PORT
    }

    private fun savePersistedConfig() {
        getSharedPreferences("proxy_config", Context.MODE_PRIVATE).edit()
            .putString("targetApi", targetApi)
            .putString("apiKey", apiKey)
            .putString("providerType", providerType)
            .putString("outputProtocol", outputProtocol)
            .putString("realModel", realModel)
            .putString("proxyHost", proxyHost)
            .putInt("proxyPort", proxyPort)
            .putBoolean("routeListenEnabled", routeListenEnabled)
            .putInt("routeListenPort", routeListenPort)
            .apply()
    }

    private fun String?.ifNullOrBlank(default: String): String =
        if (this == null || this.isBlank()) default else this

    private fun startProxyServer() {
        try {
            httpServer?.stop()
            httpServer = ProxyServer(proxyHost, proxyPort)
            httpServer?.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            isRunning = true
            updateNotification("运行中 · $proxyHost:$proxyPort")
            log("✅ 代理已启动：http://$proxyHost:$proxyPort")
            log("✅ Android Studio Local Provider 使用端口：$proxyPort")
            log("✅ 当前对外模型：$realModel")
            log("✅ 转发至下游协议：$outputProtocol")
            if (routeListenEnabled) {
                startRouteListener()
            } else {
                log("ℹ️ 路由监听模式：关闭")
            }
            sendLogToActivity("✅ 代理服务已启动：http://$proxyHost:$proxyPort")
        } catch (e: Exception) {
            isRunning = false
            Log.e(TAG, "Failed to start proxy server", e)
            logException("启动代理失败", e)
            updateNotification("启动失败")
            stopSelf()
        }
    }

    private fun stopProxyServer() {
        try {
            stopRouteListener()
            httpServer?.stop()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping proxy server", e)
            logException("停止代理服务异常", e)
        } finally {
            httpServer = null
            isRunning = false
            log("🛑 代理服务已停止")
            sendLogToActivity("🛑 代理服务已停止")
        }
    }

    override fun onDestroy() {
        stopProxyServer()
        routeClientExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "AI代理转发服务",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "AI API 转发前台服务"
                setShowBadge(false)
                enableVibration(false)
                enableLights(false)
                setSound(null, null)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(content: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("AI 转发服务")
            .setContentText(content)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(content: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(content))
    }

    private fun sendLogToActivity(message: String) {
        Intent(MainActivity.ACTION_LOG_UPDATE).apply {
            setPackage(packageName)
            putExtra("log", message)
        }.also(::sendBroadcast)
    }

    private fun log(message: String) {
        Log.d(TAG, message)
        try {
            val logFile = File(logDir, "proxy.log")
            val timestamp = java.text.SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss.SSS",
                Locale.getDefault()
            ).format(java.util.Date())
            logFile.appendText("[$timestamp] $message\n")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write log", e)
        }
        sendLogToActivity(message)
    }

    private fun logException(context: String, e: Throwable) {
        val stack = e.stackTraceToString()
        log("❌ $context: ${e.javaClass.simpleName}: ${e.message}\n$stack")
    }


    /**
     * 路由监听模式：
     * - 仅在 routeListenEnabled=true 时启动；
     * - 监听 0.0.0.0:routeListenPort，允许同一局域网设备连接；
     * - 上游地址从 targetApi 的 scheme/host/port 中提取；
     * - 不解析、不修改 TCP 内容，只做双向字节流复制。
     */
    private fun startRouteListener() {
        if (!routeListenEnabled) {
            stopRouteListener()
            return
        }
        if (routeRunning) return

        val upstream = resolveRouteUpstream() ?: run {
            log("❌ 路由监听启动失败：无法从 targetApi 解析上游地址：$targetApi")
            return
        }

        try {
            routeServerSocket = ServerSocket(routeListenPort, 64, java.net.InetAddress.getByName(DEFAULT_ROUTE_LISTEN_HOST))
            routeRunning = true
            routeAcceptThread = Thread({
                log("🛣️ 路由监听模式已开启：$DEFAULT_ROUTE_LISTEN_HOST:$routeListenPort -> ${upstream.first}:${upstream.second}")
                while (routeRunning) {
                    try {
                        val downstream = routeServerSocket?.accept() ?: break
                        routeClientExecutor.execute {
                            handleRouteConnection(downstream, upstream.first, upstream.second)
                        }
                    } catch (e: SocketException) {
                        if (routeRunning) logException("路由监听 accept 异常", e)
                    } catch (e: Exception) {
                        if (routeRunning) logException("路由监听 accept 异常", e)
                    }
                }
            }, "RouteAccept")
            routeAcceptThread?.start()
            updateNotification(
                if (isRunning) {
                    "运行中 · $proxyHost:$proxyPort · 路由:$routeListenPort"
                } else {
                    "路由监听中 · $routeListenPort"
                }
            )
        } catch (e: Exception) {
            routeRunning = false
            try { routeServerSocket?.close() } catch (_: Exception) {}
            routeServerSocket = null
            routeAcceptThread = null
            logException("启动路由监听失败", e)
        }
    }

    private fun stopRouteListener() {
        routeRunning = false
        try { routeServerSocket?.close() } catch (_: Exception) {}
        routeServerSocket = null
        routeAcceptThread?.interrupt()
        routeAcceptThread = null

        synchronized(activeRouteSockets) {
            activeRouteSockets.toList().forEach { socket ->
                try { socket.close() } catch (_: Exception) {}
            }
            activeRouteSockets.clear()
        }

        if (routeListenEnabled) {
            log("🛑 路由监听模式已停止")
        }
        updateNotification(if (isRunning) "运行中 · $proxyHost:$proxyPort" else "已停止")
    }

    private fun resolveRouteUpstream(): Pair<String, Int>? {
        return try {
            val uri = URI(targetApi.trim())
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            val port = when {
                uri.port in 1..65535 -> uri.port
                scheme == "https" -> 443
                scheme == "http" -> 80
                else -> return null
            }
            host to port
        } catch (_: Exception) {
            null
        }
    }

    private fun handleRouteConnection(
        downstream: Socket,
        upstreamHost: String,
        upstreamPort: Int
    ) {
        var upstream: Socket? = null
        try {
            downstream.tcpNoDelay = true
            downstream.keepAlive = true
            upstream = Socket(upstreamHost, upstreamPort).apply {
                tcpNoDelay = true
                keepAlive = true
            }

            activeRouteSockets.add(downstream)
            activeRouteSockets.add(upstream)

            val remote = downstream.remoteSocketAddress?.toString() ?: "unknown"
            log("🔌 路由连接：$remote -> $upstreamHost:$upstreamPort")

            val upstreamSocket = upstream
            val downToUp = Thread({
                copyRouteStream(
                    source = downstream.getInputStream(),
                    target = upstreamSocket.getOutputStream(),
                    direction = "下游→上游"
                )
            }, "RouteDownToUp")

            val upToDown = Thread({
                copyRouteStream(
                    source = upstreamSocket.getInputStream(),
                    target = downstream.getOutputStream(),
                    direction = "上游→下游"
                )
            }, "RouteUpToDown")

            downToUp.start()
            upToDown.start()

            downToUp.join()
            upToDown.interrupt()
            try { upstreamSocket.shutdownOutput() } catch (_: Exception) {}
            try { downstream.shutdownOutput() } catch (_: Exception) {}
            upToDown.join(1000)
        } catch (e: Exception) {
            if (routeRunning) {
                log("⚠️ 路由连接失败：${e.javaClass.simpleName}: ${e.message}")
            }
        } finally {
            activeRouteSockets.remove(downstream)
            upstream?.let { activeRouteSockets.remove(it) }
            try { downstream.close() } catch (_: Exception) {}
            try { upstream?.close() } catch (_: Exception) {}
            log("🔌 路由连接结束")
        }
    }

    private fun copyRouteStream(source: InputStream, target: OutputStream, direction: String) {
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        try {
            while (routeRunning) {
                val read = source.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                target.write(buffer, 0, read)
                target.flush()
                total += read
            }
        } catch (_: SocketException) {
            // 对端主动断开时属于正常结束。
        } catch (e: Exception) {
            if (routeRunning) {
                log("⚠️ 路由 $direction 传输异常：${e.javaClass.simpleName}: ${e.message}")
            }
        } finally {
            log("📦 路由 $direction 结束，共传输 ${total} 字节")
        }
    }

    inner class ProxyServer(host: String, port: Int) : NanoHTTPD(host, port) {
        override fun serve(session: IHTTPSession): Response {
            val uri = session.uri
            val method = session.method
            log("📡 ${method.name} $uri from ${session.remoteIpAddress}")

            return try {
                when {
                    method == Method.GET && (uri == "/" || uri == "/health" || uri == "/v1/health") ->
                        jsonResponse(
                            Response.Status.OK,
                            JSONObject()
                                .put("ok", true)
                                .put("service", "aizhuanfa")
                                .put("model", realModel)
                                .put("output_protocol", outputProtocol)
                                .toString()
                        )

                    method == Method.GET && isModelsPathForOutputProtocol(uri) ->
                        buildModelsResponseForOutputProtocol()

                    method == Method.GET && uri.startsWith("/v1/models/") && outputProtocol.equals("OpenAI-compatible", true) ->
                        buildSingleModelResponse(uri.removePrefix("/v1/models/"))

                    method == Method.GET && uri == "/api/tags" && outputProtocol.equals("Ollama", true) ->
                        buildOllamaTagsResponse()

                    method == Method.GET && uri == "/api/version" && outputProtocol.equals("Ollama", true) ->
                        jsonResponse(Response.Status.OK, "{\"version\":\"0.0.1-aizhuanfa\"}")

                    method == Method.POST && (uri == "/api/show" || uri == "/api/show/") && outputProtocol.equals("Ollama", true) ->
                        handleOllamaShow(session)

                    method == Method.POST && isChatPathForOutputProtocol(uri) ->
                        handleDownstreamChat(session)

                    method == Method.POST && uri == "/v1/completions" && outputProtocol.equals("OpenAI-compatible", true) ->
                        handleCompletions(session)

                    method == Method.OPTIONS ->
                        newFixedLengthResponse(Response.Status.OK, "text/plain", "")

                    else -> {
                        log("⚠️ 未匹配路径：${method.name} $uri；当前下游协议=$outputProtocol")
                        jsonResponse(Response.Status.NOT_FOUND, errorJson("Not found for output protocol $outputProtocol: $uri"))
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "serve() error", e)
                logException("serve() 异常", e)
                jsonResponse(
                    Response.Status.INTERNAL_ERROR,
                    errorJson(e.message ?: "Internal server error")
                )
            }
        }

        /**
         * 下游协议入口：这里的 outputProtocol 只控制“客户端如何调用本代理以及本代理如何返回”。
         * 它绝不会决定上游服务商协议；上游协议由 providerType 决定。
         */
        private fun handleDownstreamChat(session: IHTTPSession): Response {
            return try {
                val raw = readJsonBody(session)
                val canonical = parseDownstreamRequest(raw, outputProtocol, session.uri)
                canonical.put("model", realModel)
                normalizeOpenAIRequest(canonical)
                applyThinkingGuide(canonical)

                val downstreamStream = canonical.optBoolean("stream", false)
                // 上游协议完全由服务商类型决定；这里得到统一的 OpenAI 风格内部响应。
                executeProviderRequest(canonical, stream = false).use { upstream ->
                    val code = upstream.code
                    val upstreamText = upstream.body?.string().orEmpty()
                    logResponseBody(code, upstreamText)

                    if (code !in 200..299) {
                        return fixedResponse(code, "application/json", upstreamText)
                    }

                    val outputBody = convertOpenAiResponseToOutputProtocol(
                        upstreamText,
                        outputProtocol,
                        realModel,
                        downstreamStream,
                        session.uri
                    )

                    if (downstreamStream) {
                        return buildDownstreamStreamingResponse(
                            outputProtocol,
                            outputBody,
                            realModel
                        )
                    }

                    fixedResponse(code, outputContentType(outputProtocol), outputBody)
                }
            } catch (e: Exception) {
                Log.e(TAG, "downstream proxy error", e)
                logException("下游 $outputProtocol 转发失败", e)
                jsonResponse(
                    Response.Status.INTERNAL_ERROR,
                    errorJson(e.message ?: "Internal server error")
                )
            }
        }

        private fun isChatPathForOutputProtocol(uri: String): Boolean {
            return when (outputProtocol.trim().lowercase()) {
                "anthropic" -> uri == "/v1/messages" || uri == "/messages"
                "google gemini" -> uri.matches(Regex("/v1beta/models/[^/]+:generateContent")) ||
                    uri.matches(Regex("/v1beta/models/[^/]+:streamGenerateContent"))
                "ollama" -> uri == "/api/chat" || uri == "/api/generate"
                else -> uri == "/v1/chat/completions" || uri == "/chat/completions"
            }
        }

        private fun isModelsPathForOutputProtocol(uri: String): Boolean {
            return when (outputProtocol.trim().lowercase()) {
                "anthropic" -> uri == "/v1/models" || uri == "/models"
                "google gemini" -> uri == "/v1beta/models" || uri == "/models"
                "ollama" -> uri == "/api/tags"
                else -> uri == "/v1/models" || uri == "/models"
            }
        }

        private fun parseDownstreamRequest(raw: JSONObject, protocol: String, uri: String): JSONObject {
            return when (protocol.trim().lowercase()) {
                "anthropic" -> parseAnthropicRequest(raw)
                "google gemini" -> parseGeminiRequest(raw)
                "ollama" -> parseOllamaRequest(raw, uri)
                else -> JSONObject(raw.toString())
            }
        }

        private fun parseAnthropicRequest(raw: JSONObject): JSONObject {
            val out = JSONObject()
            out.put("model", raw.optString("model", realModel))
            out.put("messages", raw.optJSONArray("messages") ?: JSONArray())
            out.put("stream", raw.optBoolean("stream", false))
            if (raw.has("max_tokens")) out.put("max_tokens", raw.opt("max_tokens"))
            if (raw.has("temperature")) out.put("temperature", raw.opt("temperature"))
            if (raw.has("top_p")) out.put("top_p", raw.opt("top_p"))
            if (raw.has("stop_sequences")) out.put("stop", raw.opt("stop_sequences"))
            if (raw.has("tools")) out.put("tools", raw.opt("tools"))
            if (raw.has("tool_choice")) out.put("tool_choice", raw.opt("tool_choice"))

            val system = raw.opt("system")
            if (system != null) {
                val systemText = extractText(system)
                if (systemText.isNotBlank()) {
                    val messages = out.optJSONArray("messages") ?: JSONArray()
                    val rebuilt = JSONArray().put(
                        JSONObject().put("role", "system").put("content", systemText)
                    )
                    for (i in 0 until messages.length()) rebuilt.put(messages.opt(i))
                    out.put("messages", rebuilt)
                }
            }
            return out
        }

        private fun parseGeminiRequest(raw: JSONObject): JSONObject {
            val out = JSONObject()
            out.put("model", realModel)
            out.put("messages", JSONArray())
            out.put("stream", raw.optBoolean("stream", false))

            val messages = out.getJSONArray("messages")
            val systemInstruction = raw.optJSONObject("systemInstruction")
            if (systemInstruction != null) {
                messages.put(JSONObject().put("role", "system").put("content", extractGeminiParts(systemInstruction.optJSONArray("parts"))))
            }

            val contents = raw.optJSONArray("contents") ?: JSONArray()
            for (i in 0 until contents.length()) {
                val item = contents.optJSONObject(i) ?: continue
                val role = if (item.optString("role").equals("model", true)) "assistant" else "user"
                val text = extractGeminiParts(item.optJSONArray("parts"))
                messages.put(JSONObject().put("role", role).put("content", text))
            }

            raw.optJSONObject("generationConfig")?.let { cfg ->
                if (cfg.has("temperature")) out.put("temperature", cfg.opt("temperature"))
                if (cfg.has("topP")) out.put("top_p", cfg.opt("topP"))
                if (cfg.has("maxOutputTokens")) out.put("max_tokens", cfg.opt("maxOutputTokens"))
                if (cfg.has("stopSequences")) out.put("stop", cfg.opt("stopSequences"))
            }
            return out
        }

        private fun parseOllamaRequest(raw: JSONObject, uri: String): JSONObject {
            val out = JSONObject(raw.toString())
            out.put("model", raw.optString("model", realModel))
            val messages = raw.optJSONArray("messages")
            if (messages != null) {
                out.put("messages", messages)
            } else if (raw.has("prompt")) {
                out.put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", raw.optString("prompt"))))
            } else {
                out.put("messages", JSONArray())
            }
            out.put("stream", raw.optBoolean("stream", false))
            raw.optJSONObject("options")?.let { options ->
                if (options.has("temperature")) out.put("temperature", options.opt("temperature"))
                if (options.has("top_p")) out.put("top_p", options.opt("top_p"))
            }
            return out
        }

        private fun extractGeminiParts(parts: JSONArray?): String {
            if (parts == null) return ""
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val text = part.optString("text")
                if (text.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append('\n')
                    sb.append(text)
                }
            }
            return sb.toString()
        }

        private fun handleCompletions(session: IHTTPSession): Response {
            val json = readJsonBody(session)
            val prompt = json.optString("prompt")
            val messages = JSONArray().apply {
                put(
                    JSONObject()
                        .put("role", "user")
                        .put("content", prompt)
                )
            }

            val translated = JSONObject(json.toString()).apply {
                put("messages", messages)
                put("model", realModel)
            }

            sessionToJsonResponse(translated)
            return proxyChatJson(translated)
        }

        private fun sessionToJsonResponse(json: JSONObject) {
            log("📥 /v1/completions 已转换为 chat/completions")
        }

        private fun proxyChatJson(json: JSONObject): Response {
            return try {
                normalizeOpenAIRequest(json)
                applyThinkingGuide(json)
                executeProviderRequest(json, stream = false).use { upstream ->
                    val text = upstream.body?.string().orEmpty()
                    logResponseBody(upstream.code, text)
                    if (!upstream.isSuccessful) {
                        return fixedResponse(upstream.code, "application/json", text)
                    }
                    fixedResponse(
                        upstream.code,
                        outputContentType("OpenAI-compatible"),
                        text
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "completions proxy error", e)
                logException("completions 转发失败", e)
                jsonResponse(
                    Response.Status.INTERNAL_ERROR,
                    errorJson(e.message ?: "Internal server error")
                )
            }
        }

        private fun handleOllamaChat(session: IHTTPSession): Response {
            return try {
                val ollama = readJsonBody(session)
                val messages = ollama.optJSONArray("messages") ?: JSONArray()

                val openAi = JSONObject().apply {
                    put("model", realModel)
                    put("messages", messages)
                    put("stream", false)

                    ollama.opt("temperature")?.let { put("temperature", it) }
                    ollama.opt("top_p")?.let { put("top_p", it) }
                    ollama.opt("tools")?.let { put("tools", it) }
                    ollama.opt("tool_choice")?.let { put("tool_choice", it) }
                }

                val upstream = executeProviderRequest(openAi, stream = false)

                upstream.use { response ->
                    val responseText = response.body?.string().orEmpty()
                    logResponseBody(response.code, responseText)

                    if (!response.isSuccessful) {
                        return fixedResponse(
                            response.code,
                            "application/json",
                            responseText
                        )
                    }

                    val ollamaResponse = openAiToOllamaResponse(responseText)
                    val streamRequested = ollama.optBoolean("stream", false)

                    if (streamRequested) {
                        return injectCompatHeaders(
                            newFixedLengthResponse(
                                Response.Status.OK,
                                "application/x-ndjson; charset=utf-8",
                                ollamaResponse + "\n"
                            )
                        )
                    }

                    return jsonResponse(Response.Status.OK, ollamaResponse)
                }
            } catch (e: Exception) {
                Log.e(TAG, "ollama chat error", e)
                logException("/api/chat 转发失败", e)
                jsonResponse(
                    Response.Status.INTERNAL_ERROR,
                    errorJson(e.message ?: "Internal server error")
                )
            }
        }

        private fun handleOllamaGenerate(session: IHTTPSession): Response {
            return try {
                val ollama = readJsonBody(session)
                val prompt = ollama.optString("prompt")

                val openAi = JSONObject().apply {
                    put("model", realModel)
                    put(
                        "messages",
                        JSONArray().put(
                            JSONObject()
                                .put("role", "user")
                                .put("content", prompt)
                        )
                    )
                    put("stream", false)

                    ollama.opt("temperature")?.let { put("temperature", it) }
                    ollama.opt("top_p")?.let { put("top_p", it) }
                }

                executeProviderRequest(openAi, stream = false).use { response ->
                    val text = response.body?.string().orEmpty()
                    logResponseBody(response.code, text)

                    if (!response.isSuccessful) {
                        return fixedResponse(
                            response.code,
                            "application/json",
                            text
                        )
                    }

                    val message = extractAssistantContent(text)

                    val result = JSONObject().apply {
                        put("model", realModel)
                        put("created_at", java.time.Instant.now().toString())
                        put("response", message)
                        put("done", true)
                    }.toString()

                    if (ollama.optBoolean("stream", false)) {
                        return injectCompatHeaders(
                            newFixedLengthResponse(
                                Response.Status.OK,
                                "application/x-ndjson; charset=utf-8",
                                result + "\n"
                            )
                        )
                    }

                    return jsonResponse(Response.Status.OK, result)
                }
            } catch (e: Exception) {
                Log.e(TAG, "ollama generate error", e)
                logException("/api/generate 转发失败", e)
                jsonResponse(
                    Response.Status.INTERNAL_ERROR,
                    errorJson(e.message ?: "Internal server error")
                )
            }
        }

        private fun handleOllamaShow(session: IHTTPSession): Response {
            val json = readJsonBody(session)
            val requestedModel = json
                .optString("name", realModel)
                .ifBlank { realModel }

            return if (requestedModel == realModel) {
                jsonResponse(
                    Response.Status.OK,
                    JSONObject().apply {
                        put("name", realModel)
                        put("model", realModel)
                        put(
                            "details",
                            JSONObject().apply {
                                put("family", "deepseek")
                                put("parameter_size", "remote")
                                put("format", "api-proxy")
                            }
                        )
                    }.toString()
                )
            } else {
                jsonResponse(
                    Response.Status.NOT_FOUND,
                    errorJson("model '${requestedModel}' not found")
                )
            }
        }


        /**
         * 根据用户选择的服务商类型选择真正的上游协议。
         * 服务商类型决定上游请求和上游响应协议；outputProtocol 不参与这里的选择。
         * 上游响应统一转换为内部 OpenAI-compatible 表示，随后再交给下游输出协议适配器。
         */
        private fun executeProviderRequest(json: JSONObject, stream: Boolean): okhttp3.Response {
            return when (providerType.trim()) {
                "Anthropic" -> executeAnthropic(json, stream)
                "Google Gemini" -> executeGemini(json, stream)
                "Ollama" -> executeOllama(json, stream)
                else -> executeOpenAiCompatible(json, stream)
            }
        }

        private fun executeAnthropic(json: JSONObject, stream: Boolean): okhttp3.Response {
            val request = JSONObject(json.toString()).apply {
                put("model", realModel)
            }
            normalizeOpenAIRequest(request)
            applyThinkingGuide(request)

            val messages = JSONArray()
            var systemText = ""
            val inputMessages = request.optJSONArray("messages") ?: JSONArray()
            for (i in 0 until inputMessages.length()) {
                val msg = inputMessages.optJSONObject(i) ?: continue
                val role = msg.optString("role", "user")
                val content = msg.opt("content")
                if (role.equals("system", true)) {
                    val text = extractText(content)
                    if (text.isNotBlank()) systemText = if (systemText.isBlank()) text else "$systemText\n$text"
                    continue
                }
                val anthropicRole = if (role.equals("assistant", true)) "assistant" else "user"
                val contentArray = JSONArray()
                if (content is JSONArray) {
                    for (j in 0 until content.length()) {
                        val part = content.opt(j)
                        if (part is JSONObject) {
                            val type = part.optString("type")
                            when (type) {
                                "text" -> contentArray.put(JSONObject().put("type", "text").put("text", part.optString("text")))
                                "image_url" -> {
                                    val url = part.optJSONObject("image_url")?.optString("url").orEmpty()
                                    if (url.startsWith("data:")) {
                                        val comma = url.indexOf(',')
                                        if (comma > 0) {
                                            val meta = url.substring(5, comma)
                                            val data = url.substring(comma + 1)
                                            val mediaType = meta.substringBefore(';').ifBlank { "image/jpeg" }
                                            contentArray.put(JSONObject().put("type", "image").put("source", JSONObject()
                                                .put("type", "base64").put("media_type", mediaType).put("data", data)))
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    val text = extractText(content)
                    if (text.isNotBlank()) contentArray.put(JSONObject().put("type", "text").put("text", text))
                }
                messages.put(JSONObject().put("role", anthropicRole).put("content", contentArray))
            }

            val anthropic = JSONObject()
                .put("model", realModel)
                .put("messages", messages)
                .put("max_tokens", request.optInt("max_tokens", 4096))
                .put("stream", false)
            if (systemText.isNotBlank()) anthropic.put("system", systemText)
            if (request.has("temperature")) anthropic.put("temperature", request.opt("temperature"))
            if (request.has("top_p")) anthropic.put("top_p", request.opt("top_p"))
            if (request.has("stop")) anthropic.put("stop_sequences", request.opt("stop"))
            if (request.has("tools")) anthropic.put("tools", convertOpenAiToolsToAnthropic(request.optJSONArray("tools")))
            if (request.has("tool_choice")) anthropic.put("tool_choice", convertOpenAiToolChoiceToAnthropic(request.opt("tool_choice")))

            val url = targetApi.trimEnd('/').let {
                when {
                    it.endsWith("/v1/messages", true) -> it
                    it.endsWith("/v1", true) -> "$it/messages"
                    else -> "$it/v1/messages"
                }
            }
            val builder = Request.Builder().url(url)
                .post(anthropic.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("anthropic-version", "2023-06-01")
                .header("User-Agent", "aizhuanfa-android/1.0")
            if (apiKey.isNotBlank()) builder.header("x-api-key", apiKey)
            val upstream = okHttpClient.newCall(builder.build()).execute()
            val body = upstream.body?.string().orEmpty()
            val code = upstream.code
            upstream.close()
            val openAiBody = if (code in 200..299) anthropicToOpenAi(body, realModel) else body
            return syntheticResponse(code, if (code in 200..299) "application/json" else "application/json", openAiBody, stream)
        }

        private fun executeGemini(json: JSONObject, stream: Boolean): okhttp3.Response {
            val request = JSONObject(json.toString()).apply { put("model", realModel) }
            normalizeOpenAIRequest(request)
            applyThinkingGuide(request)
            val contents = JSONArray()
            var systemInstruction: JSONObject? = null
            val msgs = request.optJSONArray("messages") ?: JSONArray()
            for (i in 0 until msgs.length()) {
                val msg = msgs.optJSONObject(i) ?: continue
                val role = msg.optString("role", "user")
                val text = extractText(msg.opt("content"))
                if (role.equals("system", true)) {
                    systemInstruction = JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text)))
                } else {
                    contents.put(JSONObject()
                        .put("role", if (role.equals("assistant", true)) "model" else "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", text))))
                }
            }
            val generationConfig = JSONObject()
            request.opt("temperature")?.let { generationConfig.put("temperature", it) }
            request.opt("top_p")?.let { generationConfig.put("topP", it) }
            request.opt("max_tokens")?.let { generationConfig.put("maxOutputTokens", it) }
            request.opt("stop")?.let { generationConfig.put("stopSequences", it) }
            val gemini = JSONObject().put("contents", contents)
            systemInstruction?.let { gemini.put("systemInstruction", it) }
            if (generationConfig.length() > 0) gemini.put("generationConfig", generationConfig)

            val root = targetApi.trimEnd('/').removeSuffix("/v1beta").removeSuffix("/v1")
            var url = "$root/v1beta/models/${encodePath(realModel)}:generateContent"
            if (apiKey.isNotBlank()) url += "?key=${encodeQuery(apiKey)}"
            val builder = Request.Builder().url(url)
                .post(gemini.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("User-Agent", "aizhuanfa-android/1.0")
            val upstream = okHttpClient.newCall(builder.build()).execute()
            val body = upstream.body?.string().orEmpty()
            val code = upstream.code
            upstream.close()
            val openAiBody = if (code in 200..299) geminiToOpenAi(body, realModel) else body
            return syntheticResponse(code, "application/json", openAiBody, stream)
        }

        private fun executeOllama(json: JSONObject, stream: Boolean): okhttp3.Response {
            val request = JSONObject(json.toString()).apply { put("model", realModel); put("stream", false) }
            normalizeOpenAIRequest(request)
            applyThinkingGuide(request)
            val root = targetApi.trimEnd('/').removeSuffix("/v1")
            val url = if (root.endsWith("/api/chat")) root else "$root/api/chat"
            val builder = Request.Builder().url(url)
                .post(request.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("User-Agent", "aizhuanfa-android/1.0")
            if (apiKey.isNotBlank()) builder.header("Authorization", "Bearer $apiKey")
            val upstream = okHttpClient.newCall(builder.build()).execute()
            val body = upstream.body?.string().orEmpty()
            val code = upstream.code
            upstream.close()
            val openAiBody = if (code in 200..299) ollamaToOpenAi(body, realModel) else body
            return syntheticResponse(code, "application/json", openAiBody, stream)
        }

        private fun convertOpenAiResponseToOutputProtocol(
            openAiBody: String,
            protocol: String,
            model: String,
            stream: Boolean,
            uri: String
        ): String {
            return when (protocol.trim().lowercase()) {
                "anthropic" -> openAiToAnthropicResponse(openAiBody, model)
                "google gemini" -> openAiToGeminiResponse(openAiBody, model)
                "ollama" -> if (uri == "/api/generate") openAiToOllamaGenerateResponse(openAiBody) else openAiToOllamaResponse(openAiBody)
                else -> openAiBody
            }
        }

        private fun outputContentType(protocol: String): String {
            return when (protocol.trim().lowercase()) {
                "ollama" -> "application/json"
                else -> "application/json"
            }
        }

        private fun buildDownstreamStreamingResponse(
            protocol: String,
            body: String,
            model: String
        ): Response {
            return when (protocol.trim().lowercase()) {
                "anthropic" -> {
                    val root = JSONObject(body)
                    val messageId = root.optString("id", "msg-aizhuanfa")
                    val content = root.optJSONArray("content") ?: JSONArray()
                    val text = content.optJSONObject(0)?.optString("text").orEmpty()
                    val events = buildString {
                        append("event: message_start\n")
                        append("data: ").append(JSONObject().put("type", "message_start").put("message", root).toString()).append("\n\n")
                        append("event: content_block_start\n")
                        append("data: ").append(JSONObject().put("type", "content_block_start").put("index", 0).put("content_block", JSONObject().put("type", "text").put("text", "")).toString()).append("\n\n")
                        if (text.isNotEmpty()) {
                            append("event: content_block_delta\n")
                            append("data: ").append(JSONObject().put("type", "content_block_delta").put("index", 0).put("delta", JSONObject().put("type", "text_delta").put("text", text)).toString()).append("\n\n")
                        }
                        append("event: content_block_stop\n")
                        append("data: ").append(JSONObject().put("type", "content_block_stop").put("index", 0).toString()).append("\n\n")
                        append("event: message_stop\n")
                        append("data: ").append(JSONObject().put("type", "message_stop").put("id", messageId).toString()).append("\n\n")
                    }
                    newFixedLengthResponse(Response.Status.OK, "text/event-stream; charset=utf-8", events)
                }
                "google gemini" -> newFixedLengthResponse(
                    Response.Status.OK,
                    "application/json; charset=utf-8",
                    body + "\n"
                )
                "ollama" -> newFixedLengthResponse(
                    Response.Status.OK,
                    "application/x-ndjson; charset=utf-8",
                    body + "\n"
                )
                else -> {
                    val chunk = "data: $body\n\ndata: [DONE]\n\n"
                    newFixedLengthResponse(Response.Status.OK, "text/event-stream; charset=utf-8", chunk)
                }
            }
        }

        private fun openAiToAnthropicResponse(openAiBody: String, model: String): String {
            val root = JSONObject(openAiBody)
            val choice = root.optJSONArray("choices")?.optJSONObject(0)
            val message = choice?.optJSONObject("message") ?: JSONObject()
            val content = JSONArray()
            val text = message.optString("content")
            if (text.isNotEmpty()) content.put(JSONObject().put("type", "text").put("text", text))
            val toolCalls = message.optJSONArray("tool_calls")
            if (toolCalls != null) {
                for (i in 0 until toolCalls.length()) {
                    val call = toolCalls.optJSONObject(i) ?: continue
                    val fn = call.optJSONObject("function") ?: continue
                    val input = try { JSONObject(fn.optString("arguments", "{}")) } catch (_: Exception) { JSONObject() }
                    content.put(JSONObject()
                        .put("type", "tool_use")
                        .put("id", call.optString("id", "toolu-aizhuanfa-$i"))
                        .put("name", fn.optString("name"))
                        .put("input", input))
                }
            }
            val finish = choice?.optString("finish_reason", "stop") ?: "stop"
            return JSONObject().apply {
                put("id", root.optString("id", "msg-aizhuanfa"))
                put("type", "message")
                put("role", "assistant")
                put("model", model)
                put("content", content)
                put("stop_reason", if (finish == "tool_calls") "tool_use" else "end_turn")
                put("stop_sequence", JSONObject.NULL)
                root.optJSONObject("usage")?.let { u ->
                    put("usage", JSONObject()
                        .put("input_tokens", u.optInt("prompt_tokens", 0))
                        .put("output_tokens", u.optInt("completion_tokens", 0)))
                }
            }.toString()
        }

        private fun openAiToGeminiResponse(openAiBody: String, model: String): String {
            val root = JSONObject(openAiBody)
            val choice = root.optJSONArray("choices")?.optJSONObject(0)
            val message = choice?.optJSONObject("message") ?: JSONObject()
            val parts = JSONArray()
            val text = message.optString("content")
            if (text.isNotEmpty()) parts.put(JSONObject().put("text", text))
            val toolCalls = message.optJSONArray("tool_calls")
            if (toolCalls != null) {
                for (i in 0 until toolCalls.length()) {
                    val call = toolCalls.optJSONObject(i) ?: continue
                    val fn = call.optJSONObject("function") ?: continue
                    val args = try { JSONObject(fn.optString("arguments", "{}")) } catch (_: Exception) { JSONObject() }
                    parts.put(JSONObject().put("functionCall", JSONObject().put("name", fn.optString("name")).put("args", args)))
                }
            }
            val candidate = JSONObject()
                .put("content", JSONObject().put("role", "model").put("parts", parts))
                .put("finishReason", if (choice?.optString("finish_reason") == "tool_calls") "STOP" else "STOP")
                .put("index", 0)
            val out = JSONObject().put("candidates", JSONArray().put(candidate))
            root.optJSONObject("usage")?.let { u ->
                out.put("usageMetadata", JSONObject()
                    .put("promptTokenCount", u.optInt("prompt_tokens", 0))
                    .put("candidatesTokenCount", u.optInt("completion_tokens", 0))
                    .put("totalTokenCount", u.optInt("total_tokens", 0)))
            }
            return out.toString()
        }

        private fun openAiToOllamaGenerateResponse(openAiBody: String): String {
            val root = JSONObject(openAiBody)
            val choice = root.optJSONArray("choices")?.optJSONObject(0)
            val message = choice?.optJSONObject("message") ?: JSONObject()
            val content = message.optString("content")
            return JSONObject().apply {
                put("model", realModel)
                put("created_at", java.time.Instant.now().toString())
                put("response", content)
                put("done", true)
                root.optJSONObject("usage")?.let { usage ->
                    put("prompt_eval_count", usage.optInt("prompt_tokens", 0))
                    put("eval_count", usage.optInt("completion_tokens", 0))
                }
            }.toString()
        }

        private fun extractText(value: Any?): String {
            if (value == null) return ""
            if (value is String) return value
            if (value is JSONObject) return value.optString("text")
            if (value is JSONArray) {
                val sb = StringBuilder()
                for (i in 0 until value.length()) {
                    val o = value.optJSONObject(i) ?: continue
                    if (o.optString("type") == "text") sb.append(o.optString("text"))
                }
                return sb.toString()
            }
            return value.toString()
        }

        private fun convertOpenAiToolsToAnthropic(tools: JSONArray?): JSONArray {
            val out = JSONArray()
            if (tools == null) return out
            for (i in 0 until tools.length()) {
                val tool = tools.optJSONObject(i) ?: continue
                val fn = tool.optJSONObject("function") ?: tool
                val item = JSONObject()
                    .put("name", fn.optString("name"))
                    .put("description", fn.optString("description"))
                    .put("input_schema", fn.optJSONObject("parameters") ?: JSONObject())
                out.put(item)
            }
            return out
        }

        private fun convertOpenAiToolChoiceToAnthropic(choice: Any?): Any? {
            if (choice == null) return null
            if (choice is String) return choice
            val obj = choice as? JSONObject ?: return choice
            return when (obj.optString("type")) {
                "function" -> JSONObject().put("type", "tool").put("name", obj.optJSONObject("function")?.optString("name"))
                else -> obj
            }
        }

        private fun anthropicToOpenAi(body: String, model: String): String {
            val root = JSONObject(body)
            val blocks = root.optJSONArray("content") ?: JSONArray()
            val text = StringBuilder()
            val toolCalls = JSONArray()
            for (i in 0 until blocks.length()) {
                val block = blocks.optJSONObject(i) ?: continue
                when (block.optString("type")) {
                    "text" -> text.append(block.optString("text"))
                    "tool_use" -> toolCalls.put(JSONObject()
                        .put("id", block.optString("id"))
                        .put("type", "function")
                        .put("function", JSONObject().put("name", block.optString("name")).put("arguments", block.optJSONObject("input")?.toString() ?: "{}")))
                }
            }
            val message = JSONObject().put("role", "assistant").put("content", text.toString())
            if (toolCalls.length() > 0) message.put("tool_calls", toolCalls)
            val usage = root.optJSONObject("usage")
            return JSONObject().apply {
                put("id", root.optString("id", "chatcmpl-aizhuanfa"))
                put("object", "chat.completion")
                put("created", System.currentTimeMillis() / 1000)
                put("model", model)
                put("choices", JSONArray().put(JSONObject().put("index", 0).put("message", message).put("finish_reason", if (toolCalls.length() > 0) "tool_calls" else "stop")))
                if (usage != null) put("usage", JSONObject().put("prompt_tokens", usage.optInt("input_tokens", 0)).put("completion_tokens", usage.optInt("output_tokens", 0)).put("total_tokens", usage.optInt("input_tokens", 0) + usage.optInt("output_tokens", 0)))
            }.toString()
        }

        private fun geminiToOpenAi(body: String, model: String): String {
            val root = JSONObject(body)
            val candidate = root.optJSONArray("candidates")?.optJSONObject(0)
            val parts = candidate?.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
            val text = StringBuilder()
            for (i in 0 until parts.length()) text.append(parts.optJSONObject(i)?.optString("text").orEmpty())
            val finish = candidate?.optString("finishReason", "STOP")?.lowercase()?.let { if (it == "stop") "stop" else it } ?: "stop"
            val usage = root.optJSONObject("usageMetadata")
            return JSONObject().apply {
                put("id", "chatcmpl-aizhuanfa")
                put("object", "chat.completion")
                put("created", System.currentTimeMillis() / 1000)
                put("model", model)
                put("choices", JSONArray().put(JSONObject().put("index", 0).put("message", JSONObject().put("role", "assistant").put("content", text.toString())).put("finish_reason", finish)))
                if (usage != null) put("usage", JSONObject().put("prompt_tokens", usage.optInt("promptTokenCount", 0)).put("completion_tokens", usage.optInt("candidatesTokenCount", 0)).put("total_tokens", usage.optInt("totalTokenCount", 0)))
            }.toString()
        }

        private fun ollamaToOpenAi(body: String, model: String): String {
            val root = JSONObject(body)
            val msg = root.optJSONObject("message")
            val content = msg?.optString("content").orEmpty()
            return JSONObject().apply {
                put("id", "chatcmpl-aizhuanfa")
                put("object", "chat.completion")
                put("created", System.currentTimeMillis() / 1000)
                put("model", model)
                put("choices", JSONArray().put(JSONObject().put("index", 0).put("message", JSONObject().put("role", "assistant").put("content", content)).put("finish_reason", "stop")))
                put("usage", JSONObject().put("prompt_tokens", root.optInt("prompt_eval_count", 0)).put("completion_tokens", root.optInt("eval_count", 0)).put("total_tokens", root.optInt("prompt_eval_count", 0) + root.optInt("eval_count", 0)))
            }.toString()
        }

        /** 将已经规范化的 OpenAI 响应包装成可供 NanoHTTPD 返回的 okhttp Response。 */
        private fun syntheticResponse(code: Int, contentType: String, body: String, stream: Boolean): okhttp3.Response {
            val response = okhttp3.Response.Builder()
                .request(Request.Builder().url("http://127.0.0.1/").build())
                .protocol(okhttp3.Protocol.HTTP_1_1)
                .code(code)
                .message(if (code in 200..299) "OK" else "Upstream Error")
                .header("Content-Type", if (stream) "text/event-stream" else contentType)
                .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
                .build()
            if (!stream) return response
            val chunk = "data: $body\n\ndata: [DONE]\n\n"
            return response.newBuilder()
                .header("Content-Type", "text/event-stream")
                .body(chunk.toResponseBody("text/event-stream; charset=utf-8".toMediaType()))
                .build()
        }

        private fun encodeQuery(value: String): String =
            java.net.URLEncoder.encode(value, "UTF-8")

        private fun encodePath(value: String): String =
            value.split('/').joinToString("/") {
                java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20")
            }

        private fun executeOpenAiCompatible(
            json: JSONObject,
            stream: Boolean
        ): okhttp3.Response {
            val requestJson = JSONObject(json.toString()).apply {
                put("model", realModel)
                put("stream", stream)
            }

            // 所有最终上游请求都经过这里。
            normalizeOpenAIRequest(requestJson)
            applyThinkingGuide(requestJson)

            val requestUrl = buildChatCompletionsUrl(targetApi)

            log("📤 请求体：${requestJson.toString().take(4000)}")

            val requestBuilder = Request.Builder()
                .url(requestUrl)
                .post(
                    requestJson.toString()
                        .toRequestBody("application/json; charset=utf-8".toMediaType())
                )
                .header("Content-Type", "application/json")
                .header(
                    "Accept",
                    if (stream) "text/event-stream" else "application/json"
                )
                .header("User-Agent", "aizhuanfa-android/1.0")

            if (apiKey.isNotBlank()) {
                requestBuilder.header("Authorization", "Bearer $apiKey")
            }

            log("➡️ 上游：$requestUrl model=$realModel stream=$stream")

            return okHttpClient.newCall(requestBuilder.build()).execute()
        }

        private fun openAiToOllamaResponse(openAiBody: String): String {
            val root = JSONObject(openAiBody)

            val message = root
                .optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")

            val content = message?.optString("content").orEmpty()
            val reasoning = message?.optString("reasoning_content").orEmpty()
            val toolCalls = message?.optJSONArray("tool_calls")

            return JSONObject().apply {
                put("model", realModel)
                put("created_at", java.time.Instant.now().toString())

                put(
                    "message",
                    JSONObject().apply {
                        put("role", "assistant")
                        put(
                            "content",
                            if (content.isNotEmpty()) content else reasoning
                        )

                        if (toolCalls != null) {
                            put("tool_calls", toolCalls)
                        }
                    }
                )

                put("done", true)

                root.optJSONObject("usage")?.let { usage ->
                    put(
                        "prompt_eval_count",
                        usage.optInt("prompt_tokens", 0)
                    )
                    put(
                        "eval_count",
                        usage.optInt("completion_tokens", 0)
                    )
                }
            }.toString()
        }

        private fun extractAssistantContent(openAiBody: String): String {
            val root = JSONObject(openAiBody)

            val message = root
                .optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?: return ""

            val content = message.optString("content")

            return if (content.isNotEmpty()) {
                content
            } else {
                message.optString("reasoning_content")
            }
        }

        private fun readJsonBody(session: IHTTPSession): JSONObject {
            val files = HashMap<String, String>()
            session.parseBody(files)

            var body = files["postData"].orEmpty()

            if (body.isBlank()) {
                body = session.inputStream
                    .bufferedReader(Charsets.UTF_8)
                    .use { it.readText() }
            }

            if (body.isBlank()) {
                throw IllegalArgumentException("Empty request body")
            }

            log("📦 请求体长度：${body.toByteArray(Charsets.UTF_8).size}")

            return JSONObject(body)
        }

        private fun normalizeOpenAIRequest(json: JSONObject) {
            if (!json.has("stream")) {
                json.put("stream", false)
            }

            if (!json.has("model") || json.optString("model").isBlank()) {
                json.put("model", realModel)
            }
        }

        /**
         * 将 1 项目的思考引导模式迁移到实际上游转发请求。
         * 思考引导作为 system prompt 注入，而不是修改用户原始消息。
         */
        private fun applyThinkingGuide(json: JSONObject) {
            val prompt = ThinkingConfigManager.buildThinkingPrompt()
            if (prompt.isBlank()) return

            val messages = json.optJSONArray("messages") ?: JSONArray()
            val normalizedMessages = JSONArray()
            var systemIndex = -1

            for (i in 0 until messages.length()) {
                val item = messages.opt(i)
                if (item is JSONObject && item.optString("role").equals("system", ignoreCase = true)) {
                    systemIndex = i
                }
                normalizedMessages.put(item)
            }

            // 防止同一个请求在兼容路径上重复注入。
            val promptMarker = "【思考要求】"
            val englishMarker = "[Thinking requirement]"
            if (normalizedMessages.toString().contains(promptMarker) ||
                normalizedMessages.toString().contains(englishMarker)) {
                json.put("messages", normalizedMessages)
                return
            }

            if (systemIndex >= 0) {
                val systemMessage = normalizedMessages.optJSONObject(systemIndex)
                if (systemMessage != null) {
                    val existing = systemMessage.optString("content")
                    systemMessage.put("content", existing + prompt)
                    normalizedMessages.put(systemIndex, systemMessage)
                }
            } else {
                val rebuilt = JSONArray()
                rebuilt.put(
                    JSONObject()
                        .put("role", "system")
                        .put("content", prompt.trimStart())
                )
                for (i in 0 until normalizedMessages.length()) {
                    rebuilt.put(normalizedMessages.opt(i))
                }
                json.put("messages", rebuilt)
                log("🧠 已注入思考引导：${ThinkingConfigManager.getDepth().value}")
                return
            }

            json.put("messages", normalizedMessages)
            log("🧠 已注入思考引导：${ThinkingConfigManager.getDepth().value}")
        }

        private fun buildChatCompletionsUrl(base: String): String {
            val normalized = base.trimEnd('/')

            return when {
                normalized.endsWith("/chat/completions") ->
                    normalized

                normalized.endsWith("/v1") ->
                    "$normalized/chat/completions"

                else ->
                    "$normalized/v1/chat/completions"
            }
        }

        private fun buildModelsResponseForOutputProtocol(): Response {
            return when (outputProtocol.trim().lowercase()) {
                "anthropic" -> {
                    jsonResponse(
                        Response.Status.OK,
                        JSONObject().apply {
                            put("data", JSONArray().put(
                                JSONObject()
                                    .put("id", realModel)
                                    .put("type", "model")
                                    .put("display_name", realModel)
                                    .put("created_at", java.time.Instant.now().toString())
                            ))
                        }.toString()
                    )
                }
                "google gemini" -> {
                    jsonResponse(
                        Response.Status.OK,
                        JSONObject().apply {
                            put("models", JSONArray().put(
                                JSONObject()
                                    .put("name", "models/$realModel")
                                    .put("displayName", realModel)
                                    .put("supportedGenerationMethods", JSONArray().put("generateContent").put("streamGenerateContent"))
                            ))
                        }.toString()
                    )
                }
                "ollama" -> buildOllamaTagsResponse()
                else -> buildModelsResponse()
            }
        }

        private fun buildModelsResponse(): Response {
            val model = JSONObject().apply {
                put("id", realModel)
                put("object", "model")
                put("created", System.currentTimeMillis() / 1000)
                put("owned_by", "aizhuanfa")
            }

            val data = JSONArray().put(model)

            return jsonResponse(
                Response.Status.OK,
                JSONObject().apply {
                    put("object", "list")
                    put("data", data)
                }.toString()
            )
        }

        private fun buildSingleModelResponse(modelId: String): Response {
            return if (modelId == realModel) {
                jsonResponse(
                    Response.Status.OK,
                    JSONObject().apply {
                        put("id", realModel)
                        put("object", "model")
                        put("created", System.currentTimeMillis() / 1000)
                        put("owned_by", "aizhuanfa")
                    }.toString()
                )
            } else {
                jsonResponse(
                    Response.Status.NOT_FOUND,
                    errorJson("Model not found: $modelId")
                )
            }
        }

        private fun buildOllamaTagsResponse(): Response {
            val model = JSONObject().apply {
                put("name", realModel)
                put("model", realModel)
                put("modified_at", "1970-01-01T00:00:00Z")
                put("size", 0)
                put("digest", "aizhuanfa-proxy")

                put(
                    "details",
                    JSONObject().apply {
                        put("parent_model", "")
                        put("format", "api-proxy")
                        put("family", "deepseek")
                        put(
                            "families",
                            JSONArray().put("deepseek")
                        )
                        put("parameter_size", "remote")
                        put("quantization_level", "")
                    }
                )
            }

            return jsonResponse(
                Response.Status.OK,
                JSONObject().apply {
                    put("models", JSONArray().put(model))
                }.toString()
            )
        }

        private fun injectCompatHeaders(response: Response): Response {
            response.addHeader("Access-Control-Allow-Origin", "*")
            response.addHeader("Access-Control-Allow-Headers", "*")
            response.addHeader(
                "Access-Control-Allow-Methods",
                "GET,POST,OPTIONS"
            )
            return response
        }

        private fun jsonResponse(
            status: Response.Status,
            body: String
        ): Response =
            injectCompatHeaders(
                newFixedLengthResponse(
                    status,
                    "application/json; charset=utf-8",
                    body
                )
            )

        private fun fixedResponse(
            code: Int,
            contentType: String,
            body: String
        ): Response {
            val response = newFixedLengthResponse(
                Response.Status.lookup(code)
                    ?: Response.Status.INTERNAL_ERROR,
                contentType,
                body
            )

            return injectCompatHeaders(response)
        }

        private fun buildStreamingResponse(
            upstream: okhttp3.Response,
            contentType: String
        ): Response {
            val body = upstream.body
                ?: return jsonResponse(
                    Response.Status.OK,
                    ""
                )

            val inputStream = body.byteStream()
            val status =
                Response.Status.lookup(upstream.code)
                    ?: Response.Status.OK

            val wrappedStream = object : InputStream() {
                override fun read(): Int =
                    inputStream.read()

                override fun read(
                    b: ByteArray,
                    off: Int,
                    len: Int
                ): Int =
                    inputStream.read(b, off, len)

                override fun available(): Int =
                    inputStream.available()

                override fun close() {
                    try {
                        inputStream.close()
                    } finally {
                        upstream.close()
                        log("✅ 流式响应结束")
                    }
                }
            }

            return injectCompatHeaders(
                newChunkedResponse(
                    status,
                    contentType,
                    wrappedStream
                )
            )
        }

        private fun logResponseBody(
            code: Int,
            body: String
        ) {
            val limited =
                if (body.length > 4000) {
                    body.take(4000) + "…"
                } else {
                    body
                }

            log("📄 上游响应体[$code]：$limited")
        }

        private fun errorJson(message: String): String =
            JSONObject().apply {
                put(
                    "error",
                    JSONObject().apply {
                        put("message", message)
                        put("type", "proxy_error")
                    }
                )
            }.toString()
    }
}
