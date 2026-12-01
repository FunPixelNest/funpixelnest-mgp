-- =============================================================================
-- TEST ONLY — delete account (migration 20261202000001_delete_account.sql).
-- Runs after 03_progression_test.sql (reuses its t.join / t.submit helpers).
-- Users 301..305 play one 5-player pool; 301 deletes the account before playing.
-- =============================================================================
\set ON_ERROR_STOP 1

insert into auth.users (id, email, phone, raw_user_meta_data)
select t.uid(n), 'del' || n || '@test', '+1555' || n, '{"name":"Real Name"}'::jsonb from generate_series(301, 305) n
on conflict do nothing;
insert into auth.identities (user_id, provider) values (t.uid(301), 'google');
insert into auth.sessions (user_id) values (t.uid(301));

do $$
declare
  v_tickets uuid[] := '{}';
  v_pool    uuid;
  v         jsonb;
  n         int;
begin
  -- Security: anon cannot call it.
  perform set_config('role', 'anon', false);
  perform t.expect_error('select public.delete_my_account()', 'permission denied for function delete_my_account', 'anon: delete_my_account');
  perform t.admin();

  -- Five players join the same Rookie pool; 302..305 submit, 301 has not played yet.
  for n in 301..305 loop
    v_tickets := v_tickets || t.join(n, 'block_puzzle_rookie');
  end loop;
  select pool_id into v_pool from public.pool_entries where ticket_id = v_tickets[1];
  for n in 2..5 loop
    perform t.submit(300 + n, v_tickets[n], 1000 * n);
  end loop;
  perform t.check((select status from public.pools where id = v_pool) <> 'completed', 'pool waits for player 301');

  -- 301 deletes the account.
  perform t.login(t.uid(301));
  v := public.delete_my_account();
  perform t.admin();
  perform t.check((v ->> 'deleted')::boolean, 'delete returns deleted=true');

  -- The pool still finishes and pays the others; 301 is last with 0 and a nameless row.
  perform t.check((select status from public.pools where id = v_pool) = 'completed', 'pool completed after forfeit');
  perform t.check((select score from public.pool_entries where ticket_id = v_tickets[1]) = 0, 'forfeit score 0');
  perform t.check((select display_name from public.pool_entries where ticket_id = v_tickets[1]) = 'Deleted player', 'entry name removed');
  perform t.check((select rank from public.pool_entries where pool_id = v_pool and player_id = t.uid(305)) = 1, '305 wins');
  perform t.check((select prize from public.pool_entries where pool_id = v_pool and player_id = t.uid(305)) = 125, '305 prize 125');

  -- Personal data gone.
  perform t.check((select display_name from public.profiles where id = t.uid(301)) = 'Deleted player', 'profile anonymous');
  perform t.check((select deleted_at from public.profiles where id = t.uid(301)) is not null, 'deleted_at set');
  perform t.check((select coins + gems from public.wallets where player_id = t.uid(301)) = 0, 'balance 0');
  perform t.check(not exists (select 1 from public.wallet_transactions where player_id = t.uid(301)), 'history deleted');
  perform t.check(not exists (select 1 from public.notifications where player_id = t.uid(301)), 'notifications deleted');
  perform t.check((select email is null and phone is null and raw_user_meta_data = '{}'::jsonb and banned_until > now()
                     from auth.users where id = t.uid(301)), 'auth user anonymous and banned');
  perform t.check(not exists (select 1 from auth.identities where user_id = t.uid(301)), 'google link removed');
  perform t.check(not exists (select 1 from auth.sessions where user_id = t.uid(301)), 'sessions removed');

  -- Other players untouched.
  perform t.check((select display_name from public.profiles where id = t.uid(302)) <> 'Deleted player', '302 untouched');
  perform t.check((select email from auth.users where id = t.uid(302)) = 'del302@test', '302 email kept');

  raise notice 'delete account test passed';
end $$;
