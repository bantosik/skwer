#!/usr/bin/env node
// PreToolUse hook: sends issue reads through issue.mjs, and makes a person approve
// anything else that could show outsiders' text.
import { readFileSync } from 'node:fs';

const READER = 'node .claude/scripts/issue.mjs';

export function decide({ tool_name, tool_input }) {
  if (tool_name === 'Bash') {
    const c = (tool_input.command ?? '').replace(/\\\n/g, ' ');
    if (/\bgh\b[^\n;|&]*\bissue\s+(view|list|ls|status)\b/.test(c))
      return ['deny', `Use "${READER} view <n>", "list" or "children <n>": it drops text by people outside the repo.`];
    if (/--include-untrusted/.test(c)) return ['ask', "This shows the agent text written by people outside the repo."];
    if (/\bgh\b[^\n;|&]*\bapi\b[^\n]*(issues|pulls|comments|graphql|search|events|notifications)/.test(c)
      || /\bgh\b[^\n;|&]*\bsearch\s+(issues|prs)\b/.test(c)
      || /\bgh\b[^\n;|&]*\bpr\s+view\b[^\n;|&]*(comments|reviews)/.test(c)
      || /github\.com\/[^\s]*\/(issues|pulls?)\b/.test(c) && /\b(curl|wget|fetch)\b/.test(c))
      return ['ask', 'This GitHub call is not filtered and may show the agent text by people outside the repo.'];
    return null;
  }
  if (/github\.com\/[^\s"]*\/(issues|pulls?|discussions)\b/.test(JSON.stringify(tool_input ?? {})))
    return ['ask', 'This page is not filtered and may show the agent text by people outside the repo.'];
  return null;
}

if (process.argv[1]?.endsWith('guard-issue-reads.mjs')) {
  try {
    const d = decide(JSON.parse(readFileSync(0, 'utf8')));
    if (d) console.log(JSON.stringify({ hookSpecificOutput: {
      hookEventName: 'PreToolUse', permissionDecision: d[0], permissionDecisionReason: d[1] } }));
  } catch (e) { console.error(`issue guard failed: ${e.message}`); process.exit(2); } // 2 = block
}
