// Run with node --test tests/apps-update.test.cjs (no dependencies).
// Keeps every catalog app in app/src/main/assets/apps.json aligned with Homedroid's
// declarative update standards in AGENTS.md.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');

const catalog = JSON.parse(fs.readFileSync('app/src/main/assets/apps.json', 'utf8'));
const mediaStack = fs.readFileSync('app/src/main/assets/media-stack.sh', 'utf8');
const validKinds = new Set(['apk', 'oci', 'stamp', 'pypi', 'manual']);

test('every catalog app declares a valid update spec', () => {
  for (const app of catalog) {
    assert.ok(app.update && typeof app.update === 'object' && !Array.isArray(app.update), `${app.id} is missing an update spec`);
    assert.ok(validKinds.has(app.update.kind), `${app.id} has unknown update.kind "${app.update.kind}"`);
  }
});

test('apk apps list non-empty packages matching their install script', () => {
  for (const app of catalog.filter(a => a.update.kind === 'apk')) {
    assert.ok(Array.isArray(app.update.packages) && app.update.packages.length > 0, `${app.id} apk packages must be non-empty`);
    for (const pkg of app.update.packages) {
      assert.match(pkg, /^[a-z0-9._+-]+$/, `${app.id} invalid apk package name "${pkg}"`);
    }
    assert.ok(app.install.includes(app.update.packages[0]), `${app.id} install script must install primary package "${app.update.packages[0]}"`);
  }
});

test('oci apps pin immutable image tags (never :latest)', () => {
  for (const app of catalog.filter(a => a.update.kind === 'oci')) {
    const entries = Object.entries(app.images || {});
    assert.ok(entries.length > 0, `${app.id} oci update requires non-empty images`);
    for (const [key, ref] of entries) {
      assert.ok(!ref.endsWith(':latest'), `${app.id} image "${key}" must not use :latest (${ref})`);
      assert.ok(ref.includes(':') || ref.includes('@sha256:'), `${app.id} image "${key}" must pin a version tag or digest (${ref})`);
    }
  }
});

test('stamp apps match their single source of truth', () => {
  const builds = [...mediaStack.matchAll(/^\s+(\w+)\/(\w+)\)\s+v=([\d.]+);\s*echo\s+"(\S+)\s+([0-9a-f]{64})"/gm)];
  const archMap = {arm64: 'aarch64', arm: 'armv7', amd64: 'x86_64'};
  for (const app of catalog.filter(a => a.update.kind === 'stamp')) {
    assert.ok(app.update.file && app.update.file.startsWith('/'), `${app.id} stamp file must be an absolute guest path`);
    if (app.update.source === 'media-stack') {
      const arches = app.arches?.length ? app.arches : Object.keys(archMap);
      for (const a of arches) {
        assert.ok(builds.some(b => b[1] === app.id && b[2] === archMap[a]), `${app.id} missing media-stack build for ${a}`);
      }
      assert.ok(mediaStack.includes('.homedroid-build'), `${app.id} expected .homedroid-build marker in media-stack.sh`);
    } else {
      assert.ok(app.update.target && typeof app.update.target === 'string', `${app.id} stamp update needs source or target`);
      if (app.id === 'stalwart') {
        const ver = /VER=(\S+)/.exec(app.install)?.[1];
        const cli = /CLI_VER=(\S+)/.exec(app.install)?.[1];
        assert.equal(app.update.target, `${ver}/${cli}`, 'stalwart update.target must match VER/CLI_VER in install script');
        assert.ok(app.install.includes(app.update.file), 'stalwart install script must write update.file');
      }
    }
  }
});

test('pypi apps declare package and venv matching install script', () => {
  for (const app of catalog.filter(a => a.update.kind === 'pypi')) {
    assert.ok(app.update.package && /^[a-zA-Z0-9._-]+$/.test(app.update.package), `${app.id} invalid pypi package`);
    assert.ok(app.update.venv && app.update.venv.startsWith('/'), `${app.id} pypi venv must be an absolute guest path`);
    assert.ok(app.install.includes(app.update.venv), `${app.id} install script must create ${app.update.venv}`);
    assert.ok(app.install.includes(app.update.package), `${app.id} install script must install ${app.update.package}`);
  }
});

