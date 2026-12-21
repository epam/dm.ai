# DMtools Configuration Guide

## 📋 Configuration Overview

DMtools uses a hierarchical configuration system with multiple sources. Configuration is loaded in priority order (highest to lowest):

1. **Environment Variables** - Set in your shell or system
2. **dmtools.env** - Local configuration file (current directory)
3. **dmtools-local.env** - User-specific configuration
4. **application.properties** - Server configuration (Spring Boot)

## 🔧 Configuration Methods

### Method 1: Environment Variables (Recommended for CI/CD)

```bash
# Export in your shell
export JIRA_BASE_PATH=https://company.atlassian.net
export JIRA_LOGIN_PASS_TOKEN=$(echo -n "email@company.com:token" | base64)
export GEMINI_API_KEY=your-api-key

# Run DMtools
dmtools list
```

### Method 2: dmtools.env File (Recommended for Development)

Create a `dmtools.env` file in your project directory:

```bash
# dmtools.env
JIRA_BASE_PATH=https://jira.mycompany.com  # Data Center URL — Atlassian Cloud does not accept raw Bearer tokens (use Basic there)
JIRA_API_TOKEN=your-raw-data-center-pat
JIRA_AUTH_TYPE=Bearer

# AI Provider (choose one)
GEMINI_API_KEY=your-gemini-api-key
#OPEN_AI_API_KEY=sk-...
#DIAL_API_KEY=...

# Azure DevOps
ADO_BASE_PATH=https://dev.azure.com/organization
ADO_PAT=your-personal-access-token
ADO_PROJECT=YourProject

# GitHub
SOURCE_GITHUB_TOKEN=ghp_...
SOURCE_REPO_PATH=/path/to/local/repo

# Figma
FIGMA_ACCESS_TOKEN=your-figma-token
```

### Method 3: dmtools-local.env (User-specific)

For personal settings that shouldn't be committed:

```bash
# ~/.dmtools/dmtools-local.env
# Personal tokens and keys
JIRA_LOGIN_PASS_TOKEN=<base64(email:api_token)>  # legacy Basic fallback; under Bearer set JIRA_API_TOKEN instead
GEMINI_API_KEY=your_personal_key
```

## 🔑 Essential Configuration Variables

### Core Settings

| Variable | Description | Required | Example |
|----------|-------------|----------|---------|
| `PROMPT_CHUNK_TOKEN_LIMIT` | Max tokens per AI prompt chunk | No | `4000` |
| `PROMPT_CHUNK_MAX_SINGLE_FILE_SIZE_MB` | Max file size for context | No | `4` |
| `DMTOOLS_DEBUG` | Enable debug logging | No | `true` |

### CLI Logging and Transcripts

When DMTools runs in normal CLI mode, most Java-side logging is suppressed to keep output clean. Use these variables to control CLI command output visibility and persistence.

| Variable | Description | Required | Example |
|----------|-------------|----------|---------|
| `DMTOOLS_CLI_LOG_FILTER` | Comma-separated substrings; matching CLI commands tee output to console and file | No | `run-agent,cursor-agent` |
| `DMTOOLS_CLI_LOG_DIR` | Directory for full CLI output transcripts | No | `.dmtools-logs/cli` |
| `DMTOOLS_JS_LOG_TOOL_CALLS` | Verbose logging of JS/MCP tool calls and args | No | `true` |

#### Selective CLI output with `DMTOOLS_CLI_LOG_FILTER`

Use this variable to make specific long-running CLI commands visible without enabling all debug logging.

```bash
# Tee run-agent.sh output to console and file
DMTOOLS_CLI_LOG_FILTER=run-agent ./dmtools.sh run agents/story_development.json

# Match multiple command patterns
DMTOOLS_CLI_LOG_FILTER=run-agent,cursor-agent,dmtools run ./dmtools.sh run agents/pr_review.json
```

How it works:
- Matching is case-insensitive and ignores surrounding whitespace.
- When a command matches, every line of its output is printed to the console even if `log4j2-cli.xml` would otherwise suppress logs.
- The same output is also written to a timestamped transcript file under `DMTOOLS_CLI_LOG_DIR` (default: `.dmtools-logs/cli`).
- In `--debug` mode the console output is already visible, so the filter only avoids duplication there; the transcript file is still written.

