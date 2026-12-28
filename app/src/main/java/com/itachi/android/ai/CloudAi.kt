package com.itachi.android.ai

import com.itachi.android.core.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class AiProvider(
    val id: String,
    val name: String,
    val baseUrl: String,
    val keyPage: String,
    val costHint: String
) {
    val secretName: String get() = if (id == "gemini") "gemini" else "ai.$id"

    companion object {
        val all = listOf(
            AiProvider(
                id = "gemini",
                name = "Google Gemini",
                baseUrl = "https://generativelanguage.googleapis.com/v1beta",
                keyPage = "https://aistudio.google.com/apikey",
                costHint = "Recommended. Free tier available (uses native Gemini REST API)."
            ),
            AiProvider(
                id = "openai",
                name = "OpenAI (ChatGPT)",
                baseUrl = "https://api.openai.com/v1",
                keyPage = "https://platform.openai.com/api-keys",
                costHint = "Paid by use on your OpenAI account."
            ),
            AiProvider(
                id = "groq",
                name = "Groq",
                baseUrl = "https://api.groq.com/openai/v1",
                keyPage = "https://console.groq.com/keys",
                costHint = "Ultra-fast inference with a free tier."
            ),
            AiProvider(
                id = "openrouter",
                name = "OpenRouter",
                baseUrl = "https://openrouter.ai/api/v1",
                keyPage = "https://openrouter.ai/settings/keys",
                costHint = "One key for many models. ':free' models cost nothing."
            ),
            AiProvider(
                id = "anthropic",
                name = "Anthropic (Claude)",
                baseUrl = "https://api.anthropic.com/v1",
                keyPage = "https://platform.claude.com/settings/keys",
                costHint = "Paid by use on your Anthropic account."
            ),
            AiProvider(
                id = "custom",
                name = "Custom Server (Ollama / LM Studio)",
                baseUrl = "",
                keyPage = "",
                costHint = "Any OpenAI-compatible URL on your LAN or server."
            )
        )

        fun of(id: String?): AiProvider = all.firstOrNull { it.id == id } ?: all[0]

        /** Auto-detects provider from pasted API key prefix so users never get "not supported". */
        fun detectFromKey(rawKey: String): AiProvider? {
            val k = rawKey.trim().removePrefix("Bearer ").trim('"', '\'', ' ')
            return when {
                k.startsWith("AIza") -> of("gemini")
                k.startsWith("gsk_") -> of("groq")
                k.startsWith("sk-or-") -> of("openrouter")
                k.startsWith("sk-ant-") -> of("anthropic")
                k.startsWith("sk-") -> of("openai")
                else -> null
            }
        }
    }
}

data class ToolCall(
    val id: String,
    val name: String,
    val argsJson: String,
    val thoughtSignature: String? = null
)

data class ChatResponse(
    val text: String,
    val toolCalls: List<ToolCall> = emptyList(),
    val promptTokens: Long = 0,
    val completionTokens: Long = 0
)

/**
 * Multi-provider AI client:
 * - Uses Google's NATIVE Gemini v1beta REST API for Gemini keys (no fragile OpenAI-shim quirks!)
 * - Uses native Anthropic Messages API for Claude keys
 * - Uses OpenAI-compatible /chat/completions for OpenAI, Groq, OpenRouter, and Custom/Ollama
 * - Auto-detects provider from key prefix & cleans pasted whitespace/quotes
 */
class CloudAi(private val settings: SettingsStore) {

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    val chosen: AiProvider
        get() = AiProvider.of(settings.get("cloud.provider", "gemini"))

    fun baseUrl(p: AiProvider): String {
        val raw = if (p.id == "custom") settings.get("cloud.url", "") else p.baseUrl
        return raw.trim().trimEnd('/')
    }

    fun model(p: AiProvider): String {
        val saved = settings.get("cloud.model.${p.id}", "").removePrefix("models/")
        if (saved.isNotBlank()) return saved
        return when (p.id) {
            "gemini" -> "gemini-flash-latest"
            "openai" -> "gpt-4o-mini"
            "anthropic" -> "claude-3-5-sonnet-latest"
            "groq" -> "llama-3.3-70b-versatile"
            "openrouter" -> "google/gemini-2.0-flash-exp:free"
            else -> ""
        }
    }

