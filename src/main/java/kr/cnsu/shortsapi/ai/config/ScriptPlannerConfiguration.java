package kr.cnsu.shortsapi.ai.config;

import kr.cnsu.shortsapi.ai.adapter.LiveScriptPlannerAdapter;
import kr.cnsu.shortsapi.ai.adapter.ScriptPlannerAdapter;
import kr.cnsu.shortsapi.ai.adapter.StubScriptPlannerAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

/**
 * 프롬프트 코치 · 3안 기획 어댑터 선택 설정.
 * - APP_LLM_MODE(app.ai.llm.mode)가 명시되면 이를 우선 적용하고, 비어 있으면 APP_AI_MODE(app.ai.mode)를 따릅니다.
 * - 덕분에 Kling API 키 결제 전(APP_AI_MODE=stub)에도 APP_LLM_MODE=live로 로컬 GPU Ollama만 단독 실연동할 수 있습니다.
 */
@Configuration
public class ScriptPlannerConfiguration {

    private static final Logger log = LoggerFactory.getLogger(ScriptPlannerConfiguration.class);

    @Bean
    public ScriptPlannerAdapter scriptPlannerAdapter(
            AiPipelineProperties aiProperties,
            ObjectMapper objectMapper
    ) {
        String effectiveLlmMode = aiProperties.resolveLlmMode();
        if ("live".equals(effectiveLlmMode)) {
            log.info("ScriptPlannerAdapter activated in LIVE mode (provider={}, model={}, baseUrl={})",
                    aiProperties.getLlm().getProvider(),
                    aiProperties.getLlm().getModel(),
                    aiProperties.getLlm().getBaseUrl());
            return new LiveScriptPlannerAdapter(aiProperties, objectMapper);
        }
        log.info("ScriptPlannerAdapter activated in STUB mode (aiMode={}, llmMode={})",
                aiProperties.getMode(), effectiveLlmMode);
        return new StubScriptPlannerAdapter();
    }
}
