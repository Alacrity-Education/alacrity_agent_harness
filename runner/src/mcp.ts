import { mcpTool, type MCPCallToolResultLike, type MCPClientLike } from '@anthropic-ai/sdk/helpers/beta/mcp';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { StreamableHTTPClientTransport } from '@modelcontextprotocol/sdk/client/streamableHttp.js';

import type { McpServerRef } from './contract.ts';

/** A tool the Tool Runner can call: an MCP tool reached through the forwarder. */
export type RunnableTool = ReturnType<typeof mcpTool>;

/** Separates the server name from the tool name: "kina__search_parts". */
export const TOOL_SEPARATOR = '__';

/** Tool names the Claude API accepts. */
const API_TOOL_NAME = /^[a-zA-Z0-9_-]{1,64}$/;

/** Safety net against a server that pages forever. */
const MAX_TOOL_PAGES = 20;

export interface ConnectedServers {
  /** All tools of the connected servers, prefixed with the server name, sorted by name. */
  tools: RunnableTool[];
  status: Record<string, 'connected' | 'failed'>;
  close(): Promise<void>;
}

export type ConnectServers = (servers: McpServerRef[], signal: AbortSignal) => Promise<ConnectedServers>;

export function prefixedName(server: string, tool: string): string {
  return `${server}${TOOL_SEPARATOR}${tool}`;
}

/**
 * Connects one MCP client per server to its forwarder URL, with the run's handle as the bearer
 * token, and lists the tools (already filtered by the forwarder's allowlist). A server that fails is
 * reported as "failed" and left out; the run continues without it.
 */
export const connectServers: ConnectServers = async (servers, signal) => {
  const clients: Client[] = [];
  const tools: RunnableTool[] = [];
  const status: Record<string, 'connected' | 'failed'> = {};

  await Promise.all(
    servers.map(async (server) => {
      const client = new Client({ name: 'aah-runner', version: '0.0.1' });
      const transport = new StreamableHTTPClientTransport(new URL(server.url), {
        requestInit: { headers: { Authorization: `Bearer ${server.handle}` } },
      });
      try {
        await client.connect(transport, { signal });
        for (const tool of await listAllTools(client, signal)) {
          const name = prefixedName(server.name, tool.name);
          if (!API_TOOL_NAME.test(name)) {
            console.warn(`Skipping tool with an unusable name on ${server.name}`);
            continue;
          }
          tools.push(renamed(mcpTool(tool, forTools(client)), name));
        }
        clients.push(client);
        status[server.name] = 'connected';
      } catch (error) {
        console.warn(`MCP server ${server.name} failed: ${(error as Error).message}`);
        status[server.name] = 'failed';
        await client.close().catch(() => {});
      }
    }),
  );

  // A stable order keeps the tool list identical between runs, which keeps the prompt cache warm.
  tools.sort((a, b) => a.name.localeCompare(b.name));
  return {
    tools,
    status,
    close: async () => {
      await Promise.allSettled(clients.map((client) => client.close()));
    },
  };
};

/**
 * mcpTool() calls the server with the tool's original name (captured when the tool is created), so only
 * the name Claude sees changes.
 */
function renamed(tool: RunnableTool, name: string): RunnableTool {
  return Object.assign(tool, { name }) as RunnableTool;
}

/**
 * Adapts the MCP client to what the Anthropic SDK's MCP helper expects. The MCP SDK's callTool() type
 * also allows a result shape from an old protocol version without `content`; reject it instead of
 * passing it on.
 */
function forTools(client: Client): MCPClientLike {
  return {
    callTool: async (params) => {
      const result = await client.callTool(params);
      if (!('content' in result) || !Array.isArray(result.content)) {
        throw new Error('MCP server returned a tool result without content');
      }
      return result as MCPCallToolResultLike;
    },
  } as MCPClientLike;
}

async function listAllTools(client: Client, signal: AbortSignal) {
  const all = [];
  let cursor: string | undefined;
  for (let page = 0; page < MAX_TOOL_PAGES; page++) {
    const result = await client.listTools(cursor ? { cursor } : undefined, { signal });
    all.push(...result.tools);
    cursor = result.nextCursor;
    if (!cursor) break;
  }
  return all;
}

/**
 * The tool surface check: every tool sent to Claude must be one of the prefixed MCP tools of a server
 * in this run. No server tools (web search, code execution, ...) and no other client tools, ever.
 * Returns the names that break the rule (empty when the check passes).
 */
export function toolSurfaceViolations(tools: readonly { name: string; type?: unknown }[], servers: McpServerRef[]): string[] {
  const prefixes = servers.map((server) => server.name + TOOL_SEPARATOR);
  return tools
    .filter((tool) => {
      const isServerTool = tool.type !== undefined && tool.type !== 'custom';
      const hasRunPrefix = prefixes.some((prefix) => tool.name.startsWith(prefix) && tool.name.length > prefix.length);
      return isServerTool || !hasRunPrefix;
    })
    .map((tool) => tool.name);
}