    fun isReady(p: AiProvider = chosen): Boolean {
        val url = baseUrl(p)
        if (url.isBlank()) return false
        if (p.id != "custom" && !settings.hasSecret(p.secretName)) return false
        return model(p).isNotBlank()
    }

    val available: Boolean
        get() = settings.flag("mind.cloud", default = true) && isReady() &&
            settings.requestsToday() < settings.number("cloud.day", 400)

    private fun explain(p: AiProvider, code: Int, rawBody: String): String {
        val msg = runCatching {
            val jo = JSONObject(rawBody)
            val err = jo.opt("error")
            when (err) {
                is JSONObject -> err.optString("message")
                is String -> err
                else -> ""
            }
        }.getOrDefault("").replace(Regex("\\b(sk|gsk|AIza)[\\w\\-*.]{4,}"), "…").take(180)

        return when {
            code == 401 || code == 403 || (code == 400 && msg.contains("API key", ignoreCase = true)) ->
                "${p.name} refused the API key. Check that you copied the full key. $msg".trim()
            code == 402 -> "${p.name} says there is no credit left on your account."
            code == 404 -> "${p.name} doesn't recognize that model. Tap Verify & Fetch Models."
            code == 429 -> "${p.name} rate limit reached. Try again in a minute."
            code >= 500 -> "${p.name} server error ($code). Try again shortly."
            else -> "${p.name} returned HTTP $code. $msg".trim()
        }
    }

    suspend fun chat(
        messages: JSONArray,
        tools: JSONArray? = null,
        deep: Boolean = false,
        maxTokens: Int = 900,
        provider: AiProvider = chosen
    ): ChatResponse = withContext(Dispatchers.IO) {
        when (provider.id) {
            "gemini" -> chatGeminiNative(messages, tools, maxTokens, provider)
            "anthropic" -> chatAnthropicNative(messages, maxTokens, provider)
            else -> chatOpenAiCompat(messages, tools, deep, maxTokens, provider)
        }
    }

    /** Native Google Gemini REST API: works with 100% of Google AI Studio keys (AIza...). */
    private fun chatGeminiNative(
        messages: JSONArray,
        tools: JSONArray?,
        maxTokens: Int,
        provider: AiProvider
    ): ChatResponse {
        val key = settings.getSecret(provider.secretName)
            ?: throw IllegalStateException("Add a Gemini API key in Settings first.")
        val mdl = model(provider).removePrefix("models/")

        val sysParts = JSONArray()
        val contents = JSONArray()
        val toolNamesById = mutableMapOf<String, String>()

        for (i in 0 until messages.length()) {
            val m = messages.getJSONObject(i)
            val role = m.optString("role")
            when (role) {
                "system" -> {
                    val text = m.optString("content")
                    if (text.isNotBlank()) sysParts.put(JSONObject().put("text", text))
                }
                "user" -> {
                    contents.put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", m.optString("content"))))
                    )
                }
                "assistant" -> {
                    val parts = JSONArray()
                    val text = m.optString("content")
                    if (text.isNotBlank()) parts.put(JSONObject().put("text", text))
                    val tcArr = m.optJSONArray("tool_calls")
                    if (tcArr != null) {
                        for (j in 0 until tcArr.length()) {
                            val tc = tcArr.getJSONObject(j)
                            val fn = tc.getJSONObject("function")
                            val fnName = fn.getString("name")
                            val tcId = tc.optString("id", "call_$j")
                            toolNamesById[tcId] = fnName
                            val argsObj = runCatching { JSONObject(fn.optString("arguments", "{}")) }.getOrDefault(JSONObject())
                            val fcPart = JSONObject().put(
                                "functionCall",
                                JSONObject().put("name", fnName).put("args", argsObj)
                            )
                            val sig = tc.optString("thought_signature", "")
                            if (sig.isNotBlank()) {
                                fcPart.put("thoughtSignature", sig)
                            }
                            parts.put(fcPart)
                        }
                    }
                    if (parts.length() > 0) {
                        contents.put(JSONObject().put("role", "model").put("parts", parts))
                    }
                }
                "tool" -> {
                    val tcId = m.optString("tool_call_id")
                    val fnName = toolNamesById[tcId] ?: "tool_result"
                    val resultText = m.optString("content")
                    contents.put(
                        JSONObject()
                            .put("role", "user")
                            .put(
                                "parts",
                                JSONArray().put(
                                    JSONObject().put(
                                        "functionResponse",
                                        JSONObject()
                                            .put("name", fnName)
                                            .put("response", JSONObject().put("result", resultText))
                                    )
                                )
                            )
                    )
                }
            }
        }

