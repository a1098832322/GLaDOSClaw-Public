const fs = require('fs');
const path = require('path');
const assert = require('node:assert/strict');
const test = require('node:test');

const server = fs.readFileSync(path.resolve(
  __dirname, '../../main/java/com/zl/ai/gladosclaw/web/WebConsoleServer.java'
), 'utf8');
const cli = fs.readFileSync(path.resolve(
  __dirname, '../../main/java/com/zl/ai/gladosclaw/cli/CliCommand.java'
), 'utf8');
const runtime = fs.readFileSync(path.resolve(
  __dirname, '../../main/java/com/zl/ai/gladosclaw/agent/AgentRuntime.java'
), 'utf8');

test('web main chat does not register persistent agent or team tools', () => {
  assert.doesNotMatch(server, /new\s+com\.zl\.ai\.gladosclaw\.tools\.AgentTool\s*\(/);
  assert.doesNotMatch(server, /new\s+com\.zl\.ai\.gladosclaw\.tools\.TeamTool\s*\(/);
  assert.doesNotMatch(server, /new\s+com\.zl\.ai\.gladosclaw\.tools\.HarnessTool\s*\(/);
  assert.match(cli, /new\s+SpawnTool\s*\(/);
  assert.doesNotMatch(cli, /new\s+CollaborateTool\s*\(/);
  assert.doesNotMatch(runtime, /processAgentResponse\s*\(\s*"main"/);
});
