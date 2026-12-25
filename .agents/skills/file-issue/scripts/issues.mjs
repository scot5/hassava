#!/usr/bin/env node
// Helper for the file-issue skill (see ../SKILL.md). The issue forms in .github/ISSUE_TEMPLATE are
// the single source of truth: this script renders a body with the same headings GitHub writes for
// a form, so issues filed by an agent look like issues filed on the web.
//
//   node issues.mjs forms                          JSON: each form's type, labels and fields (id, label, required, options)
//   node issues.mjs search <words...>              JSON: open and closed issues matching the words (for duplicates)
//   node issues.mjs create <type> --title <text> --file <path> [--label <name>]... [--dry-run]
//                                                  field values as a JSON object in the file (or on stdin without
//                                                  --file), keyed by field id;
//                                                  prints {number, url, title, labels}, or the rendered issue with --dry-run
//   node issues.mjs labels                         creates the type and area labels that are missing
//
// <type> is a form's file name without .yml: bug, gap, tech-debt, verify-on-device, feature.
// The `area` field gives the `area: <key>` label; the form's own labels come from its `labels:` line.

import { execFileSync } from 'node:child_process'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'

const MARKER = '<!-- file-issue-skill -->'
const NO_RESPONSE = '_No response_' // what GitHub writes for an empty form field
const AREA_COLOR = 'bfdadc'
const TYPE_LABELS = {
  bug: { color: 'd73a4a', description: "Something isn't working" },
  enhancement: { color: 'a2eeef', description: 'New feature or request' },
  gap: { color: 'fbca04', description: 'Behaviour missing or incomplete compared with the spec' },
  'tech-debt': {
    color: 'c5def5',
    description: 'Works, but the code costs us: shortcuts, flaky tests, slow code'
  },
  'verify-on-device': { color: '5319e7', description: 'Confirm on real hardware or a real Home Assistant' }
}

function run(cmd, args, input) {
  return execFileSync(cmd, args, {
    encoding: 'utf8',
    input,
    maxBuffer: 16 * 1024 * 1024,
    stdio: ['pipe', 'pipe', 'pipe']
  })
}
const gh = (args, input) => run('gh', args, input)
const ghJson = (args) => JSON.parse(gh(args))

function fail(message) {
  console.error(`issues.mjs: ${message}`)
  process.exit(1)
}

// ---------- forms ----------

const ROOT = run('git', ['rev-parse', '--show-toplevel']).trim()
const FORMS_DIR = join(ROOT, '.github', 'ISSUE_TEMPLATE')

