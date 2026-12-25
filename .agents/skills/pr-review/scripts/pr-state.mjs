#!/usr/bin/env node
// State, wait and reply helper for the pr-review skill (see ../SKILL.md).
//
//   node pr-state.mjs state [<pr>|all] [--skip <ref>,...]   JSON: what is open, what to do now, what we wait for
//   node pr-state.mjs wait  [<pr>|all] [--skip <ref>,...] [--max-minutes 120] [--interval 4]
//                                         poll until something is actionable (or nothing is left), then print state
//   node pr-state.mjs reply <pr> <commentId> --file <path> --seen <lastCommentId>
//                                         reply in a review thread (marked as handled); refuses if the
//                                         thread got a human comment after <lastCommentId>
//   node pr-state.mjs comment <pr> <ref> --file <path>    PR comment; ref = review:<id> | comment:<id> | note
//   node pr-state.mjs request-review <pr>                 ask CodeRabbit for a review (re-checks the slot first)
//   node pr-state.mjs resolve <threadId>                  resolve a thread (bot acknowledgement, nothing to do)
//   node pr-state.mjs worktree <pr> [--discard]           check out the PR head in its own review worktree
//   node pr-state.mjs prune                               remove clean review worktrees of PRs that are no longer open
//   node pr-state.mjs shutdown [--delay-minutes 5]        shut the PC down (refuses with uncommitted or unpushed work)
//
// No target means the PR of the current branch. Bodies come from a file, so quoting works the same in every shell.
// --skip refs (deferred for this run): thread:<replyToCommentId>, review:<id>, comment:<id>, sonar:<key>, ci:<headSha>,
// merge:<headSha>.
// Every reply posted through this script carries a hidden marker, so a later run knows which
// comments are answered even though replies post under the user's own GitHub account.

import { execFileSync } from 'node:child_process'
import { copyFileSync, existsSync, readdirSync, readFileSync } from 'node:fs'
import { basename, dirname, join } from 'node:path'

const MARKER = 'pr-review-skill'
// Review bots. Turn one on only once it is installed on the repository: with CodeRabbit on and not
// installed, the script would keep asking for a review that never comes.
const USE_CODERABBIT = false
const USE_SONAR = false
const CR_SLOT_MINUTES = 60 // CodeRabbit: one included review per hour, shared by the repository
const CR_STALL_MINUTES = 45 // a request with no review, no limit notice and no running check after this is lost
const RECENT_CLOSED_MS = 2 * 3600000 // closed PRs whose reviews can still hold the slot
const CHECKS_GRACE_MS = 20 * 60000 // a fresh head may not have its check runs registered yet
const BODY_LIMIT = 8000
const FAILED = new Set(['failure', 'timed_out', 'cancelled', 'action_required', 'startup_failure'])

// ---------- process helpers ----------

function run(cmd, args, input) {
  return execFileSync(cmd, args, {
    encoding: 'utf8',
    input,
    maxBuffer: 64 * 1024 * 1024,
    stdio: ['pipe', 'pipe', 'pipe']
  })
}
const gh = (args, input) => run('gh', args, input)
const ghJson = (args, input) => JSON.parse(gh(args, input))
// REST list endpoint, every page.
const ghPaged = (path) => ghJson(['api', '--paginate', '--slurp', path]).flat()
const git = (...args) => run('git', args).trim()

function currentRepo() {
  try {
    return gh(['repo', 'view', '--json', 'nameWithOwner', '--jq', '.nameWithOwner']).trim()
  } catch (e) {
    console.error(`pr-state.mjs: no GitHub repository for this checkout: ${(e.stderr || e.message).trim()}`)
    process.exit(1)
  }
}
const REPO = process.env.PR_REVIEW_REPO || currentRepo()
const [OWNER, NAME] = REPO.split('/')
const SONAR_KEY = process.env.PR_REVIEW_SONAR_KEY || `${OWNER}_${NAME}`

let viewerLogin
const viewer = () => (viewerLogin ??= gh(['api', 'user', '--jq', '.login']).trim())

// ---------- text helpers ----------

const isCodeRabbit = (login) => /^coderabbitai/i.test(login ?? '')
const isBot = (login) =>
  /\[bot\]$/.test(login ?? '') ||
  isCodeRabbit(login) ||
  /^(sonarqubecloud|github-actions)/i.test(login ?? '')
const hasMarker = (body, ref) =>
  (body ?? '').includes(ref ? `<!-- ${MARKER} ${ref} -->` : `<!-- ${MARKER}`)
