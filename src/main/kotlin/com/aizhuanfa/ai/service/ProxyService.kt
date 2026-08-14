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
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.util.Locale
import java.util.concurrent.TimeUnit

class ProxyService : Service() {
    companion object {
        const val DEFAULT_TARGET_API = "http://127.0.0.1:8765/v1"
        const val DEFAULT_API_KEY = "sk-deekseep-WZIRQks0Xz8ol54FXUj_DsXLfDvDTcyJ0iXtWskdEjA"
        const val DEFAULT_MODEL = "deepseek-reasoner"
        const val DEFAULT_PROXY_HOST = "127.0.0.1"
        const val DEFAULT_PROXY_PORT = 11434

        private const val CHANNEL_ID = "proxy_channel"
        // 改为 public，供 MainActivity 取消通知使用
        const val NOTIFICATION_ID = 1001
        private const val TAG = "ProxyService"
    }

    private var httpServer: ProxyServer? = null
    private var isRunning = false

    private var targetApi: String = DEFAULT_TARGET_API
    private var apiKey: String = DEFAULT_API_KEY
    private var realModel: String = DEFAULT_MODEL
    private var proxyHost: String = DEFAULT_PROXY_HOST
    private var proxyPort: Int = DEFAULT_PROXY_PORT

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
        loadPersistedConfig()
        createNotificationChannel()
        log("ℹ️ ProxyService onCreate")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null) {
            targetApi = intent.getStringExtra("targetApi")?.trim()?.ifBlank { DEFAULT_TARGET_API } ?: targetApi
            apiKey = intent.getStringExtra("apiKey")?.trim()?.ifBlank { DEFAULT_API_KEY } ?: apiKey
            realModel = intent.getStringExtra("realModel")?.trim()?.ifBlank { DEFAULT_MODEL } ?: realModel
            proxyHost = intent.getStringExtra("proxyHost")?.trim()?.ifBlank { DEFAULT_PROXY_HOST } ?: proxyHost
            proxyPort = intent.getIntExtra("proxyPort", proxyPort).takeIf { it in 1..65535 } ?: DEFAULT_PROXY_PORT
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
        realModel = prefs.getString("realModel", DEFAULT_MODEL)?.trim().ifNullOrBlank(DEFAULT_MODEL)
        proxyHost = prefs.getString("proxyHost", DEFAULT_PROXY_HOST)?.trim().ifNullOrBlank(DEFAULT_PROXY_HOST)
        proxyPort = prefs.getInt("proxyPort", DEFAULT_PROXY_PORT).takeIf { it in 1..65535 } ?: DEFAULT_PROXY_PORT
    }

    private fun savePersistedConfig() {
        getSharedPreferences("proxy_config", Context.MODE_PRIVATE).edit()
            .putString("targetApi", targetApi)
            .putString("apiKey", apiKey)
            .putString("realModel", realModel)
            .putString("proxyHost", proxyHost)
            .putInt("proxyPort", proxyPort)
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
            log("✅ 对外模型固定暴露为：$realModel")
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
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "AI转发服务",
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
                            "{\"ok\":true,\"service\":\"aizhuanfa\",\"model\":\"$realModel\"}"
                        )

                    method == Method.GET && (uri == "/v1/models" || uri == "/models") ->
                        buildModelsResponse()

                    method == Method.GET && uri.startsWith("/v1/models/") ->
                        buildSingleModelResponse(uri.removePrefix("/v1/models/"))

                    method == Method.GET && uri == "/api/tags" ->
                        buildOllamaTagsResponse()

                    method == Method.GET && uri == "/api/version" ->
                        jsonResponse(Response.Status.OK, "{\"version\":\"0.0.1-aizhuanfa\"}")

                    method == Method.POST && (uri == "/api/show" || uri == "/api/show/") ->
                        handleOllamaShow(session)

                    method == Method.POST && (uri == "/v1/chat/completions" || uri == "/chat/completions") ->
                        handleChatCompletions(session)

                    method == Method.POST && uri == "/api/chat" ->
                        handleOllamaChat(session)

                    method == Method.POST && uri == "/api/generate" ->
                        handleOllamaGenerate(session)

                    method == Method.POST && uri == "/v1/completions" ->
                        handleCompletions(session)

                    method == Method.OPTIONS ->
                        newFixedLengthResponse(Response.Status.OK, "text/plain", "")

                    else -> {
                        log("⚠️ 未匹配路径：${method.name} $uri")
                        jsonResponse(Response.Status.NOT_FOUND, errorJson("Not found: $uri"))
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

        private fun handleChatCompletions(session: IHTTPSession): Response {
            return try {
                val json = readJsonBody(session)
                val originalModel = json.optString("model")
                if (originalModel.isBlank()) {
                    json.put("model", realModel)
                } else if (originalModel != realModel) {
                    log("🔁 模型重写：$originalModel -> $realModel")
                    json.put("model", realModel)
                }

                normalizeOpenAIRequest(json)

                // 最终发送前强制检查一次：当上游模型为 deepseek-reasoner 时，
                // 无论客户端传入什么参数，都强制开启 Reasoner / 深度思考模式。
                forceDeepSeekReasoning(json)

                val streamRequested = json.optBoolean("stream", false)
                val requestUrl = buildChatCompletionsUrl(targetApi)
                val body = json.toString()

                log(
                    "📥 OpenAI 请求：model=${json.optString("model")}, " +
                        "stream=$streamRequested, bytes=${body.toByteArray().size}"
                )
                log("📤 请求体：${body.take(4000)}")
                log("➡️ 上游：$requestUrl")

                val requestBuilder = Request.Builder()
                    .url(requestUrl)
                    .post(
                        body.toRequestBody(
                            "application/json; charset=utf-8".toMediaType()
                        )
                    )
                    .header("Content-Type", "application/json")
                    .header(
                        "Accept",
                        if (streamRequested) "text/event-stream" else "application/json"
                    )
                    .header("User-Agent", "aizhuanfa-android/1.0")

                if (apiKey.isNotBlank()) {
                    requestBuilder.header("Authorization", "Bearer $apiKey")
                }

                okHttpClient.newCall(requestBuilder.build()).execute().use { upstream ->
                    val responseCode = upstream.code
                    val contentType = upstream.header("Content-Type")
                        ?: if (streamRequested) {
                            "text/event-stream"
                        } else {
                            "application/json"
                        }

                    log("⬅️ 上游响应：$responseCode $contentType")

                    if (
                        streamRequested ||
                        contentType.contains("text/event-stream", ignoreCase = true)
                    ) {
                        return buildStreamingResponse(upstream, contentType)
                    }

                    val responseText = upstream.body?.string().orEmpty()
                    logResponseBody(responseCode, responseText)
                    fixedResponse(responseCode, contentType, responseText)
                }
            } catch (e: Exception) {
                Log.e(TAG, "chat completions error", e)
                logException("chat/completions 转发失败", e)
                jsonResponse(
                    Response.Status.INTERNAL_ERROR,
                    errorJson(e.message ?: "Internal server error")
                )
            }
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

                // 最终发送前再次强制开启 Reasoner 深度思考模式。
                forceDeepSeekReasoning(json)

                val requestUrl = buildChatCompletionsUrl(targetApi)

                log("📤 请求体：${json.toString().take(4000)}")

                val builder = Request.Builder()
                    .url(requestUrl)
                    .post(
                        json.toString()
                            .toRequestBody("application/json; charset=utf-8".toMediaType())
                    )
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")

                if (apiKey.isNotBlank()) {
                    builder.header("Authorization", "Bearer $apiKey")
                }

                okHttpClient.newCall(builder.build()).execute().use { upstream ->
                    val type = upstream.header("Content-Type") ?: "application/json"
                    val text = upstream.body?.string().orEmpty()

                    logResponseBody(upstream.code, text)
                    fixedResponse(upstream.code, type, text)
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

                val upstream = executeOpenAi(openAi, stream = false)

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

                executeOpenAi(openAi, stream = false).use { response ->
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

        private fun executeOpenAi(
            json: JSONObject,
            stream: Boolean
        ): okhttp3.Response {
            val requestJson = JSONObject(json.toString()).apply {
                put("model", realModel)
                put("stream", stream)
            }

            // 所有最终上游请求都经过这里，因此这里是最后一道强制开关。
            normalizeOpenAIRequest(requestJson)

            // 在序列化并发送给上游之前，强制打开 DeepSeek Reasoner 深度思考。
            forceDeepSeekReasoning(requestJson)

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
         * 在最终发送到上游之前，强制开启 DeepSeek Reasoner 深度思考。
         *
         * 只有当请求模型确实为 deepseek-reasoner 时才注入，不影响其它模型。
         *
         * 上游代理可能识别不同的参数别名，因此同时发送：
         * - thinking_enabled=true
         * - deep_think=true
         * - enable_thinking=true
         * - thinking=true
         * - reasoning_effort=medium
         * - reasoning={"effort":"medium"}
         *
         * 上游代理可能识别不同的参数别名，因此这里同时注入常见兼容字段：
         * - thinking_enabled=true
         * - deep_think=true
         * - enable_thinking=true
         * - thinking=true
         * - reasoning_effort=medium
         * - reasoning={"effort":"medium"}
         *
         * 仅在模型为 deepseek-reasoner 时启用，不影响其它模型。
         */
        private fun forceDeepSeekReasoning(json: JSONObject) {
            val model = json.optString("model", realModel).trim()

            if (!model.equals("deepseek-reasoner", ignoreCase = true)) {
                return
            }

            // 无条件覆盖客户端传入的同名参数，确保最终请求一定开启深度思考。
            json.put("thinking_enabled", true)
            json.put("deep_think", true)
            json.put("enable_thinking", true)
            json.put("thinking", true)
            json.put("reasoning_effort", "medium")
            json.put(
                "reasoning",
                JSONObject().put("effort", "medium")
            )

            log(
                "🧠 DeepSeek Reasoner 深度思考已开启：" +
                    "thinking_enabled=true, " +
                    "deep_think=true, " +
                    "enable_thinking=true, " +
                    "thinking=true, " +
                    "reasoning_effort=medium, " +
                    "reasoning.effort=medium"
            )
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
