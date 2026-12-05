---
name: create-gallery-skill
description: >-
  Author on-device Agent Skills for Google AI Edge Gallery (SKILL.md frontmatter,
  text-only personas, JS run_js skills with scripts/index.html, native
  run_intent skills). Use when adding or debugging skills under skills/,
  packaging featured skills, or loading skills via URL / local import / GitHub
  Pages.
---

# Create Gallery Agent Skills

Canonical guide: `skills/README.md`. Reuse examples in `skills/built-in/` and
`skills/featured/` instead of inventing a new layout. Android ships a copy
under `Android/src/app/src/main/assets/skills/` for the app binary—prefer
editing repo-root `skills/` for community / Pages hosting.

## Folder layout

Kebab-case directory name matching the skill `name`:

```text
my-skill/
├── SKILL.md
├── scripts/          # JS skills: index.html (+ optional .js)
└── assets/           # optional webview.html, media
```

## SKILL.md

YAML frontmatter then instructions. The model matches on `name` /
`description`, then loads the body:

```markdown
---
name: my-skill
description: One-line trigger description for the LLM.
metadata:
  homepage: https://example.com/my-skill   # optional, clickable in Skill Manager
---

# My skill

## Instructions
...
```

### Text-only

Persona / scenario only—no `scripts/`. See `skills/built-in/kitchen-adventure`.

### JavaScript (`run_js`)

Instruct the model to call `run_js` with:

- `script name`: `index.html` (optional if the entry is named `index.html`)
- `data`: stringified JSON of the fields you document

In `scripts/index.html`, define
`window['ai_edge_gallery_get_result'] = async (data) => { ... }` and return
**stringified JSON** with either `result` or `error`. Optional response fields:

- `image.base64` — image in chat
- `webview.url` / `webview.aspectRatio` — inline UI from `assets/`

Secrets: set `metadata.require-secret: true` (and optional
`require-secret-description`). The app prompts the user and passes the secret as
the second argument to `ai_edge_gallery_get_result`—never put API keys in the
LLM prompt. Example pattern: `skills/built-in/calculate-hash`,
`query-wikipedia`, `interactive-map`, `mood-tracker`.

### Native (`run_intent`)

Instruct the model to call `run_intent` with `intent` and a JSON `parameters`
string. Built-ins include email/SMS-style flows (see
`skills/built-in/send-email`). New device capabilities need app code in
`Android/.../customtasks/agentchat/IntentHandler.kt`.

## Load skills in the app

1. **Featured list** — Agent Skills → Skills chip → (+) → featured list
   (`skills/featured/`).
2. **URL** — URL must point at the **skill folder** (so `.../SKILL.md` loads in
   a browser). Host JS assets on real static hosting (GitHub Pages, etc.);
   `raw.githubusercontent.com` is `text/plain` and breaks webview execution.
   For GitHub Pages, add a root `.nojekyll` so `SKILL.md` is not converted to
   HTML. This repo deploys `skills/` via `.github/workflows/static.yml`.
3. **Local import** — `adb push my-skill/ /sdcard/Download/` then Import local
   skill in Skill Manager.

## Share

Post in the
[Skills Discussions category](https://github.com/google-ai-edge/gallery/discussions/categories/skills)
using the repo discussion template.

## Debug JS skills

Expand the in-app execution panel for call payload and console logs (see Tips
in `skills/README.md`).