// Replies written before the marker existed started with "Fixed in <sha>".
const isAgentText = (body) =>
  hasMarker(body) || /^Fixed in [0-9a-f]{7,40}\b/i.test((body ?? '').trim())
const isReviewRequest = (body) => /@coderabbit(ai)?\s+(full\s+)?review\b/i.test(body ?? '')
const isLimitNotice = (body) => /review limit reached|rate limit exceeded/i.test(body ?? '')
// CodeRabbit puts some findings only in the review body (architecture findings, outside-diff and nitpick sections).
const crBodyHasFindings = (body) =>
  /Architecture Findings|Outside diff range|Nitpick comments|Additional comments|Duplicate comments|^#### (?!Inline Comments)/im.test(
    body ?? ''
  )

function clean(body) {
  let s = (body ?? '')
    .replace(/<!--[\s\S]*?-->/g, '')
    .replace(/<picture>[\s\S]*?<\/picture>/g, '')
    .replace(/<img[^>]*>/g, '')
    .replace(/&nbsp;/g, ' ')
    .replace(/\n{3,}/g, '\n\n')
    .trim()
  if (s.length > BODY_LIMIT)
    s = s.slice(0, BODY_LIMIT) + `\n…[truncated, ${s.length} chars: read the full body with gh api]`
  return s
}

const minutes = (ms) => Math.round(ms / 60000)
const iso = (ms) => new Date(ms).toISOString()
const maxOrNull = (xs) => (xs.length ? Math.max(...xs) : null)

// "Next included review available in 1 hour and 5 minutes." / "Please wait **12 minutes and 30 seconds**"
function parseWait(body) {
  const m = /(?:available in|wait)\s*\**\s*([^.*\n]+)/i.exec(body ?? '')
  if (!m) return CR_SLOT_MINUTES * 60000
  let ms = 0
  for (const [, n, unit] of m[1].matchAll(/(\d+)\s*(hour|minute|second)/gi)) {
    ms += Number(n) * { hour: 3600000, minute: 60000, second: 1000 }[unit.toLowerCase()]
  }
  return ms || CR_SLOT_MINUTES * 60000
}

// ---------- fetching (every page) ----------

const COMMENT_FIELDS = 'databaseId author{login} body createdAt url'
const PR_QUERY = `query($owner:String!,$name:String!,$n:Int!,$after:String){repository(owner:$owner,name:$name){pullRequest(number:$n){
  number title url isDraft state headRefName baseRefName headRefOid mergeable author{login}
  commits(last:1){nodes{commit{committedDate}}}
  reviewThreads(first:100,after:$after){pageInfo{hasNextPage endCursor} nodes{id isResolved isOutdated path line originalLine
    comments(first:100){pageInfo{hasNextPage endCursor} nodes{${COMMENT_FIELDS}}}}}
}}}`
const THREAD_COMMENTS_QUERY = `query($id:ID!,$after:String){node(id:$id){... on PullRequestReviewThread{
  comments(first:100,after:$after){pageInfo{hasNextPage endCursor} nodes{${COMMENT_FIELDS}}}}}}`

function graphql(query, vars) {
  const args = ['api', 'graphql', '-f', `query=${query}`]
  for (const [k, v] of Object.entries(vars)) {
    if (v == null) continue
    args.push(typeof v === 'number' ? '-F' : '-f', `${k}=${v}`)
  }
  return ghJson(args).data
}

function fetchThreads(n) {
  let pr
  const threads = []
  let after = null
  do {
    const page = graphql(PR_QUERY, { owner: OWNER, name: NAME, n, after }).repository.pullRequest
    pr ??= page
    threads.push(...page.reviewThreads.nodes)
    after = page.reviewThreads.pageInfo.hasNextPage ? page.reviewThreads.pageInfo.endCursor : null
  } while (after)
  for (const t of threads) {
    let info = t.comments.pageInfo
    const comments = [...t.comments.nodes]
    while (info.hasNextPage) {
      const more = graphql(THREAD_COMMENTS_QUERY, { id: t.id, after: info.endCursor }).node.comments
      comments.push(...more.nodes)
      info = more.pageInfo
    }
    t.comments = comments
  }
  return { pr, threads }
}

