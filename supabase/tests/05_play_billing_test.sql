-- =============================================================================
-- TEST ONLY — Google Play coin packs (migration 20261202000002_play_billing.sql).
-- =============================================================================
\set ON_ERROR_STOP 1

insert into auth.users (id, email) select t.uid(n), 'pay' || n || '@test' from generate_series(401, 402) n on conflict do nothing;

-- Let the test helpers run while the role is service_role.
grant usage on schema t to service_role;
grant execute on all functions in schema t to service_role;
grant select on all tables in schema t to service_role;

do $$
declare v jsonb; c bigint; u1 uuid := t.uid(401); u2 uuid := t.uid(402);
begin
  -- Players and guests can't call it; only the service role (the Edge Function).
  perform set_config('role', 'authenticated', false);
  perform t.expect_error(format('select public.grant_play_purchase(%L, %L, %L, %L)', u1, 'coins_10k', 'tok-1', 'GPA.1'),
                         'permission denied for function grant_play_purchase', 'authenticated: grant_play_purchase');
  perform set_config('role', 'anon', false);
  perform t.expect_error(format('select public.grant_play_purchase(%L, %L, %L, %L)', u1, 'coins_10k', 'tok-1', 'GPA.1'),
                         'permission denied for function grant_play_purchase', 'anon: grant_play_purchase');
  perform t.admin();

  perform public._ensure_profile(t.uid(401), null);
  c := t.coins(t.uid(401));
  perform set_config('role', 'service_role', false);
  v := public.grant_play_purchase(u1, 'coins_10k', 'tok-1', 'GPA.1');
  perform t.admin();
  perform t.check((v ->> 'granted')::boolean and (v ->> 'coins')::bigint = 10000, 'first grant adds 10000');
  perform t.check(t.coins(t.uid(401)) = c + 10000, 'wallet credited once');
  perform t.check(exists (select 1 from public.wallet_transactions where player_id = t.uid(401) and description = 'Store: 10K Coins'), 'store tx text');

  -- Retry with the same token: no second credit.
  perform set_config('role', 'service_role', false);
  v := public.grant_play_purchase(u1, 'coins_10k', 'tok-1', 'GPA.1');
  perform t.admin();
  perform t.check((v ->> 'already')::boolean and not (v ->> 'granted')::boolean, 'retry answers already');
  perform t.check(t.coins(t.uid(401)) = c + 10000, 'no double credit');

  -- Someone else's token, unknown pack, empty token.
  perform set_config('role', 'service_role', false);
  perform t.expect_error(format('select public.grant_play_purchase(%L, %L, %L, %L)', u2, 'coins_10k', 'tok-1', 'GPA.1'), 'PURCHASE_OTHER_PLAYER', 'token of another player');
  perform t.expect_error(format('select public.grant_play_purchase(%L, %L, %L, null)', u1, 'coins_nope', 'tok-2'), 'PACK_NOT_FOUND', 'unknown pack');
  perform t.expect_error(format('select public.grant_play_purchase(%L, %L, %L, null)', u1, 'coins_10k', ''), 'INVALID_PURCHASE', 'empty token');
  perform t.admin();

  -- Players can't read purchase records.
  perform t.login(t.uid(401));
  perform t.check((select count(*) from public.play_purchases) = 0, 'play_purchases hidden from players');
  perform t.admin();
  raise notice 'play billing: all checks passed';
end $$;
