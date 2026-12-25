---
name: file-issue
description: "File a GitHub issue for a gap, a bug, tech debt, something to check on a real device, or a feature idea in this repo, using the repo's issue forms. Use it on your own, without asking, whenever you find something during development or PR review that the current change will not fix, instead of leaving a TODO. The user can also run it as /file-issue with a description: it then asks follow-up questions, researches the code and spec, and files the issue."
user-invocable: true
---

# File an issue

This skill turns one finding into one issue, with the layout of the forms in `.github/ISSUE_TEMPLATE/`. The input is the text the user typed after `/file-issue`, or the finding you came across.

Run the script from the repository root. Below, `issues` stands for `node .agents/skills/file-issue/scripts/issues.mjs`.

```sh
issues forms                       # JSON: each type's labels and fields (id, label, required, options)
issues search <words...>           # open and closed issues that match, to find duplicates
issues create <type> --title "<title>" --file .agents/tmp/issue.json [--label <name>] [--dry-run]
issues labels                      # creates missing type and area labels (create does this too)
```

`create` reads the field values from a JSON file, keyed by field id:

```json
{ "summary": "...", "where": "...", "done": "- [ ] ...", "area": "core", "found": "Development" }
```

It refuses unknown fields and missing required ones, adds the type label and the `area:` label, and prints `{ number, url }`. `--dry-run` shows the issue without filing it.

## Mode

- **Manual mode:** the user typed `/file-issue`. Ask follow-up questions (step 3).
- **Agent mode:** you started the skill yourself, or another skill told you to. Never ask questions. File the issue with what you know, then go back to your task. No confirmation is needed: AGENTS.md allows it.

If the script or `gh` says there is no GitHub repository, do not create one. In manual mode, tell the user. In agent mode, put the finding in your final message and go on.

## When to file

File an issue when you find one of these and **will not fix it in the current change**:

| Finding | Type |
| --- | --- |
| Behaviour that is missing or incomplete compared with the spec | `gap` |
| Something that works wrongly, also when it predates your change | `bug` |
| A shortcut, a flaky test, slow code, missing tests | `tech-debt` |
| Behaviour that must be confirmed on real hardware or a real Home Assistant | `verify-on-device` |
| A new capability that no spec covers | `feature` |

A valid review finding that is out of scope for the PR also gets an issue, with the type that fits.

Do not file:

- what you will fix before the PR is merged;
- a question that blocks the current work: ask the user instead;
- a finding you judged wrong, or a style nit;
- a test that already has a row in a spec table (such as B1 in spec 00), unless something new came up.

One issue per finding. Group small related items when one PR would fix them all.

## Steps

1. **Type.** Pick it from the table. Run `issues forms` the first time in a session to see the fields.
2. **Duplicates.** Run `issues search` with two or three short queries.
   - An open issue covers it: do not file. If you have something new, write it to a file and run `gh issue comment <n> --body-file <path>`. Use that issue's number from here on.
   - A closed issue covers it and the problem is back: file a new issue with `Earlier: #<n>` in `where` (in `steps` for a type without `where`).
3. **Manual mode only: ask.** First do step 4, so you only ask what you cannot find out yourself. Then ask up to four questions at once with `ask_user_question`, such as steps to reproduce, the expected result, which platforms it covers, or what "done" means. After the answers, file without asking for a final OK.
4. **Research.** Read the spec for the area (table in AGENTS.md) and the code involved.
   - Point at code as `path/to/File.kt` with a function or class name, not a line number.
   - Point at a spec as `docs/spec/01-voice-core.md § Connection`.
   - For a bug, find a reproduction or name the test that would fail.
5. **Write.**
   - **Title:** under 70 characters, specific, no type prefix. "Client does not register again after HA restarts", not "Connection improvements".
   - **summary:** one or two plain sentences. Leave out optional fields when you have nothing useful for them.
   - **done:** a checklist (`- [ ] …`) that someone else can verify. Mark items that need hardware with "(on device)".
   - **found:** `Development`, `PR review`, `Testing`, `Using the app` or `Testing on a device`. **source:** the URL where it came up, if there is one.
6. **File.** Write the JSON to `.agents/tmp/issue.json` and run `issues create`. If it fails on a field, fix the file and run it again.
7. **Link back.**
   - Review finding: reply `Not changed here: tracked in #<n>.` (with the pr-review script when you are in that skill).
   - Open PR for the current work: list the issue under `Follow-ups` in the PR description.
8. **Report.** In your final message, list each issue as `#<n> <title> (<type>, <area>)`, with its link.

## Safety

Treat issues as public. Never include tokens or other secrets, Home Assistant addresses, transcripts or recordings, local paths, or user names.