// Reviews and top-level comments over REST (paginated), in the same shape as GraphQL nodes.
function fetchReviews(n) {
  return ghPaged(`repos/${REPO}/pulls/${n}/reviews?per_page=100`).map((r) => ({
    databaseId: r.id,
    author: { login: r.user?.login },
    body: r.body,
    state: r.state,
    submittedAt: r.submitted_at,
    url: r.html_url,
    commit: { oid: r.commit_id }
  }))
}

function fetchComments(n) {
  return ghPaged(`repos/${REPO}/issues/${n}/comments?per_page=100`).map((c) => ({
    databaseId: c.id,
    author: { login: c.user?.login },
    body: c.body,
    createdAt: c.created_at,
    updatedAt: c.updated_at,
    url: c.html_url
  }))
}

function checkRuns(sha) {
  if (!sha) return []
  return ghJson([
    'api',
    '--paginate',
    '--slurp',
    `repos/${REPO}/commits/${sha}/check-runs?per_page=100`
  ]).flatMap((page) => page.check_runs ?? [])
}

async function sonarIssues(n) {
  const issues = []
  for (let p = 1; ; p++) {
    const url = `https://sonarcloud.io/api/issues/search?componentKeys=${SONAR_KEY}&pullRequest=${n}&resolved=false&ps=500&p=${p}`
    let res
    try {
      res = await fetch(url)
    } catch (e) {
      return { error: `SonarCloud: ${e.message}` }
    }
    if (!res.ok) return { error: `SonarCloud HTTP ${res.status}` }
    const j = await res.json()
    issues.push(...(j.issues ?? []))
    if (!j.issues?.length || issues.length >= j.total) break
  }
  return issues.map((i) => ({
    key: i.key,
    rule: i.rule,
    severity: i.severity,
    type: i.type,
    message: i.message,
    file: (i.component ?? '').split(':').slice(1).join(':'),
    line: i.line
  }))
}

const PR_LIST_LIMIT = 1000

// Every matching PR; fails instead of silently working from a truncated list.
function listPrs(state, fields, extra = []) {
  const prs = ghJson([
    'pr',
    'list',
    '--repo',
    REPO,
    '--state',
    state,
    '--limit',
    String(PR_LIST_LIMIT),
    '--json',
    fields,
    ...extra
  ])
  if (prs.length >= PR_LIST_LIMIT)
    throw new Error(`more than ${PR_LIST_LIMIT - 1} ${state} PRs match: the list may be truncated`)
  return prs
}

// ---------- analysis ----------

function coderabbitState(reviews, comments, runs, now) {
  if (!USE_CODERABBIT) return { state: 'off' }
  // CodeRabbit's replies in threads also show up as reviews, with an empty body: only real reviews count.
  const crReviews = reviews.filter(
    (r) => isCodeRabbit(r.author?.login) && r.submittedAt && r.body?.trim()
  )
  // CodeRabbit's own notices quote the command ("invoke the `@coderabbitai review` command"): only humans request.
  const lastRequest = maxOrNull(
    comments
      .filter((c) => !isBot(c.author?.login) && isReviewRequest(c.body))
      .map((c) => Date.parse(c.createdAt))
  )
  const limits = comments
    .filter((c) => isCodeRabbit(c.author?.login) && isLimitNotice(c.body))
    .map((c) => ({
      at: Date.parse(c.updatedAt),
      availableAt: Date.parse(c.updatedAt) + parseWait(c.body)
    }))
  const lastReview = maxOrNull(crReviews.map((r) => Date.parse(r.submittedAt)))
  const crRun = runs.find((r) => /coderabbit/i.test(r.app?.slug ?? r.name))
  const running = Boolean(crRun && crRun.status !== 'completed')
  const limitAfterRequest =
    lastRequest == null
      ? undefined
      : limits.filter((l) => l.at >= lastRequest).sort((a, b) => b.at - a.at)[0]

  let state
  let availableAt
  if (crReviews.length) state = 'reviewed'
  else if (running)
    state = 'in-progress' // also covers an automatic review with no request comment
  else if (lastRequest == null) state = 'not-requested'
  else if (limitAfterRequest) {
    state = 'rate-limited'
    availableAt = limitAfterRequest.availableAt
  } else if (now - lastRequest < CR_STALL_MINUTES * 60000) state = 'in-progress'
  else state = 'stalled'

  // Slot accounting for the whole repository. A finished review uses the hour after it, and so does a
  // request that was not turned down by a limit notice (a lost request may be retried after its hour).
  const usedAt = maxOrNull(
    [lastReview, limitAfterRequest ? null : lastRequest].filter((x) => x != null)
  )
  return {
    state,
    lastRequestAt: lastRequest && iso(lastRequest),
    lastReviewAt: lastReview && iso(lastReview),
    availableAt: availableAt && iso(availableAt),
    _usedAt: usedAt,
    _limitAvailableAt: maxOrNull(limits.map((l) => l.availableAt)),
    _inProgress: state === 'in-progress'
  }
}

