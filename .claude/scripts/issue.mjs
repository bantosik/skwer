#!/usr/bin/env node
// Reads GitHub issues for agents. Text by people outside the repo is dropped here,
// before it is printed, so it never reaches the model.
//   issue.mjs view <n> | list [open|closed|all] | children <n>   [-R owner/repo] [--include-untrusted]
import { execFileSync } from 'node:child_process';
import { pathToFileURL } from 'node:url';

const TRUSTED = new Set(['OWNER', 'MEMBER', 'COLLABORATOR']);
const trusted = (x) => TRUSTED.has(x.author_association);

export function cleanIssue(i, all = false) {
  const ok = all || trusted(i);
  return {
    number: i.number, id: i.id, state: i.state, trustedAuthor: trusted(i),
    author: i.user?.login, createdAt: i.created_at, updatedAt: i.updated_at,
    labels: (i.labels ?? []).map((l) => l.name),
    assignees: (i.assignees ?? []).map((a) => a.login),
    openBlockers: i.issue_dependencies_summary?.blocked_by ?? null,
    title: ok ? i.title : '[withheld: outside author]',
    body: ok ? i.body : '[withheld: outside author]',
  };
}

export function cleanComments(comments, all = false) {
  const kept = comments.filter((c) => all || trusted(c));
  return {
    comments: kept.map((c) => ({ author: c.user?.login, trustedAuthor: trusted(c), createdAt: c.created_at, body: c.body })),
    withheldComments: comments.length - kept.length,
  };
}

function main(argv) {
  const args = [...argv];
  const all = args.includes('--include-untrusted');
  if (all) args.splice(args.indexOf('--include-untrusted'), 1);
  let repo = '{owner}/{repo}';
  const r = args.indexOf('-R');
  if (r >= 0) [, repo] = args.splice(r, 2);
  const [cmd, arg] = args;
  const get = (path) => JSON.parse(execFileSync('gh', ['api', '--paginate', '--slurp', `repos/${repo}/${path}`],
    { encoding: 'utf8', maxBuffer: 1 << 28 })).flat();
  const needNumber = () => { if (!/^\d+$/.test(arg ?? '')) throw new Error(`${cmd} needs an issue number`); };

  if (cmd === 'view') {
    needNumber();
    const [issue] = get(`issues/${arg}`);
    return { ...cleanIssue(issue, all), ...cleanComments(get(`issues/${arg}/comments?per_page=100`), all) };
  }
  if (cmd === 'children') {
    needNumber();
    return get(`issues/${arg}/sub_issues?per_page=100`).map((i) => cleanIssue(i, all));
  }
  if (cmd === 'list') {
    const state = arg ?? 'open';
    if (!['open', 'closed', 'all'].includes(state)) throw new Error('state must be open, closed or all');
    return get(`issues?state=${state}&per_page=100`).filter((i) => !i.pull_request).map((i) => cleanIssue(i, all));
  }
  throw new Error('usage: issue.mjs view <n> | list [open|closed|all] | children <n> [-R owner/repo] [--include-untrusted]');
}

if (import.meta.url === pathToFileURL(process.argv[1]).href) {
  try { console.log(JSON.stringify(main(process.argv.slice(2)), null, 2)); }
  catch (e) { console.error(e.message.split('\n')[0]); process.exit(1); }
}
