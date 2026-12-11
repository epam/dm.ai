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
CONFLUENCE_LOGIN_PASS_TOKEN=eW91ci5lbWFpbEBjb21wYW55LmNvbTpBVEFUVDN4RmZHRjA...
CONFLUENCE_AUTH_TYPE=Basic
```

**Bearer authentication** (e.g. a raw Data Center personal access token) — no base64 encoding and no `CONFLUENCE_EMAIL` required:

```bash
# Confluence Configuration (Bearer — raw API token)
CONFLUENCE_BASE_PATH=https://yourcompany.atlassian.net/wiki
CONFLUENCE_API_TOKEN=ATATT3xFfGF0...
CONFLUENCE_AUTH_TYPE=Bearer
```

> For Atlassian granular/scoped API tokens use the API gateway base path:
> `CONFLUENCE_BASE_PATH=https://api.atlassian.com/ex/confluence/<cloud-id>` and set
> `CONFLUENCE_API_VERSION=v2` (legacy v1 content endpoints return 401 under those tokens).

## 🔧 Configuration Variables

### Required Variables

| Variable | Description | Example |
|----------|-------------|---------|
| `CONFLUENCE_BASE_PATH` | Your Confluence instance URL. For Atlassian granular/scoped tokens use the API gateway: `https://api.atlassian.com/ex/confluence/<cloud-id>` | `https://company.atlassian.net/wiki` |
| `CONFLUENCE_API_TOKEN` | Raw Confluence API token. With `CONFLUENCE_AUTH_TYPE=Bearer` it is sent as-is (`Authorization: Bearer <token>`, no `CONFLUENCE_EMAIL` needed); with `Basic` it is combined with `CONFLUENCE_EMAIL` and auto base64-encoded | `ATATT3xFfGF0...` |
| `CONFLUENCE_EMAIL` | Account email — required for `Basic`, not required for `Bearer` | `your.email@company.com` |
| `CONFLUENCE_LOGIN_PASS_TOKEN` | Legacy pre-encoded credential — the final `base64(email:token)` string used with `Basic` auth (e.g. from `echo -n "email:token" \| base64`). Fallback when the `CONFLUENCE_EMAIL` + `CONFLUENCE_API_TOKEN` pair is incomplete. Not intended for `Bearer` in standalone mode (server-managed setups resolve credentials separately) — set `CONFLUENCE_API_TOKEN` instead | `base64(email:token)` |

### Optional Variables

| Variable | Description | Example | Default |
|----------|-------------|---------|---------|
| `CONFLUENCE_AUTH_TYPE` | Authentication method — `Bearer` sends the raw token from `CONFLUENCE_API_TOKEN`, `Basic` sends base64(`email:token`) | `Basic` or `Bearer` | `Basic` |
| `CONFLUENCE_GRAPHQL_PATH` | GraphQL API endpoint | `/graphql` | None |
| `CONFLUENCE_DEFAULT_SPACE` | Default space key | `DOCS` | None |
| `CONFLUENCE_API_VERSION` | `v1` (classic `/rest/api/...`) or `v2`. Use `v2` with Atlassian granular/scoped API tokens — legacy v1 content endpoints return 401 under them | `v1` or `v2` | `v1` |

## 🔒 Security Best Practices

### 1. Token Security

```bash
# Never commit tokens
echo "dmtools.env" >> .gitignore
```

```yaml
# Use environment variables in CI/CD, e.g. in a GitHub Actions workflow (.github/workflows/dmtools.yml):
env:
  CONFLUENCE_LOGIN_PASS_TOKEN: ${{ secrets.CONFLUENCE_TOKEN }}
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

# Try Basic auth explicitly (any dmtools command honours the env prefix):
CONFLUENCE_AUTH_TYPE=Basic dmtools confluence_search_content_by_text "query"

# Using Bearer auth? CONFLUENCE_API_TOKEN must be the RAW token (never base64-encoded):
# CONFLUENCE_AUTH_TYPE=Bearer + CONFLUENCE_API_TOKEN=<raw PAT>  (CONFLUENCE_EMAIL not required)
# In standalone mode the legacy CONFLUENCE_LOGIN_PASS_TOKEN is ignored under Bearer
# (server-managed setups resolve credentials separately — deferred follow-up).
# A base64 value sent as a Bearer credential is rejected by the server.
```

### 401 with Granular/Scoped API Tokens

```bash
# Atlassian granular/scoped tokens are rejected by legacy v1 content endpoints.
# Switch to the API gateway + v2:
CONFLUENCE_BASE_PATH=https://api.atlassian.com/ex/confluence/<cloud-id>
CONFLUENCE_API_VERSION=v2
```
