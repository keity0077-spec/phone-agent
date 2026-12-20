package com.voiceagent.core

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.models.beta.AnthropicBeta
import com.anthropic.models.beta.messages.BetaBase64ImageSource
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral
import com.anthropic.models.beta.messages.BetaContentBlockParam
import com.anthropic.models.beta.messages.BetaImageBlockParam
import com.anthropic.models.beta.messages.BetaMessage
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaStopReason
import com.anthropic.models.beta.messages.BetaTextBlockParam
import com.anthropic.models.beta.messages.BetaTool
import com.anthropic.models.beta.messages.BetaToolResultBlockParam
import com.anthropic.models.beta.messages.MessageCreateParams
import java.util.Base64

/**
 * Claude 버전. 대화 기록은 덧붙이기만 한다(중간 삭제·수정 없음): Claude Opus 5.5의
 * 사고 블록이 이전 기록과 맞아야 하기 때문. 대신 단계 수를 제한한다.
 */
class ClaudeAgent(
    apiKey: String,
    private val model: String = DEFAULT_MODEL,
    private val effort: BetaOutputConfig.Effort = BetaOutputConfig.Effort.LOW,
    private val controller: PhoneController,
    private val ui: AgentUi,
    private val isCancelled: () -> Boolean,
    /** Opus 5.5 전용 고속 모드: 출력 속도 최대 2.5배, 요금 2배 */
    private val fastMode: Boolean = false,
) : PhoneAgent {
    companion object {
        const val DEFAULT_MODEL = "claude-opus-5-5"
        val MODELS = listOf("claude-opus-5-5", "claude-sonnet-5-5", "claude-haiku-5-5")
    }

    private val client: AnthropicClient = AnthropicOkHttpClient.builder().apiKey(apiKey).build()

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
        val params = MessageCreateParams.builder()
            .model(model)
            .maxTokens(16000L)
            .system(AgentTools.SYSTEM_PROMPT)
            .outputConfig(BetaOutputConfig.builder().effort(effort).build())
            // 매 요청이 이전 기록 전체를 다시 보내므로 자동 캐싱으로 비용을 줄인다.
            .cacheControl(BetaCacheControlEphemeral.builder().build())
        AgentTools.TOOLS.forEach { params.addTool(toBetaTool(it)) }
        if (fastMode && model == "claude-opus-5-5") params.speed(MessageCreateParams.Speed.FAST)
        if (!model.startsWith("claude-haiku")) {
            // 안전 분류기가 요청을 거절하면 서버가 다른 모델로 자동 재시도한다.
            params.addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01).fallbacksDefault()
        }

        ui.status("화면을 보는 중…")
        params.addUserMessageOfContentBlockParams(listOf(text("사용자 명령: $command")) + observation())

        for (step in 1..AgentTools.MAX_STEPS) {
            if (isCancelled()) { ui.finished("중지했어요."); return }
            ui.status("생각하는 중… ($step)")
            val t0 = System.currentTimeMillis()

            val response: BetaMessage = try {
                client.beta().messages().create(params.build())
            } catch (e: AnthropicServiceException) {
                ui.finished("Claude 서버 오류: ${e.statusCode()} ${e.message}"); return
            } catch (e: AnthropicException) {
                ui.finished("연결 오류: ${e.message}"); return
            }
            aiMs += System.currentTimeMillis() - t0
            steps = step

            when (response.stopReason().orElse(null)) {
                BetaStopReason.REFUSAL -> { ui.finished("이 요청은 처리할 수 없어요."); return }
                BetaStopReason.MAX_TOKENS -> { ui.finished("응답이 너무 길어져 멈췄어요. 명령을 나눠서 말해 주세요."); return }
                else -> {}
            }
            params.addMessage(response)

            val uses = response.content().mapNotNull { it.toolUse().orElse(null) }
            if (uses.isEmpty()) {
                val said = response.content().mapNotNull { it.text().orElse(null)?.text() }.joinToString(" ")
                ui.finished(said.ifBlank { "끝났어요." }); return
            }

            val results = mutableListOf<BetaContentBlockParam>()
            var finishSummary: String? = null
            for (use in uses) {
                if (isCancelled()) break
                val input: Map<*, *> = use._input().convert(Map::class.java) ?: emptyMap<String, Any>()
                val (output, isError) = AgentTools.execute(use.name(), input, controller, ui) { finishSummary = it }
                results += BetaContentBlockParam.ofToolResult(
                    BetaToolResultBlockParam.builder().toolUseId(use.id()).content(output).isError(isError).build()
                )
            }
            finishSummary?.let { ui.finished(it); return }
            if (isCancelled()) { ui.finished("중지했어요."); return }

            controller.waitForSettle(350)
            params.addUserMessageOfContentBlockParams(results + observation())
        }
        ui.finished(AgentTools.STEP_LIMIT_MESSAGE)
    }

    private fun observation(): List<BetaContentBlockParam> {
        val shot = controller.screenshot()
        val blocks = mutableListOf(text(AgentTools.screenNote(shot, controller)))
        if (shot != null) {
            blocks += BetaContentBlockParam.ofImage(
                BetaImageBlockParam.builder()
                    .source(
                        BetaBase64ImageSource.builder()
                            .mediaType(BetaBase64ImageSource.MediaType.IMAGE_JPEG)
                            .data(Base64.getEncoder().encodeToString(shot.jpeg))
                            .build()
                    )
                    .build()
            )
        }
        return blocks
    }

    private fun text(s: String) = BetaContentBlockParam.ofText(BetaTextBlockParam.builder().text(s).build())

    private fun toBetaTool(spec: ToolSpec): BetaTool =
        BetaTool.builder()
            .name(spec.name)
            .description(spec.description)
            .inputSchema(
                BetaTool.InputSchema.builder()
                    .properties(JsonValue.from(spec.props))
                    .required(spec.required)
                    .putAdditionalProperty("additionalProperties", JsonValue.from(false))
                    .build()
            )
            .strict(true)
            .build()
}