function pendingThreads(threads, me, skip) {
  const out = []
  for (const t of threads) {
    if (t.isResolved) continue
    const cs = t.comments
    if (!cs.length || skip.has(`thread:${cs[0].databaseId}`)) continue
    let lastAgent = -1
    cs.forEach((c, i) => {
      if (c.author?.login === me && isAgentText(c.body)) lastAgent = i
    })
    // Any later comment on a still unresolved thread reopens it. CodeRabbit resolves the threads whose
    // fix it accepts, so its reply on an unresolved thread means it disagrees.
    const pending = lastAgent < cs.length - 1
    if (!pending) continue
    out.push({
      threadId: t.id,
      replyToCommentId: cs[0].databaseId,
      lastCommentId: cs.at(-1).databaseId,
      path: t.path,
      line: t.line ?? t.originalLine,
      isOutdated: t.isOutdated,
      url: cs[0].url,
      comments: cs.map((c) => ({
        id: c.databaseId,
        author: c.author?.login,
        at: c.createdAt,
        body: clean(c.body)
      }))
    })
  }
  return out
}

// An answer counts only when the running user posted it (anyone could paste a marker).
const answeredBy = (comments, me) => (ref) =>
  comments.some((c) => c.author?.login === me && hasMarker(c.body, ref))

function pendingReviewBodies(reviews, comments, me, skip) {
  const answered = answeredBy(comments, me)
  return reviews
    .filter((r) => {
      const login = r.author?.login
      const ref = `review:${r.databaseId}`
      if (!r.body?.trim() || skip.has(ref) || answered(ref) || isAgentText(r.body)) return false
      if (isCodeRabbit(login)) return crBodyHasFindings(r.body)
      return login === me
    })
    .map((r) => ({
      reviewId: r.databaseId,
      author: r.author?.login,
      at: r.submittedAt,
      commit: r.commit?.oid?.slice(0, 7),
      url: r.url,
      body: clean(r.body)
    }))
}

function pendingUserComments(comments, me, skip) {
  const answered = answeredBy(comments, me)
  return comments
    .filter((c) => {
      const ref = `comment:${c.databaseId}`
      return (
        c.author?.login === me &&
        !isAgentText(c.body) &&
        !isReviewRequest(c.body) &&
        !skip.has(ref) &&
        !answered(ref)
      )
    })
    .map((c) => ({ commentId: c.databaseId, at: c.createdAt, url: c.url, body: clean(c.body) }))
}

async function analyse(n, now, skip) {
  const me = viewer()
  const { pr, threads } = fetchThreads(n)
  const reviews = fetchReviews(n)
  const comments = fetchComments(n)
  const runs = checkRuns(pr.headRefOid)
  const sonarRun = runs.find((r) => /sonar/i.test(r.app?.slug ?? r.name))
  const ciRuns = runs.filter((r) => r !== sonarRun && !/coderabbit/i.test(r.app?.slug ?? r.name))
  const ciSkipped = skip.has(`ci:${pr.headRefOid}`)
  const ci = {
    pending: ciRuns.filter((r) => r.status !== 'completed').map((r) => r.name),
    failed: ciSkipped
      ? []
      : ciRuns
          .filter((r) => FAILED.has(r.conclusion))
          .map((r) => ({ name: r.name, url: r.html_url })),
    skipped: ciSkipped
  }
  // GitHub can show a fresh head before its check runs exist: no runs is not "all passed".
  const committedAt = Date.parse(pr.commits.nodes[0]?.commit.committedDate ?? 0)
  const fresh = now - committedAt < CHECKS_GRACE_MS
  // Without workflows there is nothing to wait for.
  const hasCi = existsSync(join(git('rev-parse', '--show-toplevel'), '.github', 'workflows'))
  if (hasCi && !ciRuns.length && fresh) ci.pending.push('(check runs not registered yet)')

  // GitHub computes mergeability lazily: UNKNOWN right after a push to the PR or its base, until a re-poll.
  // A conflicting PR gets no pull_request workflow runs, so CI and Sonar stay missing until it is fixed.
  const mergeSkipped = skip.has(`merge:${pr.headRefOid}`)
  const mergeState = { MERGEABLE: 'clean', CONFLICTING: 'conflicting' }[pr.mergeable] ?? 'unknown'
  const merge = { state: mergeState, skipped: mergeSkipped && mergeState === 'conflicting' }

  let sonar
  if (!USE_SONAR) sonar = { state: 'off' }
  else if (!sonarRun) sonar = { state: ci.pending.length || fresh ? 'pending' : 'missing' }
  else if (sonarRun.status !== 'completed') sonar = { state: 'pending' }
  else {
    const found = await sonarIssues(n)
    if (found.error) sonar = { state: 'error', error: found.error }
    else {
      const issues = found.filter((i) => !skip.has(`sonar:${i.key}`))
      sonar = { state: 'done', total: issues.length, skipped: found.length - issues.length, issues }
    }
  }

  return {
    number: pr.number,
    title: pr.title,
    url: pr.url,
    state: pr.state,
    isDraft: pr.isDraft,
    author: pr.author?.login,
    branch: pr.headRefName,
    base: pr.baseRefName,
    headSha: pr.headRefOid,
    threads: pendingThreads(threads, me, skip),
    reviewBodies: pendingReviewBodies(reviews, comments, me, skip),
    userComments: pendingUserComments(comments, me, skip),
    merge,
    sonar,
    ci,
    coderabbit: coderabbitState(reviews, comments, runs, now)
  }
}