        val body = JSONObject().apply {
            if (sysParts.length() > 0) {
                put("systemInstruction", JSONObject().put("parts", sysParts))
            }
            put("contents", contents)
            put("generationConfig", JSONObject().put("maxOutputTokens", maxTokens + 600))
            if (tools != null && tools.length() > 0) {
                val decls = JSONArray()
                for (i in 0 until tools.length()) {
                    val fn = tools.getJSONObject(i).optJSONObject("function") ?: continue
                    val d = JSONObject()
                        .put("name", fn.getString("name"))
                        .put("description", fn.optString("description"))
                    fn.optJSONObject("parameters")?.let { d.put("parameters", it) }
                    decls.put(d)
                }
                if (decls.length() > 0) {
                    put("tools", JSONArray().put(JSONObject().put("functionDeclarations", decls)))
                }
            }
        }

        val url = "${baseUrl(provider)}/models/$mdl:generateContent?key=$key"
        val req = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody(jsonMedia))
            .build()

        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException(explain(provider, resp.code, raw))
            }
            val root = JSONObject(raw)
            val candidates = root.optJSONArray("candidates")
                ?: throw IllegalStateException("Gemini returned no candidates.")
            if (candidates.length() == 0) {
                throw IllegalStateException("Gemini returned an empty response.")
            }
            val parts = candidates.getJSONObject(0).optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
            val textSb = StringBuilder()
            val calls = mutableListOf<ToolCall>()
            for (i in 0 until parts.length()) {
                val part = parts.getJSONObject(i)
                if (part.has("text")) {
                    // Skip internal Gemini thinking text parts from spoken/shown answer
                    if (!part.optBoolean("thought", false)) {
                        textSb.append(part.optString("text"))
                    }
                } else if (part.has("functionCall")) {
                    val fc = part.getJSONObject("functionCall")
                    val fnName = fc.optString("name")
                    val fnArgs = fc.optJSONObject("args")?.toString() ?: "{}"
                    val sig = part.optString("thoughtSignature", "").takeIf { it.isNotBlank() }
                    calls.add(ToolCall(id = "gem_call_${System.nanoTime()}_$i", name = fnName, argsJson = fnArgs, thoughtSignature = sig))
                }
            }
            val meta = root.optJSONObject("usageMetadata")
            val pTok = meta?.optLong("promptTokenCount", 0L) ?: 0L
            val cTok = meta?.optLong("candidatesTokenCount", 0L) ?: 0L
            settings.addUsage(provider.id, pTok, cTok)
            return ChatResponse(textSb.toString().trim(), calls, pTok, cTok)
        }
    }

    /** Native Anthropic Messages API for Claude keys (sk-ant-...). */
    private fun chatAnthropicNative(
        messages: JSONArray,
        maxTokens: Int,
        provider: AiProvider
    ): ChatResponse {
        val key = settings.getSecret(provider.secretName)
            ?: throw IllegalStateException("Add an Anthropic API key in Settings first.")
        val mdl = model(provider)
        val systemSb = StringBuilder()
        val msgs = JSONArray()
        for (i in 0 until messages.length()) {
            val m = messages.getJSONObject(i)
            val role = m.optString("role")
            val content = m.optString("content")
            if (role == "system") {
                if (content.isNotBlank()) systemSb.append(content).append("\n")
            } else if (role == "user" || role == "assistant") {
                if (content.isNotBlank()) {
                    msgs.put(JSONObject().put("role", role).put("content", content))
                }
            }
        }
        val body = JSONObject().apply {
            put("model", mdl)
            put("max_tokens", maxTokens + 400)
            if (systemSb.isNotBlank()) put("system", systemSb.toString().trim())
            put("messages", msgs)
        }
        val req = Request.Builder()
            .url("${baseUrl(provider)}/messages")
            .addHeader("x-api-key", key)
            .addHeader("anthropic-version", "2023-06-01")
            .post(body.toString().toRequestBody(jsonMedia))
            .build()

        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IllegalStateException(explain(provider, resp.code, raw))
            val root = JSONObject(raw)
            val contentArr = root.optJSONArray("content") ?: JSONArray()
            val text = (0 until contentArr.length())
                .mapNotNull { contentArr.getJSONObject(it).optString("text").takeIf { t -> t.isNotBlank() } }
                .joinToString("\n")
            val usage = root.optJSONObject("usage")
            val pTok = usage?.optLong("input_tokens", 0L) ?: 0L
            val cTok = usage?.optLong("output_tokens", 0L) ?: 0L
            settings.addUsage(provider.id, pTok, cTok)
            return ChatResponse(text.trim(), emptyList(), pTok, cTok)
        }
    }

    /** Standard OpenAI-compatible chat completions (OpenAI, Groq, OpenRouter, Ollama/Custom). */
    private fun chatOpenAiCompat(
        messages: JSONArray,
        tools: JSONArray?,
        deep: Boolean,
        maxTokens: Int,
        provider: AiProvider
    ): ChatResponse {
        val mdl = model(provider)
        require(mdl.isNotBlank()) { "No model selected for ${provider.name}." }
        val rootUrl = baseUrl(provider)
        require(rootUrl.startsWith("https://") || rootUrl.startsWith("http://192.168.") || rootUrl.startsWith("http://10.") || rootUrl.startsWith("http://127.0.0.1") || rootUrl.startsWith("http://localhost")) {
            "Server URL must start with https:// (or be a local LAN address)."
        }

        val body = JSONObject().apply {
            put("model", mdl)
            put("messages", messages)
            if (provider.id == "openai") {
                put("max_completion_tokens", maxTokens + if (deep) 800 else 300)
            } else {
                put("max_tokens", maxTokens + if (deep) 800 else 300)
            }
            if (tools != null && tools.length() > 0) {
                put("tools", tools)
            }
        }

        val reqBuilder = Request.Builder()
            .url("$rootUrl/chat/completions")
            .post(body.toString().toRequestBody(jsonMedia))
        val key = settings.getSecret(provider.secretName)
        if (!key.isNullOrBlank()) {
            reqBuilder.addHeader("Authorization", "Bearer $key")
        }

        client.newCall(reqBuilder.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException(explain(provider, resp.code, raw))
            }
            val root = JSONObject(raw)
            val choices = root.optJSONArray("choices")
                ?: throw IllegalStateException("${provider.name} sent no answer.")
            if (choices.length() == 0) throw IllegalStateException("${provider.name} sent an empty answer.")
            val msgObj = choices.getJSONObject(0).getJSONObject("message")
            val text = if (msgObj.isNull("content")) "" else msgObj.optString("content", "")
            val tcList = mutableListOf<ToolCall>()
            val tcArr = msgObj.optJSONArray("tool_calls")
            if (tcArr != null) {
                for (i in 0 until tcArr.length()) {
                    val tc = tcArr.getJSONObject(i)
                    val fn = tc.getJSONObject("function")
                    tcList.add(
                        ToolCall(
                            id = tc.optString("id", "call_$i"),
                            name = fn.getString("name"),
                            argsJson = fn.optString("arguments", "{}")
                        )
                    )
                }
            }
            val usage = root.optJSONObject("usage")
            val pTok = usage?.optLong("prompt_tokens", 0L) ?: 0L
            val cTok = usage?.optLong("completion_tokens", 0L) ?: 0L
            settings.addUsage(provider.id, pTok, cTok)
            return ChatResponse(text.trim(), tcList, pTok, cTok)
        }
    }

    suspend fun fetchModels(providerId: String): Pair<List<String>, String?> = withContext(Dispatchers.IO) {
        val p = AiProvider.of(providerId)
        val key = settings.getSecret(p.secretName)
        if (p.id != "custom" && key.isNullOrBlank()) {
            throw IllegalStateException("Add an API key for ${p.name} first.")
        }

        if (p.id == "gemini") {
            val req = Request.Builder()
                .url("${baseUrl(p)}/models?key=$key")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw IllegalStateException(explain(p, resp.code, raw))
                val arr = JSONObject(raw).optJSONArray("models")
                    ?: throw IllegalStateException("Gemini returned an unexpected model list.")
                val ids = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val m = arr.getJSONObject(i)
                    val name = m.optString("name").removePrefix("models/")
                    val methods = m.optJSONArray("supportedGenerationMethods")?.toString().orEmpty()
                    if (name.isNotBlank() && methods.contains("generateContent")) {
                        ids.add(name)
                    }
                }
                val excluded = Regex("embed|imagen|veo|lyria|tts|audio|image|robotics|aqa|computer-use|1\\.5|2\\.0", RegexOption.IGNORE_CASE)
                val chatIds = ids.distinct().filter { !excluded.containsMatchIn(it) }
                val list = chatIds.ifEmpty { ids.distinct() }
                val best = list.firstOrNull { it == "gemini-flash-latest" }
                    ?: list.firstOrNull { it.contains("flash-lite", ignoreCase = true) }
                    ?: list.firstOrNull { it.contains("flash", ignoreCase = true) }
                    ?: list.firstOrNull()
                return@withContext list to best
            }
        }

        val path = if (p.id == "anthropic") "/models?limit=100" else "/models"
        val rb = Request.Builder().url(baseUrl(p) + path).get()
        if (!key.isNullOrBlank()) {
            if (p.id == "anthropic") {
                rb.addHeader("x-api-key", key)
                rb.addHeader("anthropic-version", "2023-06-01")
            } else {
                rb.addHeader("Authorization", "Bearer $key")
            }
        }
        client.newCall(rb.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IllegalStateException(explain(p, resp.code, raw))
            val data = JSONObject(raw).optJSONArray("data")
                ?: throw IllegalStateException("${p.name} returned an unexpected model list.")
            val ids = mutableListOf<String>()
            val exclude = Regex("embed|whisper|tts|audio|image|imagen|veo|dall-e|moderation|realtime|transcri", RegexOption.IGNORE_CASE)
            for (i in 0 until data.length()) {
                val id = data.getJSONObject(i).optString("id").removePrefix("models/")
                if (id.isNotBlank() && (p.id == "custom" || !exclude.containsMatchIn(id))) {
                    ids.add(id)
                }
            }
            val unique = ids.distinct()
            val best = when (p.id) {
                "openai" -> unique.firstOrNull { it == "gpt-4o-mini" } ?: unique.firstOrNull { it.contains("gpt-4") }
                "anthropic" -> unique.firstOrNull { it.contains("sonnet") }
                "openrouter" -> unique.firstOrNull { it.endsWith(":free") }
                "groq" -> unique.firstOrNull { it.contains("llama-3.3-70b") } ?: unique.firstOrNull { it.contains("70b") }
                else -> unique.firstOrNull()
            } ?: unique.firstOrNull()
            unique to best
        }
    }

    suspend fun testConnection(providerId: String): String = withContext(Dispatchers.IO) {
        val p = AiProvider.of(providerId)
        val (models, best) = fetchModels(providerId)
        if (best != null && settings.get("cloud.model.${p.id}", "").isBlank()) {
            settings.set("cloud.model.${p.id}", best)
        }
        val testMsgs = JSONArray().apply {
            put(JSONObject().put("role", "user").put("content", "Reply with only: OK"))
        }
        val resp = chat(testMsgs, tools = null, deep = false, maxTokens = 20, provider = p)
        "Connected! ${p.name} (${model(p)}) replied: \"${resp.text.take(40)}\" (${models.size} models available)."
    }
}
