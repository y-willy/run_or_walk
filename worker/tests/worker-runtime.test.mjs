import assert from 'node:assert/strict';
import { test } from 'node:test';
import { unstable_dev } from 'wrangler';

// Load the real entry point in workerd. Bundling alone accepts invalid exports.
test('local Worker starts and validates requests before contacting providers', async t => {
  const worker = await unstable_dev('src/index.ts', {
    local: true, port: 0, persist: false, experimental: { disableExperimentalWarning: true },
  });
  t.after(() => worker.stop());

  const health = await worker.fetch('/health');
  assert.equal(health.status, 200);
  assert.deepEqual(await health.json(), { status: 'ok' });

  for (const [path, method, status, code] of [
    ['/subway', 'GET', 400, 'INVALID_STATION'],
    ['/missing', 'GET', 404, 'NOT_FOUND'],
    ['/health', 'POST', 405, 'METHOD_NOT_ALLOWED'],
  ]) {
    const response = await worker.fetch(path, { method });
    assert.equal(response.status, status);
    assert.equal((await response.json()).error.code, code);
  }
});
