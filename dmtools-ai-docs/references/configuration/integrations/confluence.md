# Confluence Configuration Guide

## 🎯 Overview

DMtools integrates with Confluence for documentation lookup and page management. Authentication supports two methods: **Basic** (Atlassian Cloud email + API token) and **Bearer** (raw API token, e.g. a Data Center personal access token).

If you only need a focused AI assistant package, see [../../installation/README.md#install-only-the-skills-you-need](../../installation/README.md#install-only-the-skills-you-need).

## 🔑 API Token Generation

### Step 1: Create Atlassian API Token

1. Go to [Atlassian Account Settings](https://id.atlassian.com/manage-profile/security/api-tokens)
2. Click **"Create API token"**
3. Give it a descriptive name: "DMtools Integration"
4. Copy the token immediately (shown only once)

### Step 2: Encode Credentials (Basic authentication only)

> Skip this step for **Bearer** authentication — the token is used as-is, no encoding needed.

```bash
# Format: email:token
echo -n "your.email@company.com:ATATT3xFfGF0..." | base64

# Example output:
# eW91ci5lbWFpbEBjb21wYW55LmNvbTpBVEFUVDN4RmZHRjA...
```

### Step 3: Configure DMtools

Add to your `dmtools.env`:

```bash
# Confluence Configuration (Basic — Atlassian Cloud email + API token)
CONFLUENCE_BASE_PATH=https://yourcompany.atlassian.net/wiki
CONFLUENCE_EMAIL=your.email@company.com
CONFLUENCE_API_TOKEN=ATATT3xFfGF0...
CONFLUENCE_AUTH_TYPE=Basic
# or legacy: CONFLUENCE_LOGIN_PASS_TOKEN=<base64(email:token)>
```

**Bearer authentication** — no base64 encoding and no `CONFLUENCE_EMAIL` required.

*Data Center personal access token* (created in your Confluence DC **Personal Access Tokens** settings — not on id.atlassian.com):

```bash
# Confluence Configuration (Bearer — DC personal access token)
CONFLUENCE_BASE_PATH=https://confluence.mycompany.com
CONFLUENCE_API_TOKEN=<personal-access-token>
CONFLUENCE_AUTH_TYPE=Bearer
```

*Atlassian granular/scoped API token* via the API gateway (page reads only — see `CONFLUENCE_API_VERSION` below for the search limitation):

```bash
# Confluence Configuration (Bearer — granular/scoped token via gateway)
CONFLUENCE_BASE_PATH=https://api.atlassian.com/ex/confluence/<cloud-id>
CONFLUENCE_API_TOKEN=<granular-token>
CONFLUENCE_AUTH_TYPE=Bearer
CONFLUENCE_API_VERSION=v2
```

## 🔧 Configuration Variables

### Required Variables

| Variable | Description | Example |
|----------|-------------|---------|
| `CONFLUENCE_BASE_PATH` | Your Confluence instance URL. For Atlassian granular/scoped tokens use the API gateway: `https://api.atlassian.com/ex/confluence/<cloud-id>` | `https://company.atlassian.net/wiki` |
| `CONFLUENCE_API_TOKEN` | Raw Confluence API token. With `CONFLUENCE_AUTH_TYPE=Bearer` it is sent as-is (`Authorization: Bearer <token>`, no `CONFLUENCE_EMAIL` needed); with `Basic` it is combined with `CONFLUENCE_EMAIL` and auto base64-encoded | `ATATT3xFfGF0...` |
| `CONFLUENCE_EMAIL` | Account email — required for `Basic`, not required for `Bearer` | `your.email@company.com` |
| `CONFLUENCE_LOGIN_PASS_TOKEN` | Legacy pre-encoded credential — the final `base64(email:token)` string used with `Basic` auth (e.g. from `echo -n "email:token" \| base64`). Fallback when the `CONFLUENCE_EMAIL` + `CONFLUENCE_API_TOKEN` pair is incomplete. Under `Bearer`, `CONFLUENCE_LOGIN_PASS_TOKEN` is ignored — set `CONFLUENCE_API_TOKEN` | `base64(email:token)` |

### Optional Variables

| Variable | Description | Example | Default |
|----------|-------------|---------|---------|
| `CONFLUENCE_AUTH_TYPE` | Authentication method — `Bearer` sends the raw token from `CONFLUENCE_API_TOKEN`, `Basic` sends base64(`email:token`) | `Basic` or `Bearer` | `Basic` |
| `CONFLUENCE_GRAPHQL_PATH` | GraphQL API endpoint root — the client appends `/graphql` to this value (e.g. the Atlassian gateway root, used to route search over GraphQL for scoped tokens) | `https://api.atlassian.com/graphql` | None |
| `CONFLUENCE_DEFAULT_SPACE` | Default space key | `DOCS` | None |
| `CONFLUENCE_API_VERSION` | `v1` (classic `/rest/api/...`) or `v2`. Use `v2` with Atlassian granular/scoped API tokens for page reads (`confluence_content_by_id`, title lookup, attachments). **Limitation:** CQL search (`confluence_search_content_by_text`) and user-profile endpoints still use the v1 REST API and return 401 under scoped tokens (tracked in [#592](https://github.com/epam/dm.ai/issues/592)); set `CONFLUENCE_GRAPHQL_PATH` to route search over GraphQL | `v1` or `v2` | `v1` |

## ✅ Testing Your Configuration

Run the built-in connectivity check:

```bash
dmtools confluence_test
```

`confluence_test` verifies authentication and reports which endpoints your token can reach — under scoped tokens the primary check may return 401 (see Troubleshooting below).

For the full list of Confluence tools, see [../../mcp-tools/confluence-tools.md](../../mcp-tools/confluence-tools.md).

## 🔒 Security Best Practices

### 1. Token Security

```bash
# Never commit tokens
echo "dmtools.env" >> .gitignore
```

```yaml
# Use environment variables in CI/CD, e.g. in a GitHub Actions workflow (.github/workflows/dmtools.yml):
env:
  CONFLUENCE_EMAIL: ${{ secrets.CONFLUENCE_EMAIL }}
  CONFLUENCE_API_TOKEN: ${{ secrets.CONFLUENCE_TOKEN }}
```

### 2. Restrict Token Permissions

In Atlassian admin:
1. Create service account: `dmtools@company.com`
2. Grant minimal permissions:
   - Read spaces and pages
   - Create/edit pages (if needed)
   - Add comments (if needed)

### 3. Rotate Tokens Regularly

```bash
# Every 90 days:
# 1. Generate new token in Atlassian
# 2. Encode new credentials (Basic only)
echo -n "email:new_token" | base64
# 3. Update dmtools.env
# 4. Test connection
# 5. Revoke old token in Atlassian
```

## 🐛 Troubleshooting

### Authentication Failed

```bash
# Error: 401 Unauthorized

# Check encoding (Basic only):
echo -n "your.email@company.com:token" | base64
# Make sure no newline at the end

# Try Basic auth explicitly:
CONFLUENCE_AUTH_TYPE=Basic dmtools confluence_search_content_by_text "query"

# Using Bearer auth? CONFLUENCE_API_TOKEN must be the RAW token (never base64-encoded):
# CONFLUENCE_AUTH_TYPE=Bearer + CONFLUENCE_API_TOKEN=<raw PAT>  (CONFLUENCE_EMAIL not required)
# Under Bearer, CONFLUENCE_LOGIN_PASS_TOKEN is ignored — set CONFLUENCE_API_TOKEN.
# A base64 value sent as a Bearer credential is rejected by the server.
```

### 401 with Granular/Scoped API Tokens

```bash
# Atlassian granular/scoped tokens are rejected by classic v1 content endpoints.
# Switch to the API gateway + v2, and send the token as Bearer:
CONFLUENCE_BASE_PATH=https://api.atlassian.com/ex/confluence/<cloud-id>
CONFLUENCE_API_TOKEN=<granular-token>
CONFLUENCE_AUTH_TYPE=Bearer
CONFLUENCE_API_VERSION=v2

# v2 covers page reads (confluence_content_by_id, title lookup, attachments).
# CQL search (confluence_search_content_by_text) and user-profile endpoints still
# use the v1 REST API and return 401 under scoped tokens (tracked in #592).
# Set CONFLUENCE_GRAPHQL_PATH=https://api.atlassian.com/graphql to route search over GraphQL.
```
