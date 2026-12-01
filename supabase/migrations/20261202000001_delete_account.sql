-- 2026-12-02: Delete account (required by Google Play for apps with accounts).
--
-- delete_my_account() removes the signed-in player's personal data and closes the account for good:
--   1. Unfinished tournament entries are forfeited (score 0), so the other players' pools still finish and pay out.
--   2. Personal data and history are deleted: coin/gem history, notifications, push tokens, claims, chests, spins,
--      league points and promotions; the balance is set to 0.
--   3. The profile becomes "Deleted player" (in finished pools other players still see a 5th row, without the name).
--   4. Sign-in is closed: Google/Apple links, sessions, email, phone and profile details from the provider are
--      removed, and the user is banned, so the account can never be used again.
-- The anonymous row is kept only so other players' tournament results stay complete.

alter table public.profiles add column if not exists deleted_at timestamptz;

create or replace function public.delete_my_account()
returns jsonb
language plpgsql
security definer
set search_path = public
as $$
declare
  v_uid    uuid := public._require_uid();
  r        record;
  v_size   int;
  v_status text;
  v_total  int;
  v_done   int;
begin
  perform public._ensure_profile(v_uid, null);

  -- 1) Forfeit unfinished entries (same locking and settle check as submit_score).
  for r in
    select e.pool_id, e.ticket_id
      from public.pool_entries e
      join public.pools p on p.id = e.pool_id
     where e.player_id = v_uid and e.submitted_at is null and p.status <> 'completed'
     order by e.pool_id
  loop
    perform 1 from public.pool_entries where pool_id = r.pool_id order by player_id for update;
    update public.pool_entries
       set score           = 0,
           duration_ms     = 0,
           submit_sequence = nextval('public.submit_sequence_seq'),
           submitted_at    = now()
     where ticket_id = r.ticket_id and submitted_at is null;
    select p.pool_size, p.status into v_size, v_status from public.pools p where p.id = r.pool_id;
    select count(*), count(submitted_at) into v_total, v_done
      from public.pool_entries where pool_id = r.pool_id;
    if v_status <> 'completed' and v_total >= v_size and v_done = v_total then
      perform public._settle_pool(r.pool_id);
    end if;
  end loop;

  -- 2) Personal data and history.
  delete from public.push_tokens          where player_id = v_uid;
  delete from public.notifications        where player_id = v_uid;
  delete from public.reward_doubles       where player_id = v_uid;
  delete from public.wallet_transactions  where player_id = v_uid;
  delete from public.daily_rewards        where player_id = v_uid;
  delete from public.free_coin_claims     where player_id = v_uid;
  delete from public.mission_claims       where player_id = v_uid;
  delete from public.challenge_claims     where player_id = v_uid;
  delete from public.chest_opens          where player_id = v_uid;
  delete from public.wheel_spins          where player_id = v_uid;
  delete from public.league_season_points where player_id = v_uid;
  delete from public.league_promotions    where player_id = v_uid;
  update public.wallets set coins = 0, gems = 0, updated_at = now() where player_id = v_uid;

  -- 3) Anonymous profile; past results keep a nameless row.
  update public.profiles
     set display_name = 'Deleted player', avatar_id = 1, xp = 0, trophies = 0, deleted_at = now()
   where id = v_uid;
  update public.pool_entries set display_name = 'Deleted player' where player_id = v_uid;

  -- 4) Close sign-in for good.
  delete from auth.identities where user_id = v_uid;
  delete from auth.sessions   where user_id = v_uid;
  update auth.users
     set email              = null,
         phone              = null,
         raw_user_meta_data = '{}'::jsonb,
         banned_until       = timestamptz '2999-01-01 00:00:00+00'
   where id = v_uid;

  return jsonb_build_object('deleted', true);
end;
$$;

revoke execute on function public.delete_my_account() from public, anon;
grant execute on function public.delete_my_account() to authenticated;

-- A deleted account must never be set up again by ensure_player (e.g. a stale session from another device).
-- _ensure_profile only creates missing rows, so the anonymous profile above stays as it is.