test('GitHub downloads in install scripts are pinned and checked against a SHA-256', () => {
  for (const app of catalog) {
    if (!/\b(wget|curl)\b[^\n]*https:\/\/github\.com\//.test(app.install)) continue;
    assert.ok(app.install.includes('sha256sum -c'), `${app.id} downloads from GitHub without a sha256sum check`);
    assert.ok(!app.install.includes('releases/latest'), `${app.id} must pin a release, not latest`);
  }
});

test('postgres pins pgweb for every phone CPU and serves on ports apart from Immich', () => {
  const pg = catalog.find(a => a.id === 'postgres');
  assert.ok(pg, 'postgres is in the catalog');
  assert.match(pg.install, /^VER=\d+\.\d+\.\d+$/m, 'pgweb version is pinned');
  for (const arch of ['aarch64', 'armv7', 'x86_64']) {
    assert.match(pg.install, new RegExp(`^\\s+${arch}\\)\\s+A=linux_\\w+; S=[0-9a-f]{64} ;;$`, 'm'), `pgweb hash for ${arch}`);
  }
  // The stamp is written only after the new binary is in place.
  assert.ok(pg.install.indexOf('mv /usr/local/bin/pgweb.new') < pg.install.indexOf('> /usr/local/share/pgweb.version'));
  assert.ok(pg.install.includes('-c port=5433'), 'database listens on 5433');
  assert.ok(pg.install.includes("listen_addresses='*'"), 'database is reachable from the network');
  assert.ok(pg.install.includes('--auth-host=scram-sha-256'), 'network logins need a password');
  // Tailscale's connections arrive from 127.0.0.1, so no host line may trust anyone.
  assert.ok(!/^host\s.*\btrust\b/m.test(pg.install), 'no host line in pg_hba.conf uses trust');
  const immich = catalog.find(a => a.id === 'immich');
  assert.ok(!JSON.stringify(immich).includes('5433'), 'Immich keeps its own port');
  const deploys = fs.readFileSync('app/src/main/java/dev/homedroid/Deploys.kt', 'utf8');
  const reserved = /RESERVED_PORTS = setOf\(([^)]*)\)/.exec(deploys)[1].split(',').map(s => Number(s.trim()));
  for (const port of [5433, pg.port]) assert.ok(reserved.includes(port), `deployments can't take port ${port}`);
  // The dashboard and phone app read a multi-service app's notice from its last service's log.
  const last = pg.services.at(-1);
  assert.equal(last.name, 'web');
  assert.ok(new RegExp(pg.notice.pattern).test('PostgreSQL login: postgres / abc123'), 'notice pattern matches the login line');
  assert.ok(last.run.join(' ').includes('echo "PostgreSQL login: postgres / $AUTH_PASS"'), 'last service prints the login line');
  assert.ok(pg.services.find(s => s.name === 'db').sysvipc, 'PostgreSQL needs System V IPC');
});

test('tailnet HTTPS ports are unique and leave 443 to the dashboard', () => {
  const ports = catalog.filter(a => a.tailnetHttps !== undefined).map(a => a.tailnetHttps);
  for (const p of ports) assert.ok(Number.isInteger(p) && p >= 1024 && p <= 65535 && p !== 443, `bad tailnetHttps ${p}`);
  assert.equal(new Set(ports).size, ports.length, 'two apps ask for the same tailnet HTTPS port');
});

