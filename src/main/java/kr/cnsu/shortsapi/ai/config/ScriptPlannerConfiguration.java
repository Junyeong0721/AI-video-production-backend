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
 * S03 프롬프트 코치 · S04 3안 기획 · S06 반복 수정 어댑터({@link ScriptPlannerAdapter})의 Spring Bean 선택 설정.
 *
 * <h3>모드 분리 설계 ({@code APP_LLM_MODE} vs {@code APP_AI_MODE})</h3>
 * <ul>
 *   <li>{@link AiPipelineProperties#resolveLlmMode()}를 통해 {@code APP_LLM_MODE}가 지정되면 최우선으로 따르고,
 *       비어 있으면 전역 {@code APP_AI_MODE}를 폴백으로 사용합니다.</li>
 *   <li>이 분리 구조 덕분에 Kling 유료 영상 API는 {@code APP_AI_MODE=stub}($0)으로 유지한 상태에서도
 *       {@code APP_LLM_MODE=live}만으로 로컬 GPU Ollama(10슬롯 프롬프트 코치 + 3안 2~6컷 생성기)를 단독 실연동할 수 있습니다.</li>
 *   <li>{@code @ConditionalOnProperty} 대신 자바 조건 분기를 사용한 이유도 두 환경변수의 우선순위 폴백을
 *       단일 진입점에서 명확하게 판단하고 기동 로그로 실제 활성 모드를 남기기 위함입니다.</li>
 * </ul>
 *
 * <h3>연결 구성요소</h3>
 * {@link AiPipelineProperties} 설정을 읽어 {@link LiveScriptPlannerAdapter} 또는 {@link StubScriptPlannerAdapter}
 * 중 하나를 빈으로 등록하며, 요청/기획 서비스 계층에서 {@link ScriptPlannerAdapter} 인터페이스로 주입받습니다.
 */
@Configuration
public class ScriptPlannerConfiguration {

    private static final Logger log = LoggerFactory.getLogger(ScriptPlannerConfiguration.class);

    /**
     * 실효 LLM 모드({@code live} / {@code stub})에 따라 기획 어댑터 구현체를 생성해 Spring 컨테이너에 등록합니다.
     *
     * @param aiProperties 외부화된 AI 파이프라인 설정(LLM 프로바이더·모델·URL·타임아웃 포함)
     * @param objectMapper LLM JSON 응답 파싱에 사용할 Jackson ObjectMapper
     * @return {@code live}이면 로컬 Ollama/OpenAI 호환 어댑터, 그 외에는 결정적 로컬 스텁 어댑터
     */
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
