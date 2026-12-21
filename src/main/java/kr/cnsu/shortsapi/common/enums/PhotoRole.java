package kr.cnsu.shortsapi.common.enums;

/**
 * 제작 요청에 첨부된 사용자 사진({@code RequestPhoto})의 영상 내 활용 역할 열거형.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>프론트엔드 스튜디오의 사진 첨부 UI에서 사용자가 각 사진의 용도를 지정하며,
 *       DB {@code request_photos.photo_role} 컬럼에 저장됩니다.</li>
 *   <li>영상 생성 파이프라인(CLIPS·COMPOSE 단계)이 사진을 I2V(Image-to-Video) 참조 소스로 쓸지,
 *       엔딩 카드 배경으로 쓸지 분기합니다.</li>
 * </ul>
 */
public enum PhotoRole {
    /** Image-to-Video(I2V) 씬 생성 시 시각적 참조 이미지로 사용 */
    I2V_REF,
    /** 영상 마지막 엔딩 카드(학교 로고·입학 안내 CTA 화면)에 배치할 사진으로 사용 */
    ENDING_CARD
}