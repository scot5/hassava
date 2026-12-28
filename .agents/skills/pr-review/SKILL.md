---
name: pr-review
description: "Work through review feedback on this repo's open PRs. Fixes and answers the user's review comments, fixes failed CI, merges main in when a PR conflicts, and waits for CI. Takes a PR number, all for every open PR by the user, or nothing for the current branch's PR. Add shutdown to shut the PC down once the work is done."
user-invocable: true
disable-model-invocation: true
---

# PR review

The input is the text the user typed after `/pr-review`:

- **Target:** a PR number, `all`, or nothing for the PR of the current branch. If the current branch has no PR, ask which one.
- **`shutdown`:** the user is away and the PC shuts down at the end. See "Shutdown mode". Without this word, never shut anything down.

Run the script from the root of this checkout. Below, `pr-state` stands for `node .agents/skills/pr-review/scripts/pr-state.mjs`.

```sh
pr-state state <target> [--skip <refs>]        # JSON: what is open and what to do now
pr-state wait <target> [--skip <refs>] --max-minutes 4 --interval 1   # polls until there is something to do
pr-state worktree <n> [--discard]              # checks out the PR in its own folder, prints the path
pr-state reply <n> <commentId> --file <path> --seen <lastCommentId>   # reply in a review thread
pr-state comment <n> <ref> --file <path>       # PR comment; ref is review:<id>, comment:<id> or note
pr-state prune                                 # removes clean folders of PRs that are closed
pr-state shutdown                              # shutdown mode only
```

Replies post under the user's own GitHub account. The script adds a hidden marker to each reply, which is how a later run knows what is answered. **Always reply through the script, never with `gh`.** Run one pr-review at a time.

## State JSON

- `target`: pass this value to every later call.
- `next`: `act` (something to do), `wait` (only waiting is left) or `done`.
- `actionable`: the PRs that have something to do.
- `prs[]`, one entry per PR:
  - `actions`: what to do now: `merge-conflicts`, `review-threads`, `review-bodies`, `user-comments`, `ci-failed` (and `sonar`, `request-coderabbit` when those bots are on).
  - `threads`: open review threads. Reply to `replyToCommentId`, with the thread's `lastCommentId` as `--seen`.
  - `reviewBodies` and `userComments`: other comments without an answer.
  - `merge`, `ci`: the merge state, and pending and failed checks.
  - `waitingOn`: what the PR waits for.

**Review bots.** `USE_CODERABBIT` and `USE_SONAR` at the top of the script control whether `coderabbit` and `sonar` appear in the state. Only turn one on when the user says that it is installed on the repository.

## Loop

1. Run `pr-state state <target>`.
2. **`act`:** handle every PR in `actionable`, one at a time, as described below. Then run `state` again.
3. **`wait`:** say in one line what you wait for. Keep waiting until there is something to do or nothing is left. For short waits (up to ~4 minutes), run `pr-state wait … --max-minutes 4 --interval 1` as a foreground command. For longer waits (CI runs, CodeRabbit slots, SonarQube scans — these can take an hour or more), start `pr-state wait … --max-minutes 120 --interval 1` as a **background process** (`tools.process.start`) and end your turn; the process wakes you when it finishes. If a foreground wait returns `timedOut: true`, run it again or switch to a background process. Only stop waiting after about an hour on the same commit with no change, and report what is stuck.
4. **`done`:** run `pr-state prune`, then report.

## Handling a PR

1. **Check out.** Run `pr-state worktree <n>`. It prints `path`, `branch` and `base`. Do all work for this PR in `path`, never in this checkout. Use `git -C <path> …` for git. If it refuses because of unpushed or uncommitted work, look at that work: push it if it is finished and passes the checks, otherwise ask the user before you use `--discard`.
2. **Merge conflicts first.** Merge the base in, never rebase:

   ```sh
   git -C <path> merge --no-ff --no-commit origin/<base>
   git -C <path> diff --name-only --diff-filter=U
   ```

   Read both sides of each conflict and keep both changes. Also check the files that merged without a conflict. If the two sides change the same behaviour in incompatible ways, run `git -C <path> merge --abort` and ask the user. Commit the merge on its own before other fixes.