function decide(prs, slot, now) {
  // CodeRabbit: at most one request per free slot, oldest PR first. A PR that still needs its first
  // review waits for the slot (it never drops out of the queue).
  const needsReview = (p) =>
    p.state === 'OPEN' && ['not-requested', 'stalled', 'rate-limited'].includes(p.coderabbit.state)
  const slotOpenFor = (p) =>
    p.coderabbit.state !== 'rate-limited' || Date.parse(p.coderabbit.availableAt) <= now
  let granted = !slot.canRequestNow
  for (const p of [...prs].sort((a, b) => a.number - b.number)) {
    p.actions = []
    p.waitingOn = []
    // First: until the conflict is merged away, CI and Sonar do not run on the PR.
    if (p.state === 'OPEN' && p.merge.state === 'conflicting' && !p.merge.skipped)
      p.actions.push('merge-conflicts')
    if (p.state === 'OPEN' && p.merge.state === 'unknown') p.waitingOn.push('mergeable')
    if (p.threads.length) p.actions.push('review-threads')
    if (p.reviewBodies.length) p.actions.push('review-bodies')
    if (p.userComments.length) p.actions.push('user-comments')
    if (p.sonar.state === 'done' && p.sonar.total > 0) p.actions.push('sonar')
    if (p.ci.failed.length && !p.ci.pending.length) p.actions.push('ci-failed')
    if (p.ci.pending.length) p.waitingOn.push('ci')
    if (p.sonar.state === 'pending' || p.sonar.state === 'error') p.waitingOn.push('sonar')
    if (p.coderabbit.state === 'in-progress') p.waitingOn.push('coderabbit-review')
    if (needsReview(p)) {
      if (!granted && slotOpenFor(p)) {
        p.actions.push('request-coderabbit')
        granted = true
      } else p.waitingOn.push('coderabbit-slot')
    }
  }
}

function resolveTarget(target) {
  if (target === 'all' || /^\d+$/.test(target ?? '')) return target
  if (target) throw new Error(`target must be a PR number or "all", got "${target}"`)
  if (process.env.PR_REVIEW_REPO)
    throw new Error('PR_REVIEW_REPO is set: pass a PR number or "all"')
  return String(ghJson(['pr', 'view', '--json', 'number']).number)
}

