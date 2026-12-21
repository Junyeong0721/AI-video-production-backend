package kr.cnsu.shortsapi;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 충남도립대학교 AI 홍보영상 제작 포털 백엔드(Spring Boot)의 진입점(Entry Point) 클래스입니다.
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>하위 패키지({@code kr.cnsu.shortsapi.*})의 컨트롤러·서비스·리포지토리·보안 설정·스케줄러를 컴포넌트 스캔으로 자동 등록합니다.</li>
 *   <li>프론트엔드 Next.js 포털의 {@code /api/v1/...} REST API 요청을 수신하고, PostgreSQL(Flyway 마이그레이션 포함) 및 AI 영상 파이프라인과 연동됩니다.</li>
 * </ul>
 *
 * <p>운영 참고:
 * <ul>
 *   <li>스케줄러 활성화({@code @EnableScheduling}), 보안 설정({@code SecurityConfig}), JWT 설정({@code JwtConfig}) 등은 별도 {@code @Configuration} 클래스에서 분리 관리합니다.</li>
 * </ul>
 */
@SpringBootApplication
public class ShortsapiApplication {

	/**
	 * Spring Boot 애플리케이션 컨텍스트를 기동하고 내장 웹 서버를 시작합니다.
	 *
	 * @param args 실행 시 전달되는 커맨드라인 인자
	 */
	public static void main(String[] args) {
		SpringApplication.run(ShortsapiApplication.class, args);
	}

}