This covers commands executed both as Teammate `cliCommands` and via the `cli_execute_command` MCP tool from JavaScript actions.

### Integration Credentials

| Integration | Required Variables | Optional Variables |
|-------------|-------------------|-------------------|
| **Jira** | `JIRA_BASE_PATH` + `JIRA_EMAIL`, `JIRA_API_TOKEN` (Basic) · or raw `JIRA_API_TOKEN` (Bearer/DC) · legacy: `JIRA_LOGIN_PASS_TOKEN` | `JIRA_AUTH_TYPE` (default `Basic`), `JIRA_FIELDS_MAPPING` |
| **Azure DevOps** | `ADO_BASE_PATH`, `ADO_PAT`, `ADO_PROJECT` | `ADO_AREA_PATH`, `ADO_ITERATION_PATH` |
| **Figma** | `FIGMA_ACCESS_TOKEN` | `FIGMA_FILE_KEY` |
| **Confluence** | `CONFLUENCE_BASE_PATH`, `CONFLUENCE_LOGIN_PASS_TOKEN` | `CONFLUENCE_DEFAULT_SPACE`, `CONFLUENCE_GRAPHQL_PATH`, `CONFLUENCE_API_VERSION` |
| **Teams** | `TEAMS_TENANT_ID`, `TEAMS_CLIENT_ID`, `TEAMS_CLIENT_SECRET` | `TEAMS_CHANNEL_ID`, `TEAMS_REFRESH_TOKEN` |
| **GitHub** | `SOURCE_GITHUB_TOKEN` | `SOURCE_REPO_PATH`, `SOURCE_ORG` |
| **GitLab** | `GITLAB_TOKEN` | `GITLAB_BASE_PATH`, `GITLAB_WORKSPACE`, `GITLAB_REPOSITORY`, `DEFAULT_TRACKER=gitlab` |

### AI Provider Configuration

Configure at least one AI provider:

| Provider | Required Variables | Optional Variables | Notes |
|----------|-------------------|-------------------|-------|
| **Gemini** | `GEMINI_API_KEY` | `GEMINI_MODEL` | Free tier available |
| **OpenAI** | `OPEN_AI_API_KEY` | `OPEN_AI_MODEL`, `OPEN_AI_ORG_ID` | GPT-4o, GPT-4-turbo |
| **Claude (Bedrock)** | `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY` | `AWS_REGION`, `BEDROCK_MODEL` | Via AWS |
| **DIAL** | `DIAL_API_KEY`, `DIAL_URL` | `DIAL_MODEL` | Enterprise gateway |
| **Ollama** | `OLLAMA_BASE_URL` | `OLLAMA_MODEL` | Local models |

#### OpenAI-compatible servers (llama.cpp, vLLM, LM Studio)

Use the OpenAI client with `DEFAULT_LLM=openai`. `OPENAI_EXTRA_BODY` is a single-line JSON object whose fields are merged into every chat request, for parameters the OpenAI API lacks. It overrides `temperature` and the max-tokens field but never `model` or `messages`; invalid JSON fails at startup.

```bash
DEFAULT_LLM=openai
OPENAI_BASE_PATH=http://llm-server.local/v1/chat/completions
OPENAI_API_KEY=not-used            # required by DMTools even if the server ignores it
OPENAI_MODEL=your-model-id
OPENAI_TEMPERATURE=1.0
OPENAI_MAX_TOKENS=32768
OPENAI_MAX_TOKENS_PARAM_NAME=max_tokens
OPENAI_EXTRA_BODY={"top_p":0.95,"top_k":20,"min_p":0.0,"chat_template_kwargs":{"enable_thinking":true}}
```

## 📝 Configuration File Examples

### Minimal Configuration (Jira + Gemini)

```bash
# dmtools.env - Minimal setup
JIRA_BASE_PATH=https://mycompany.atlassian.net
JIRA_LOGIN_PASS_TOKEN=<your-base64-encoded-email:api-token>
GEMINI_API_KEY=YOUR_GEMINI_API_KEY_HERE
```

### Full Development Configuration