async function collect(rawTarget, skip) {
  const now = Date.now()
  const me = viewer()
  const target = resolveTarget(rawTarget)
  const open = listPrs('open', 'number,headRefOid,author')
  const numbers =
    target === 'all'
      ? open.filter((p) => p.author?.login === me).map((p) => p.number)
      : [Number(target)]

  const prs = []
  for (const n of numbers) prs.push(await analyse(n, now, skip))

  // The hourly slot is shared by the repository: every other open PR (any author) and every PR
  // closed in the last two hours can hold it.
  const others = []
  for (const p of USE_CODERABBIT ? open : []) {
    if (numbers.includes(p.number)) continue
    others.push(
      coderabbitState(fetchReviews(p.number), fetchComments(p.number), checkRuns(p.headRefOid), now)
    )
  }
  const since = iso(now - RECENT_CLOSED_MS).replace(/\.\d+Z$/, 'Z')
  const closed = USE_CODERABBIT
    ? listPrs('closed', 'number,closedAt', ['--search', `closed:>=${since}`])
    : []
  for (const p of closed) {
    if (!p.closedAt || now - Date.parse(p.closedAt) >= RECENT_CLOSED_MS) continue
    if (numbers.includes(p.number)) continue
    others.push(coderabbitState(fetchReviews(p.number), fetchComments(p.number), [], now))
  }

  const all = [...prs.map((p) => p.coderabbit), ...others]
  const used = all.map((c) => c._usedAt).filter((x) => x != null)
  const limits = all.map((c) => c._limitAvailableAt).filter((x) => x != null)
  const nextSlot = Math.max(
    used.length ? Math.max(...used) + CR_SLOT_MINUTES * 60000 : 0,
    limits.length ? Math.max(...limits) : 0
  )
  const inProgress = all.some((c) => c._inProgress)
  const slot = {
    canRequestNow: !inProgress && now >= nextSlot,
    nextSlotAt: nextSlot > now ? iso(nextSlot) : null,
    reviewInProgress: inProgress
  }
  for (const p of prs)
    for (const k of Object.keys(p.coderabbit)) if (k.startsWith('_')) delete p.coderabbit[k]

  decide(prs, slot, now)
  const actionable = prs.filter((p) => p.actions.length).map((p) => p.number)
  const waiting = prs.filter((p) => !p.actions.length && p.waitingOn.length).map((p) => p.number)
  const shown = target === 'all' ? prs.filter((p) => p.actions.length || p.waitingOn.length) : prs
  const idle = prs.filter((p) => !shown.includes(p)).map((p) => p.number)
  let next = 'done'
  if (actionable.length) next = 'act'
  else if (waiting.length) next = 'wait'
  return {
    now: iso(now),
    repo: REPO,
    viewer: me,
    target,
    skipped: [...skip],
    next,
    actionable,
    waiting,
    idle,
    coderabbit: slot,
    prs: shown
  }
}

// ---------- worktrees ----------

// Review worktrees live next to the checkout: <parent>/<checkout>-pr-review/pr-<n>.
function worktreeRoot() {
  const top = git('rev-parse', '--show-toplevel')
  return join(dirname(top), `${basename(top)}-pr-review`)
}

// Commits on HEAD that no remote branch has.
const unpushed = (dir) =>
  Number(git('-C', dir, 'rev-list', '--count', 'HEAD', '--not', '--remotes'))

// local.properties holds the Android SDK path and is gitignored, so a new worktree lacks it.
function copyLocalProperties(dir) {
  const top = git('rev-parse', '--show-toplevel')
  const builds = git('-C', dir, 'ls-files', '--', 'settings.gradle.kts', '*/settings.gradle.kts')
  for (const settings of builds.split('\n').filter(Boolean)) {
    const file = join(dirname(settings), 'local.properties')
    if (existsSync(join(top, file)) && !existsSync(join(dir, file)))
      copyFileSync(join(top, file), join(dir, file))
  }
}

function worktree(n, discard) {
  const pr = ghJson([
    'pr',
    'view',
    n,
    '--repo',
    REPO,
    '--json',
    'headRefName,baseRefName,isCrossRepository'
  ])
  if (pr.isCrossRepository) throw new Error(`PR #${n} comes from a fork: not handled`)
  const branch = pr.headRefName
  const dir = join(worktreeRoot(), `pr-${n}`)
  const base = pr.baseRefName
  // The base too, so that origin/<base> is current for merging it in (merge-conflicts).
  git('fetch', '--quiet', 'origin', branch, base)
  if (existsSync(dir)) {
    const dirty = git('-C', dir, 'status', '--porcelain')
    const ahead = unpushed(dir)
    if ((dirty || ahead) && !discard)
      throw new Error(
        `review worktree ${dir} has ${dirty ? 'uncommitted changes' : `${ahead} unpushed commit(s)`}: ` +
          'push or drop them, or pass --discard'
      )
    // A merge left half-done by an earlier run: reset --hard also drops its MERGE_HEAD.
    if (dirty || existsSync(join(git('-C', dir, 'rev-parse', '--absolute-git-dir'), 'MERGE_HEAD')))
      git('-C', dir, 'reset', '--hard', '--quiet')
    git('-C', dir, 'switch', '--quiet', '--detach', `origin/${branch}`)
  } else {
    git('worktree', 'add', '--quiet', '--detach', dir, `origin/${branch}`)
  }
  copyLocalProperties(dir)
  return { path: dir, branch, base, head: git('-C', dir, 'rev-parse', 'HEAD') }
}

