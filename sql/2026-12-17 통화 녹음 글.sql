-- 통화 녹음 글은 관계 기록에만(2026-12-17 룡 「관계 기록 안에 … 그 사람에게 들어가면 최근 통화 나오고 … 업무 기록엔 있을 필요가 없지」).
-- 통화 줄(rel_records)에 받아쓴 글 칸을 둔다. 업무 기록 「노트」(work_notes)에는 더 넣지 않는다.
-- 칸 값: null = 글 없음 / '⏳ 전사 중…' = 받아쓰는 중(업무 기록 서버가 ElevenLabs에 맡김) / '⚠ …' = 실패 / 그 밖 = 글.
-- 글은 길어서 rel_sync에는 상태(tr)만 싣고, 글은 「전문 보기」를 누를 때 rel_transcript로 받는다.

alter table rel_records add column if not exists transcript text;

create or replace function rel_tr_state(t text) returns text language sql immutable as $$
  select case when t is null or btrim(t) = '' then null when t like '⏳%' then 'wait' when t like '⚠%' then 'fail' else 'done' end
$$;

create or replace function public.rel_sync(p_token text)
 returns json
 language plpgsql
 stable security definer
 set search_path to 'public', 'extensions'
as $function$
declare w work_members := rel_member(p_token); mine text[];
begin
  select coalesce(array_agg(area order by created_at, area),'{}') into mine from rel_my_areas where work_member_id = w.id;
  return json_build_object(
    'me', json_build_object('name', w.name,
       'areas', to_json(coalesce(w.visible_companies,'{}') || mine),
       'private', to_json(mine)),
    'people', (select coalesce(json_agg(json_build_object(
         'id', p.id, 'name', p.name, 'phones', p.phones, 'mine', p.created_by=w.id,
         'areas', to_json(p.areas), 'profile', p.profile
       ) order by p.name),'[]')
       from rel_people p where p.created_by = w.id),
    'records', (select coalesce(json_agg(json_build_object(
         'id', r.id, 'person_id', r.person_id, 'area', r.area, 'kind', r.kind, 'dir', r.direction,
         'at', r.happened_at, 'dur', r.duration_s, 'body', r.body, 'sit', r.situation, 'mine', true, 'by', w.name,
         'note', r.note_id is not null, 'tr', rel_tr_state(r.transcript)
       ) order by r.happened_at desc),'[]')
       from rel_records r where r.created_by = w.id)
  );
end $function$;

-- 「전문 보기」: 내 통화 한 줄의 받아쓴 글
create or replace function public.rel_transcript(p_token text, p_id uuid)
 returns json
 language plpgsql
 stable security definer
 set search_path to 'public', 'extensions'
as $function$
declare w work_members := rel_member(p_token); t text;
begin
  select transcript into t from rel_records where id = p_id and created_by = w.id and kind = 'call';
  return json_build_object('text', t, 'tr', rel_tr_state(t));
end $function$;

-- 익시오 녹음 글 붙이기: 이제 노트로 보내지 않고 그 통화 줄에 넣는다
create or replace function public.rel_add_transcript(p_token text, p_record uuid, p_body text)
 returns json
 language plpgsql
 security definer
 set search_path to 'public', 'extensions'
as $function$
declare w work_members := rel_member(p_token); r rel_records; t text := btrim(coalesce(p_body,''));
begin
  select * into r from rel_records where id=p_record and created_by=w.id and kind='call';
  if r.id is null then return json_build_object('error','내 통화에만 붙일 수 있어요.'); end if;
  if length(t) < 5 then return json_build_object('error','붙일 글이 비어 있어요.'); end if;
  if length(t) > 200000 then return json_build_object('error','글이 너무 길어요.'); end if;
  update rel_records set transcript = E'원본: 통화 글 붙이기\n\n' || t, updated_at = now() where id = r.id;
  return json_build_object('id', r.id);
end $function$;

-- ── 업무 기록 서버·받아쓰기 웹훅이 쓰는 좁은 함수(service_role만) ──
-- 관계 기록 표는 업무 기록 서버도 못 읽게 잠겨 있다(관계 기록은 나만). 받아쓰기에 필요한 상태 바꾸기만 이 함수로 한다. 글을 읽는 함수는 없다.
-- 상태 값: '⏳ 전사 중' → '⏳ 전사 중 (맡김)' → 글 / '⚠ …'

create or replace function public.rel_rec_claim(p_token text, p_id uuid, p_key text)
 returns json language plpgsql security definer set search_path to 'public', 'extensions'
as $f$
declare w work_members; r rel_records;
begin
  begin w := rel_member(p_token); exception when others then return json_build_object('error','auth'); end;
  if p_id is not null then select * into r from rel_records where id=p_id and created_by=w.id and kind='call';
  else select * into r from rel_records where call_key=p_key and created_by=w.id and kind='call'; end if;
  if r.id is null then return json_build_object('error','notfound'); end if;
  if r.transcript is not null and btrim(r.transcript) <> '' and r.transcript not like '⏳%' and r.transcript not like '⚠%' then return json_build_object('id', r.id, 'done', true); end if;
  if r.transcript = '⏳ 전사 중 (맡김)' and r.updated_at > now() - interval '6 hours' then return json_build_object('id', r.id, 'done', true); end if;
  if r.transcript is distinct from '⏳ 전사 중' then update rel_records set transcript='⏳ 전사 중', updated_at=now() where id=r.id; end if;
  return json_build_object('id', r.id);
end $f$;

create or replace function public.rel_rec_reserve(p_token text, p_id uuid)
 returns json language plpgsql security definer set search_path to 'public', 'extensions'
as $f$
declare w work_members; n int;
begin
  begin w := rel_member(p_token); exception when others then return json_build_object('error','auth'); end;
  update rel_records set transcript='⏳ 전사 중 (맡김)', updated_at=now()
   where id=p_id and created_by=w.id and kind='call' and transcript='⏳ 전사 중';
  get diagnostics n = row_count;
  return json_build_object('ok', n = 1);
end $f$;

create or replace function public.rel_rec_release(p_id uuid)
 returns void language sql security definer set search_path to 'public', 'extensions'
as $f$ update rel_records set transcript='⏳ 전사 중', updated_at=now() where id=p_id and transcript='⏳ 전사 중 (맡김)' $f$;

create or replace function public.rel_rec_fill(p_id uuid, p_text text)
 returns void language sql security definer set search_path to 'public', 'extensions'
as $f$ update rel_records set transcript=p_text, updated_at=now() where id=p_id and transcript like '⏳%' $f$;

revoke all on function public.rel_rec_claim(text,uuid,text), public.rel_rec_reserve(text,uuid), public.rel_rec_release(uuid), public.rel_rec_fill(uuid,text) from public, anon, authenticated;
grant execute on function public.rel_rec_claim(text,uuid,text), public.rel_rec_reserve(text,uuid), public.rel_rec_release(uuid), public.rel_rec_fill(uuid,text) to service_role;
