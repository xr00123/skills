---
name: dm-readonly
description: Connect to a Dameng database from a project's generator.properties and safely inspect tables or read a limited number of rows. Use when Codex needs to test a DM connection, list tables, inspect columns, or read test data without allowing arbitrary SQL or database writes.
---

# Dameng read-only access

Use `scripts/dm-readonly.sh` for every database operation. Never print connection properties or secrets.

## Workflow

1. Run from the target project or pass `--project <project-root>`.
2. Start with `check`, then use `list-tables`, `describe`, or `read`.
3. Parse the JSON response.
4. If `status` is `needs_input`, ask only for fields named in `missing`. Pass temporary values through `DM_DB_URL`, `DM_DB_USERNAME`, `DM_DB_PASSWORD`, `DM_JDBC_DRIVER`, and `DM_JDBC_JAR`; do not save secrets unless the user explicitly requests it.
5. If multiple `generator.properties` or driver JAR files are returned in `candidates`, ask the user to choose one and retry with `--config` or `--driver-jar`.

## Commands

```bash
scripts/dm-readonly.sh --project "$PWD" check
scripts/dm-readonly.sh --project "$PWD" list-tables --schema WMS --limit 100
scripts/dm-readonly.sh --project "$PWD" describe --schema WMS --table WMS_ORDER
scripts/dm-readonly.sh --project "$PWD" read --schema WMS --table WMS_ORDER --columns ID,ORDER_NO,STATUS --filter STATUS=NEW --limit 20
```

Repeat `--filter COLUMN=VALUE` for multiple equality filters. The tool does not accept arbitrary SQL. Keep `--limit` at or below 100.

## Safety

- Require a database account whose DM permissions contain only the necessary `SELECT` grants. JDBC read-only mode is defense in depth, not the security boundary.
- Use this only with development or test databases unless the user explicitly authorizes a production read.
- Do not expose passwords, full connection strings, or sensitive row data in chat.
- Do not modify this tool to support INSERT, UPDATE, DELETE, DDL, procedures, or free-form SQL as part of a read task.
