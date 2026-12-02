// =============================================================================
// verify-purchase — Supabase Edge Function (Deno)
// =============================================================================
// Called by the app after a Google Play coin-pack purchase:
//   POST { "product_id": "coins_10k", "purchase_token": "..." }
//   Authorization: Bearer <the player's Supabase access token>
//
// What it does:
//   1. Finds the signed-in player from their access token.
//   2. Asks the Google Play Developer API about the purchase token
//      (purchases.products.get) with the Play service account.
//   3. Accepts only a completed purchase of that product whose obfuscated account id is this player.
//   4. Credits the pack once (database function grant_play_purchase; retries answer "already").
//   5. Consumes the purchase on Google Play so the pack can be bought again (the app also consumes).
//
// Answers:
//   200 { granted: true,  already: false, coins }   coins added now
//   200 { granted: false, already: true,  coins }   this purchase was credited before
//   202 { pending: true }                            payment not finished yet (e.g. cash / slow card)
//   4xx/5xx { error: "CODE" }
//
// Secrets (Dashboard → Edge Functions → Secrets):
//   PLAY_SERVICE_ACCOUNT  the whole JSON key of a Google Cloud service account that has access to this app
//                         in Play Console (Users and permissions → "View financial data" + "Manage orders").
//   PLAY_PACKAGE_NAME     optional, default com.funpixelnest.mgp
//   (SUPABASE_URL, SUPABASE_ANON_KEY and SUPABASE_SERVICE_ROLE_KEY are provided automatically.)
//
// Deploy with:  supabase functions deploy verify-purchase
// (the gateway checks the player's JWT; we read the player from it below.)
// =============================================================================

import { createClient } from "npm:@supabase/supabase-js@2";

const SUPABASE_URL = Deno.env.get("SUPABASE_URL") ?? "";
const SERVICE_ROLE_KEY = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") ?? "";
const PACKAGE_NAME = Deno.env.get("PLAY_PACKAGE_NAME") ?? "com.funpixelnest.mgp";

const PLAY_SCOPE = "https://www.googleapis.com/auth/androidpublisher";
const DEFAULT_TOKEN_URI = "https://oauth2.googleapis.com/token";
const PRODUCT_ID = /^[a-z0-9_.]{1,100}$/;

interface ServiceAccount {
  client_email: string;
  private_key: string;
  token_uri?: string;
}

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
}

