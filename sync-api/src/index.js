// Sereno cloud sync worker (single file).
// Endpoints:
//   GET  /health
//   POST /auth/register  {email,password}
//   POST /auth/login     {email,password}
//   GET  /items?kind=...   (Bearer)
//   POST /items            {kind, items:[{id,data,updatedAt,deleted}]} (Bearer)
//   GET  /backup           (Bearer)
//   POST /backup           body = raw JSON snapshot (Bearer)

const PBKDF2_ITERS = 100000;
const JWT_TTL_SECONDS = 30 * 24 * 3600;

function json(data, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(data), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Access-Control-Allow-Origin": "*",
      "Access-Control-Allow-Headers": "Authorization, Content-Type",
      "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
      ...extraHeaders,
    },
  });
}

function err(message, status = 400) {
  return json({ error: message }, status);
}

function b64urlEncode(bytes) {
  let str = "";
  const arr = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  for (let i = 0; i < arr.length; i++) str += String.fromCharCode(arr[i]);
  return btoa(str).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function b64urlDecode(str) {
  str = str.replace(/-/g, "+").replace(/_/g, "/");
  while (str.length % 4) str += "=";
  const bin = atob(str);
  const arr = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
  return arr;
}

async function hmacSign(secret, data) {
  const key = await crypto.subtle.importKey(
    "raw",
    new TextEncoder().encode(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const sig = await crypto.subtle.sign("HMAC", key, new TextEncoder().encode(data));
  return b64urlEncode(sig);
}

async function makeJwt(secret, payload) {
  const header = { alg: "HS256", typ: "JWT" };
  const now = Math.floor(Date.now() / 1000);
  const body = { ...payload, iat: now, exp: now + JWT_TTL_SECONDS };
  const h = b64urlEncode(new TextEncoder().encode(JSON.stringify(header)));
  const p = b64urlEncode(new TextEncoder().encode(JSON.stringify(body)));
  const sig = await hmacSign(secret, h + "." + p);
  return h + "." + p + "." + sig;
}

async function verifyJwt(secret, token) {
  if (!token || typeof token !== "string") return null;
  const parts = token.split(".");
  if (parts.length !== 3) return null;
  const [h, p, s] = parts;
  const expected = await hmacSign(secret, h + "." + p);
  if (expected !== s) return null;
  let payload;
  try {
    payload = JSON.parse(new TextDecoder().decode(b64urlDecode(p)));
  } catch {
    return null;
  }
  const now = Math.floor(Date.now() / 1000);
  if (payload.exp && payload.exp < now) return null;
  return payload;
}

function randomId() {
  const arr = new Uint8Array(16);
  crypto.getRandomValues(arr);
  return Array.from(arr).map((b) => b.toString(16).padStart(2, "0")).join("");
}

function randomSalt() {
  const arr = new Uint8Array(16);
  crypto.getRandomValues(arr);
  return b64urlEncode(arr);
}

async function hashPassword(password, salt) {
  const enc = new TextEncoder();
  const keyMaterial = await crypto.subtle.importKey(
    "raw",
    enc.encode(password),
    "PBKDF2",
    false,
    ["deriveBits"]
  );
  const bits = await crypto.subtle.deriveBits(
    { name: "PBKDF2", salt: b64urlDecode(salt), iterations: PBKDF2_ITERS, hash: "SHA-256" },
    keyMaterial,
    256
  );
  return b64urlEncode(bits);
}

async function getUserFromRequest(request, env) {
  const auth = request.headers.get("Authorization") || "";
  const m = auth.match(/^Bearer\s+(.+)$/i);
  if (!m) return null;
  const payload = await verifyJwt(env.JWT_SECRET, m[1]);
  if (!payload || !payload.sub) return null;
  return payload.sub;
}

async function handleRegister(request, env) {
  let body;
  try { body = await request.json(); } catch { return err("JSON inválido"); }
  const email = String(body.email || "").trim().toLowerCase();
  const password = String(body.password || "");
  if (!email || !email.includes("@")) return err("Email inválido");
  if (password.length < 6) return err("Senha muito curta");
  const existing = await env.sereno_db
    .prepare("SELECT id FROM users WHERE email = ?")
    .bind(email)
    .first();
  if (existing) return err("Email já cadastrado", 409);
  const id = randomId();
  const salt = randomSalt();
  const hash = await hashPassword(password, salt);
  const now = Date.now();
  await env.sereno_db
    .prepare("INSERT INTO users (id, email, password_hash, salt, created_at) VALUES (?,?,?,?,?)")
    .bind(id, email, hash, salt, now)
    .run();
  const token = await makeJwt(env.JWT_SECRET, { sub: id, email });
  return json({ token, userId: id });
}

async function handleLogin(request, env) {
  let body;
  try { body = await request.json(); } catch { return err("JSON inválido"); }
  const email = String(body.email || "").trim().toLowerCase();
  const password = String(body.password || "");
  const user = await env.sereno_db
    .prepare("SELECT id, password_hash, salt FROM users WHERE email = ?")
    .bind(email)
    .first();
  if (!user) return err("Credenciais inválidas", 401);
  const hash = await hashPassword(password, user.salt);
  if (hash !== user.password_hash) return err("Credenciais inválidas", 401);
  const token = await makeJwt(env.JWT_SECRET, { sub: user.id, email });
  return json({ token, userId: user.id });
}

async function handleGetItems(request, env, userId) {
  const url = new URL(request.url);
  const kind = url.searchParams.get("kind") || "";
  if (!kind) return err("kind obrigatório");
  const { results } = await env.sereno_db
    .prepare("SELECT item_id, data_json, updated_at, deleted FROM items WHERE user_id = ? AND kind = ?")
    .bind(userId, kind)
    .all();
  const items = (results || []).map((r) => ({
    id: r.item_id,
    data: safeParse(r.data_json),
    updatedAt: r.updated_at,
    deleted: r.deleted === 1,
  }));
  return json({ items });
}

function safeParse(s) {
  try { return JSON.parse(s); } catch { return null; }
}

async function handlePostItems(request, env, userId) {
  let body;
  try { body = await request.json(); } catch { return err("JSON inválido"); }
  const kind = String(body.kind || "");
  if (!kind) return err("kind obrigatório");
  const items = Array.isArray(body.items) ? body.items : [];
  const stmts = [];
  for (const it of items) {
    const id = String(it.id || "");
    if (!id) continue;
    const updatedAt = Number(it.updatedAt) || Date.now();
    const deleted = it.deleted ? 1 : 0;
    const dataJson = JSON.stringify(it.data == null ? {} : it.data);
    // upsert with last-write-wins
    stmts.push(
      env.sereno_db
        .prepare(
          `INSERT INTO items (user_id, kind, item_id, data_json, updated_at, deleted)
           VALUES (?,?,?,?,?,?)
           ON CONFLICT(user_id, kind, item_id) DO UPDATE SET
             data_json = excluded.data_json,
             updated_at = excluded.updated_at,
             deleted = excluded.deleted
           WHERE excluded.updated_at >= items.updated_at`
        )
        .bind(userId, kind, id, dataJson, updatedAt, deleted)
    );
  }
  if (stmts.length) await env.sereno_db.batch(stmts);
  return json({ ok: true, count: stmts.length });
}

async function handleGetBackup(request, env, userId) {
  const obj = await env.sereno_backups.get(`backups/${userId}/latest.json`);
  if (!obj) return err("Sem backup", 404);
  const text = await obj.text();
  return new Response(text, {
    status: 200,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Access-Control-Allow-Origin": "*",
    },
  });
}

async function handlePostBackup(request, env, userId) {
  const text = await request.text();
  if (!text) return err("Corpo vazio");
  // validate JSON
  try { JSON.parse(text); } catch { return err("JSON inválido"); }
  await env.sereno_backups.put(`backups/${userId}/latest.json`, text, {
    httpMetadata: { contentType: "application/json" },
  });
  return json({ ok: true });
}

export default {
  async fetch(request, env) {
    if (request.method === "OPTIONS") {
      return new Response(null, {
        status: 204,
        headers: {
          "Access-Control-Allow-Origin": "*",
          "Access-Control-Allow-Headers": "Authorization, Content-Type",
          "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
        },
      });
    }
    const url = new URL(request.url);
    const path = url.pathname;

    if (path === "/health" && request.method === "GET") {
      return json({ ok: true, service: "sereno-sync" });
    }

    if (path === "/auth/register" && request.method === "POST") {
      return handleRegister(request, env);
    }
    if (path === "/auth/login" && request.method === "POST") {
      return handleLogin(request, env);
    }

    // authenticated routes
    const userId = await getUserFromRequest(request, env);
    if (!userId) return err("Não autorizado", 401);

    if (path === "/items" && request.method === "GET") {
      return handleGetItems(request, env, userId);
    }
    if (path === "/items" && request.method === "POST") {
      return handlePostItems(request, env, userId);
    }
    if (path === "/backup" && request.method === "GET") {
      return handleGetBackup(request, env, userId);
    }
    if (path === "/backup" && request.method === "POST") {
      return handlePostBackup(request, env, userId);
    }

    return err("Não encontrado", 404);
  },
};