test('supabase lite pins its binaries, needs PostgreSQL and serves the supabase-js paths', () => {
  const sb = catalog.find(a => a.id === 'supabase');
  assert.ok(sb, 'supabase is in the catalog');
  const auth = /^AUTH_VER=(\S+)$/m.exec(sb.install)?.[1];
  const rest = /^REST_VER=(\S+)$/m.exec(sb.install)?.[1];
  const rev = /^SCRIPTS_REV=(\S+)$/m.exec(sb.install)?.[1];
  assert.equal(sb.update.target, `${auth}/${rest}/${rev}`, 'update.target matches AUTH_VER/REST_VER/SCRIPTS_REV');
  // The binaries are downloaded again only when their versions change, not for a script revision.
  assert.ok(sb.install.includes('if [ "$(cat /opt/supabase-lite/release/.version 2>/dev/null)" != "$AUTH_VER/$REST_VER" ]; then'));
  assert.ok(sb.install.includes(`printf '%s' "$AUTH_VER/$REST_VER/$SCRIPTS_REV" > /usr/local/share/supabase-lite.version`));
  for (const arch of ['aarch64', 'x86_64']) {
    assert.match(sb.install, new RegExp(`^\\s+${arch}\\)\\s+AA=\\w+; AS=[0-9a-f]{64}\\n\\s+RA=[\\w-]+; RS=[0-9a-f]{64} ;;$`, 'm'), `hashes for ${arch}`);
  }
  assert.deepEqual(sb.arches, ['arm64', 'amd64'], 'GoTrue and PostgREST only publish 64-bit builds');
  // The version stamp is the very last thing written, after every file is in place.
  assert.ok(sb.install.trimEnd().endsWith(`> ${sb.update.file}`), 'stamp is written last');
  assert.ok(sb.install.startsWith('[ -x /usr/local/bin/homedroid-postgres ]'), 'refuses to install without PostgreSQL');
  assert.equal(sb.tailnetHttps, 8443);
  // Every project's auth and data API sit behind the gateway at the paths supabase-js calls.
  assert.match(sb.install, /handle_path \/%s\/auth\/v1\/\*/);
  assert.match(sb.install, /handle_path \/%s\/rest\/v1\/\*/);
  // supabase-js adds request headers over time (x-retry-count broke a fixed list), so the
  // preflight allows whatever the browser asks for.
  assert.ok(sb.install.includes('Access-Control-Allow-Headers "{http.request.header.Access-Control-Request-Headers}"'),
    'CORS allows the headers the browser asks for');
  assert.ok(!/Access-Control-Allow-Credentials/.test(sb.install), 'no credentialed CORS');
  // GoTrue and PostgREST listen on loopback only; the gateway is the way in.
  assert.ok(sb.install.includes('GOTRUE_API_HOST=127.0.0.1') && sb.install.includes('PGRST_SERVER_HOST=127.0.0.1'));
  assert.ok(sb.install.includes('GOTRUE_DISABLE_SIGNUP="${DISABLE_SIGNUP:-true}"'), 'sign-ups are off unless turned on');
  // The user-account copy is one transaction, and the dump with password hashes is deleted.
  assert.ok(sb.install.includes('sb_psql -1 -d "$DB" -f "$tmp/auth.sql"'));
  assert.ok(sb.install.includes(`trap 'rm -rf "$tmp"' EXIT INT TERM`));
  const deploys = fs.readFileSync('app/src/main/java/dev/homedroid/Deploys.kt', 'utf8');
  for (const range of ['(54320..54321)', '(54400..54599)', '(54600..54999)']) assert.ok(deploys.includes(range), `deployments can't take ${range}`);
  // Edge functions: Deno and git are installed, the runner is written, and the gateway streams them.
  assert.match(sb.install, /^apk add --no-cache .*\bdeno\b.*\bgit\b/m);
  assert.ok(sb.install.includes("cat > /opt/supabase-lite/fn-runner.ts <<'SH'"));
  assert.ok(sb.install.includes('flush_interval -1'), 'function answers stream through the gateway');
  assert.ok(sb.install.includes('uri strip_prefix /%s/functions/v1/%s'));
  assert.ok(sb.install.includes('SB_FN_BASE=54600'));
  assert.ok(new RegExp(sb.notice.pattern).test('Supabase lite: projects joblogger · keys: supa info <project>'));
});