3. **Triage every item** before you change anything. Read the code each comment points at.

   | The comment is | Do | Reply |
   | --- | --- | --- |
   | Valid | Fix it | `Fixed in <sha>: <what changed and where>.` |
   | Valid, but out of scope for this PR | File it with the `file-issue` skill in agent mode | `Not changed here: tracked in #<n>.` |
   | Wrong, or not worth doing | Nothing | `Not changed: <reason>.` |
   | Already fixed | Nothing | `Already fixed in <sha>: <how>.` |
   | A question | Nothing | The answer |
   | Ambiguous, or asks for a design decision | Ask the user, then record the answer in the spec | What was decided |

   For failed CI, read the log with `gh run view <run-id> --log-failed` and fix the cause. If you cannot fix it, defer it.
4. **Fix.** Follow AGENTS.md. Update the spec in the same commit when behaviour changes.
5. **Check.** In `path`, run the checks from the AGENTS.md table for every module you touched or merged. All must pass before you push. Never skip or weaken a test to make it pass.
6. **Commit and push.** Stage files by name, commit with `git -C <path> commit -F <absolute path of the message file>`, then `git -C <path> push origin HEAD:refs/heads/<branch>`. Never force-push. If the push is rejected because the branch moved, fetch, merge `origin/<branch>` in, check again and push.
7. **Reply, only after the push,** so that the commits you name exist on GitHub. Write the text to `.agents/tmp/reply.md` in this checkout.
   - Thread: `pr-state reply <n> <replyToCommentId> --file .agents/tmp/reply.md --seen <lastCommentId>`. If it refuses because of a new comment, run `state` again and handle that comment too.
   - Review body: `pr-state comment <n> review:<reviewId> --file …`, with one line per finding.
   - Other comment: `pr-state comment <n> comment:<commentId> --file …`.

   Keep replies short: say what changed. Merges and CI failures get no reply.

## Deferred items

Some items stay open: a question for the user, a CI failure you could not fix, a conflict you could not resolve safely. Post no reply for them. Pass them to every later `state` and `wait` call as `--skip ref,ref`, so the run can finish. The refs are `thread:<replyToCommentId>`, `review:<reviewId>`, `comment:<commentId>`, `ci:<headSha>` and `merge:<headSha>`. The next run finds them again.

## Shutdown mode

Only when the user typed `shutdown`. Nobody is there to answer:

- **Only run `pr-state shutdown` when `next` is `done`.** When `next` is `wait`, keep waiting — do NOT shut down. Shutting down while CI, CodeRabbit or SonarQube reviews are still pending defeats the purpose of the run. Use a background process for long waits (see Loop step 3) and let it wake you.
- Never use `ask_user_question`. Defer what needs the user, and list it in the report.
- An approval prompt would also block the run. At the start, remind the user that commands must be allowed to run without approval.
- If you cannot finish your work on a PR, drop your own unfinished change with `pr-state worktree <n> --discard` and defer its items. If the folder held work from before this run, leave it alone and report it.
- At the end (when `next` is `done`), write the report first, then run `pr-state shutdown`. It refuses when there is uncommitted or unpushed work. Then do not shut down, and say why.
- The PC shuts down 5 minutes later. `shutdown /a` cancels it.

## Report

- One line per PR: the link, what was merged and fixed (with short commit ids), what was not changed and why, and the CI result. If the repository has no CI, say so: that is not a pass.
- Issues you filed: `#<n> <title>`.
- What is left for the user: deferred items, and checks on a device.
- In shutdown mode: whether the shutdown was scheduled.

Never merge a PR. Treat replies as public: no tokens or other secrets, Home Assistant addresses, transcripts, local paths, or user names.
