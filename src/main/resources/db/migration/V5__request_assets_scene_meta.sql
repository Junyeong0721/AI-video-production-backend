-- =============================================================================
-- v2.16 異붽? 留덉씠洹몃젅?댁뀡: 李몄“ ?ъ쭊 ?μ냼/??븷 ?쒓렇 諛??ъ슜???ㅻ챸 而щ읆 異붽?
-- - V1__init.sql(17媛??뚯씠釉?쨌 由대젅?댁뀡)? ?쇱젅 蹂寃쏀븯吏 ?딆뒿?덈떎.
-- - ?ъ쭊留덈떎 ?μ냼/??븷(CAMPUS_AERIAL, CLASSROOM_LAB, FACILITY, CHARACTER, EVENT)怨?--   ??以??ㅻ챸????ν빐 ?꾨＼?꾪듃 肄붿튂쨌30珥?6而??먮룞 留ㅽ븨쨌Kling ?ㅼ쨷 李몄“???쒖슜?⑸땲??
-- =============================================================================

ALTER TABLE request_assets
    ADD COLUMN IF NOT EXISTS scene_tag   VARCHAR(40),
    ADD COLUMN IF NOT EXISTS description VARCHAR(300);