const unquote = (s) => s.trim().replace(/^(["'])(.*)\1$/, '$2')

// The forms use a fixed subset of YAML (one key per line, fixed indents), so a line parser is enough.
const FORM_RULES = [
  [/^(name|description):\s*(.*)$/, (form, _f, m) => (form[m[1]] = unquote(m[2]))],
  [
    /^labels:\s*\[(.*)\]\s*$/,
    (form, _f, m) => (form.labels = m[1].split(',').map(unquote).filter(Boolean))
  ],
  [/^ {4}id:\s*(\S+)/, (_form, field, m) => (field.id = m[1])],
  [/^ {6}label:\s*(.*)$/, (_form, field, m) => (field.label = unquote(m[1]))],
  [/^ {6}render:\s*(\S+)/, (_form, field, m) => (field.render = m[1])],
  [/^ {6}required:\s*(true|false)/, (_form, field, m) => (field.required = m[1] === 'true')],
  [/^ {8}- (.*)$/, (_form, field, m) => field.options.push(unquote(m[1]))]
]

function parseForm(type, text) {
  const form = { type, name: '', description: '', labels: [], fields: [] }
  let field = null
  let blockIndent = -1 // inside a `key: |` block scalar (a placeholder): skip its lines
  for (const line of text.split(/\r?\n/)) {
    if (/^\s*(#|$)/.test(line)) continue
    const indent = line.length - line.trimStart().length
    if (blockIndent >= 0 && indent > blockIndent) continue
    blockIndent = /:\s*[|>][-+]?\s*$/.test(line) ? indent : -1
    const start = /^ {2}- type:\s*(\S+)/.exec(line)
    if (start) {
      field = { kind: start[1], id: '', label: '', required: false, options: [] }
      form.fields.push(field)
      continue
    }
    for (const [re, apply] of FORM_RULES) {
      const m = re.exec(line)
      if (m && (field || !line.startsWith(' '))) {
        apply(form, field, m)
        break
      }
    }
  }
  form.fields = form.fields.filter((f) => f.id && f.kind !== 'markdown')
  return form
}

function loadForms() {
  return readdirSync(FORMS_DIR)
    .filter((f) => f.endsWith('.yml') && f !== 'config.yml')
    .map((f) => parseForm(f.slice(0, -4), readFileSync(join(FORMS_DIR, f), 'utf8')))
}

// "editor: edit commands, ..." -> "editor"
const areaKey = (option) => option.split(':')[0].trim()

// ---------- body ----------

function fence(value, lang) {
  const longest = Math.max(2, ...(value.match(/`+/g) ?? []).map((s) => s.length))
  const ticks = '`'.repeat(longest + 1)
  return `${ticks}${lang}\n${value}\n${ticks}`
}

function normalizeChoice(field, value) {
  const v = value.trim().toLowerCase()
  const hit =
    field.options.find((o) => o.toLowerCase() === v) ??
    field.options.find((o) => areaKey(o).toLowerCase() === v)
  if (!hit)
    fail(`"${value}" is not an option of "${field.id}". Options: ${field.options.join(' | ')}`)
  return hit
}

function renderBody(form, values) {
  const known = new Set(form.fields.map((f) => f.id))
  const unknown = Object.keys(values).filter((k) => !known.has(k))
  if (unknown.length)
    fail(`unknown fields for ${form.type}: ${unknown.join(', ')}. Fields: ${[...known].join(', ')}`)

  const resolved = {}
  const sections = form.fields.map((field) => {
    let value = String(values[field.id] ?? '').trim()
    if (!value && field.required) fail(`field "${field.id}" (${field.label}) is required`)
    if (value && field.kind === 'dropdown') value = normalizeChoice(field, value)
    resolved[field.id] = value
    let text = NO_RESPONSE
    if (value) text = field.render ? fence(value, field.render) : value
    return `### ${field.label}\n\n${text}`
  })
  return { body: `${sections.join('\n\n')}\n\n${MARKER}\n`, resolved }
}

// ---------- labels ----------

function wantedLabels(forms) {
  const wanted = new Map(Object.entries(TYPE_LABELS))
  for (const form of forms) {
    const area = form.fields.find((f) => f.id === 'area')
    for (const option of area?.options ?? []) {
      const description = option.slice(option.indexOf(':') + 1).trim()
      wanted.set(`area: ${areaKey(option)}`, { color: AREA_COLOR, description })
    }
  }
  return wanted
}

function ensureLabels(names, forms) {
  const existing = new Set(
    ghJson(['label', 'list', '--limit', '500', '--json', 'name']).map((l) => l.name)
  )
  const wanted = wantedLabels(forms)
  const created = []
  for (const name of names) {
    if (existing.has(name)) continue
    const def = wanted.get(name)
    if (!def) fail(`label "${name}" does not exist, and the script does not define it`)
    gh(['label', 'create', name, '--color', def.color, '--description', def.description])
    created.push(name)
  }
  return created
}

// ---------- commands ----------

function readStdin() {
  try {
    return readFileSync(0, 'utf8')
  } catch {
    return ''
  }
}

function parseFlags(args) {
  const flags = { labels: [], dryRun: false, title: '', file: '', rest: [] }
  for (let i = 0; i < args.length; i++) {
    const a = args[i]
    if (a === '--dry-run') flags.dryRun = true
    else if (a === '--title') flags.title = args[++i] ?? ''
    else if (a === '--file') flags.file = args[++i] ?? ''
    else if (a === '--label') flags.labels.push(args[++i] ?? '')
    else flags.rest.push(a)
  }
  return flags
}

function cmdCreate(args) {
  const flags = parseFlags(args)
  const type = flags.rest[0]
  const forms = loadForms()
  const form = forms.find((f) => f.type === type)
  if (!form) fail(`unknown type "${type}". Types: ${forms.map((f) => f.type).join(', ')}`)
  const title = flags.title.trim()
  if (!title) fail('--title is required')

  let values
  try {
    values = JSON.parse((flags.file ? readFileSync(flags.file, 'utf8') : readStdin()).replace(/^\uFEFF/, '') || '{}')
  } catch (e) {
    fail(`cannot read the field values as JSON: ${e.message}`)
  }
  if (typeof values !== 'object' || values === null || Array.isArray(values))
    fail('the field values must be a JSON object')

  const { body, resolved } = renderBody(form, values)
  const labels = [...form.labels]
  if (resolved.area) labels.push(`area: ${areaKey(resolved.area)}`)
  labels.push(...flags.labels.filter(Boolean))

  if (flags.dryRun) {
    console.log(JSON.stringify({ dryRun: true, type, title, labels, body }, null, 2))
    return
  }
  const created = ensureLabels(labels, forms)
  const args2 = ['issue', 'create', '--title', title, '--body-file', '-']
  for (const l of labels) args2.push('--label', l)
  const url = gh(args2, body).trim().split(/\s+/).pop()
  const number = Number(/\/issues\/(\d+)/.exec(url)?.[1])
  console.log(JSON.stringify({ number, url, title, labels, createdLabels: created }, null, 2))
}

function cmdSearch(words) {
  const query = words.join(' ').trim()
  if (!query) fail('search needs words')
  const issues = ghJson([
    'issue',
    'list',
    '--state',
    'all',
    '--limit',
    '20',
    '--search',
    query,
    '--json',
    'number,title,state,labels,url'
  ])
  const out = issues.map((i) => ({ ...i, labels: i.labels.map((l) => l.name) }))
  console.log(JSON.stringify(out, null, 2))
}

function cmdLabels() {
  const forms = loadForms()
  const created = ensureLabels([...wantedLabels(forms).keys()], forms)
  console.log(JSON.stringify({ created }, null, 2))
}

const [command, ...rest] = process.argv.slice(2)
switch (command) {
  case 'forms':
    console.log(JSON.stringify(loadForms(), null, 2))
    break
  case 'search':
    cmdSearch(rest)
    break
  case 'create':
    cmdCreate(rest)
    break
  case 'labels':
    cmdLabels()
    break
  default:
    fail(
      'usage: issues.mjs forms | search <words...> | create <type> --title <text> --file <path> [--label <name>]... [--dry-run] | labels'
    )
}
