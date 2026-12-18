import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile, mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { randomUUID } from 'node:crypto';
import { PGlite } from '@electric-sql/pglite';
import sharp from 'sharp';
import { CommunityStore } from '../src/learning-store.mjs';
import { createReferenceGateway } from '../src/v2/gateway.mjs';
import { createCommunityServer } from '../src/server.mjs';
import { listen } from './support.mjs';

test('archives require review and protect personal fields and uploaded images', { timeout: 60000 }, async t => {
  const pg = new PGlite(), directory = await mkdtemp(join(tmpdir(), 'artlive-reference-acl-'));
  for (const name of ['001_foundation', '002_learning_community', '003_reference_community', '004_expert_archives']) {
    await pg.exec(await readFile(new URL('../db/' + name + '.sql', import.meta.url), 'utf8'));
  }
  const database = { query: (...args) => pg.query(...args), transaction: work => pg.transaction(work) };
  const core = {
    async communityIdentity(token) {
      const id = Number(token);
      if (![101, 202, 303].includes(id)) throw Object.assign(new Error('Invalid fixture identity'), { status: 401 });
      return { id, username: 'acl_' + id, displayName: '隔离账号 ' + id, email: id + '@example.invalid', admin: id === 202 };
    },
    async authenticate(token) { return { id: token, displayName: '隔离账号 ' + token }; },
  };
  const store = new CommunityStore(database); assert(await store.ready());
  const gateway = await createReferenceGateway({ database, core, mediaRoot: directory, allowedOrigin: 'http://localhost:3000',
    providerFetch: () => { throw new Error('This isolated test must not call a model'); } });
  const server = createCommunityServer({ store, core, reference: gateway, allowedOrigin: 'http://localhost:3000' });
  const base = await listen(server);
  t.after(async () => { server.closeAllConnections(); await server.drain(); await pg.close(); await rm(directory, { recursive: true, force: true }); });
  async function request(actor, path, method = 'GET', body, preview = false) {
    const binary = Buffer.isBuffer(body);
    const response = await fetch(base + '/api/v2/community' + path, { method,
      headers: { ...(preview ? {'x-artlive-preview':'1'} : {}), authorization: 'Bearer ' + actor, 'x-request-id': randomUUID(),
        ...(body === undefined ? {} : { 'content-type': binary ? 'image/png' : 'application/json' }) },
      body: body === undefined ? undefined : binary ? body : JSON.stringify(body) });
    const json = response.headers.get('content-type')?.includes('application/json');
    return { status: response.status, data: json ? await response.json() : Buffer.from(await response.arrayBuffer()) };
  }
  async function ok(...args) {
    const result = await request(...args); assert(result.status < 400, JSON.stringify(result)); return result.data.data;
  }
  const { fields } = await ok(101, '/api/archives');
  const values = kind => Object.fromEntries(fields[kind].filter(field => field.required)
    .map(field => [field.label, field.options?.[0] || '隔离测试']));
  await ok(101, '/api/archives', 'POST', { kind:'personal', values:values('personal') });
  const personal = (await ok(101, '/api/archives')).items[0];
  assert.equal((await ok(303, '/api/archives')).items.length, 0);
  assert.equal((await request(303, '/api/archives', 'PATCH', { id:personal.id, revision:1, status:'published' })).status, 403);
  await ok(202, '/api/archives', 'PATCH', { id:personal.id, revision:1, status:'published' });
  assert.deepEqual(Object.keys((await ok(303, '/api/archives')).items[0].values).sort(), ['标准姓名','艺名、字号、斋号、曾用名'].sort());

  const png = await sharp({ create:{ width:20, height:20, channels:3, background:'#eeeeee' } }).png().toBuffer();
  const { url:image } = await ok(101, '/api/uploads?type=image', 'POST', png);
  assert.equal((await request(303, '/api/archives', 'POST', { kind:'work', values:values('work'), image })).status,403);
  await ok(101, '/api/archives', 'POST', { kind:'work', values:values('work'), image });
  const work=(await ok(101, '/api/archives')).items.find(row=>row.kind==='work');
  assert.equal((await request(303, image)).status,404);
  const restricted = await ok(202, '/api/archives', 'GET', undefined, true);
  assert.equal(restricted.canReview, false);
  assert.equal(restricted.items.some(row=>row.id===work.id), false);
  assert.equal('授权确认' in restricted.items[0].values, false);
  assert.equal((await request(202, image, 'GET', undefined, true)).status, 404);
  assert.equal((await request(202, '/api/archives', 'PATCH', {id:work.id, revision:1, status:'published'}, true)).status, 403);
  assert.equal((await ok(202, '/api/archives')).canReview, true);
  assert.equal((await request(202, image)).status, 200);
  await ok(202, '/api/archives', 'PATCH', { id:work.id, revision:1, status:'published' });
  assert.equal((await request(303, image)).status,200);
  assert.equal((await ok(303, '/api/archives')).items.find(row=>row.kind==='work').image,image);

  await ok(101, '/api/archives', 'POST', { kind:'master', values:values('master') });
  assert.equal((await ok(101, '/api/archives')).items.length,3);
});