```bash
# dmtools.env - Complete development setup
# Jira Configuration
JIRA_BASE_PATH=https://jira.mycompany.com  # Data Center URL — Atlassian Cloud does not accept raw Bearer tokens (use Basic there)
JIRA_API_TOKEN=YOUR_RAW_DATA_CENTER_PAT
JIRA_AUTH_TYPE=Bearer
JIRA_FIELDS_MAPPING=customfield_10001:StoryPoints,customfield_10002:Epic

# Azure DevOps
ADO_BASE_PATH=https://dev.azure.com/myorg
ADO_PAT=YOUR_ADO_PERSONAL_ACCESS_TOKEN
ADO_PROJECT=MyProject
ADO_AREA_PATH=MyProject\\Backend
ADO_ITERATION_PATH=MyProject\\Sprint 23

# AI Providers (multiple configured, runtime selection)
GEMINI_API_KEY=YOUR_GEMINI_API_KEY_HERE
GEMINI_MODEL=gemini-2.0-flash
OPEN_AI_API_KEY=YOUR_OPENAI_API_KEY_HERE
OPEN_AI_MODEL=gpt-4o

# Source Control
SOURCE_GITHUB_TOKEN=YOUR_GITHUB_TOKEN_HERE
SOURCE_REPO_PATH=/Users/me/projects/myapp
SOURCE_ORG=mycompany

# Figma
FIGMA_ACCESS_TOKEN=YOUR_FIGMA_ACCESS_TOKEN_HERE
FIGMA_FILE_KEY=ABC123XYZ

# Confluence
CONFLUENCE_BASE_PATH=https://mycompany.atlassian.net/wiki
CONFLUENCE_LOGIN_PASS_TOKEN=<your-base64-encoded-email:api-token>
CONFLUENCE_DEFAULT_SPACE=DOCS
# Use v2 REST API (required for Atlassian granular/scoped API tokens; legacy v1
# content endpoints 401 under them). Default: v1 (classic /rest/api/...).
# CONFLUENCE_API_VERSION=v2

# Performance Tuning
PROMPT_CHUNK_TOKEN_LIMIT=4000
PROMPT_CHUNK_MAX_SINGLE_FILE_SIZE_MB=4
```

### CI/CD Configuration

```yaml
# .github/workflows/dmtools.yml
env:
  JIRA_BASE_PATH: ${{ vars.JIRA_BASE_PATH }}
  JIRA_EMAIL: ${{ secrets.JIRA_EMAIL }}
  JIRA_API_TOKEN: ${{ secrets.JIRA_TOKEN }}  # raw token (Bearer: DC PAT / OAuth; Basic: combined with JIRA_EMAIL)
  JIRA_AUTH_TYPE: ${{ vars.JIRA_AUTH_TYPE }}
  GEMINI_API_KEY: ${{ secrets.GEMINI_API_KEY }}
```

## 🔐 Security Best Practices

### 1. Never Commit Credentials

```bash
# .gitignore
dmtools.env
dmtools-local.env
*.env
.env*
```

### 2. Encode Jira credentials correctly (Basic only)

```bash
# Basic: encode email:api_token (encoding is not security — it is the required credential format)
echo -n "email@company.com:api_token" | base64
# Output: <your-base64-encoded-email:api-token>

# Set in configuration (legacy var)
JIRA_LOGIN_PASS_TOKEN=<your-base64-encoded-email:api-token>

# Bearer (Data Center): no encoding — put the raw PAT in JIRA_API_TOKEN with JIRA_AUTH_TYPE=Bearer
```

### 3. Rotate Tokens Regularly

- API tokens should be rotated every 90 days
- Use separate tokens for dev/staging/production
- Revoke unused tokens immediately

### 4. Use Environment-Specific Files

```bash
dmtools.env.development
dmtools.env.staging
dmtools.env.production
```

### 5. Secure Storage Options

For production environments, consider:
- AWS Secrets Manager
- HashiCorp Vault
- Azure Key Vault
- Kubernetes Secrets

## 🧪 Testing Configuration

### Verify Jira Connection

```bash
# Test Jira access
dmtools jira_get_ticket PROJ-123

# Search tickets
dmtools jira_search_by_jql "project = PROJ AND status = Open"
```

### Verify AI Provider

