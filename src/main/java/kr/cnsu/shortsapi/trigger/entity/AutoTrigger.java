package kr.cnsu.shortsapi.trigger.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import java.time.Instant;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 입시 일정 D-n 자동 영상 초안 생성 규칙 JPA 엔티티({@code auto_triggers} 테이블, {@code V1__init.sql}).
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>화면/API: S04 자동 생성 규칙 관리({@link kr.cnsu.shortsapi.trigger.controller.AutoTriggerController}, {@link kr.cnsu.shortsapi.trigger.service.AutoTriggerService})</li>
 *   <li>기준 테이블: {@code admission_schedules} ({@code scheduleId}로 참조)</li>
 *   <li>실행 스케줄러: {@link kr.cnsu.shortsapi.trigger.scheduler.AutoTriggerScheduler}가 매시 정각(KST) {@code base_date - offset_days = 오늘} 조건을 평가해 {@code DRAFT} 제작 요청을 자동 생성합니다.</li>
 * </ul>
 *
 * <p>핵심 설계 주의사항:
 * <ul>
 *   <li>{@code lastTriggeredAt}은 {@code insertable = false, updatable = false}로 매핑되어 있습니다.
 *       스케줄러가 {@code JdbcTemplate}으로 갱신한 최근 실행 시각을 관리자 규칙 수정(JPA UPDATE)이 실수로 {@code null}이나 과거 값으로 덮어쓰지 않도록 보호하기 위함입니다.</li>
 * </ul>
 */
@Entity
@Table(name = "auto_triggers")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class AutoTrigger {

    /** 자동 생성 규칙 고유 PK */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 규칙 이름 (자동 생성되는 요청 제목의 접두 본문에 사용, 최대 120자) */
    @Column(nullable = false, length = 120)
    private String name;

    /** 기준이 되는 입시 일정({@code admission_schedules.id}) FK */
    @Column(name = "schedule_id", nullable = false)
    private Long scheduleId;

    /** 기준 입시 일정 며칠 전에 실행할지 나타내는 D-n 오프셋 일수 (0~90, 예: 7이면 D-7) */
    @Column(name = "offset_days", nullable = false)
    private int offsetDays;

    /** 자동 생성할 쇼츠 영상 길이(초; 허용값 10/15/20/25/30) */
    @Column(name = "duration_sec", nullable = false)
    private short durationSec;

    /** 자동 생성 요청에 기본 지정할 TTS 성우 코드 (최대 50자) */
    @Column(name = "tts_voice", nullable = false, length = 50)
    private String ttsVoice;

    /** 규칙 활성화 여부 ({@code true}일 때만 스케줄러 실행 대상에 포함) */
    @Column(nullable = false)
    private boolean active;

    /**
     * 스케줄러가 이 규칙으로 마지막 초안을 생성한 시각 (UTC timestamptz).
     * 당일 중복 생성을 막는 멱등성 기준 컬럼이며, JPA 쓰기에서 제외해 스케줄러의 JDBC 갱신과 충돌하지 않게 보호합니다.
     */
    @Column(name = "last_triggered_at", insertable = false, updatable = false, columnDefinition = "timestamptz")
    private Instant lastTriggeredAt;

    /** 레코드 최초 생성 시각 (UTC timestamptz, 수정 불가) */
    @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "timestamptz")
    private Instant createdAt;

    /** 레코드 최종 수정 시각 (UTC timestamptz) */
    @Column(name = "updated_at", nullable = false, columnDefinition = "timestamptz")
    private Instant updatedAt;

    /**
     * 새 자동 생성 규칙 엔티티를 생성합니다.
     *
     * @param name        규칙 이름
     * @param scheduleId  기준 입시 일정 ID
     * @param offsetDays  D-n 오프셋 일수
     * @param durationSec 영상 길이(초)
     * @param ttsVoice    기본 TTS 음성 코드
     * @param active      초기 활성화 여부
     * @return 영속화 전 {@link AutoTrigger} 인스턴스
     */
    public static AutoTrigger create(String name, Long scheduleId, int offsetDays, int durationSec,
                                     String ttsVoice, boolean active) {
        AutoTrigger trigger = new AutoTrigger();
        trigger.update(name, scheduleId, offsetDays, durationSec, ttsVoice, active);
        return trigger;
    }

    /**
     * 자동 생성 규칙의 모든 설정 필드를 갱신합니다.
     *
     * @param name        규칙 이름
     * @param scheduleId  기준 입시 일정 ID
     * @param offsetDays  D-n 오프셋 일수
     * @param durationSec 영상 길이(초)
     * @param ttsVoice    기본 TTS 음성 코드
     * @param active      활성화 여부
     */
    public void update(String name, Long scheduleId, int offsetDays, int durationSec,
                       String ttsVoice, boolean active) {
        this.name = name;
        this.scheduleId = scheduleId;
        this.offsetDays = offsetDays;
        this.durationSec = (short) durationSec;
        this.ttsVoice = ttsVoice;
        this.active = active;
    }

    /**
     * 규칙의 활성화 여부만 전환합니다.
     *
     * @param active {@code true}면 활성화, {@code false}면 비활성화
     */
    public void changeActive(boolean active) {
        this.active = active;
    }

    /** 최초 INSERT 직전 생성·수정 시각을 현재 UTC 시각으로 기록합니다. */
    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    /** UPDATE 직전 최종 수정 시각을 현재 UTC 시각으로 갱신합니다. */
    @PreUpdate
    void onUpdate() {
        this.updatedAt = Instant.now();
    }
}
