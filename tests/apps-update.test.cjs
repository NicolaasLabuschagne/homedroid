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
