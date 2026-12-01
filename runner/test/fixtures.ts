/** A valid POST /run body, shared by the tests. */
export const validRequest = () => ({
  requestId: 'req-1',
  systemPrompt: 'You answer questions about electronic parts.',
  history: [
    { role: 'user', text: 'hi' },
    { role: 'assistant', text: 'hello' },
  ],
  message: 'Find a 10uF 0805 capacitor',
  mcpServers: [{ name: 'kina', url: 'http://app:8080/mcp/kina', handle: 'h-1' }],
  limits: { maxTurns: 10, maxBudgetUsd: 0.5, timeoutMs: 120000 },
});
