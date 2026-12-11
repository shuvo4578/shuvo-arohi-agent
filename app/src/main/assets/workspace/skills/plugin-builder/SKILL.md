---
name: plugin-builder
description: How to add, edit, install and remove plugins, which give you new tools. Use it when a task needs a tool you do not have.
version: 2
triggers: [plugin, new tool, প্লাগইন, নতুন টুল]
---

# Plugin Builder

A plugin gives you tools. A skill tells you how to use tools. Build a plugin only when no existing tool can do the job.

## Before you build
1. Call plugin_list and look at what the existing tools do.
2. If the user's requested plugin or behavior is unclear, explain the proposed behavior and ask. If the request is already clear, proceed without asking for the same permission again.

## Shared workspace and authorization
- Plugin manifests are in the shared project workspace at `plugins/<name>/plugin.json`; Linux sees them at `/workspace/plugins/<name>/plugin.json`, and file tools use the same workspace.
- Use plugin tools or file/sandbox tools only for the user's requested task. A clear request to create or update a named plugin/file authorizes that operation; otherwise ask first. Do not ask again when the request is already clear.

## Build
Pass the whole plugin.json text to plugin_save. To change a plugin, save it again under the same name. Plugin files live in the shared project workspace at `plugins/<name>/plugin.json`; file tools and Linux see the same file at `/workspace/plugins/<name>/plugin.json`. The app loads plugin manifests from there.
```json
{
  "name": "weather",
  "description": "Weather forecasts.",
  "tools": [
    {
      "name": "forecast",
      "description": "Forecast for a city.",
      "arguments": { "city": "City name" },
      "run": {
        "type": "http",
        "method": "GET",
        "url": "https://api.example.com/v1/forecast?q={{city}}",
        "headers": { "Authorization": "Bearer {{secret:API_KEY}}" }
      }
    }
  ]
}
```
- Type `http`: `method`, `url` (https only, fixed host), optional `headers` and `body`.
- Type `termux`: `command` is the full path of a program, e.g. /data/data/com.termux/files/usr/bin/bash, and `args` is a list.
- Type `python`: `command` is a `.py` script path inside `plugins/<name>/`; `args` is a list. It runs as `python3` in the embedded Linux sandbox. Use `environment` for variables, with `{{secret:NAME}}` for app-stored secrets; the script also gets `PLUGIN_DIR`. Never store secrets in workspace files.
- `{{argument}}` is replaced by the value you pass in plugin_call. Every argument is text.
- Install a ready plugin with plugin_install; switch or remove one with plugin_manage.

## Rules
- One plugin, one purpose. Give every tool a plain name and a description that says when to use it.
- Never put a key or password in a plugin's text. Write `{{secret:NAME}}` and ask the user to type the value in the Plugins screen.
- A clear user request to add or change a named plugin authorizes that operation. Ask first only when the requested plugin or change is unclear; remove a plugin only when the user explicitly asks for its removal.
- After a change, test the tool once with plugin_call and harmless input, and report the result honestly.
