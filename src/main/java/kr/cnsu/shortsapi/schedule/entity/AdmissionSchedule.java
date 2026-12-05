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
 * 입시 일정 마스터 (V1__init.sql의 admission_schedules 테이블).
 * 홈 화면 D-n 카드와 자동 생성 규칙(auto_triggers)의 기준 날짜가 됩니다.
 */
@Entity
@Table(name = "admission_schedules")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class AdmissionSchedule {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 120)
    private String name;

    @Column(name = "base_date", nullable = false)
    private LocalDate baseDate;

    @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "timestamptz")
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false, columnDefinition = "timestamptz")
    private Instant updatedAt;

    public static AdmissionSchedule create(String name, LocalDate baseDate) {
        AdmissionSchedule schedule = new AdmissionSchedule();
        schedule.name = name;
        schedule.baseDate = baseDate;
        return schedule;
    }

    public void update(String name, LocalDate baseDate) {
        this.name = name;
        this.baseDate = baseDate;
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
