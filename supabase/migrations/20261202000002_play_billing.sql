-- 2026-12-02: Real coin packs through Google Play Billing.
--
-- Flow:
--   1. The app buys a pack with Google Play (product id = store_packs.id, e.g. "coins_10k").
--   2. The app sends the purchase token to the Edge Function "verify-purchase".
--   3. The function asks Google Play whether the token is a real, paid purchase of that product by this player,
--      then calls grant_play_purchase() below with the service role.
--   4. grant_play_purchase() credits the pack exactly once per purchase token (retries return "already").
--   5. The purchase is consumed (by the function and the app), so the pack can be bought again.
--
-- Also switches off the free demo purchases (purchase_pack_demo) on the live server.

create table if not exists public.play_purchases (
  purchase_token text        primary key,
  player_id      uuid        not null,
  product_id     text        not null,
  order_id       text        null,
  coins          bigint      not null,
  created_at     timestamptz not null default now()
);
create index if not exists play_purchases_player_idx on public.play_purchases (player_id, created_at desc);

-- No policies: players can't read or write this table; only the service role (the Edge Function) uses it.
alter table public.play_purchases enable row level security;

create or replace function public.grant_play_purchase(
  p_player_id  uuid,
  p_product_id text,
  p_token      text,
  p_order_id   text
)
returns jsonb
language plpgsql
security definer
set search_path = public
as $$
declare
  v_pack     public.store_packs%rowtype;
  v_total    bigint;
  v_existing public.play_purchases%rowtype;
begin
  if p_player_id is null or coalesce(p_token, '') = '' then
    raise exception 'INVALID_PURCHASE';
  end if;

  -- A bought pack is honoured even if it was switched off in the store afterwards.
  select * into v_pack from public.store_packs where id = p_product_id;
  if not found then
    raise exception 'PACK_NOT_FOUND';
  end if;
  v_total := v_pack.coins + v_pack.bonus_coins;

  insert into public.play_purchases (purchase_token, player_id, product_id, order_id, coins)
  values (p_token, p_player_id, p_product_id, p_order_id, v_total)
  on conflict (purchase_token) do nothing;

  if not found then
    select * into v_existing from public.play_purchases where purchase_token = p_token;
    if v_existing.player_id <> p_player_id then
      raise exception 'PURCHASE_OTHER_PLAYER';
    end if;
    return jsonb_build_object('granted', false, 'already', true, 'coins', v_existing.coins);
  end if;

  perform public._ensure_profile(p_player_id, null);
  perform public._credit(p_player_id, v_total, 'Store: ' || v_pack.name);
  return jsonb_build_object('granted', true, 'already', false, 'coins', v_total);
end;
$$;

revoke execute on function public.grant_play_purchase(uuid, text, text, text) from public, anon, authenticated;
grant execute on function public.grant_play_purchase(uuid, text, text, text) to service_role;

-- Free demo purchases off (purchase_pack_demo answers PURCHASES_DISABLED).
insert into public.app_settings (key, value) values ('demo_purchases_enabled', 'false')
on conflict (key) do update set value = 'false';
