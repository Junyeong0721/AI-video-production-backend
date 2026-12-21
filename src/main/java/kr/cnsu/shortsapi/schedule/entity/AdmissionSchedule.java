package kr.cnsu.shortsapi.schedule.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.LocalDate;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 입시 일정 마스터 JPA 엔티티({@code admission_schedules} 테이블, {@code V1__init.sql}).
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>화면: S02 홈 대시보드 D-n 카운트다운 카드, S04 자동 생성 규칙 등록/수정, S08 관리자 입시 일정 관리</li>
 *   <li>참조 테이블/서비스: {@code auto_triggers.schedule_id}가 이 엔티티의 {@code id}를 외래키로 참조하며,
 *       {@link kr.cnsu.shortsapi.trigger.scheduler.AutoTriggerScheduler}가 {@code base_date - offset_days}로 자동 요청 생성일을 계산합니다.</li>
 * </ul>
 *
 * <p>설계 규칙:
 * <ul>
 *   <li>{@code baseDate}는 타임존 영향이 없는 순수 달력 날짜({@link LocalDate}, KST 기준)로 관리합니다.</li>
 *   <li>생성·수정은 정적 팩토리 {@link #create}와 도메인 메서드 {@link #update}로만 수행합니다.</li>
 * </ul>
 */
@Entity
@Table(name = "admission_schedules")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class AdmissionSchedule {

    /** 입시 일정 고유 PK */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 입시 일정명 (예: "2027 수시 1차 원서접수 시작", 최대 120자) */
    @Column(nullable = false, length = 120)
    private String name;

    /** D-n 계산의 기준이 되는 입시 일정 날짜 (KST 달력 날짜) */
    @Column(name = "base_date", nullable = false)
    private LocalDate baseDate;

    /** 레코드 최초 생성 시각 (UTC timestamptz, 수정 불가) */
    @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "timestamptz")
    private Instant createdAt;

    /** 레코드 최종 수정 시각 (UTC timestamptz) */
    @Column(name = "updated_at", nullable = false, columnDefinition = "timestamptz")
    private Instant updatedAt;

    /**
     * 새 입시 일정 엔티티를 생성합니다.
     *
     * @param name     입시 일정명
     * @param baseDate 기준 날짜
     * @return 영속화 전 {@link AdmissionSchedule} 인스턴스
     */
    public static AdmissionSchedule create(String name, LocalDate baseDate) {
        AdmissionSchedule schedule = new AdmissionSchedule();
        schedule.name = name;
        schedule.baseDate = baseDate;
        return schedule;
    }

    /**
     * 입시 일정명과 기준 날짜를 변경합니다.
     * 기준 날짜 변경은 연결된 {@code auto_triggers}의 다음 실행 예정일 계산에 즉시 반영됩니다.
     *
     * @param name     새 입시 일정명
     * @param baseDate 새 기준 날짜
     */
    public void update(String name, LocalDate baseDate) {
        this.name = name;
        this.baseDate = baseDate;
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