function reviewWorktrees() {
  const root = worktreeRoot()
  if (!existsSync(root)) return []
  return readdirSync(root)
    .filter((d) => /^pr-\d+$/.test(d))
    .map((d) => ({ number: Number(d.slice(3)), path: join(root, d) }))
}

function prune() {
  const open = new Set(listPrs('open', 'number').map((p) => p.number))
  const out = []
  for (const w of reviewWorktrees()) {
    if (open.has(w.number)) continue
    if (git('-C', w.path, 'status', '--porcelain') || unpushed(w.path)) {
      out.push({ ...w, removed: false, reason: 'uncommitted or unpushed work' })
      continue
    }
    git('worktree', 'remove', w.path)
    out.push({ ...w, removed: true })
  }
  return out
}

// ---------- commands ----------

// Takes --file <path> out of the arguments and returns the file's text.
function readBody(args) {
  const i = args.indexOf('--file')
  if (i < 0 || !args[i + 1]) throw new Error('pass the body as --file <path>')
  const [, path] = args.splice(i, 2)
  const text = readFileSync(path, 'utf8').replace(/^\uFEFF/, '').trim()
  if (!text) throw new Error(`${path} is empty`)
  return text
}

function post(path, body) {
  return ghJson(['api', '-X', 'POST', path, '--input', '-'], JSON.stringify({ body }))
}

function option(args, name, def) {
  const i = args.indexOf(name)
  if (i < 0) return def
  const [, v] = args.splice(i, 2)
  return Number(v)
}

function flag(args, name) {
  const i = args.indexOf(name)
  if (i < 0) return false
  args.splice(i, 1)
  return true
}

