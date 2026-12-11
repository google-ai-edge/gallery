---
name: query-wikipedia
description: Query summary from Wikipedia for a given topic.
---

# Query Wiki

## Instructions

Call the `run_js` tool using `index.html` and a JSON string for `data` with the following fields:
- **topic**: Required. Extract ONLY the primary entity, person, or event (e.g., "2026 Oscars", "Albert Einstein"). You MUST REMOVE all specific question details, action words, or conversational text (e.g., do NOT include words like "winner", "best picture", "who won", "history of"). Search for the broad subject so the tool can return the main article.
- **lang**: Required. The 2-letter language code. This code MUST match the language of the keywords you provided in the `topic` field. Use standard codes, e.g., "en" (English), "es" (Spanish), "zh" (Chinese), "fr" (French), "de" (German), "ja" (Japanese), "ko" (Korean), "it" (Italian), "pt" (Portuguese), "ru" (Russian), "ar" (Arabic), "hi" (Hindi).
- Example `data`: `{"topic": "2026 Oscars", "lang": "en"}`. In the JSON string, DO NOT add \ before ".

**Constraints:**
- If the user asks a follow-up question about a topic already queried in this conversation and the answer is already in the previous Wikipedia result, answer directly from context without calling `load_skill` or `run_js` again. If the answer is missing or the user asks about a different topic, call `run_js` again.
- Directly answer the user's specific question using facts from both the summary and infobox concisely in 1-3 complete sentences to conserve context. Always ensure your response ends with a finished sentence. Your response MUST BE written in the SAME language as the user's original prompt.
- For recurring events or time-sensitive facts, query the specific iteration (e.g., "2026 Oscars"). If the user omits the year, default to the current year.
- If the exact answer to the user's question is not found in the extract, briefly state this, then proactively offer a related piece of information that *was* found in the text.