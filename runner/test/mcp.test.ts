import assert from 'node:assert/strict';
import http from 'node:http';
import type { AddressInfo } from 'node:net';
import { after, before, test } from 'node:test';

import { connectServers, prefixedName, toolSurfaceViolations } from '../src/mcp.ts';

/**
 * A minimal MCP server over Streamable HTTP (JSON answers), standing in for the Spring forwarder.
 * Records the Authorization header and the tool calls it receives.
 */
function fakeMcpServer(toolNames: string[]) {
  const seen = { authorization: [] as string[], calls: [] as string[] };
  const server = http.createServer(async (req, res) => {
    seen.authorization.push(String(req.headers.authorization));
    if (req.method !== 'POST') {
      res.writeHead(405).end(); // no server-to-client stream, like the forwarder
      return;
    }
    let body = '';
    for await (const chunk of req) body += chunk;
    const message = JSON.parse(body);
    if (message.id === undefined) {
      res.writeHead(202).end(); // notification
      return;
    }
    let result: unknown;
    switch (message.method) {
      case 'initialize':
        result = { protocolVersion: message.params.protocolVersion, capabilities: { tools: {} }, serverInfo: { name: 'fake', version: '1' } };
        break;
      case 'tools/list':
        result = { tools: toolNames.map((name) => ({ name, description: `${name} tool`, inputSchema: { type: 'object', properties: {} } })) };
        break;
      case 'tools/call':
        seen.calls.push(message.params.name);
        result = { content: [{ type: 'text', text: `result of ${message.params.name}` }] };
        break;
      default:
        res.writeHead(200, { 'Content-Type': 'application/json' })
          .end(JSON.stringify({ jsonrpc: '2.0', id: message.id, error: { code: -32601, message: 'not allowed' } }));
        return;
    }
    res.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify({ jsonrpc: '2.0', id: message.id, result }));
  });
  return { server, seen };
}

const kina = fakeMcpServer(['search_parts', 'get_part']);
const inventree = fakeMcpServer(['search_parts']);
const url = (server: http.Server) => `http://127.0.0.1:${(server.address() as AddressInfo).port}/mcp`;

before(async () => {
  await new Promise<void>((resolve) => kina.server.listen(0, '127.0.0.1', resolve));
  await new Promise<void>((resolve) => inventree.server.listen(0, '127.0.0.1', resolve));
});
after(() => {
  kina.server.close();
  inventree.server.close();
});

test('tools of every server are prefixed, sorted, and sent with the handle', async () => {
  const servers = await connectServers(
    [
      { name: 'kina', url: url(kina.server), handle: 'kina-handle' },
      { name: 'inventree', url: url(inventree.server), handle: 'inv-handle' },
    ],
    new AbortController().signal,
  );
  try {
    assert.deepEqual(servers.status, { kina: 'connected', inventree: 'connected' });
    // Both servers have "search_parts": the prefix keeps them apart.
    assert.deepEqual(servers.tools.map((t) => t.name), ['inventree__search_parts', 'kina__get_part', 'kina__search_parts']);
    assert.ok(kina.seen.authorization.every((value) => value === 'Bearer kina-handle'));
    assert.ok(inventree.seen.authorization.every((value) => value === 'Bearer inv-handle'));

    // Calling the prefixed tool calls the original name on the right server.
    const tool = servers.tools.find((t) => t.name === 'kina__search_parts');
    const output = await tool!.run({});
    assert.deepEqual(kina.seen.calls, ['search_parts']);
    assert.match(JSON.stringify(output), /result of search_parts/);
  } finally {
    await servers.close();
  }
});

test('a server that cannot be reached is reported as failed and the others still work', async () => {
  const servers = await connectServers(
    [
      { name: 'kina', url: url(kina.server), handle: 'kina-handle' },
      { name: 'down', url: 'http://127.0.0.1:1/mcp', handle: 'x' },
    ],
    new AbortController().signal,
  );
  try {
    assert.deepEqual(servers.status, { kina: 'connected', down: 'failed' });
    assert.ok(servers.tools.every((t) => t.name.startsWith('kina__')));
  } finally {
    await servers.close();
  }
});

test('tool surface check accepts only prefixed tools of servers in the run', () => {
  const servers = [{ name: 'kina', url: 'http://a/mcp', handle: 'h' }];
  assert.deepEqual(toolSurfaceViolations([{ name: prefixedName('kina', 'search_parts') }], servers), []);
  assert.deepEqual(toolSurfaceViolations([{ name: 'search_parts' }], servers), ['search_parts']);
  assert.deepEqual(toolSurfaceViolations([{ name: 'inventree__get_part' }], servers), ['inventree__get_part']);
  assert.deepEqual(toolSurfaceViolations([{ name: 'kina__' }], servers), ['kina__']);
  // A server tool (web search, code execution, ...) is never allowed, whatever its name.
  assert.deepEqual(toolSurfaceViolations([{ name: 'kina__web', type: 'web_search_20260209' }], servers), ['kina__web']);
});
