// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2024 EPAM Systems, Inc.

package com.github.istin.dmtools.common.utils;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Collectors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class PropertyReader {

  private static final Logger logger = LogManager.getLogger(PropertyReader.class);

  private static volatile String PATH_TO_CONFIG_FILE = "/config.properties";

  private static final int DEFAULT_AI_RETRY_AMOUNT = 3;
  private static final long DEFAULT_AI_RETRY_DELAY_STEP = 20000L;
  public static final String DEFAULT_JSAI_CLIENT_NAME = "JSAIClientFromProperties";
  private static final String DEFAULT_GEMINI_BASE_PATH = "https://generativelanguage.googleapis.com/v1beta/models";

  private static final Pattern ENV_VAR_PLACEHOLDER_PATTERN =
      Pattern.compile("\\$(?:\\{([A-Za-z_][A-Za-z0-9_]*)\\}|([A-Za-z_][A-Za-z0-9_]*))");

  /** Thread-local overrides applied by per-job envVariables params (highest priority). */
  private static final ThreadLocal<Map<String, String>> THREAD_LOCAL_OVERRIDES = new ThreadLocal<>();

  /**
   * Set per-thread environment variable overrides. Called by JobRunner before executing a job.
   * These overrides take precedence over all other configuration sources.
   */
  public static void setOverrides(Map<String, String> overrides) {
    if (overrides == null) {
      THREAD_LOCAL_OVERRIDES.remove();
    } else {
      THREAD_LOCAL_OVERRIDES.set(resolveEnvVariables(overrides));
    }
  }

  /**
   * Clear per-thread overrides. Always called in a finally block after job execution.
   */
  public static void clearOverrides() {
    THREAD_LOCAL_OVERRIDES.remove();
  }

  /**
   * Get the current per-thread environment variable overrides.
   * Used by CliExecutionHelper to propagate envVariables from JSON config into subprocess env.
   *
   * @return unmodifiable view of current overrides, or empty map if none set
   */
  public static Map<String, String> getOverrides() {
    Map<String, String> overrides = THREAD_LOCAL_OVERRIDES.get();
    return overrides != null ? Collections.unmodifiableMap(overrides) : Collections.emptyMap();
  }

  /**
   * Resolves {@code $VAR_NAME} and {@code ${VAR_NAME}} placeholders in the values of
   * {@code rawOverrides} against other entries in {@code rawOverrides}, {@code config.properties},
   * {@code dmtools.env}, and {@link System#getenv(String)}. Unset variables are preserved as-is.
   */
  public static Map<String, String> resolveEnvVariables(Map<String, String> rawOverrides) {
    return resolveEnvVariables(rawOverrides, null);
  }

  /**
   * Resolves {@code $VAR_NAME} and {@code ${VAR_NAME}} placeholders in the values of
   * {@code rawOverrides}.
   *
   * <p>Resolution order for {@code VAR_NAME}:
   * <ol>
   *   <li>{@code extraEnv} (if provided and contains a non-null value for {@code VAR_NAME})</li>
   *   <li>{@code rawOverrides} (if {@code VAR_NAME} is another key in {@code rawOverrides} != current key, non-recursively)</li>
   *   <li>{@link PropertyReader#getValueIgnoringOverrides(String)} ({@code config.properties} &rarr; {@code dmtools.env} &rarr; {@code System.getenv})</li>
   *   <li>If still {@code null}, the {@code $VAR_NAME} / {@code ${VAR_NAME}} token is preserved unchanged</li>
   * </ol>
   */
  public static Map<String, String> resolveEnvVariables(
      Map<String, String> rawOverrides,
      Map<String, String> extraEnv) {
    if (rawOverrides == null) {
      return null;
    }
    if (rawOverrides.isEmpty()) {
      return Collections.emptyMap();
    }
    PropertyReader baseReader = new PropertyReader();
    Map<String, String> resolved = new LinkedHashMap<>(rawOverrides.size());
    for (Map.Entry<String, String> entry : rawOverrides.entrySet()) {
      String key = entry.getKey();
      String value = entry.getValue();
      resolved.put(key, interpolateValue(key, value, rawOverrides, extraEnv, baseReader));
    }
    return resolved;
  }

  private static String interpolateValue(
      String currentKey,
      String value,
      Map<String, String> rawOverrides,
      Map<String, String> extraEnv,
      PropertyReader baseReader) {
    if (value == null || !value.contains("$")) {
      return value;
    }
    Matcher matcher = ENV_VAR_PLACEHOLDER_PATTERN.matcher(value);
    StringBuilder sb = new StringBuilder();
    while (matcher.find()) {
      String varName = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
      String replacement = lookupPlaceholderValue(varName, currentKey, rawOverrides, extraEnv, baseReader);
      if (replacement != null) {
        matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
      } else {
        matcher.appendReplacement(sb, Matcher.quoteReplacement(matcher.group(0)));
      }
    }
    matcher.appendTail(sb);
    return sb.toString();
  }

  private static String lookupPlaceholderValue(
      String varName,
      String currentKey,
      Map<String, String> rawOverrides,
      Map<String, String> extraEnv,
      PropertyReader baseReader) {
    if (extraEnv != null) {
      String fromExtra = extraEnv.get(varName);
      if (fromExtra != null) {
        return fromExtra;
      }
    }
    if (rawOverrides != null && !varName.equals(currentKey)) {
      String fromOverrides = rawOverrides.get(varName);
      if (fromOverrides != null) {
        return fromOverrides;
      }
    }
    return baseReader.getValueIgnoringOverrides(varName);
  }

  /**
   * Resets the cached property state for testing purposes.
   * Package-private to restrict use to unit tests in the same package.
   * Do NOT call from production code.
   */
  static void resetForTesting() {
    prop = null;
    envFileProps = null;
    globalEnvFileProps = null;
    projectRoot = null;
  }

  public static void setConfigFile(String resourcePath) {
    PATH_TO_CONFIG_FILE = resourcePath;
  }


  private static volatile Properties prop;
  private static volatile Properties envFileProps;
  private static volatile Properties globalEnvFileProps;
  private static volatile Path projectRoot = null;

  /**
   * Finds the project root by walking up the directory tree looking for Gradle project markers.
   * Caches the result to avoid repeated filesystem operations.
   * @return Path to the project root, or user.dir as fallback
   */
  private static Path findProjectRoot() {
    if (projectRoot != null) {
      return projectRoot;
    }
    synchronized (PropertyReader.class) {
      if (projectRoot != null) {
        return projectRoot;
      }
      Path current = Paths.get(System.getProperty("user.dir"));
      while (current != null) {
        if (Files.exists(current.resolve("settings.gradle")) ||
          Files.exists(current.resolve("settings.gradle.kts"))) {
          projectRoot = current;
          logger.debug("Detected project root at: {}", projectRoot);
          return projectRoot;
        }
        current = current.getParent();
      }
      // Fallback to user.dir if no Gradle project markers found
      projectRoot = Paths.get(System.getProperty("user.dir"));
      logger.debug("No Gradle project markers found, using user.dir as project root: {}", projectRoot);
      return projectRoot;
    }
  }

  /**
   * Loads properties from dmtools.env file.
   * First tries project root, then falls back to current working directory.
   * This is called lazily on first access.
   */
  private static void loadEnvFileProperties() {
    if (envFileProps != null) {
      return; // Already loaded
    }
    synchronized (PropertyReader.class) {
      if (envFileProps != null) {
        return; // Another thread loaded it while we waited
      }
      Properties local = new Properties();

      // Priority 1: Try to load from project root directory
      Path root = findProjectRoot();
      Path envFileAtRoot = root.resolve("dmtools.env");
      if (Files.exists(envFileAtRoot) && Files.isRegularFile(envFileAtRoot)) {
        try {
          Map<String, String> envVars = CommandLineUtils.loadEnvironmentFromFile(envFileAtRoot.toString());
          if (!envVars.isEmpty()) {
            envVars.forEach(local::setProperty);
            logger.debug("Loaded {} properties from dmtools.env at project root: {}", envVars.size(), envFileAtRoot);
            envFileProps = local;
            return;
          }
        } catch (Exception e) {
          logger.warn("Failed to load dmtools.env from {}: {}", envFileAtRoot, e.getMessage());
        }
      }

      // Priority 2: Fall back to current working directory (if different from project root)
      String currentDir = System.getProperty("user.dir");
      if (currentDir != null && !currentDir.equals(root.toString())) {
        Path envFile = Paths.get(currentDir, "dmtools.env");
        if (Files.exists(envFile) && Files.isRegularFile(envFile)) {
          try {
            Map<String, String> envVars = CommandLineUtils.loadEnvironmentFromFile(envFile.toString());
            if (!envVars.isEmpty()) {
              envVars.forEach(local::setProperty);
              logger.debug("Loaded {} properties from dmtools.env at working directory: {}", envVars.size(), envFile);
              envFileProps = local;
              return;
            }
          } catch (Exception e) {
            logger.warn("Failed to load dmtools.env from {}: {}", envFile, e.getMessage());
          }
        }
      }

      logger.debug("dmtools.env not found in project root ({}) or working directory ({})", root, currentDir);
      envFileProps = local; // publish empty props so next caller skips loading
    }
  }

  /**
   * Resolves the global DMTools configuration directory: {@code DMTOOLS_INSTALL_DIR}
   * (when set via system property or environment variable), else {@code ~/.dmtools}.
   */
  public static Path resolveGlobalDmtoolsDir() {
    String customDir = System.getProperty("DMTOOLS_INSTALL_DIR");
    if (customDir == null || customDir.trim().isEmpty()) {
      customDir = System.getenv("DMTOOLS_INSTALL_DIR");
    }
    if (customDir != null && !customDir.trim().isEmpty()) {
      return Paths.get(customDir.trim());
    }
    String userHome = System.getProperty("user.home");
    if (userHome == null || userHome.trim().isEmpty()) {
      userHome = System.getenv("HOME");
    }
    if (userHome == null || userHome.trim().isEmpty()) {
      return null;
    }
    return Paths.get(userHome.trim(), ".dmtools");
  }

  /**
   * Loads global user-level properties from {@code ~/.dmtools/dmtools.env} and
   * {@code ~/.dmtools/env} (respecting {@code DMTOOLS_INSTALL_DIR}).
   * Both files are merged when present, with {@code dmtools.env} taking precedence
   * over {@code env} for duplicate keys.
   */
  public static Map<String, String> loadGlobalEnvVariables() {
    Path globalDir = resolveGlobalDmtoolsDir();
    if (globalDir == null) {
      return Collections.emptyMap();
    }
    Map<String, String> merged = new LinkedHashMap<>();
    for (String fileName : new String[]{"env", "dmtools.env"}) {
      Path candidate = globalDir.resolve(fileName);
      if (Files.exists(candidate) && Files.isRegularFile(candidate)) {
        try {
          Map<String, String> loaded = CommandLineUtils.loadEnvironmentFromFile(candidate.toString());
          if (!loaded.isEmpty()) {
            merged.putAll(loaded);
            logger.debug("Loaded {} properties from global env file: {}", loaded.size(), candidate);
          }
        } catch (Exception e) {
          logger.warn("Failed to load global env file {}: {}", candidate, e.getMessage());
        }
      }
    }
    return merged;
  }

  private static void loadGlobalEnvFileProperties() {
    if (globalEnvFileProps != null) {
      return;
    }
    synchronized (PropertyReader.class) {
      if (globalEnvFileProps != null) {
        return;
      }
      Properties global = new Properties();
      loadGlobalEnvVariables().forEach(global::setProperty);
      globalEnvFileProps = global;
    }
  }

  public String getValue(String propertyKey) {
    // Priority 0: Thread-local overrides (set per-job via envVariables params)
    Map<String, String> overrides = THREAD_LOCAL_OVERRIDES.get();
    if (overrides != null && overrides.containsKey(propertyKey)) {
      return overrides.get(propertyKey);
    }
    return getValueIgnoringOverrides(propertyKey);
  }

  private String getValueIgnoringOverrides(String propertyKey) {
    if (prop == null) {
      synchronized (PropertyReader.class) {
        if (prop == null) {
          Properties local = new Properties();
          InputStream input = null;
          boolean loadedFromFile = false;

          // Priority 1: Try to load from root project's src/main/resources/config.properties
          try {
            Path root = findProjectRoot();
            Path configFile = root.resolve("src/main/resources/config.properties");
            if (Files.exists(configFile) && Files.isRegularFile(configFile)) {
              input = Files.newInputStream(configFile);
              local.load(input);
              loadedFromFile = true;
              logger.debug("Loaded config.properties from root project: {}", configFile);
            }
          } catch (IOException e) {
            logger.debug("Could not load config.properties from root project: {}", e.getMessage());
          } finally {
            if (input != null) {
              try {
                input.close();
              } catch (IOException e) {
                logger.error("Unexpected error", e);
              }
              input = null;
            }
          }

          // Priority 2: Fall back to dmtools-core embedded resource (classpath)
          if (!loadedFromFile) {
            try {
              input = getClass().getResourceAsStream(PATH_TO_CONFIG_FILE);
              if (input != null) {
                local.load(input);
                logger.debug("Loaded config.properties from classpath resource: {}", PATH_TO_CONFIG_FILE);
              }
            } catch (IOException e) {
              logger.warn("Could not load config.properties from classpath: {}", e.getMessage());
            } finally {
              try {
                if (input != null) {
                  input.close();
                }
              } catch (IOException e) {
                logger.error("Unexpected error", e);
              }
            }
          }

          prop = local; // publish fully-constructed object to volatile field
        }
      }
    }
    
    // Priority 1: Resource file (config.properties)
    String property = prop.getProperty(propertyKey);
    if (property != null && !property.isEmpty()) {
      return property;
    }
    
    // Priority 2: dmtools.env file
    loadEnvFileProperties();
    property = envFileProps.getProperty(propertyKey);
    if (property != null && !property.isEmpty()) {
      return property;
    }
    
    // Priority 3: System environment variables
    String envValue = System.getenv(propertyKey);
    if (envValue != null && !envValue.isEmpty()) {
      return envValue;
    }

    // Priority 4: Global ~/.dmtools/dmtools.env and ~/.dmtools/env fallback
    loadGlobalEnvFileProperties();
    property = globalEnvFileProps.getProperty(propertyKey);
    if (property != null && !property.isEmpty()) {
      return property;
    }

    return envValue;
  }

  public String getValue(String propertyKey, String defaultValue) {
    String value = getValue(propertyKey);
    if (value == null || value.isEmpty()) {
      return defaultValue;
    }
    return value;
  }

  // -------------------------------------------------------------------------
  // CLI output configuration
  // -------------------------------------------------------------------------

  /** Configuration key that controls the default CLI output format (json | toon | mini). */
  public static final String CLI_OUTPUT = "CLI_OUTPUT";

  /**
   * Returns the configured CLI output format identifier, or {@code null} if not set.
   * Follows the standard source-priority order: thread-local overrides →
   * config.properties → dmtools.env → environment variables.
   */
  public String getCliOutput() {
    return getValue(CLI_OUTPUT);
  }

  // -------------------------------------------------------------------------
  // File read security configuration
  // -------------------------------------------------------------------------

  /**
   * Configuration key for the comma-separated list of glob patterns that
   * {@code file_read} is allowed to access even when they resolve outside the
   * working directory.
   *
   * <p>Example value: {@code ../.dmtools/**,../config/**}</p>
   */
  public static final String DMTOOLS_FILE_READ_ALLOWED_PATHS = "DMTOOLS_FILE_READ_ALLOWED_PATHS";

  /**
   * Returns the raw comma-separated glob pattern string, or {@code null} when not set.
   * Callers are responsible for splitting on {@code ","} and resolving patterns.
   */
  public String getFileReadAllowedPaths() {
    return getValue(DMTOOLS_FILE_READ_ALLOWED_PATHS);
  }

  public String getJiraLoginPassToken() {
    // Priority 1: Use separate email and API token if both are available
    String email = getJiraEmail();
    String apiToken = getJiraApiToken();
    
    if (email != null && !email.trim().isEmpty() && 
      apiToken != null && !apiToken.trim().isEmpty()) {
      // Automatically combine email:token and base64 encode
      String credentials = email.trim() + ":" + apiToken.trim();
      return Base64.getEncoder().encodeToString(credentials.getBytes());
    }
    
    // Priority 2: Fall back to existing base64-encoded token
    return getValue(JIRA_LOGIN_PASS_TOKEN);
  }
  
  public String getJiraEmail() {
    return getValue(JIRA_EMAIL);
  }
  
  public String getJiraApiToken() {
    return getValue(JIRA_API_TOKEN);
  }

  public String getJiraBasePath() {
    return getValue(JIRA_BASE_PATH);
  }

  public String getJiraAuthType() {
    return getValue(JIRA_AUTH_TYPE);
  }

  public boolean isJiraWaitBeforePerform() {
    String value = getValue(JIRA_WAIT_BEFORE_PERFORM);
    if (value == null) {
      return false;
    }
    return Boolean.parseBoolean(value);
  }

  public boolean isJiraLoggingEnabled() {
    String value = getValue(JIRA_LOGGING_ENABLED);
    if (value == null) {
      return false;
    }
    return Boolean.parseBoolean(value);
  }

  public boolean isJiraClearCache() {
    String value = getValue(JIRA_CLEAR_CACHE);
    if (value == null) {
      return false;
    }
    return Boolean.parseBoolean(value);
  }

  public boolean isJiraTransformCustomFieldsToNames() {
    return Boolean.parseBoolean(getValue("JIRA_TRANSFORM_CUSTOM_FIELDS_TO_NAMES", "true"));
  }

  public String getJiraExtraFieldsProject() {
    return getValue(JIRA_EXTRA_FIELDS_PROJECT, "TS");
  }

    public int getJiraMaxSearchResults() {
        String jiraMaxSearchResults = getValue("JIRA_MAX_SEARCH_RESULTS");
        if (jiraMaxSearchResults == null || jiraMaxSearchResults.trim().isEmpty()) {
            return -1;
        }
        try {
            return Integer.parseInt(jiraMaxSearchResults.trim());
        } catch (NumberFormatException e) {
            logger.error("Invalid JIRA_MAX_SEARCH_RESULTS value: " + jiraMaxSearchResults + ", using default -1");
            return -1;
        }
    }

  public String[] getJiraExtraFields() {
    String value = getValue(JIRA_EXTRA_FIELDS);
    if (value == null) {
      return null;
    }
    return value.split(",");
  }

  public static final String JIRA_ISSUE_IGNORE_PREFIXES = "JIRA_ISSUE_IGNORE_PREFIXES";
  public static final String JIRA_ISSUE_ALLOWED_PREFIXES = "JIRA_ISSUE_ALLOWED_PREFIXES";

  public Set<String> getJiraIssueIgnorePrefixes() {
    return parseUpperCasePrefixSet(getValue(JIRA_ISSUE_IGNORE_PREFIXES));
  }

  public Set<String> getJiraIssueAllowedPrefixes() {
    return parseUpperCasePrefixSet(getValue(JIRA_ISSUE_ALLOWED_PREFIXES));
  }

  private Set<String> parseUpperCasePrefixSet(String value) {
    if (value == null || value.trim().isEmpty()) {
      return Collections.emptySet();
    }
    Set<String> result = new HashSet<>();
    for (String prefix : value.split(",")) {
      String trimmed = prefix.trim().toUpperCase(Locale.ROOT);
      if (!trimmed.isEmpty()) {
        result.add(trimmed);
      }
    }
    return Collections.unmodifiableSet(result);
  }

  public String getXrayClientId() {
    return getValue(XRAY_CLIENT_ID);
  }

  public String getXrayClientSecret() {
    return getValue(XRAY_CLIENT_SECRET);
  }

  public String getXrayBasePath() {
    return getValue(XRAY_BASE_PATH);
  }

  public boolean isXrayCachePostRequestsEnabled() {
    String value = getValue("XRAY_CACHE_POST_REQUESTS_ENABLED");
    if (value == null) {
      return false;
    }
    return Boolean.parseBoolean(value);
  }

  public boolean isCacheEnabled() {
    String value = getValue("DMTOOLS_CACHE_ENABLED");
    if (value == null) {
      return false;
    }
    return Boolean.parseBoolean(value);
  }

  public static final String DMTOOLS_CACHE_DIR = "DMTOOLS_CACHE_DIR";

  /**
   * Base directory where REST clients store their cache folders (e.g.
   * {@code cacheAzureDevOpsClient}, {@code cacheBasicJiraClient}).
   * Defaults to {@code ~/.dmtools/cache} (falling back to
   * {@code <java.io.tmpdir>/dmtools-cache} when {@code user.home} is blank)
   * so client caches never pollute the current working directory.
   */
  public String getCacheDir() {
    String value = getValue(DMTOOLS_CACHE_DIR);
    if (value != null && !value.trim().isEmpty()) {
      return value.trim();
    }
    String userHome = System.getProperty("user.home");
    if (userHome != null && !userHome.trim().isEmpty()) {
      return new File(new File(userHome.trim(), ".dmtools"), "cache").getPath();
    }
    String tmpDir = System.getProperty("java.io.tmpdir", ".");
    return new File(tmpDir, "dmtools-cache").getPath();
  }

  /**
   * Resolves a client cache folder name against {@link #getCacheDir()}.
   * If {@code folderName} is already an absolute path, returns it unchanged.
   */
  public static String resolveCacheFolderPath(String folderName) {
    if (folderName == null || folderName.trim().isEmpty()) {
      return new PropertyReader().getCacheDir();
    }
    File candidate = new File(folderName);
    if (candidate.isAbsolute()) {
      return candidate.getPath();
    }
    return new File(new PropertyReader().getCacheDir(), folderName).getPath();
  }

  /**
   * Whether generated JS MCP tool wrappers should verbosely log at runtime:
   * the full call args via console.log(...) on every invocation (JobJavaScriptBridge),
   * and the "Exposed MCP tool X to JavaScript" registration listing at JS context
   * startup. Off by default — tool args can include large file contents (e.g. an
   * entire file_write payload), which floods CI logs; opt in for local debugging.
   */
  public boolean isJsToolCallLoggingEnabled() {
    String value = getValue("DMTOOLS_JS_LOG_TOOL_CALLS");
    if (value == null) {
      return false;
    }
    return Boolean.parseBoolean(value) || "1".equals(value);
  }

  /**
   * Directory where {@link CommandLineUtils#runCommand} persists the complete,
   * untruncated output of any command whose console logging was capped (see
   * DEFAULT_MAX_LOGGED_OUTPUT_LINES / maxLinesToLog). This is intentionally
   * DECOUPLED from DMTOOLS_JS_LOG_TOOL_CALLS: that flag also enables verbose
   * per-call JS/MCP tool argument dumping (JobJavaScriptBridge), which can
   * include large payloads (e.g. full file_write contents) and is unwanted
   * noise when the only goal is recovering a capped CLI subprocess transcript
   * (e.g. a nested `dmtools run ...` invoked via cli_execute_command).
   * <p>
   * Full-output persistence only fires when a command's output actually
   * exceeds the logging cap — short/trivial commands (e.g. `git status`,
   * `git checkout`) never produce a file, so normal agent runs with many
   * small shell calls (pre/post JS actions, git plumbing, etc.) don't get
   * cluttered with log files.
   * <p>
   * Set to an empty string to disable persisting these files entirely.
   * Defaults to ".dmtools-logs/cli" (relative to the process working directory).
   */
  public String getCliFullOutputLogDir() {
    return getValue("DMTOOLS_CLI_LOG_DIR", ".dmtools-logs/cli");
  }

  /**
   * Comma-separated list of substrings that, when found in a CLI command, force the
   * command's full output to be written both to the console and to a transcript file.
   * This works independently of the active log4j configuration, so it is useful when
   * CLI logging is otherwise suppressed (e.g. {@code log4j2-cli.xml} with Root=OFF).
   * <p>
   * Example: {@code DMTOOLS_CLI_LOG_FILTER=run-agent,cursor-agent,dmtools run}
   * <p>
   * Matching is case-insensitive and ignores surrounding whitespace. An empty or
   * unset value disables the filter.
   */
  public String[] getCliLogFilter() {
    String value = getValue("DMTOOLS_CLI_LOG_FILTER");
    if (value == null || value.isBlank()) {
      return new String[0];
    }
    String[] parts = value.split(",");
    List<String> trimmed = new ArrayList<>();
    for (String part : parts) {
      String pattern = part.trim();
      if (!pattern.isEmpty()) {
        trimmed.add(pattern);
      }
    }
    return trimmed.toArray(new String[0]);
  }

  public boolean isXrayCacheGetRequestsEnabled() {
    String value = getValue("XRAY_CACHE_GET_REQUESTS_ENABLED");
    if (value == null) {
      return false;
    }
    return Boolean.parseBoolean(value);
  }

  public boolean isXrayParallelFetchEnabled() {
    String value = getValue(XRAY_PARALLEL_FETCH_ENABLED);
    if (value == null) {
      return false;
    }
    return Boolean.parseBoolean(value);
  }

  public boolean isXrayEnrichmentEnabledByDefault() {
    String value = getValue(XRAY_ENRICHMENT_ENABLED_BY_DEFAULT);
    if (value == null) {
      return true;
    }
    return Boolean.parseBoolean(value);
  }

  public int getXrayParallelBatchSize() {
    String value = getValue(XRAY_PARALLEL_BATCH_SIZE);
    if (value == null || value.isEmpty()) {
      return 100;
    }
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException e) {
      logger.warn("Invalid XRAY_PARALLEL_BATCH_SIZE value: {}, using default: 100", value);
      return 100;
    }
  }

  public int getXrayParallelThreads() {
    String value = getValue(XRAY_PARALLEL_THREADS);
    if (value == null || value.isEmpty()) {
      return 2;
    }
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException e) {
      logger.warn("Invalid XRAY_PARALLEL_THREADS value: {}, using default: 2", value);
      return 2;
    }
  }

  public long getXrayParallelDelayMs() {
    String value = getValue(XRAY_PARALLEL_DELAY_MS);
    if (value == null || value.isEmpty()) {
      return 500L;
    }
    try {
      return Long.parseLong(value);
    } catch (NumberFormatException e) {
      logger.warn("Invalid XRAY_PARALLEL_DELAY_MS value: {}, using default: 500", value);
      return 500L;
    }
  }

  public Long getSleepTimeRequest() {
    String value = getValue("SLEEP_TIME_REQUEST");
    if (value == null || value.isEmpty()) {
      return 300L;
    }
    return Long.parseLong(value);
  }


  public String getRallyToken() {
    return getValue(RALLY_TOKEN);
  }

  public String getRallyPath() {
    return getValue(RALLY_PATH);
  }

  // Azure DevOps (ADO) configuration methods
  public String getAdoOrganization() {
    return getValue(ADO_ORGANIZATION);
  }

  public String getAdoProject() {
    return getValue(ADO_PROJECT);
  }

  public String getAdoPatToken() {
    return getValue(ADO_PAT_TOKEN);
  }

  public String getAdoBasePath() {
    String value = getValue(ADO_BASE_PATH);
    if (value == null || value.isEmpty()) {
      return "https://dev.azure.com";
    }
    return value;
  }

  public String getBitbucketToken() {
    return getValue(BITBUCKET_TOKEN);
  }

  public String getBitbucketApiVersion() {
    return getValue(BITBUCKET_API_VERSION);
  }

  public String getBitbucketWorkspace() {
    return getValue(BITBUCKET_WORKSPACE);
  }

  public String getBitbucketRepository() {
    return getValue(BITBUCKET_REPOSITORY);
  }

  public String getBitbucketBranch() {
    return getValue(BITBUCKET_BRANCH);
  }

  public String getBitbucketBasePath() {
    return getValue(BITBUCKET_BASE_PATH);
  }

  public String getGithubToken() {
    return getValue(SOURCE_GITHUB_TOKEN);
  }

  /**
   * Base URL of the agent pack registry used to resolve {@code <agent>@<version>}
   * and {@code <agent>@latest} references in {@code dmtools run} and in
   * {@code parent.path} inheritance. The registry serves a flat layout:
   * {@code catalog.json} (agent → latest version) and {@code <agent>-<version>.zip}
   * (plus an optional {@code .zip.sha256} sibling). Configured via
   * {@code DMTOOLS_PACK_REGISTRY}.
   */
  public String getPackRegistry() {
    return getValue(DMTOOLS_PACK_REGISTRY);
  }

  public String getPackRegistryToken() {
    return getValue(DMTOOLS_PACK_REGISTRY_TOKEN);
  }

  public String getPackRegistryAuthScheme() {
    return getValue(DMTOOLS_PACK_REGISTRY_AUTH_SCHEME);
  }

  public String getPackRegistryHeaders() {
    return getValue(DMTOOLS_PACK_REGISTRY_HEADERS);
  }

  public String getGithubWorkspace() {
    return getValue(SOURCE_GITHUB_WORKSPACE);
  }

  public String getGithubRepository() {
    return getValue(SOURCE_GITHUB_REPOSITORY);
  }

  public String getGithubBranch() {
    return getValue(SOURCE_GITHUB_BRANCH);
  }

  public String getGithubBasePath() {
    String value = getValue(SOURCE_GITHUB_BASE_PATH);
    if (value == null || value.isEmpty()) {
      return "https://api.github.com";
    }
    return value;
  }

  public String getGitLabToken() {
    return getValue(GITLAB_TOKEN);
  }

  public String getGitLabWorkspace() {
    return getValue(GITLAB_WORKSPACE);
  }

  public String getGitLabRepository() {
    return getValue(GITLAB_REPOSITORY);
  }

  public String getGitLabBranch() {
    return getValue(GITLAB_BRANCH);
  }

  public String getGitLabBasePath() {
    return getValue(GITLAB_BASE_PATH);
  }

  public String getConfluenceBasePath() {
    return getValue(CONFLUENCE_BASE_PATH);
  }

  public String getConfluenceLoginPassToken() {
    String authType = getConfluenceAuthType();

    // Under Bearer auth the credential comes ONLY from CONFLUENCE_API_TOKEN (raw, no base64;
    // CONFLUENCE_EMAIL not required) — the legacy CONFLUENCE_LOGIN_PASS_TOKEN property is ignored
    if ("Bearer".equalsIgnoreCase(authType)) {
      String apiToken = getConfluenceApiToken();
      return (apiToken == null || apiToken.trim().isEmpty()) ? null : apiToken.trim();
    }

    // Priority 1: Use separate email and API token if both are available
    String email = getConfluenceEmail();
    String apiToken = getConfluenceApiToken();

    if (email != null && !email.trim().isEmpty() &&
      apiToken != null && !apiToken.trim().isEmpty()) {
      // For Basic auth (default), combine email:token and base64 encode
      String credentials = email.trim() + ":" + apiToken.trim();
      return Base64.getEncoder().encodeToString(credentials.getBytes());
    }

    // Priority 2: Fall back to existing base64-encoded token
    return getValue(CONFLUENCE_LOGIN_PASS_TOKEN);
  }
  
  public String getConfluenceEmail() {
    return getValue(CONFLUENCE_EMAIL);
  }
  
  public String getConfluenceApiToken() {
    return getValue(CONFLUENCE_API_TOKEN);
  }
  
  public String getConfluenceAuthType() {
    String authType = getValue(CONFLUENCE_AUTH_TYPE);
    // Default to Basic if not specified
    return authType != null ? authType : "Basic";
  }

  public String getConfluenceGraphQLPath() {
    return getValue(CONFLUENCE_GRAPHQL_PATH);
  }

  /**
   * Confluence REST API version to use for content reads. "v1" (default) uses the
   * classic {basePath}/rest/api/... endpoints; "v2" uses {basePath}/wiki/api/v2/...
   * which is required when authenticating with Atlassian granular/scoped API tokens
   * (the legacy v1 content endpoints return 401 scope-mismatch under such tokens).
   */
  public String getConfluenceApiVersion() {
    String value = getValue(CONFLUENCE_API_VERSION);
    return (value != null && !value.trim().isEmpty()) ? value.trim().toLowerCase() : "v1";
  }

  public String getConfluenceDefaultSpace() {
    return getValue(CONFLUENCE_DEFAULT_SPACE);
  }

  public String getDialBathPath() {
    String value = getValue(DIAL_BASE_PATH, null);
    if (value != null) {
      return value;
    }
    return getValue("DIAL_BATH_PATH");
  }

  public String getDialIApiKey() {
    return getValue(DIAL_API_KEY);
  }

  public String getDialModel() {
    return getValue("DIAL_MODEL");
  }

  public String getDialApiVersion() {
    return getValue(DIAL_API_VERSION);
  }

  public String getCodeAIModel() {
    return getValue("CODE_AI_MODEL");
  }

  public String getTestAIModel() {
    return getValue("TEST_AI_MODEL");
  }

  public String getFigmaBasePath() {
    return getValue(FIGMA_BASE_PATH);
  }

  public String getFigmaApiKey() {
    return getValue(FIGMA_TOKEN);
  }

  public String getFigmaClientId() {
    return getValue(FIGMA_CLIENT_ID);
  }

  public String getFigmaClientSecret() {
    return getValue(FIGMA_CLIENT_SECRET);
  }

  public String getFigmaOAuth2RefreshToken() {
    return getValue(FIGMA_OAUTH_REFRESH_TOKEN);
  }

  public String getFigmaOAuth2AccessToken() {
    return getValue(FIGMA_OAUTH_ACCESS_TOKEN);
  }

  public String getFigmaOAuth2Scopes() {
    String value = getValue(FIGMA_SCOPE);
    if (value != null && !value.trim().isEmpty()) {
      return value;
    }
    return getValue("FIGMA_OAUTH_SCOPES");
  }

  public String getFigmaRedirectUri() {
    return getValue(FIGMA_REDIRECT_URI);
  }

  public Integer getDefaultTicketWeightIfNoSPs() {
    String value = getValue(DEFAULT_TICKET_WEIGHT_IF_NO_SP);
    if (value == null || value.isEmpty()) {
      return -1;
    }
    return Integer.parseInt(value);
  }

  public String[] getDefaultTicketStoryPointsFields() {
    String value = getValue("DEFAULT_TICKET_STORY_POINTS_FIELDS");
    if (value == null || value.isEmpty()) {
      return null;
    }
    return value.split(",");
  }

  /**
   * Returns human-readable field names to try when looking up story points after
   * JIRA_TRANSFORM_CUSTOM_FIELDS_TO_NAMES renames customfield_XXXX keys to their names.
   * Reads DEFAULT_TICKET_STORY_POINTS_FIELD_NAMES if set, otherwise auto-detects from
   * JIRA_EXTRA_FIELDS by finding entries whose name contains "story point" (case-insensitive).
   */
  public String[] getDefaultTicketStoryPointsFieldHumanNames() {
    String explicit = getValue("DEFAULT_TICKET_STORY_POINTS_FIELD_NAMES");
    if (explicit != null && !explicit.isEmpty()) {
      return explicit.split(",");
    }
    // Auto-detect: scan JIRA_EXTRA_FIELDS for entries that look like SP field names
    String[] extraFields = getJiraExtraFields();
    if (extraFields != null) {
      java.util.List<String> candidates = new java.util.ArrayList<>();
      for (String f : extraFields) {
        if (f != null && f.trim().toLowerCase().contains("story point")) {
          candidates.add(f.trim());
        }
      }
      if (!candidates.isEmpty()) {
        return candidates.toArray(new String[0]);
      }
    }
    return null;
  }

  public Double getLinesOfCodeDivider() {
    String value = getValue(LINES_OF_CODE_DIVIDER);
    if (value == null || value.isEmpty()) {
      return 1d;
    }
    return Double.parseDouble(value);
  }

  public Double getTimeSpentOnDivider() {
    String value = getValue(TIME_SPENT_ON_DIVIDER);
    if (value == null || value.isEmpty()) {
      return 1d;
    }
    return Double.parseDouble(value);
  }

  public Double getTicketFieldsChangedDivider(String fieldName) {
    String value = getValue("TICKET_FIELDS_CHANGED_DIVIDER_"+ fieldName.toUpperCase());
    if (value == null) {
      String defaultValue = getValue(TICKET_FIELDS_CHANGED_DIVIDER_DEFAULT);
      if (defaultValue != null && !defaultValue.isEmpty()) {
        return Double.parseDouble(defaultValue);
      }
      return 1d;
    }
    return Double.parseDouble(value);
  }


  public boolean isReadPullRequestDiff() {
    String value = getValue("IS_READ_PULL_REQUEST_DIFF");
    if (value == null) {
      return true;
    }
    return Boolean.parseBoolean(value);
  }

  /**
   * Gets the number of retry attempts for AI operations
   * @return number of retries, default is 3
   */
  public int getAiRetryAmount() {
    String value = getValue("AI_RETRY_AMOUNT");
    if (value == null || value.trim().isEmpty()) {
      return DEFAULT_AI_RETRY_AMOUNT;
    }
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException e) {
      return DEFAULT_AI_RETRY_AMOUNT;
    }
  }

  /**
   * Gets the delay step in milliseconds between retry attempts
   * The actual delay will be multiplied by the attempt number
   * @return delay step in milliseconds, default is 20000 (20 seconds)
   */
  public long getAiRetryDelayStep() {
    String value = getValue("AI_RETRY_DELAY_STEP");
    if (value == null || value.trim().isEmpty()) {
      return DEFAULT_AI_RETRY_DELAY_STEP;
    }
    try {
      return Long.parseLong(value);
    } catch (NumberFormatException e) {
      return DEFAULT_AI_RETRY_DELAY_STEP;
    }
  }

  // Default values (matching the ones from PromptPreparation)
  private static final int DEFAULT_PROMPT_CHUNK_TOKEN_LIMIT = 50000;
  private static final long DEFAULT_PROMPT_CHUNK_MAX_SINGLE_FILE_SIZE = 4 * 1024 * 1024; // 5MB
  private static final long DEFAULT_PROMPT_CHUNK_MAX_TOTAL_FILES_SIZE = 4 * 1024 * 1024; // 5MB
  private static final int DEFAULT_PROMPT_CHUNK_MAX_FILES = 10;
  private static final long DEFAULT_FILE_TO_TEXT_MAX_TEXT_FILE_SIZE = 4 * 1024 * 1024; // 4MB

  /**
   * Gets the maximum token limit for AI model
   * @return token limit, default is 50000
   */
  public int getPromptChunkTokenLimit() {
    String value = getValue("PROMPT_CHUNK_TOKEN_LIMIT");
    if (value == null || value.trim().isEmpty()) {
      return DEFAULT_PROMPT_CHUNK_TOKEN_LIMIT;
    }
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException e) {
      return DEFAULT_PROMPT_CHUNK_TOKEN_LIMIT;
    }
  }

  /**
   * Gets the maximum size in bytes for a single file
   * @return maximum file size in bytes, default is 5MB
   */
  public long getPromptChunkMaxSingleFileSize() {
    String value = getValue("PROMPT_CHUNK_MAX_SINGLE_FILE_SIZE_MB");
    if (value == null || value.trim().isEmpty()) {
      return DEFAULT_PROMPT_CHUNK_MAX_SINGLE_FILE_SIZE;
    }
    try {
      // Convert MB to bytes
      return Long.parseLong(value) * 1024 * 1024;
    } catch (NumberFormatException e) {
      return DEFAULT_PROMPT_CHUNK_MAX_SINGLE_FILE_SIZE;
    }
  }

  /**
   * Gets the maximum total size in bytes for all files in a chunk
   * @return maximum total files size in bytes, default is 5MB
   */
  public long getPromptChunkMaxTotalFilesSize() {
    String value = getValue("PROMPT_CHUNK_MAX_TOTAL_FILES_SIZE_MB");
    if (value == null || value.trim().isEmpty()) {
      return DEFAULT_PROMPT_CHUNK_MAX_TOTAL_FILES_SIZE;
    }
    try {
      // Convert MB to bytes
      return Long.parseLong(value) * 1024 * 1024;
    } catch (NumberFormatException e) {
      return DEFAULT_PROMPT_CHUNK_MAX_TOTAL_FILES_SIZE;
    }
  }

  /**
   * Gets the maximum number of files allowed per chunk
   * @return maximum files per chunk, default is 10
   */
  public int getPromptChunkMaxFiles() {
    String value = getValue("PROMPT_CHUNK_MAX_FILES");
    if (value == null || value.trim().isEmpty()) {
      return DEFAULT_PROMPT_CHUNK_MAX_FILES;
    }
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException e) {
      return DEFAULT_PROMPT_CHUNK_MAX_FILES;
    }
  }

  /**
   * Gets the maximum size in bytes for a file to be read into memory as text
   * by FileToTextTransformer. Larger files are passed as file references instead
   * (OOM protection). Configured via {@code FILE_TO_TEXT_MAX_FILE_SIZE_MB}.
   * @return maximum text file size in bytes, default is 4MB
   */
  public long getFileToTextMaxTextFileSize() {
    String value = getValue("FILE_TO_TEXT_MAX_FILE_SIZE_MB");
    if (value == null || value.trim().isEmpty()) {
      return DEFAULT_FILE_TO_TEXT_MAX_TEXT_FILE_SIZE;
    }
    try {
      // Convert MB to bytes
      return Long.parseLong(value.trim()) * 1024 * 1024;
    } catch (NumberFormatException e) {
      return DEFAULT_FILE_TO_TEXT_MAX_TEXT_FILE_SIZE;
    }
  }

  /**
   * Returns the maximum attachment file size (in bytes) allowed for AI clients.
   * Read from {@code AI_ATTACHMENT_MAX_SIZE_MB}. Returns 0 (no limit) if not set.
   */
  public long getAIAttachmentMaxSizeBytes() {
    String value = getValue("AI_ATTACHMENT_MAX_SIZE_MB");
    if (value == null || value.trim().isEmpty()) {
      return 0;
    }
    try {
      long mb = Long.parseLong(value.trim());
      return mb * 1024 * 1024;
    } catch (NumberFormatException e) {
      return 0;
    }
  }

  /**
   * Returns the set of allowed file extensions (lowercase, without dot) for AI client attachments.
   * Read from {@code AI_ATTACHMENT_ALLOWED_EXTENSIONS} as a comma-separated list.
   * Returns an empty set if not set (all extensions allowed).
   */
  public Set<String> getAIAttachmentAllowedExtensions() {
    String value = getValue("AI_ATTACHMENT_ALLOWED_EXTENSIONS");
    if (value == null || value.trim().isEmpty()) {
      return Collections.emptySet();
    }
    Set<String> result = new HashSet<>();
    for (String ext : value.split(",")) {
      String trimmed = ext.trim().toLowerCase();
      if (!trimmed.isEmpty()) {
        result.add(trimmed);
      }
    }
    return Collections.unmodifiableSet(result);
  }

  // JSAIClient specific properties
  public String getJsScriptPath() {
    return getValue("JSAI_SCRIPT_PATH");
  }

  public String getJsScriptContent() {
    return getValue("JSAI_SCRIPT_CONTENT");
  }

  public String getJsClientName() {
    String value = getValue("JSAI_CLIENT_NAME");
    return (value == null || value.trim().isEmpty()) ? DEFAULT_JSAI_CLIENT_NAME : value;
  }

  public String getJsDefaultModel() {
    return getValue("JSAI_DEFAULT_MODEL");
  }

  public String getJsBasePath() {
    return getValue("JSAI_BASE_PATH");
  }

  public String[] getJsSecretsKeys() {
    String value = getValue("JSAI_SECRETS_KEYS");
    if (value == null || value.trim().isEmpty()) {
      return null; 
    }
    return value.split(",");
  }

  public Map<String, String> getAllProperties() {
    Properties props = loadProperties();
    return props.stringPropertyNames().stream()
        .collect(Collectors.toMap(name -> name, props::getProperty));
  }

  private Properties loadProperties() {
    Properties props = new Properties();
    InputStream input = null;
    try {
      input = getClass().getResourceAsStream(PATH_TO_CONFIG_FILE);
      if (input != null) {
        props.load(input);
      }
    } catch (IOException e) {
      throw new IllegalStateException("Property file not found");
    } finally {
      try {
        if (input != null) {
          input.close();
        }
      } catch (IOException e) {
        logger.error("Unexpected error", e);
      }
    }
    return props;
  }

  public static final String DIAL_MODEL = "DIAL_MODEL";
  public static final String CODE_AI_MODEL = "CODE_AI_MODEL";
  public static final String TEST_AI_MODEL = "TEST_AI_MODEL";
  public static final String GEMINI_API_KEY = "GEMINI_API_KEY";
  public static final String GEMINI_MODEL_KEY = "GEMINI_MODEL";
  public static final String GEMINI_DEFAULT_MODEL_KEY = "GEMINI_DEFAULT_MODEL";
  public static final String GEMINI_BASE_PATH_KEY = "GEMINI_BASE_PATH";
  public static final String OLLAMA_BASE_PATH = "OLLAMA_BASE_PATH";
  public static final String OLLAMA_MODEL = "OLLAMA_MODEL";
  public static final String OLLAMA_NUM_CTX = "OLLAMA_NUM_CTX";
  public static final String OLLAMA_NUM_PREDICT = "OLLAMA_NUM_PREDICT";
  public static final String ANTHROPIC_BASE_PATH = "ANTHROPIC_BASE_PATH";
  public static final String ANTHROPIC_MODEL = "ANTHROPIC_MODEL";
  public static final String ANTHROPIC_MAX_TOKENS = "ANTHROPIC_MAX_TOKENS";
  public static final String BEDROCK_BASE_PATH = "BEDROCK_BASE_PATH";
  public static final String BEDROCK_REGION = "BEDROCK_REGION";
  public static final String BEDROCK_MODEL_ID = "BEDROCK_MODEL_ID";
  public static final String BEDROCK_BEARER_TOKEN = "BEDROCK_BEARER_TOKEN";
  public static final String AWS_BEARER_TOKEN_BEDROCK = "AWS_BEARER_TOKEN_BEDROCK";
  public static final String BEDROCK_ACCESS_KEY_ID = "BEDROCK_ACCESS_KEY_ID";
  public static final String BEDROCK_SECRET_ACCESS_KEY = "BEDROCK_SECRET_ACCESS_KEY";
  public static final String BEDROCK_SESSION_TOKEN = "BEDROCK_SESSION_TOKEN";
  public static final String BEDROCK_MAX_TOKENS = "BEDROCK_MAX_TOKENS";
  public static final String BEDROCK_TEMPERATURE = "BEDROCK_TEMPERATURE";
  public static final String OPENAI_API_KEY = "OPENAI_API_KEY";
  public static final String OPENAI_BASE_PATH = "OPENAI_BASE_PATH";
  public static final String OPENAI_MODEL = "OPENAI_MODEL";
  public static final String OPENAI_MAX_TOKENS = "OPENAI_MAX_TOKENS";
  public static final String OPENAI_TEMPERATURE = "OPENAI_TEMPERATURE";
  public static final String OPENAI_MAX_TOKENS_PARAM_NAME = "OPENAI_MAX_TOKENS_PARAM_NAME";
  public static final String OPENAI_EXTRA_BODY = "OPENAI_EXTRA_BODY";
  public static final String DEFAULT_LLM = "DEFAULT_LLM";
  public static final String DEFAULT_TRACKER = "DEFAULT_TRACKER";

  // Misc configuration
  public static final String DEFAULT_TICKET_WEIGHT_IF_NO_SP = "DEFAULT_TICKET_WEIGHT_IF_NO_SP";
  public static final String LINES_OF_CODE_DIVIDER = "LINES_OF_CODE_DIVIDER";
  public static final String TIME_SPENT_ON_DIVIDER = "TIME_SPENT_ON_DIVIDER";
  public static final String TICKET_FIELDS_CHANGED_DIVIDER_DEFAULT = "TICKET_FIELDS_CHANGED_DIVIDER_DEFAULT";

  // Jira configuration
  public static final String JIRA_BASE_PATH = "JIRA_BASE_PATH";
  public static final String JIRA_EMAIL = "JIRA_EMAIL";
  public static final String JIRA_API_TOKEN = "JIRA_API_TOKEN";
  public static final String JIRA_LOGIN_PASS_TOKEN = "JIRA_LOGIN_PASS_TOKEN";
  public static final String JIRA_AUTH_TYPE = "JIRA_AUTH_TYPE";
  public static final String JIRA_WAIT_BEFORE_PERFORM = "JIRA_WAIT_BEFORE_PERFORM";
  public static final String JIRA_LOGGING_ENABLED = "JIRA_LOGGING_ENABLED";
  public static final String JIRA_CLEAR_CACHE = "JIRA_CLEAR_CACHE";
  public static final String JIRA_EXTRA_FIELDS_PROJECT = "JIRA_EXTRA_FIELDS_PROJECT";
  public static final String JIRA_EXTRA_FIELDS = "JIRA_EXTRA_FIELDS";

  // Confluence configuration
  public static final String CONFLUENCE_BASE_PATH = "CONFLUENCE_BASE_PATH";
  public static final String CONFLUENCE_EMAIL = "CONFLUENCE_EMAIL";
  public static final String CONFLUENCE_API_TOKEN = "CONFLUENCE_API_TOKEN";
  public static final String CONFLUENCE_LOGIN_PASS_TOKEN = "CONFLUENCE_LOGIN_PASS_TOKEN";
  public static final String CONFLUENCE_AUTH_TYPE = "CONFLUENCE_AUTH_TYPE";
  public static final String CONFLUENCE_GRAPHQL_PATH = "CONFLUENCE_GRAPHQL_PATH";
  public static final String CONFLUENCE_DEFAULT_SPACE = "CONFLUENCE_DEFAULT_SPACE";
  public static final String CONFLUENCE_API_VERSION = "CONFLUENCE_API_VERSION";

  // Figma configuration
  public static final String FIGMA_BASE_PATH = "FIGMA_BASE_PATH";

  public static final String FIGMA_TOKEN = "FIGMA_TOKEN";
  public static final String FIGMA_CLIENT_ID = "FIGMA_CLIENT_ID";
  public static final String FIGMA_CLIENT_SECRET = "FIGMA_CLIENT_SECRET";
  public static final String FIGMA_OAUTH_REFRESH_TOKEN = "FIGMA_OAUTH_REFRESH_TOKEN";
  public static final String FIGMA_OAUTH_ACCESS_TOKEN = "FIGMA_OAUTH_ACCESS_TOKEN";
  public static final String FIGMA_SCOPE = "FIGMA_SCOPE";
  public static final String FIGMA_REDIRECT_URI = "FIGMA_REDIRECT_URI";

  // GitHub configuration
  public static final String SOURCE_GITHUB_TOKEN = "SOURCE_GITHUB_TOKEN";
  public static final String DMTOOLS_PACK_REGISTRY = "DMTOOLS_PACK_REGISTRY";
  public static final String DMTOOLS_PACK_REGISTRY_TOKEN = "DMTOOLS_PACK_REGISTRY_TOKEN";
  public static final String DMTOOLS_PACK_REGISTRY_AUTH_SCHEME = "DMTOOLS_PACK_REGISTRY_AUTH_SCHEME";
  public static final String DMTOOLS_PACK_REGISTRY_HEADERS = "DMTOOLS_PACK_REGISTRY_HEADERS";
  public static final String SOURCE_GITHUB_WORKSPACE = "SOURCE_GITHUB_WORKSPACE";
  public static final String SOURCE_GITHUB_REPOSITORY = "SOURCE_GITHUB_REPOSITORY";
  public static final String SOURCE_GITHUB_BRANCH = "SOURCE_GITHUB_BRANCH";
  public static final String SOURCE_GITHUB_BASE_PATH = "SOURCE_GITHUB_BASE_PATH";

  // GitLab configuration
  public static final String GITLAB_TOKEN = "GITLAB_TOKEN";
  public static final String GITLAB_WORKSPACE = "GITLAB_WORKSPACE";
  public static final String GITLAB_REPOSITORY = "GITLAB_REPOSITORY";
  public static final String GITLAB_BRANCH = "GITLAB_BRANCH";
  public static final String GITLAB_BASE_PATH = "GITLAB_BASE_PATH";

  // Bitbucket configuration
  public static final String BITBUCKET_TOKEN = "BITBUCKET_TOKEN";
  public static final String BITBUCKET_API_VERSION = "BITBUCKET_API_VERSION";
  public static final String BITBUCKET_WORKSPACE = "BITBUCKET_WORKSPACE";
  public static final String BITBUCKET_REPOSITORY = "BITBUCKET_REPOSITORY";
  public static final String BITBUCKET_BRANCH = "BITBUCKET_BRANCH";
  public static final String BITBUCKET_BASE_PATH = "BITBUCKET_BASE_PATH";

  // Azure DevOps configuration
  public static final String ADO_ORGANIZATION = "ADO_ORGANIZATION";
  public static final String ADO_PROJECT = "ADO_PROJECT";
  public static final String ADO_PAT_TOKEN = "ADO_PAT_TOKEN";
  public static final String ADO_BASE_PATH = "ADO_BASE_PATH";

  // Rally configuration
  public static final String RALLY_TOKEN = "RALLY_TOKEN";
  public static final String RALLY_PATH = "RALLY_PATH";

  // TestRail configuration
  public static final String TESTRAIL_BASE_PATH = "TESTRAIL_BASE_PATH";
  public static final String TESTRAIL_USERNAME = "TESTRAIL_USERNAME";
  public static final String TESTRAIL_API_KEY = "TESTRAIL_API_KEY";
  public static final String TESTRAIL_PROJECT = "TESTRAIL_PROJECT";
  public static final String TESTRAIL_LOGGING_ENABLED = "TESTRAIL_LOGGING_ENABLED";
  // Optional: default output format ("md"/"markdown" or "html", default "html") applied by
  // testrail_get_case/testrail_get_all_cases/testrail_search_cases when the caller does not
  // explicitly pass a format parameter. Set to "markdown" to make every TestRail integration
  // (including internal callers like TestCasesGenerator's related-test-case search) return
  // clean Markdown by default, without needing per-call-site changes -- avoiding the token
  // bloat of raw HTML (which can carry 20-30x overhead from inline CSS styling).
  public static final String TESTRAIL_DEFAULT_FORMAT = "TESTRAIL_DEFAULT_FORMAT";

  // Bitrise configuration
  public static final String BITRISE_TOKEN = "BITRISE_TOKEN";
  public static final String BITRISE_BASE_PATH = "BITRISE_BASE_PATH";
  public static final String BITRISE_APP_SLUG = "BITRISE_APP_SLUG";

  // Jenkins configuration
  public static final String JENKINS_BASE_PATH = "JENKINS_BASE_PATH";
  public static final String JENKINS_USER = "JENKINS_USER";
  public static final String JENKINS_API_TOKEN = "JENKINS_API_TOKEN";

  // Xray configuration
  public static final String XRAY_CLIENT_ID = "XRAY_CLIENT_ID";
  public static final String XRAY_CLIENT_SECRET = "XRAY_CLIENT_SECRET";
  public static final String XRAY_BASE_PATH = "XRAY_BASE_PATH";

  // Rovo MCP configuration
  public static final String ROVO_MCP_URL = "ROVO_MCP_URL";
  public static final String ROVO_EMAIL = "ROVO_EMAIL";
  public static final String ROVO_API_TOKEN = "ROVO_API_TOKEN";
  public static final String ROVO_LOGIN_PASS_TOKEN = "ROVO_LOGIN_PASS_TOKEN";
  public static final String ROVO_AUTH_TYPE = "ROVO_AUTH_TYPE";
  public static final String ROVO_CLOUD_ID = "ROVO_CLOUD_ID";

  // Microsoft Teams configuration
  public static final String TEAMS_BASE_PATH = "TEAMS_BASE_PATH";
  public static final String TEAMS_CLIENT_ID = "TEAMS_CLIENT_ID";
  public static final String TEAMS_TENANT_ID = "TEAMS_TENANT_ID";
  public static final String TEAMS_SCOPES = "TEAMS_SCOPES";
  public static final String TEAMS_AUTH_METHOD = "TEAMS_AUTH_METHOD";
  public static final String TEAMS_AUTH_PORT = "TEAMS_AUTH_PORT";
  public static final String TEAMS_TOKEN_CACHE_PATH = "TEAMS_TOKEN_CACHE_PATH";
  public static final String TEAMS_REFRESH_TOKEN = "TEAMS_REFRESH_TOKEN";

  // DIAL configuration
  public static final String DIAL_BASE_PATH = "DIAL_BASE_PATH";
  public static final String DIAL_API_KEY = "DIAL_API_KEY";
  public static final String DIAL_API_VERSION = "DIAL_API_VERSION";


  public static final String IMAGE_MAX_DIMENSION = "IMAGE_MAX_DIMENSION";
  public static final String IMAGE_JPEG_QUALITY = "IMAGE_JPEG_QUALITY";

  // X-ray parallel fetch configuration
  public static final String XRAY_PARALLEL_FETCH_ENABLED = "XRAY_PARALLEL_FETCH_ENABLED";
  public static final String XRAY_PARALLEL_BATCH_SIZE = "XRAY_PARALLEL_BATCH_SIZE";
  public static final String XRAY_PARALLEL_THREADS = "XRAY_PARALLEL_THREADS";
  public static final String XRAY_PARALLEL_DELAY_MS = "XRAY_PARALLEL_DELAY_MS";
  public static final String XRAY_ENRICHMENT_ENABLED_BY_DEFAULT = "XRAY_ENRICHMENT_ENABLED_BY_DEFAULT";

  public String getGeminiApiKey() {
    return getValue(GEMINI_API_KEY);
  }

  public String getGeminiDefaultModel() {
    // Priority 1: GEMINI_MODEL (shorter, more intuitive)
    String model = getValue(GEMINI_MODEL_KEY);
    if (model != null && !model.trim().isEmpty() && !model.startsWith("$")) {
      return model;
    }

    // Priority 2: GEMINI_DEFAULT_MODEL (for backward compatibility)
    model = getValue(GEMINI_DEFAULT_MODEL_KEY);
    if (model != null && !model.trim().isEmpty() && !model.startsWith("$")) {
      return model;
    }

    // No hardcoded default - model must be explicitly configured
    return null;
  }

  public String getGeminiBasePath() {
    return getValue(GEMINI_BASE_PATH_KEY, DEFAULT_GEMINI_BASE_PATH);
  }

  // Microsoft Teams configuration
  public String getTeamsClientId() {
    return getValue(TEAMS_CLIENT_ID);
  }

  public String getTeamsTenantId() {
    return getValue(TEAMS_TENANT_ID, "common");
  }

  public String getTeamsScopes() {
    return getValue(TEAMS_SCOPES, 
      "User.Read Chat.Read ChatMessage.Read Mail.Read " +
      "Team.ReadBasic.All Channel.ReadBasic.All " +
      "openid profile email offline_access");
  }

  public String getTeamsAuthMethod() {
    return getValue(TEAMS_AUTH_METHOD, "device");
  }

  public int getTeamsAuthPort() {
    String value = getValue(TEAMS_AUTH_PORT);
    if (value == null || value.trim().isEmpty()) {
      return 8080;
    }
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException e) {
      return 8080;
    }
  }

  public String getTeamsTokenCachePath() {
    return getValue(TEAMS_TOKEN_CACHE_PATH, "./teams.token");
  }

  public String getTeamsRefreshToken() {
    return getValue(TEAMS_REFRESH_TOKEN);
  }

  // Microsoft SharePoint configuration (reuses Teams auth, adds Files.Read)
  public String getSharePointScopes() {
    // SharePoint needs Files.Read.All or Files.ReadWrite.All in addition to Teams scopes
    return getValue("SHAREPOINT_SCOPES", 
      "User.Read Chat.Read ChatMessage.Read Mail.Read " +
      "Team.ReadBasic.All Channel.ReadBasic.All " +
      "Files.Read.All Sites.Read.All " +
      "openid profile email offline_access");
  }

  // Ollama configuration
  public String getOllamaBasePath() {
    return getValue(OLLAMA_BASE_PATH, "http://localhost:11434");
  }

  public String getOllamaModel() {
    return getValue(OLLAMA_MODEL);
  }

  public int getOllamaNumCtx() {
    String value = getValue(OLLAMA_NUM_CTX);
    if (value == null || value.trim().isEmpty()) {
      return 16384;
    }
    try {
      return Integer.parseInt(value.trim());
    } catch (NumberFormatException e) {
      logger.warn("Invalid OLLAMA_NUM_CTX value: {}, using default 16384", value);
      return 16384;
    }
  }

  public int getOllamaNumPredict() {
    String value = getValue(OLLAMA_NUM_PREDICT);
    if (value == null || value.trim().isEmpty()) {
      return -1;
    }
    try {
      return Integer.parseInt(value.trim());
    } catch (NumberFormatException e) {
      logger.warn("Invalid OLLAMA_NUM_PREDICT value: {}, using default -1", value);
      return -1;
    }
  }

  public String getOllamaCustomHeaderNames() {
    return getValue("OLLAMA_CUSTOM_HEADER_NAMES");
  }

  public String getOllamaCustomHeaderValues() {
    return getValue("OLLAMA_CUSTOM_HEADER_VALUES");
  }

  // Anthropic configuration
  public String getAnthropicBasePath() {
    return getValue(ANTHROPIC_BASE_PATH, "https://api.anthropic.com/v1/messages");
  }

  public String getAnthropicModel() {
    return getValue(ANTHROPIC_MODEL);
  }

  public int getAnthropicMaxTokens() {
    String value = getValue(ANTHROPIC_MAX_TOKENS);
    if (value == null || value.trim().isEmpty()) {
      return 4096;
    }
    try {
      return Integer.parseInt(value.trim());
    } catch (NumberFormatException e) {
      logger.warn("Invalid ANTHROPIC_MAX_TOKENS value: {}, using default 4096", value);
      return 4096;
    }
  }

  public static final String ANTHROPIC_CUSTOM_HEADER_NAMES = "ANTHROPIC_CUSTOM_HEADER_NAMES";
  public static final String ANTHROPIC_CUSTOM_HEADER_VALUES = "ANTHROPIC_CUSTOM_HEADER_VALUES";

  public String getAnthropicCustomHeaderNames() {
    return getValue(ANTHROPIC_CUSTOM_HEADER_NAMES);
  }

  public String getAnthropicCustomHeaderValues() {
    return getValue(ANTHROPIC_CUSTOM_HEADER_VALUES);
  }

  // Bedrock configuration
  public String getBedrockBasePath() {
    String basePath = getValue(BEDROCK_BASE_PATH);
    String region = getBedrockRegion();
    if (basePath != null && !basePath.trim().isEmpty()) {
      return basePath;
    }
    if (region != null && !region.trim().isEmpty()) {
      return "https://bedrock-runtime." + region + ".amazonaws.com";
    }
    return null;
  }

  public String getBedrockRegion() {
    return getValue(BEDROCK_REGION);
  }

  public String getBedrockModelId() {
    return getValue(BEDROCK_MODEL_ID);
  }

  public String getBedrockBearerToken() {
    // Check AWS_BEARER_TOKEN_BEDROCK first (alternative name), then fall back to BEDROCK_BEARER_TOKEN
    String token = getValue(AWS_BEARER_TOKEN_BEDROCK);
    if (token != null && !token.trim().isEmpty() && !token.startsWith("$")) {
      return token;
    }
    return getValue(BEDROCK_BEARER_TOKEN);
  }

  public String getBedrockAccessKeyId() {
    return getValue(BEDROCK_ACCESS_KEY_ID);
  }

  public String getBedrockSecretAccessKey() {
    return getValue(BEDROCK_SECRET_ACCESS_KEY);
  }

  public String getBedrockSessionToken() {
    return getValue(BEDROCK_SESSION_TOKEN);
  }

  public int getBedrockMaxTokens() {
    String value = getValue(BEDROCK_MAX_TOKENS);
    if (value == null || value.trim().isEmpty()) {
      return 4096;
    }
    try {
      int maxTokens = Integer.parseInt(value.trim());
      // Validate minimum value
      if (maxTokens < 1) {
        logger.warn("Invalid BEDROCK_MAX_TOKENS value: {}, using default 4096", value);
        return 4096;
      }
      return maxTokens;
    } catch (NumberFormatException e) {
      logger.warn("Invalid BEDROCK_MAX_TOKENS value: {}, using default 4096", value);
      return 4096;
    }
  }

  public double getBedrockTemperature() {
    String value = getValue(BEDROCK_TEMPERATURE);
    if (value == null || value.trim().isEmpty()) {
      return 1.0;
    }
    try {
      double temperature = Double.parseDouble(value.trim());
      // Validate range 0.0-1.0
      if (temperature < 0.0) {
        logger.warn("Invalid BEDROCK_TEMPERATURE value: {}, using default 1.0", value);
        return 1.0;
      }
      if (temperature > 1.0) {
        logger.warn("BEDROCK_TEMPERATURE value {} exceeds maximum 1.0, using 1.0", value);
        return 1.0;
      }
      return temperature;
    } catch (NumberFormatException e) {
      logger.warn("Invalid BEDROCK_TEMPERATURE value: {}, using default 1.0", value);
      return 1.0;
    }
  }

  // OpenAI configuration
  public String getOpenAIApiKey() {
    return getValue(OPENAI_API_KEY);
  }

  public String getOpenAIBasePath() {
    return getValue(OPENAI_BASE_PATH, "https://api.openai.com/v1/chat/completions");
  }

  public String getOpenAIModel() {
    return getValue(OPENAI_MODEL);
  }

  public int getOpenAIMaxTokens() {
    String value = getValue(OPENAI_MAX_TOKENS);
    if (value == null || value.trim().isEmpty()) {
      return 4096; // Default max tokens for OpenAI
    }
    try {
      return Integer.parseInt(value.trim());
    } catch (NumberFormatException e) {
      logger.warn("Invalid OPENAI_MAX_TOKENS value: {}, using default 4096", value);
      return 4096;
    }
  }

  public double getOpenAITemperature() {
    String value = getValue(OPENAI_TEMPERATURE);
    if (value == null || value.trim().isEmpty()) {
      return -1; // Default: don't send temperature (let model use its default)
    }
    try {
      double temperature = Double.parseDouble(value.trim());
      // Allow negative values as a signal to skip sending temperature parameter
      // -1 means "don't send temperature, use model default"
      if (temperature < 0.0) {
        return temperature; // Return as-is (will be checked in OpenAIClient)
      }
      if (temperature > 2.0) {
        logger.warn("OPENAI_TEMPERATURE value {} exceeds maximum 2.0, using 2.0", value);
        return 2.0;
      }
      return temperature;
    } catch (NumberFormatException e) {
      logger.warn("Invalid OPENAI_TEMPERATURE value: {}, using default -1 (skip)", value);
      return -1;
    }
  }

  public String getOpenAIMaxTokensParamName() {
    // Default to max_completion_tokens for newer models (gpt-4-turbo, gpt-4o, o1-*, etc.)
    // Use "max_tokens" for older models (gpt-3.5-turbo, gpt-4 base)
    // Use empty string to skip sending the parameter
    return getValue(OPENAI_MAX_TOKENS_PARAM_NAME, "max_completion_tokens");
  }

  /**
   * JSON object whose fields are merged into every OpenAI chat request body,
   * e.g. {@code {"top_k":20,"min_p":0.0}}. Returns null when not set.
   */
  public String getOpenAIExtraBody() {
    return getValue(OPENAI_EXTRA_BODY);
  }

  public String getDefaultLLM() {
    return getValue(DEFAULT_LLM);
  }

  public String getDefaultTracker() {
    return getValue(DEFAULT_TRACKER);
  }

  public int getImageMaxDimension() {
    return Integer.parseInt(getValue(IMAGE_MAX_DIMENSION, "8000"));
  }

  public float getImageJpegQuality() {
    return Float.parseFloat(getValue(IMAGE_JPEG_QUALITY, "0.9"));
  }

    public boolean isCacheManagerLoggingEnabled() {
    String value = getValue("CACHE_MANAGER_LOGGING_ENABLED");
    if (value == null) {
      return false;
    }
    return Boolean.parseBoolean(value);
    }

  // TestRail configuration methods
  public String getTestRailBasePath() {
    return getValue(TESTRAIL_BASE_PATH);
  }

  public String getTestRailUsername() {
    return getValue(TESTRAIL_USERNAME);
  }

  public String getTestRailApiKey() {
    return getValue(TESTRAIL_API_KEY);
  }

  public String getTestRailProject() {
    return getValue(TESTRAIL_PROJECT);
  }

  public boolean isTestRailLoggingEnabled() {
    String value = getValue(TESTRAIL_LOGGING_ENABLED);
    if (value == null) {
      return false;
    }
    return Boolean.parseBoolean(value);
  }

  public String getTestRailDefaultFormat() {
    String value = getValue(TESTRAIL_DEFAULT_FORMAT);
    return (value == null || value.isBlank()) ? "html" : value;
  }

  // -------------------------------------------------------------------------
  // Bitrise
  // -------------------------------------------------------------------------

  public String getBitriseToken() {
    return getValue(BITRISE_TOKEN);
  }

  public String getBitriseBasePath() {
    String value = getValue(BITRISE_BASE_PATH);
    if (value == null || value.isEmpty()) {
      return "https://api.bitrise.io/v0.1";
    }
    return value;
  }

  public String getBitriseAppSlug() {
    return getValue(BITRISE_APP_SLUG);
  }

  // -------------------------------------------------------------------------
  // Jenkins
  // -------------------------------------------------------------------------

  public String getJenkinsBasePath() {
    String value = getValue(JENKINS_BASE_PATH);
    if (value == null || value.isEmpty()) {
      return "http://localhost:8080";
    }
    return value;
  }

  public String getJenkinsUser() {
    return getValue(JENKINS_USER);
  }

  public String getJenkinsApiToken() {
    return getValue(JENKINS_API_TOKEN);
  }

  // -------------------------------------------------------------------------
  // Rovo MCP
  // -------------------------------------------------------------------------

  public String getRovoMcpUrl() {
    String value = getValue(ROVO_MCP_URL);
    if (value == null || value.trim().isEmpty()) {
      return "https://mcp.atlassian.com/v2/mcp";
    }
    return value.trim();
  }

  public String getRovoEmail() {
    return getValue(ROVO_EMAIL);
  }

  public String getRovoApiToken() {
    return getValue(ROVO_API_TOKEN);
  }

  public String getRovoAuthType() {
    String authType = getValue(ROVO_AUTH_TYPE);
    return (authType != null && !authType.trim().isEmpty()) ? authType.trim() : "Basic";
  }

  public String getRovoLoginPassToken() {
    String email = getRovoEmail();
    String apiToken = getRovoApiToken();
    String authType = getRovoAuthType();

    if (email != null && !email.trim().isEmpty()
        && apiToken != null && !apiToken.trim().isEmpty()) {
      if ("Bearer".equalsIgnoreCase(authType)) {
        return apiToken.trim();
      }
      String credentials = email.trim() + ":" + apiToken.trim();
      return Base64.getEncoder().encodeToString(credentials.getBytes());
    }
    if ("Bearer".equalsIgnoreCase(authType)
        && apiToken != null && !apiToken.trim().isEmpty()) {
      return apiToken.trim();
    }

    return getValue(ROVO_LOGIN_PASS_TOKEN);
  }

  public String getRovoCloudId() {
    return getValue(ROVO_CLOUD_ID);
  }
}
