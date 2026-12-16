# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

---

# context-mode — MANDATORY routing rules

You have context-mode MCP tools available. These rules are NOT optional — they protect your context window from flooding. A single unrouted command can dump 56 KB into context and waste the entire session.

## BLOCKED commands — do NOT attempt these

### curl / wget — BLOCKED
Any Bash command containing `curl` or `wget` is intercepted and replaced with an error message. Do NOT retry.
Instead use:
- `ctx_fetch_and_index(url, source)` to fetch and index web pages
- `ctx_execute(language: "javascript", code: "const r = await fetch(...)")` to run HTTP calls in sandbox

### Inline HTTP — BLOCKED
Any Bash command containing `fetch('http`, `requests.get(`, `requests.post(`, `http.get(`, or `http.request(` is intercepted and replaced with an error message. Do NOT retry with Bash.
Instead use:
- `ctx_execute(language, code)` to run HTTP calls in sandbox — only stdout enters context

### WebFetch — BLOCKED
WebFetch calls are denied entirely. The URL is extracted and you are told to use `ctx_fetch_and_index` instead.
Instead use:
- `ctx_fetch_and_index(url, source)` then `ctx_search(queries)` to query the indexed content

## REDIRECTED tools — use sandbox equivalents

### Bash (>20 lines output)
Bash is ONLY for: `git`, `mkdir`, `rm`, `mv`, `cd`, `ls`, `npm install`, `pip install`, and other short-output commands.
For everything else, use:
- `ctx_batch_execute(commands, queries)` — run multiple commands + search in ONE call
- `ctx_execute(language: "shell", code: "...")` — run in sandbox, only stdout enters context

### Read (for analysis)
If you are reading a file to **Edit** it → Read is correct (Edit needs content in context).
If you are reading to **analyze, explore, or summarize** → use `ctx_execute_file(path, language, code)` instead. Only your printed summary enters context. The raw file content stays in the sandbox.

### Grep (large results)
Grep results can flood context. Use `ctx_execute(language: "shell", code: "grep ...")` to run searches in sandbox. Only your printed summary enters context.

## Tool selection hierarchy

1. **GATHER**: `ctx_batch_execute(commands, queries)` — Primary tool. Runs all commands, auto-indexes output, returns search results. ONE call replaces 30+ individual calls.
2. **FOLLOW-UP**: `ctx_search(queries: ["q1", "q2", ...])` — Query indexed content. Pass ALL questions as array in ONE call.
3. **PROCESSING**: `ctx_execute(language, code)` | `ctx_execute_file(path, language, code)` — Sandbox execution. Only stdout enters context.
4. **WEB**: `ctx_fetch_and_index(url, source)` then `ctx_search(queries)` — Fetch, chunk, index, query. Raw HTML never enters context.
5. **INDEX**: `ctx_index(content, source)` — Store content in FTS5 knowledge base for later search.

## Subagent routing

When spawning subagents (Agent/Task tool), the routing block is automatically injected into their prompt. Bash-type subagents are upgraded to general-purpose so they have access to MCP tools. You do NOT need to manually instruct subagents about context-mode.

## Output constraints

- Keep responses under 500 words.
- Write artifacts (code, configs, PRDs) to FILES — never return them as inline text. Return only: file path + 1-line description.
- When indexing content, use descriptive source labels so others can `ctx_search(source: "label")` later.

## ctx commands

| Command | Action |
|---------|--------|
| `ctx stats` | Call the `ctx_stats` MCP tool and display the full output verbatim |
| `ctx doctor` | Call the `ctx_doctor` MCP tool, run the returned shell command, display as checklist |
| `ctx upgrade` | Call the `ctx_upgrade` MCP tool, run the returned shell command, display as checklist |

---

# Project: BankPlus-Ender

A Paper Minecraft plugin (Java 21, Paper API 1.21.4) providing a bank system with multiple banks, interest, loans, and multi-server support.

## Build

```bash
./gradlew shadowJar
```

Output: `build/libs/BankPlus-*.jar` (fat JAR with shaded dependencies). No test suite exists.

## Architecture

### Entry Point & Lifecycle
`BankPlus.java` is the main plugin class. On enable it calls `BPData` to load configs, register listeners, and initialize storage. It requires **Vault** + an economy plugin; **PlaceholderAPI** is optional.

### Storage Layer (`sql/`, `managers/`)
Three storage backends share a common interface:
- **File** (default): per-player YAML files in `playerdata/`
- **MySQL**: via HikariCP connection pool (`BPSQL.java`)
- **Multi-instance**: MySQL + Redis pub/sub for cross-server balance sync

Data migration: `/bankplus transferData filesToDatabase`

### Player & Bank Model
- `BPPlayer` — holds a player's balances across all banks; loaded into `PlayerRegistry` on join
- `Bank` — defined in `multiple_banks.yml`; has tiers/upgrades, interest settings, GUI config
- `BankRegistry` — holds all loaded `Bank` instances

### Transaction Flow
1. Command or GUI click triggers a transaction util in `economy/EconomyUtils`
2. `BPPreTransactionEvent` fires (cancelable by other plugins)
3. Balance is modified; Vault economy is updated
4. `BPAfterTransactionEvent` fires
5. If MySQL mode, change is written via `BPSQL`; if multi-instance, Redis publishes the update

### Command System
- `BPCmdRegistry` maps command names → `BPCommand` subclasses
- `BPCmdExecution` is the registered Bukkit executor/tab-completer
- Each command class handles permission checks and argument parsing internally

### Interest System (`interest/`)
`BPInterest` runs on a configurable scheduler. Supports different rates for online vs offline players. In multi-instance mode, interest distribution is coordinated through Redis to avoid double-application.

### GUI System (`bankSystem/BankGui`)
GUIs are built from YAML configs per bank. Supports custom model data items and player head textures. `BankClickListener` (five priority variants registered based on config) handles slot interactions; deposits/withdrawals via chat use `PlayerChatListener`.

### Key Config Files (`src/main/resources/`)
| File | Purpose |
|------|---------|
| `config.yml` | MySQL, Redis, multi-instance, general settings |
| `multiple_banks.yml` | Bank definitions (tiers, interest, GUI layout) |
| `messages.yml` | All user-facing messages |
| `bankplus_main_gui_base_file.yml` | Default GUI template |

## Dependencies (shaded into JAR)
HikariCP, Caffeine (cache), Jedis (Redis) — all relocated under `me.pulsi_.bankplus.libs.*` to avoid classpath conflicts.
