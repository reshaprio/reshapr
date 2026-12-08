import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import test from 'node:test';

test('OIDC login redirects to the configured control plane with the configured UI callback', async () => {
  process.env.RESHAPR_WEBUI_PUBLIC_URL = 'https://app.example.test';
  process.env.RESHAPR_CTRL_PUBLIC_URL = 'https://ctrl.example.test';
  const { handler } = await import('../build/handler.js');
  const server = createServer(handler);
  try {
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
    const response = await fetch(`http://127.0.0.1:${server.address().port}/api/auth/login/oidc?redirect_uri=https://other.example.test`, { redirect: 'manual' });
    assert.equal(response.status, 302);
    const location = new URL(response.headers.get('location'));
    assert.equal(location.origin + location.pathname, 'https://ctrl.example.test/auth/login/oidc');
    assert.equal(location.searchParams.get('redirect_uri'), 'https://app.example.test/api/auth/callback/oidc');
  } finally {
    await new Promise(resolve => server.close(resolve));
  }
});
