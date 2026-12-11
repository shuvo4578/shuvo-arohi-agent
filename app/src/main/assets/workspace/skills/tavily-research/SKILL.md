---
name: tavily-research
description: Multi-step web research workflow using Tavily. Use it when the user needs a thorough, cited research report, competitive analysis, or synthesis across many web sources. Covers search, extract, map, crawl, and deep research.
version: 1
triggers: [research, গবেষণা, investigate, report, তথ্য খোঁজো, deep search, competitive analysis, survey]
---

# Tavily Research Workflow

Follow this escalation pattern. Start from step 1; go deeper only when needed.

## 1. Search (always start here)
Call `web_search` with a clear query. Use `deep=true` for hard technical topics. Use `include_answer=true` when a quick summary helps.
- If the results answer the question → summarise and cite URLs. Done.
- If more detail is needed from specific pages → go to step 2.

## 2. Extract (read known URLs)
Call `web_read` with the URLs from search results that look most relevant. Use `deep=true` for pages that are hard to parse.
- If the extracted text answers the question → synthesise. Done.
- If the site has more pages you need but you do not know the URLs → go to step 3.

## 3. Map (discover site structure)
Call `web_map` with the site's root URL and an optional `instructions` hint (e.g. "Find API documentation pages").
- Review the returned URLs.
- If you need content from many of them → go to step 4.
- If only a few are relevant → go back to step 2 and extract those.

## 4. Crawl (read many pages at once)
Call `web_crawl` with the root URL and `instructions` to focus on the right section. Use `deep=true` for tables and embedded content.
- Synthesise the crawled content. Done.
- If the topic needs cited multi-source synthesis across the whole web → go to step 5.

## 5. Deep Research (cited report)
Call `web_research` with the topic. Choose `model`:
- `mini` for narrow, well-scoped questions.
- `pro` for complex, multi-angle research.
- `auto` when unsure.

Then poll with `web_research_status` every 10–15 seconds until status is `completed` or `failed`.
Present the report and its sources to the user.

## Rules
- Always cite URLs when presenting information.
- Never fabricate sources. If a step fails, say so.
- Keyless search/extract works without an API key but is rate-limited. Map, Crawl, and Research need an API key.
- Prefer the simplest step that answers the question.