function base64url(input: ArrayBuffer | Uint8Array | string): string {
  const bytes = typeof input === "string"
    ? new TextEncoder().encode(input)
    : input instanceof Uint8Array ? input : new Uint8Array(input);
  let bin = "";
  for (const b of bytes) bin += String.fromCharCode(b);
  return btoa(bin).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

async function importPrivateKey(pem: string): Promise<CryptoKey> {
  const b64 = pem
    .replace(/-----BEGIN PRIVATE KEY-----/, "")
    .replace(/-----END PRIVATE KEY-----/, "")
    .replace(/\\n/g, "")
    .replace(/\s+/g, "");
  const der = Uint8Array.from(atob(b64), (c) => c.charCodeAt(0));
  return await crypto.subtle.importKey("pkcs8", der, { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["sign"]);
}

let serviceAccount: ServiceAccount | null = null;
let cachedToken: { value: string; expiresAt: number } | null = null;

function getServiceAccount(): ServiceAccount {
  if (serviceAccount) return serviceAccount;
  const raw = Deno.env.get("PLAY_SERVICE_ACCOUNT");
  if (!raw) throw new Error("PLAY_SERVICE_ACCOUNT secret is not set");
  const parsed = JSON.parse(raw) as ServiceAccount;
  if (!parsed.client_email || !parsed.private_key) throw new Error("PLAY_SERVICE_ACCOUNT is missing client_email or private_key");
  serviceAccount = parsed;
  return parsed;
}

async function getAccessToken(): Promise<string> {
  const now = Math.floor(Date.now() / 1000);
  if (cachedToken && cachedToken.expiresAt - 300 > now) return cachedToken.value;
  const sa = getServiceAccount();
  const tokenUri = sa.token_uri || DEFAULT_TOKEN_URI;
  const header = { alg: "RS256", typ: "JWT" };
  const claims = { iss: sa.client_email, scope: PLAY_SCOPE, aud: tokenUri, iat: now, exp: now + 3600 };
  const unsigned = `${base64url(JSON.stringify(header))}.${base64url(JSON.stringify(claims))}`;
  const key = await importPrivateKey(sa.private_key);
  const signature = await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, new TextEncoder().encode(unsigned));
  const res = await fetch(tokenUri, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({ grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer", assertion: `${unsigned}.${base64url(signature)}` }),
  });
  if (!res.ok) throw new Error(`OAuth token exchange failed: ${res.status} ${await res.text()}`);
  const data = await res.json() as { access_token: string; expires_in?: number };
  cachedToken = { value: data.access_token, expiresAt: now + (data.expires_in ?? 3600) };
  return data.access_token;
}

function playUrl(productId: string, token: string, suffix = ""): string {
  return `https://androidpublisher.googleapis.com/androidpublisher/v3/applications/${encodeURIComponent(PACKAGE_NAME)}` +
    `/purchases/products/${encodeURIComponent(productId)}/tokens/${encodeURIComponent(token)}${suffix}`;
}

interface ProductPurchase {
  purchaseState?: number; // 0 purchased, 1 canceled, 2 pending
  consumptionState?: number; // 0 not consumed, 1 consumed
  orderId?: string;
  obfuscatedExternalAccountId?: string;
  productId?: string;
}

Deno.serve(async (req) => {
  if (req.method !== "POST") return json({ error: "METHOD_NOT_ALLOWED" }, 405);

  // 1) The player.
  const jwt = (req.headers.get("Authorization") ?? "").replace(/^Bearer\s+/i, "");
  if (!jwt) return json({ error: "NOT_AUTHENTICATED" }, 401);
  const admin = createClient(SUPABASE_URL, SERVICE_ROLE_KEY, { auth: { persistSession: false } });
  const { data: userData, error: userError } = await admin.auth.getUser(jwt);
  const user = userData?.user;
  if (userError || !user) return json({ error: "NOT_AUTHENTICATED" }, 401);

  let body: { product_id?: string; purchase_token?: string };
  try {
    body = await req.json();
  } catch {
    return json({ error: "BAD_REQUEST" }, 400);
  }
  const productId = body.product_id ?? "";
  const token = body.purchase_token ?? "";
  if (!PRODUCT_ID.test(productId) || token.length < 10 || token.length > 4096) return json({ error: "BAD_REQUEST" }, 400);

  // 2) Ask Google Play.
  let purchase: ProductPurchase;
  try {
    const access = await getAccessToken();
    const res = await fetch(playUrl(productId, token), { headers: { Authorization: `Bearer ${access}` } });
    if (res.status === 404 || res.status === 400 || res.status === 410) return json({ error: "PURCHASE_NOT_FOUND" }, 400);
    if (!res.ok) {
      console.error("play get failed", res.status, await res.text());
      return json({ error: "PLAY_UNAVAILABLE" }, 502);
    }
    purchase = await res.json() as ProductPurchase;
  } catch (e) {
    console.error("play check error", e);
    return json({ error: "PLAY_UNAVAILABLE" }, 502);
  }

  // 3) Only a finished purchase made by this player.
  if (purchase.purchaseState === 2) return json({ pending: true }, 202);
  if (purchase.purchaseState !== 0) return json({ error: "PURCHASE_NOT_COMPLETED" }, 400);
  if (purchase.obfuscatedExternalAccountId && purchase.obfuscatedExternalAccountId !== user.id) {
    return json({ error: "PURCHASE_OTHER_PLAYER" }, 403);
  }

  // 4) Credit once.
  const { data, error } = await admin.rpc("grant_play_purchase", {
    p_player_id: user.id,
    p_product_id: productId,
    p_token: token,
    p_order_id: purchase.orderId ?? null,
  });
  if (error) {
    const code = /PACK_NOT_FOUND|PURCHASE_OTHER_PLAYER|INVALID_PURCHASE/.exec(error.message)?.[0] ?? "GRANT_FAILED";
    console.error("grant failed", error.message);
    return json({ error: code }, code === "GRANT_FAILED" ? 500 : 400);
  }

  // 5) Consume, so the same pack can be bought again (best effort; the app consumes too).
  if (purchase.consumptionState !== 1) {
    try {
      const access = await getAccessToken();
      const res = await fetch(playUrl(productId, token, ":consume"), { method: "POST", headers: { Authorization: `Bearer ${access}` } });
      if (!res.ok) console.warn("consume failed", res.status, await res.text());
    } catch (e) {
      console.warn("consume error", e);
    }
  }

  return json(data);
});