```bash
# Test Gemini
dmtools gemini_ai_chat "Hello, are you working?"

# Test OpenAI
dmtools openai_ai_chat "Hello, are you working?"
```

### Verify Azure DevOps

```bash
# Get work item
dmtools ado_get_work_item 12345

# List iterations
dmtools ado_get_iterations
```

### List All Configured Tools

```bash
# Show all available MCP tools
dmtools list

# Should display 67+ tools if all integrations are configured
```

## 🔄 Configuration Precedence Examples

```bash
# Scenario 1: Environment variable overrides file
export GEMINI_API_KEY=env-key
# dmtools.env contains: GEMINI_API_KEY=file-key
# Result: env-key is used

# Scenario 2: dmtools.env overrides dmtools-local.env
# dmtools.env: JIRA_BASE_PATH=https://prod.atlassian.net
# dmtools-local.env: JIRA_BASE_PATH=https://dev.atlassian.net
# Result: https://prod.atlassian.net is used

# Scenario 3: Check active configuration
dmtools --show-config  # Shows resolved configuration
```

## 📊 Configuration for Different Workflows

### Test Case Generation Setup

```bash
# Required for test generation
JIRA_BASE_PATH=https://company.atlassian.net
JIRA_LOGIN_PASS_TOKEN=...
GEMINI_API_KEY=...  # Or other AI provider

# Optional for enhanced features
XRAY_CLIENT_ID=...  # For Xray integration
CONFLUENCE_BASE_PATH=...  # For documentation
```

### Code Generation Setup

```bash
# Required
SOURCE_GITHUB_TOKEN=...
SOURCE_REPO_PATH=/path/to/repo
OPEN_AI_API_KEY=...  # GPT-4 recommended for code

# Optional
SONAR_TOKEN=...  # For code quality checks
```

### Documentation Generation Setup

```bash
# Required
CONFLUENCE_BASE_PATH=...
CONFLUENCE_LOGIN_PASS_TOKEN=...
CONFLUENCE_SPACE_KEY=DOCS

# AI provider for content generation
GEMINI_API_KEY=...
```

### Private Agent Pack Registry Setup (`<agent>@latest`)

```bash
# Private GitHub Releases (no local HTTP server or gh release download needed)
DMTOOLS_PACK_REGISTRY=https://github.com/your-org/your-private-agents/releases/latest/download
# Or shorthand: DMTOOLS_PACK_REGISTRY=github://your-org/your-private-agents
DMTOOLS_PACK_REGISTRY_TOKEN=ghp_...  # Falls back to SOURCE_GITHUB_TOKEN / GH_TOKEN / GITHUB_TOKEN for GitHub URLs

# Private Artifactory / JFrog / GitLab Package Registry
# DMTOOLS_PACK_REGISTRY=https://artifactory.yourcompany.example/artifactory/agent-packs
# DMTOOLS_PACK_REGISTRY_AUTH_SCHEME=Bearer   # Default: Bearer (use raw/none to send token as-is)
# DMTOOLS_PACK_REGISTRY_HEADERS={"X-JFrog-Art-Api":"...","Custom-Header":"..."}
```

## 🚀 Next Steps

1. **Choose your integrations** - Start with Jira and one AI provider
2. **Create dmtools.env** - Copy examples above and add your credentials
3. **Test connections** - Run test commands to verify setup
4. **Explore specific guides**:
   - [Jira Configuration](integrations/jira.md)
   - [Gemini AI Setup](ai-providers/gemini.md)
   - [Azure DevOps Setup](integrations/ado.md)
   - [CLI Output Formats](cli-output-formats.md)

## 🆘 Troubleshooting

Common configuration issues:

| Issue | Solution |
|-------|----------|
| "Authentication failed" | Jira: Basic needs base64(email:token); Bearer needs the raw token — switching to Basic requires JIRA_EMAIL + JIRA_API_TOKEN |
| "API rate limit" | Add delays or use different API keys |
| "Connection refused" | Verify BASE_PATH URLs and network access |
| "Invalid API key" | Regenerate token from provider dashboard |

---

*Need help? Check integration-specific guides or report issues at [github.com/epam/dm.ai/issues](https://github.com/epam/dm.ai/issues)*
