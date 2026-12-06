// Run with node --test tests/supabase-functions.test.cjs (no dependencies).
// Supabase (lite)'s Edge Function runner (fn-runner.ts, written by the module's install script in
// apps.json): it must keep every function on its own port on 127.0.0.1 and let a request through
// only with a JWT signed by the project's secret, as Supabase does, unless the function opts out.
// Deno isn't needed: the TypeScript is stripped with Node's own stripper and run against a fake Deno.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const crypto = require('node:crypto');
const {stripTypeScriptTypes} = require('node:module');

const install = JSON.parse(fs.readFileSync('app/src/main/assets/apps.json', 'utf8')).find(a => a.id === 'supabase').install;
const runner = /cat > \/opt\/supabase-lite\/fn-runner\.ts <<'SH'\n([\s\S]*?)\nSH\n/.exec(install)?.[1];
const SECRET = 'project-jwt-secret-project-jwt-secret';

/** Loads the runner with [env]; returns the patched Deno.serve and the calls it made to the real one. */
async function load(env) {
  const calls = [];
  const Deno = {env: {get: k => env[k]}, serve: (options, handler) => { calls.push({options, handler}); return {finished: Promise.resolve()}; }};
  const ctx = vm.createContext({Deno, crypto: globalThis.crypto, atob, TextEncoder, TextDecoder, Response, Request, Date, JSON, console: {log() {}}});
  const js = stripTypeScriptTypes(runner).replace('await import(entry);', 'globalThis.imported = entry;');
  await vm.runInContext(`(async () => {\n${js}\n})()`, ctx);
  return {serve: ctx.Deno.serve, calls, ctx};
}

const b64 = o => Buffer.from(JSON.stringify(o)).toString('base64url');
function jwt(payload, {key = SECRET, alg = 'HS256'} = {}) {
  const head = b64({alg, typ: 'JWT'}), body = b64(payload);
  return `${head}.${body}.${crypto.createHmac('sha256', key).update(`${head}.${body}`).digest('base64url')}`;
}
const call = (handler, token, method = 'POST') =>
  handler(new Request('http://127.0.0.1/', {method, headers: token ? {Authorization: `Bearer ${token}`} : {}}), {});
const env = {FN_ENTRY: 'file:///data/fn/index.ts', FN_PORT: '54601', FN_JWT_SECRET: SECRET};
const ok = () => new Response('hello');

test('the runner is in the catalog', () => { assert.ok(runner && runner.includes('Deno.serve')); });

test('loads the function and keeps it on its own port on 127.0.0.1', async () => {
  const {serve, calls, ctx} = await load(env);
  assert.equal(ctx.imported, env.FN_ENTRY);
  serve(ok);
  serve({port: 9999, hostname: '0.0.0.0'}, ok);
  serve({port: 8000, handler: ok});
  assert.equal(calls.length, 3);
  for (const c of calls) {
    assert.equal(c.options.hostname, '127.0.0.1');
    assert.equal(c.options.port, 54601);
    assert.equal(c.options.handler, undefined);
  }
});

test('lets through only JWTs signed with the project secret and not expired', async () => {
  const {serve, calls} = await load(env);
  serve(ok);
  const guarded = calls[0].handler;
  const now = Math.floor(Date.now() / 1000);
  assert.equal(await (await call(guarded, jwt({role: 'anon', exp: now + 3600}))).text(), 'hello');
  assert.equal((await call(guarded, jwt({role: 'authenticated'}))).status, 200, 'no exp is accepted');
  for (const [why, token] of [
    ['no token', null],
    ['not a JWT', 'not-a-token'],
    ['another secret', jwt({role: 'anon'}, {key: 'someone-elses-secret'})],
    ['alg none', jwt({role: 'anon'}, {alg: 'none'})],
    ['expired', jwt({role: 'anon', exp: now - 60})],
    ['tampered payload', (() => { const [h, , s] = jwt({role: 'anon'}).split('.'); return `${h}.${b64({role: 'service_role'})}.${s}`; })()],
  ]) {
    const res = await call(guarded, token);
    assert.equal(res.status, 401, why);
    assert.deepEqual(await res.json(), {code: 401, message: 'Invalid JWT'});
    assert.equal(res.headers.get('access-control-allow-origin'), '*', 'the browser can read the 401');
  }
});

test('preflights and functions with verify_jwt = false need no token', async () => {
  const {serve, calls} = await load(env);
  serve(ok);
  assert.equal((await call(calls[0].handler, null, 'OPTIONS')).status, 200);
  const open = await load({...env, FN_VERIFY_JWT: 'false'});
  open.serve(ok);
  assert.equal((await call(open.calls[0].handler, null)).status, 200);
});

test('refuses to start without an entry or port', async () => {
  await assert.rejects(load({FN_JWT_SECRET: SECRET}), /FN_ENTRY and FN_PORT are required/);
});
