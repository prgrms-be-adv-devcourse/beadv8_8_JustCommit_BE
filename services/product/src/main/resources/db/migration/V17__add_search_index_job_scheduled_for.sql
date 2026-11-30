-- product 서비스 V17: 정합성 점검 회차 선점 (#637, docs/reference/schedulers.md 「검색 정합성 점검」)
-- 스케줄러가 등록한 작업만 예정 실행 시각을 적는다 (직접 요청한 재색인 · 전체 색인은 null).
-- 같은 종류 · 같은 회차는 한 번만: 앞 파드가 점검을 끝낸 뒤 늦게 깬 파드가 같은 회차를 다시 등록하지 못하게
alter table search_index_job add column scheduled_for timestamp(6);
create unique index uk_search_index_job_scheduled on search_index_job (type, scheduled_for) where scheduled_for is not null;
