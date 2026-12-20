package com.voiceagent.core

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Gemini 버전. Gemini API(generateContent, REST)를 직접 부른다.
 * 모델이 돌려준 content는 그대로 기록에 붙인다: 최신 Gemini 모델은 사고 서명(thoughtSignature)이
 * 다음 요청에 그대로 돌아와야 함수 호출 맥락을 이어 간다.
 */
class GeminiAgent(
    private val apiKey: String,
    private val model: String = DEFAULT_MODEL,
    private val controller: PhoneController,
    private val ui: AgentUi,
    private val isCancelled: () -> Boolean,
) : PhoneAgent {
    companion object {
        const val DEFAULT_MODEL = "gemini-helium"
        val MODELS = listOf("gemini-helium", "gemini-4-neon", "gemini-4-carbon")
        private const val BASE = "https://generativelanguage.googleapis.com/v1beta/models/"
    }

    private val json = ObjectMapper()
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .build()

    private val toolsNode: ArrayNode = json.createArrayNode().apply {
        val decls = json.createArrayNode()
        for (t in AgentTools.TOOLS) {
            val d = json.createObjectNode().put("name", t.name).put("description", t.description)
            if (t.props.isNotEmpty()) {
                d.set<JsonNode>("parameters", json.valueToTree(
                    mapOf("type" to "object", "properties" to t.props, "required" to t.required)))
            }
            decls.add(d)
        }
        add(json.createObjectNode().set<JsonNode>("functionDeclarations", decls))
    }

    private var aiMs = 0L
    private var steps = 0

    override fun run(command: String) {
        val start = System.currentTimeMillis()
        try { runInner(command) } finally {
            val total = (System.currentTimeMillis() - start) / 1000.0
            ui.stats("${steps}단계 · 총 %.1f초 (AI 응답 %.1f초)".format(total, aiMs / 1000.0))
        }
    }

    private fun runInner(command: String) {
        val contents = json.createArrayNode()
        ui.status("화면을 보는 중…")
        contents.add(userContent(listOf(textPart("사용자 명령: $command")) + observation()))

        for (step in 1..AgentTools.MAX_STEPS) {
            if (isCancelled()) { ui.finished("중지했어요."); return }
            ui.status("생각하는 중… ($step)")
            val t0 = System.currentTimeMillis()

            val response = try {
                call(contents)
            } catch (e: GeminiError) {
                ui.finished(e.message ?: "Gemini 오류"); return
            } catch (e: IOException) {
                ui.finished("연결 오류: ${e.message}"); return
            }
            aiMs += System.currentTimeMillis() - t0
            steps = step

            val blocked = response.path("promptFeedback").path("blockReason").asText("")
            if (blocked.isNotEmpty()) { ui.finished("이 요청은 처리할 수 없어요. ($blocked)"); return }
            val candidate = response.path("candidates").path(0)
            val content = candidate.path("content")
            val finish = candidate.path("finishReason").asText("")
            if (content.isMissingNode || content.path("parts").size() == 0) {
                ui.finished(if (finish == "MAX_TOKENS") "응답이 너무 길어져 멈췄어요. 명령을 나눠서 말해 주세요."
                            else "Gemini가 답을 주지 않았어요. ($finish)")
                return
            }
            contents.add(content) // 사고 서명 포함 그대로

            val calls = content.path("parts").filter { it.has("functionCall") }.map { it.path("functionCall") }
            if (calls.isEmpty()) {
                val said = content.path("parts").mapNotNull { p -> p.path("text").takeIf { it.isTextual && !p.path("thought").asBoolean(false) }?.asText() }
                    .joinToString(" ")
                ui.finished(said.ifBlank { "끝났어요." }); return
            }

            val parts = mutableListOf<ObjectNode>()
            var finishSummary: String? = null
            for (fc in calls) {
                if (isCancelled()) break
                val name = fc.path("name").asText()
                val args: Map<*, *> = json.convertValue(fc.path("args"), Map::class.java) ?: emptyMap<String, Any>()
                val (output, isError) = AgentTools.execute(name, args, controller, ui) { finishSummary = it }
                val fr = json.createObjectNode().put("name", name)
                if (fc.has("id")) fr.put("id", fc.path("id").asText())
                fr.set<JsonNode>("response", json.createObjectNode().put(if (isError) "error" else "result", output))
                parts += json.createObjectNode().set<ObjectNode>("functionResponse", fr)
            }
            finishSummary?.let { ui.finished(it); return }
            if (isCancelled()) { ui.finished("중지했어요."); return }

            controller.waitForSettle(350)
            contents.add(userContent(parts + observation()))
        }
        ui.finished(AgentTools.STEP_LIMIT_MESSAGE)
    }

    private class GeminiError(message: String) : Exception(message)

    private fun call(contents: ArrayNode): JsonNode {
        val body = json.createObjectNode()
        body.set<JsonNode>("systemInstruction",
            json.createObjectNode().set("parts", json.createArrayNode().add(textPart(AgentTools.SYSTEM_PROMPT))))
        body.set<JsonNode>("contents", contents)
        body.set<JsonNode>("tools", toolsNode)
        body.set<JsonNode>("generationConfig", json.createObjectNode().put("maxOutputTokens", 16000))

        val req = Request.Builder()
            .url("$BASE$model:generateContent")
            .header("x-goog-api-key", apiKey)
            .post(json.writeValueAsString(body).toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { res ->
            val text = res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                val msg = runCatching { json.readTree(text).path("error").path("message").asText() }.getOrNull().orEmpty()
                throw GeminiError(when (res.code) {
                    429 -> "Gemini 사용량 한도에 걸렸어요(무료 등급이면 분당·일일 한도). 잠시 뒤 다시 해 주세요."
                    400 -> "Gemini 요청 오류: $msg"
                    401, 403 -> "Gemini API 키가 맞지 않아요: $msg"
                    404 -> "Gemini 모델 '$model'을 찾지 못했어요: $msg"
                    else -> "Gemini 서버 오류 ${res.code}: $msg"
                })
            }
            return json.readTree(text)
        }
    }

    private fun observation(): List<ObjectNode> {
        val shot = controller.screenshot()
        val parts = mutableListOf(textPart(AgentTools.screenNote(shot, controller)))
        if (shot != null) {
            val inline = json.createObjectNode()
                .put("mimeType", "image/jpeg")
                .put("data", Base64.getEncoder().encodeToString(shot.jpeg))
            parts += json.createObjectNode().set<ObjectNode>("inlineData", inline)
        }
        return parts
    }

    private fun textPart(s: String): ObjectNode = json.createObjectNode().put("text", s)

    private fun userContent(parts: List<ObjectNode>): ObjectNode =
        json.createObjectNode().put("role", "user").also { c ->
            c.set<JsonNode>("parts", json.createArrayNode().also { a -> parts.forEach { a.add(it) } })
        }
}