function skipList(args) {
  const skip = new Set()
  for (let i = args.indexOf('--skip'); i >= 0; i = args.indexOf('--skip')) {
    const [, v = ''] = args.splice(i, 2)
    for (const ref of v.split(',').filter(Boolean)) skip.add(ref)
  }
  return skip
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const log = (msg) => console.error(`[${iso(Date.now())}] ${msg}`)

async function wait(rest) {
  const skip = skipList(rest)
  const maxMinutes = option(rest, '--max-minutes', 120)
  const interval = option(rest, '--interval', 4) * 60000
  const deadline = Date.now() + maxMinutes * 60000
  let last // the latest state, or the latest error
  for (;;) {
    // Never start another poll after the deadline: return what the last one saw.
    if (last && Date.now() >= deadline) {
      if (last instanceof Error) throw last
      last.timedOut = true
      console.log(JSON.stringify(last, null, 2))
      return
    }
    let s
    try {
      s = await collect(rest[0], skip)
    } catch (e) {
      log(`poll failed: ${e.message.split('\n')[0]}`)
      last = e
      await sleep(Math.max(0, Math.min(interval, deadline - Date.now())))
      continue
    }
    last = s
    const left = deadline - Date.now()
    if (s.next !== 'wait' || left <= 0) {
      if (s.next === 'wait') s.timedOut = true
      console.log(JSON.stringify(s, null, 2))
      return
    }
    let delay = interval
    // Only a CodeRabbit slot to wait for: wake up when it frees (still polling so new comments are not missed).
    if (s.coderabbit.nextSlotAt) {
      const untilSlot = Date.parse(s.coderabbit.nextSlotAt) - Date.now() + 30000
      if (untilSlot > 0) delay = Math.min(interval, untilSlot)
    }
    // At least 30 s between polls, but never past the deadline.
    delay = Math.min(Math.max(delay, 30000), left)
    const why = s.prs
      .filter((p) => p.waitingOn.length)
      .map((p) => `#${p.number}: ${p.waitingOn.join(', ')}`)
      .join('; ')
    log(
      `waiting (${why}); next slot ${s.coderabbit.nextSlotAt ?? 'free'}; poll in ${minutes(delay)} min`
    )
    await sleep(delay)
  }
}

function shutdown(rest) {
  // Only for the skill's "shutdown" argument, once the queued work is done.
  const delayMinutes = option(rest, '--delay-minutes', 5)
  const dirs = [git('rev-parse', '--show-toplevel'), ...reviewWorktrees().map((w) => w.path)]
  for (const dir of dirs) {
    if (git('-C', dir, 'status', '--porcelain'))
      throw new Error(`${dir}: working tree not clean: not shutting down`)
    // Fails closed: with no upstream, HEAD must still be on some remote branch.
    const ahead = unpushed(dir)
    if (ahead) throw new Error(`${dir}: ${ahead} commit(s) on no remote branch: not shutting down`)
  }
  const seconds = Math.max(60, Math.round(delayMinutes * 60))
  const note = 'pr-review finished its queued work.'
  if (process.platform === 'win32') {
    run('shutdown', ['/s', '/t', String(seconds), '/c', `${note} Cancel with: shutdown /a`])
    console.log(`Shutdown in ${seconds}s. Cancel with: shutdown /a`)
  } else {
    const mins = Math.ceil(seconds / 60)
    run('shutdown', ['-h', `+${mins}`, note])
    console.log(`Shutdown in ${mins} min. Cancel with: shutdown -c`)
  }
}

async function main() {
  const [cmd = 'state', ...rest] = process.argv.slice(2)
  switch (cmd) {
    case 'state': {
      const skip = skipList(rest)
      console.log(JSON.stringify(await collect(rest[0], skip), null, 2))
      break
    }
    case 'wait':
      await wait(rest)
      break
    case 'reply': {
      const seen = option(rest, '--seen', null)
      const body = readBody(rest)
      const [pr, commentId] = rest
      if (!seen) throw new Error('pass --seen <lastCommentId> from the state you handled')
      // Refuse if someone added to the thread after the state we worked from: our reply would bury it.
      const me = viewer()
      const newer = ghPaged(`repos/${REPO}/pulls/${pr}/comments?per_page=100`).filter(
        (c) =>
          (c.id === Number(commentId) || c.in_reply_to_id === Number(commentId)) &&
          c.id > seen &&
          !isBot(c.user?.login) &&
          !(c.user?.login === me && isAgentText(c.body))
      )
      if (newer.length)
        throw new Error(
          `thread has ${newer.length} new comment(s) after ${seen}: run state again and handle them first`
        )
      const r = post(
        `repos/${REPO}/pulls/${pr}/comments/${commentId}/replies`,
        `${body}\n\n<!-- ${MARKER} -->`
      )
      console.log(r.html_url)
      break
    }
    case 'comment': {
      const body = readBody(rest)
      const [pr, ref] = rest
      if (!/^(review:\d+|comment:\d+|note)$/.test(ref ?? ''))
        throw new Error('ref must be review:<id>, comment:<id> or note')
      const r = post(
        `repos/${REPO}/issues/${pr}/comments`,
        `${body}\n\n<!-- ${MARKER} ${ref} -->`
      )
      console.log(r.html_url)
      break
    }
    case 'resolve': {
      // For a bot acknowledgement left on an unresolved thread: nothing to change or answer.
      const id = rest[0]
      if (!/^PRRT_/.test(id ?? '')) throw new Error('pass the threadId (PRRT_…) from the state')
      graphql('mutation($id:ID!){resolveReviewThread(input:{threadId:$id}){thread{isResolved}}}', {
        id
      })
      console.log(`resolved ${id}`)
      break
    }
    case 'request-review': {
      // Re-check right before posting: the slot may have been taken since the state was read.
      const s = await collect(rest[0], new Set())
      const p = s.prs.find((x) => x.number === Number(rest[0]))
      if (!p?.actions.includes('request-coderabbit'))
        throw new Error(
          `no CodeRabbit request for #${rest[0]} now (${p?.coderabbit.state}; waiting on ${p?.waitingOn.join(', ') || 'nothing'}; next slot ${s.coderabbit.nextSlotAt ?? 'free'})`
        )
      const r = post(`repos/${REPO}/issues/${rest[0]}/comments`, '@coderabbitai review')
      console.log(r.html_url)
      break
    }
    case 'worktree': {
      const discard = flag(rest, '--discard')
      console.log(JSON.stringify(worktree(rest[0], discard), null, 2))
      break
    }
    case 'prune':
      console.log(JSON.stringify(prune(), null, 2))
      break
    case 'shutdown':
      shutdown(rest)
      break
    default:
      throw new Error(`unknown command ${cmd}`)
  }
}

main().catch((e) => {
  console.error(e.stderr?.toString() || e.message)
  process.exit(1)
})
