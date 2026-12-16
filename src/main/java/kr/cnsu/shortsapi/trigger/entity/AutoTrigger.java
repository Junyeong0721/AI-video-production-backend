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
 * 입시 일정 D-n 자동 생성 규칙 (V1__init.sql의 auto_triggers 테이블).
 * 실제로 날짜가 되면 요청을 만드는 스케줄러는 나중 단계에서 붙입니다.
 */
@Entity
@Table(name = "auto_triggers")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class AutoTrigger {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 120)
    private String name;

    @Column(name = "schedule_id", nullable = false)
    private Long scheduleId;

    @Column(name = "offset_days", nullable = false)
    private int offsetDays;

    @Column(name = "duration_sec", nullable = false)
    private short durationSec;

    @Column(name = "tts_voice", nullable = false, length = 50)
    private String ttsVoice;

    @Column(nullable = false)
    private boolean active;

    @Column(name = "last_triggered_at", insertable = false, updatable = false, columnDefinition = "timestamptz")
    private Instant lastTriggeredAt;

    @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "timestamptz")
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false, columnDefinition = "timestamptz")
    private Instant updatedAt;

    public static AutoTrigger create(String name, Long scheduleId, int offsetDays, int durationSec,
                                     String ttsVoice, boolean active) {
        AutoTrigger trigger = new AutoTrigger();
        trigger.update(name, scheduleId, offsetDays, durationSec, ttsVoice, active);
        return trigger;
    }

    public void update(String name, Long scheduleId, int offsetDays, int durationSec,
                       String ttsVoice, boolean active) {
        this.name = name;
        this.scheduleId = scheduleId;
        this.offsetDays = offsetDays;
        this.durationSec = (short) durationSec;
        this.ttsVoice = ttsVoice;
        this.active = active;
    }

    public void changeActive(boolean active) {
        this.active = active;
    }

    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        this.updatedAt = Instant.now();
    }
}
