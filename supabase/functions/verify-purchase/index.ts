// =============================================================================
// verify-purchase — Supabase Edge Function (Deno)
// =============================================================================
// Called by the app after a Google Play coin-pack purchase:
//   POST { "product_id", "purchase_token", "original_json", "signature" }
//   Authorization: Bearer <the player's Supabase access token>
//
// What it does:
//   1. Finds the signed-in player from their access token.
//   2. Checks the purchase signature with the app's Google Play licensing public key
//      (Play Console → Monetise with Play → Monetisation setup → Licensing). Only Google can make a valid
//      signature, so a modified app can't invent purchases. No Google Cloud service account is needed.
//   3. Accepts only a finished purchase of this app and this product, made by this player
//      (obfuscatedAccountId = player id, set by the app when it opens the payment sheet).
//   4. Credits the pack once (database function grant_play_purchase; the purchase token is the key,
//      so a replayed or retried purchase answers "already").
//   The app consumes the purchase afterwards, so the pack can be bought again.
//
// Answers:
//   200 { granted: true,  already: false, coins }   coins added now
//   200 { granted: false, already: true,  coins }   this purchase was credited before
//   202 { pending: true }                            payment not finished yet
//   4xx/5xx { error: "CODE" }
//
// Deploy: Dashboard → Edge Functions → verify-purchase (or `supabase functions deploy verify-purchase`).
// =============================================================================

import { createClient } from "npm:@supabase/supabase-js@2";

const SUPABASE_URL = Deno.env.get("SUPABASE_URL") ?? "";
const SERVICE_ROLE_KEY = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") ?? "";
const PACKAGE_NAME = Deno.env.get("PLAY_PACKAGE_NAME") ?? "com.funpixelnest.mgp";

// Public key (not a secret): Play Console → Arcade Clash → Monetisation setup → Licensing.
const PLAY_LICENSE_KEY = Deno.env.get("PLAY_LICENSE_KEY") ??
  "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAsfDz2GeDBWFgy6YqsCSCcTyoEhOp+wbEiB5ursyNGKRv3KuuBcKiptnGmbcMwLHZ0xYGjqy34H+B3zy1KOTxcwVoqgoxfV+zg/2I1zrw/Fqu3hGEAV9ahfQjSGv3aN/P6pJeKTlcEbKJRicJkW276DhpB6tKAvgrnV0S5uqYxKvTeoo0kPyzI5KjVjsyLp1ds4HW9s5wqrLv13jMQVxiqxQ41lWa6hB31DeeKBDpIig5tRy/x4Y1IYEY3a18iGz0pQbAdD57TnFyyPV594+TP2w4QI0v/kgSjjrPbFW3t9AFDqfa8ZhLrWQWh9PXurwJOLYlTWUY2rwJ5aUjgPkI9wIDAQAB";

const PRODUCT_ID = /^[a-z0-9_.]{1,100}$/;

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
}

function b64ToBytes(b64: string): Uint8Array {
  return Uint8Array.from(atob(b64.replace(/\s+/g, "")), (c) => c.charCodeAt(0));
}

let publicKey: CryptoKey | null = null;
async function getPublicKey(): Promise<CryptoKey> {
  if (publicKey) return publicKey;
  publicKey = await crypto.subtle.importKey(
    "spki",
    b64ToBytes(PLAY_LICENSE_KEY),
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-1" }, // Google Play signs purchases with SHA1withRSA
    false,
    ["verify"],
  );
  return publicKey;
}

async function signatureValid(originalJson: string, signature: string): Promise<boolean> {
  try {
    return await crypto.subtle.verify(
      "RSASSA-PKCS1-v1_5",
      await getPublicKey(),
      b64ToBytes(signature),
      new TextEncoder().encode(originalJson),
    );
  } catch {
    return false;
  }
}

interface PlayPurchaseJson {
  orderId?: string;
  packageName?: string;
  productId?: string;
  purchaseToken?: string;
  purchaseState?: number; // 0 purchased, 4 pending
  obfuscatedAccountId?: string;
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

  let body: { product_id?: string; purchase_token?: string; original_json?: string; signature?: string };
  try {
    body = await req.json();
  } catch {
    return json({ error: "BAD_REQUEST" }, 400);
  }
  const productId = body.product_id ?? "";
  const token = body.purchase_token ?? "";
  const originalJson = body.original_json ?? "";
  const signature = body.signature ?? "";
  if (!PRODUCT_ID.test(productId) || token.length < 10 || token.length > 4096 || !originalJson || !signature ||
      originalJson.length > 10000 || signature.length > 2000) {
    return json({ error: "BAD_REQUEST" }, 400);
  }

  // 2) Signed by Google Play?
  if (!(await signatureValid(originalJson, signature))) return json({ error: "PURCHASE_NOT_FOUND" }, 400);

  // 3) This app, this product, this token, this player, finished.
  let p: PlayPurchaseJson;
  try {
    p = JSON.parse(originalJson) as PlayPurchaseJson;
  } catch {
    return json({ error: "BAD_REQUEST" }, 400);
  }
  if (p.packageName !== PACKAGE_NAME || p.productId !== productId || p.purchaseToken !== token) {
    return json({ error: "PURCHASE_NOT_FOUND" }, 400);
  }
  if (p.obfuscatedAccountId !== user.id) return json({ error: "PURCHASE_OTHER_PLAYER" }, 403);
  if (p.purchaseState === 4) return json({ pending: true }, 202);
  if ((p.purchaseState ?? 0) !== 0) return json({ error: "PURCHASE_NOT_COMPLETED" }, 400);

  // 4) Credit once.
  const { data, error } = await admin.rpc("grant_play_purchase", {
    p_player_id: user.id,
    p_product_id: productId,
    p_token: token,
    p_order_id: p.orderId ?? null,
  });
  if (error) {
    const code = /PACK_NOT_FOUND|PURCHASE_OTHER_PLAYER|INVALID_PURCHASE/.exec(error.message)?.[0] ?? "GRANT_FAILED";
    console.error("grant failed", error.message);
    return json({ error: code }, code === "GRANT_FAILED" ? 500 : 400);
  }
  return json(data);
});
