// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2024 EPAM Systems, Inc.

package com.github.istin.dmtools.pack;

import com.github.istin.dmtools.common.utils.PropertyReader;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Authenticated HTTP transport and GitHub Releases resolver for the Agent Pack
 * Registry ({@code DMTOOLS_PACK_REGISTRY}).
 *
 * <p>Supports:
 * <ul>
 *   <li>Bearer / custom-scheme token auth ({@code DMTOOLS_PACK_REGISTRY_TOKEN} +
 *       {@code DMTOOLS_PACK_REGISTRY_AUTH_SCHEME}, defaulting to {@code Bearer}),
 *       with fallback to {@code SOURCE_GITHUB_TOKEN} / {@code GH_TOKEN} /
 *       {@code GITHUB_TOKEN} for GitHub registries.</li>
 *   <li>Arbitrary custom HTTP headers ({@code DMTOOLS_PACK_REGISTRY_HEADERS} as a
 *       JSON object or {@code Header: Value} lines) for Artifactory/JFrog, GitLab
 *       Package Registry, corporate proxies, etc.</li>
 *   <li>Transparent private GitHub Releases resolution (browser URLs
 *       {@code https://github.com/<owner>/<repo>/releases/latest/download} and
 *       {@code /releases/download/<tag>}, API URLs
 *       {@code https://api.github.com/repos/<owner>/<repo>/releases/...}, and
 *       shorthand {@code github://<owner>/<repo>[@<tag>]}) via the GitHub Releases
 *       REST API + asset download endpoint ({@code Accept: application/octet-stream}).</li>
 *   <li>Cross-origin redirect safety: HTTP {@code 301/302/303/307/308} redirects
 *       to another origin (such as {@code objects.githubusercontent.com} / S3
 *       presigned URLs) strip {@code Authorization} and all custom registry
 *       headers so credentials never leak and S3 never rejects the request with
 *       {@code 400 Bad Request}.</li>
 * </ul>
 */
public final class PackRegistryHttp {

    private static final Logger logger = LogManager.getLogger(PackRegistryHttp.class);

    public static final String ENV_PACK_REGISTRY = PropertyReader.DMTOOLS_PACK_REGISTRY;
    public static final String ENV_PACK_REGISTRY_TOKEN = PropertyReader.DMTOOLS_PACK_REGISTRY_TOKEN;
    public static final String ENV_PACK_REGISTRY_AUTH_SCHEME = PropertyReader.DMTOOLS_PACK_REGISTRY_AUTH_SCHEME;
    public static final String ENV_PACK_REGISTRY_HEADERS = PropertyReader.DMTOOLS_PACK_REGISTRY_HEADERS;

    private static final int MAX_REDIRECTS = 10;

    /** {@code github://<owner>/<repo>} or {@code github://<owner>/<repo>@<tag|latest>}. */
    private static final Pattern GITHUB_SCHEME_BASE = Pattern.compile(
            "^github://([A-Za-z0-9._-]+)/([A-Za-z0-9._-]+?)(?:@([^/]+))?/?$");

    /** {@code github://<owner>/<repo>[@<tag>]/<asset>} produced by {@code <registry>/<asset>}. */
    private static final Pattern GITHUB_SCHEME_ASSET = Pattern.compile(
            "^github://([A-Za-z0-9._-]+)/([A-Za-z0-9._-]+?)(?:@([^/]+))?/([^/]+)$");

    /** {@code <origin>/<owner>/<repo>/releases/latest/download/<asset>}. */
    private static final Pattern GITHUB_BROWSER_LATEST_ASSET = Pattern.compile(
            "^(https?://[^/]+)/([A-Za-z0-9._-]+)/([A-Za-z0-9._-]+)/releases/latest/download/([^/?#]+)$");

    /** {@code <origin>/<owner>/<repo>/releases/download/<tag>/<asset>}. */
    private static final Pattern GITHUB_BROWSER_TAG_ASSET = Pattern.compile(
            "^(https?://[^/]+)/([A-Za-z0-9._-]+)/([A-Za-z0-9._-]+)/releases/download/([^/]+)/([^/?#]+)$");

    /** {@code <apiOrigin>(/api/v3)?/repos/<owner>/<repo>/releases/latest/<asset>}. */
    private static final Pattern GITHUB_API_LATEST_ASSET = Pattern.compile(
            "^(https?://[^/]+(?:/api/v3)?)/repos/([A-Za-z0-9._-]+)/([A-Za-z0-9._-]+)/releases/latest/([^/?#]+)$");

    /** {@code <apiOrigin>(/api/v3)?/repos/<owner>/<repo>/releases/tags/<tag>/<asset>}. */
    private static final Pattern GITHUB_API_TAG_ASSET = Pattern.compile(
            "^(https?://[^/]+(?:/api/v3)?)/repos/([A-Za-z0-9._-]+)/([A-Za-z0-9._-]+)/releases/tags/([^/]+)/([^/?#]+)$");

    private final OkHttpClient singleHopClient;
    private final Function<String, String> propLookup;
    private final Map<String, JSONObject> releaseCache = new LinkedHashMap<>();

    /** Minimal HTTP response holder (status 0 marks a transport error). */
    public static final class HttpResult {
        public final int statusCode;
        public final byte[] body;

        public HttpResult(int statusCode, byte[] body) {
            this.statusCode = statusCode;
            this.body = body;
        }
    }

    /** Parsed GitHub release asset coordinates. */
    public static final class GitHubReleaseAsset {
        public final String webOrigin;
        public final String apiBase;
        public final String owner;
        public final String repo;
        /** {@code null} when targeting {@code /releases/latest}. */
        public final String tag;
        public final String assetName;

        public GitHubReleaseAsset(String webOrigin, String apiBase, String owner,
                                  String repo, String tag, String assetName) {
            this.webOrigin = webOrigin;
            this.apiBase = apiBase;
            this.owner = owner;
            this.repo = repo;
            this.tag = tag;
            this.assetName = assetName;
        }

        public String releaseEndpoint() {
            String suffix = (tag == null || tag.isEmpty() || "latest".equals(tag))
                    ? "/releases/latest"
                    : "/releases/tags/" + tag;
            return apiBase + "/repos/" + owner + "/" + repo + suffix;
        }
    }

    public PackRegistryHttp() {
        this(defaultPropertyLookup());
    }

    public PackRegistryHttp(Function<String, String> propLookup) {
        this.propLookup = propLookup != null ? propLookup : defaultPropertyLookup();
        // Follow redirects manually so Authorization & custom secret headers are
        // stripped whenever a 301/302/303/307/308 crosses origins (e.g. GitHub API
        // -> objects.githubusercontent.com / S3 presigned URL).
        this.singleHopClient = new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
    }

    public static Function<String, String> defaultPropertyLookup() {
        return key -> {
            try {
                String val = new PropertyReader().getValue(key);
                if (val != null && !val.trim().isEmpty()) {
                    return val;
                }
            } catch (Exception ignored) {
                // fall back to System.getenv
            }
            return System.getenv(key);
        };
    }

    /** Looks up a configuration property/env var, returning trimmed non-empty or {@code null}. */
    public String lookup(String key) {
        String raw = propLookup.apply(key);
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * Normalizes a configured {@code DMTOOLS_PACK_REGISTRY} value: trims whitespace
     * and trailing slashes, and normalizes {@code github://<owner>/<repo>[@<tag>]}
     * or GitHub release URLs into a clean base prefix without trailing {@code /}.
     */
    public static String normalizeRegistryBase(String raw) {
        if (raw == null) {
            return null;
        }
        String url = raw.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        if (url.isEmpty()) {
            return null;
        }
        Matcher gh = GITHUB_SCHEME_BASE.matcher(url);
        if (gh.matches()) {
            String owner = gh.group(1);
            String repo = gh.group(2);
            String tag = gh.group(3);
            if (tag == null || tag.isEmpty() || "latest".equals(tag)) {
                return "https://github.com/" + owner + "/" + repo + "/releases/latest/download";
            }
            return "https://github.com/" + owner + "/" + repo + "/releases/download/" + tag;
        }
        // Normalize bare https://github.com/<owner>/<repo>/releases/latest -> .../latest/download
        if (url.matches("^https?://[^/]+/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+/releases/latest$")) {
            return url + "/download";
        }
        // Normalize https://github.com/<owner>/<repo>/releases/tag/<tag> -> .../releases/download/<tag>
        Matcher tagPage = Pattern.compile(
                "^(https?://[^/]+/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+)/releases/tag/([^/?#]+)$").matcher(url);
        if (tagPage.matches()) {
            return tagPage.group(1) + "/releases/download/" + tagPage.group(2);
        }
        return url;
    }

    /**
     * Parses {@code DMTOOLS_PACK_REGISTRY_HEADERS} from either a JSON object
     * ({@code {"X-JFrog-Art-Api":"...","Custom":"..."}}) or newline/semicolon
     * separated {@code Header: Value} pairs. Never logs raw header values.
     */
    public static Map<String, String> parseCustomHeaders(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return Collections.emptyMap();
        }
        String trimmed = raw.trim();
        Map<String, String> out = new LinkedHashMap<>();
        if (trimmed.startsWith("{")) {
            try {
                JSONObject obj = new JSONObject(trimmed);
                for (String key : obj.keySet()) {
                    String name = key == null ? "" : key.trim();
                    Object valObj = obj.opt(key);
                    String val = valObj == null || JSONObject.NULL.equals(valObj) ? "" : String.valueOf(valObj).trim();
                    if (isValidHeaderName(name) && isValidHeaderValue(val) && !val.isEmpty()) {
                        out.put(name, val);
                    }
                }
                return out;
            } catch (Exception e) {
                throw new AgentPackException("Invalid JSON in DMTOOLS_PACK_REGISTRY_HEADERS");
            }
        }
        String[] entries = trimmed.contains("\n") ? trimmed.split("\\r?\\n") : trimmed.split(";");
        for (String entry : entries) {
            String line = entry.trim();
            if (line.isEmpty()) {
                continue;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                throw new AgentPackException("Malformed header entry in DMTOOLS_PACK_REGISTRY_HEADERS (expected 'Header: Value')");
            }
            String name = line.substring(0, colon).trim();
            String val = line.substring(colon + 1).trim();
            if (!isValidHeaderName(name) || !isValidHeaderValue(val)) {
                throw new AgentPackException("Invalid header name or value in DMTOOLS_PACK_REGISTRY_HEADERS");
            }
            if (!val.isEmpty()) {
                out.put(name, val);
            }
        }
        return out;
    }

    private static boolean isValidHeaderName(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c <= 0x20 || c >= 0x7F || c == ':') {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidHeaderValue(String value) {
        return value != null && value.indexOf('\r') < 0 && value.indexOf('\n') < 0;
    }

    /**
     * Parses a URL as a GitHub Release asset reference (browser URL, GitHub REST API
     * pseudo-URL, or {@code github://} URL), or returns {@code null}.
     */
    public static GitHubReleaseAsset parseGitHubReleaseAsset(String url) {
        if (url == null) {
            return null;
        }
        Matcher m = GITHUB_SCHEME_ASSET.matcher(url);
        if (m.matches()) {
            return new GitHubReleaseAsset(
                    "https://github.com", "https://api.github.com",
                    m.group(1), m.group(2), m.group(3), m.group(4));
        }
        GitHubReleaseAsset browser = matchAssetPattern(url, GITHUB_BROWSER_LATEST_ASSET, GITHUB_BROWSER_TAG_ASSET, true);
        if (browser != null) {
            return browser;
        }
        return matchAssetPattern(url, GITHUB_API_LATEST_ASSET, GITHUB_API_TAG_ASSET, false);
    }

    private static GitHubReleaseAsset matchAssetPattern(String url, Pattern latestPattern,
                                                        Pattern tagPattern, boolean originIsWeb) {
        Matcher latest = latestPattern.matcher(url);
        if (latest.matches()) {
            String base = latest.group(1);
            String web = originIsWeb ? base : webOriginForApiBase(base);
            String api = originIsWeb ? apiBaseForWebOrigin(base) : base;
            return new GitHubReleaseAsset(web, api, latest.group(2), latest.group(3), null, latest.group(4));
        }
        Matcher tagged = tagPattern.matcher(url);
        if (tagged.matches()) {
            String base = tagged.group(1);
            String web = originIsWeb ? base : webOriginForApiBase(base);
            String api = originIsWeb ? apiBaseForWebOrigin(base) : base;
            return new GitHubReleaseAsset(web, api, tagged.group(2), tagged.group(3), tagged.group(4), tagged.group(5));
        }
        return null;
    }

    private static String apiBaseForWebOrigin(String origin) {
        if ("https://github.com".equalsIgnoreCase(origin)) {
            return "https://api.github.com";
        }
        return origin;
    }

    private static String webOriginForApiBase(String apiBase) {
        if ("https://api.github.com".equalsIgnoreCase(apiBase)) {
            return "https://github.com";
        }
        if (apiBase.toLowerCase(Locale.ROOT).endsWith("/api/v3")) {
            return apiBase.substring(0, apiBase.length() - "/api/v3".length());
        }
        return apiBase;
    }

    public static boolean isGitHubUrl(String url) {
        if (url == null) {
            return false;
        }
        if (url.startsWith("github://")) {
            return true;
        }
        String host = hostOf(url);
        if (host == null) {
            return false;
        }
        String lower = host.toLowerCase(Locale.ROOT);
        return "github.com".equals(lower) || "api.github.com".equals(lower);
    }

    /**
     * Resolves the effective auth token for {@code targetUrl}:
     * <ol>
     *   <li>{@code DMTOOLS_PACK_REGISTRY_TOKEN} when targeting the configured pack registry
     *       (or when no explicit {@code explicitGithubToken} overrides a non-registry URL).</li>
     *   <li>For GitHub URLs (or a GitHub-Release-shaped local test server when an explicit
     *       token was passed): {@code explicitGithubToken}, then {@code SOURCE_GITHUB_TOKEN},
     *       {@code GH_TOKEN}, {@code GITHUB_TOKEN}.</li>
     * </ol>
     */
    public String resolveToken(String targetUrl, String configuredRegistry, String explicitGithubToken) {
        boolean inRegistry = isWithinRegistry(targetUrl, configuredRegistry);
        if (inRegistry) {
            String regToken = lookup(ENV_PACK_REGISTRY_TOKEN);
            if (regToken != null) {
                return regToken;
            }
        }
        if (isGitHubUrl(targetUrl) || (inRegistry && isGitHubUrl(configuredRegistry))) {
            if (explicitGithubToken != null && !explicitGithubToken.trim().isEmpty()) {
                return explicitGithubToken.trim();
            }
            for (String key : new String[]{"SOURCE_GITHUB_TOKEN", "GH_TOKEN", "GITHUB_TOKEN"}) {
                String fallback = lookup(key);
                if (fallback != null) {
                    return fallback;
                }
            }
        } else if (explicitGithubToken != null && !explicitGithubToken.trim().isEmpty()
                && parseGitHubReleaseAsset(targetUrl) != null) {
            // Test seam: loopback mock GitHub Releases server with an explicit token.
            return explicitGithubToken.trim();
        }
        if (!inRegistry && configuredRegistry == null) {
            String regToken = lookup(ENV_PACK_REGISTRY_TOKEN);
            if (regToken != null && !isGitHubUrl(targetUrl)) {
                return regToken;
            }
        }
        return null;
    }

    private boolean isWithinRegistry(String targetUrl, String configuredRegistry) {
        if (targetUrl == null || configuredRegistry == null || configuredRegistry.isEmpty()) {
            return false;
        }
        String normReg = normalizeRegistryBase(configuredRegistry);
        if (normReg == null) {
            return false;
        }
        if (targetUrl.startsWith(normReg + "/") || targetUrl.equals(normReg)) {
            return true;
        }
        return sameOrigin(targetUrl, normReg);
    }

    /** Formats the {@code Authorization} header value using {@code DMTOOLS_PACK_REGISTRY_AUTH_SCHEME}. */
    public String formatAuthorizationValue(String token, boolean hasExplicitRegistryToken) {
        if (token == null || token.isEmpty()) {
            return null;
        }
        String scheme = hasExplicitRegistryToken ? lookup(ENV_PACK_REGISTRY_AUTH_SCHEME) : null;
        if (scheme == null || scheme.isEmpty()) {
            scheme = "Bearer";
        }
        if ("none".equalsIgnoreCase(scheme) || "raw".equalsIgnoreCase(scheme)) {
            return token;
        }
        // If caller already included the scheme prefix (e.g. "Bearer xxx" or "Basic xxx"), keep as-is.
        if (token.regionMatches(true, 0, scheme + " ", 0, scheme.length() + 1)) {
            return token;
        }
        return scheme + " " + token;
    }

    /** Builds origin-scoped headers (Accept + custom registry headers + Authorization). */
    public Map<String, String> buildHeaders(String targetUrl, String accept,
                                            String configuredRegistry, String explicitGithubToken) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (accept != null && !accept.isEmpty()) {
            headers.put("Accept", accept);
        }
        boolean inRegistry = isWithinRegistry(targetUrl, configuredRegistry);
        if (inRegistry) {
            headers.putAll(parseCustomHeaders(lookup(ENV_PACK_REGISTRY_HEADERS)));
        }
        boolean hasAuthorization = headers.keySet().stream()
                .anyMatch(k -> "authorization".equalsIgnoreCase(k));
        if (!hasAuthorization) {
            boolean explicitRegToken = inRegistry && lookup(ENV_PACK_REGISTRY_TOKEN) != null;
            String token = resolveToken(targetUrl, configuredRegistry, explicitGithubToken);
            if (token != null) {
                headers.put("Authorization", formatAuthorizationValue(token, explicitRegToken));
            }
        }
        return headers;
    }

    /**
     * Fetches an asset (catalog, {@code .zip}, or {@code .sha256}).
     *
     * <p>When {@code url} points to a GitHub Release asset AND either a token is
     * available or {@code url} uses the GitHub API / {@code github://} form, resolves
     * the release via the GitHub REST API and downloads the matching asset's API
     * {@code url} with {@code Accept: application/octet-stream} (the only way GitHub
     * serves private release assets — browser {@code /releases/.../download/...} URLs
     * return 404 on private repositories). Falls back to a direct HTTP GET for public
     * browser URLs or local HTTP servers that do not expose the Releases REST API.
     */
    public HttpResult fetchAsset(String url, String configuredRegistry, String explicitGithubToken) {
        GitHubReleaseAsset ghAsset = parseGitHubReleaseAsset(url);
        String token = resolveToken(url, configuredRegistry, explicitGithubToken);
        boolean apiStyleInput = url != null && (url.startsWith("github://") || url.contains("/repos/"));
        if (ghAsset != null && (token != null || apiStyleInput)) {
            HttpResult viaApi = fetchViaGitHubReleasesApi(ghAsset, configuredRegistry, explicitGithubToken);
            if (viaApi != null) {
                return viaApi;
            }
            if (apiStyleInput) {
                return new HttpResult(404, new byte[0]);
            }
        }
        Map<String, String> headers = buildHeaders(
                url, "application/octet-stream", configuredRegistry, explicitGithubToken);
        return getFollowingRedirects(url, headers);
    }

    /** Performs a JSON GET (e.g. GitHub Releases listing fallback) with safe redirects. */
    public HttpResult fetchJson(String url, String configuredRegistry, String explicitGithubToken) {
        Map<String, String> headers = buildHeaders(
                url, "application/vnd.github+json", configuredRegistry, explicitGithubToken);
        return getFollowingRedirects(url, headers);
    }

    /**
     * Searches earlier GitHub releases ({@code /repos/{owner}/{repo}/releases})
     * when a pinned pack asset 404s in the current release, downloading via the
     * asset API {@code url} when present (supports private repositories).
     */
    public HttpResult fetchFromEarlierGitHubReleases(String url, String configuredRegistry,
                                                     String explicitGithubToken) {
        return fetchFromEarlierGitHubReleases(url, configuredRegistry, explicitGithubToken, true);
    }

    public HttpResult fetchFromEarlierGitHubReleases(String url, String configuredRegistry,
                                                     String explicitGithubToken, boolean logFound) {
        GitHubReleaseAsset ghAsset = parseGitHubReleaseAsset(url);
        if (ghAsset == null) {
            return null;
        }
        String foundUrl = findAssetUrlInEarlierReleases(ghAsset, configuredRegistry, explicitGithubToken);
        if (foundUrl == null) {
            return null;
        }
        Map<String, String> headers = buildHeaders(
                foundUrl, "application/octet-stream", configuredRegistry, explicitGithubToken);
        if (!headers.containsKey("Authorization")) {
            String token = resolveToken(url, configuredRegistry, explicitGithubToken);
            if (token != null && sameOriginOrGitHubApi(ghAsset.apiBase, foundUrl)) {
                boolean explicitRegToken = isWithinRegistry(url, configuredRegistry)
                        && lookup(ENV_PACK_REGISTRY_TOKEN) != null;
                headers.put("Authorization", formatAuthorizationValue(token, explicitRegToken));
            }
        }
        HttpResult res = getFollowingRedirects(foundUrl, headers);
        if (res.statusCode == 200) {
            if (logFound) {
                System.err.println("Resolved pinned pack asset from earlier release -> "
                        + ghAsset.owner + "/" + ghAsset.repo + "/" + ghAsset.assetName);
            }
            return res;
        }
        return null;
    }

    /** Resolves a sibling {@code .sha256} from earlier releases when the zip came from there. */
    public String findAssetUrlInEarlierReleases(GitHubReleaseAsset ghAsset, String configuredRegistry,
                                                String explicitGithubToken) {
        for (int page = 1; page <= 3; page++) {
            String apiUrl = ghAsset.apiBase + "/repos/" + ghAsset.owner + "/" + ghAsset.repo
                    + "/releases?per_page=100&page=" + page;
            HttpResult res = fetchJson(apiUrl, configuredRegistry, explicitGithubToken);
            if (res.statusCode != 200) {
                return null;
            }
            try {
                JSONArray releases = new JSONArray(new String(res.body, StandardCharsets.UTF_8));
                if (releases.isEmpty()) {
                    return null;
                }
                for (int i = 0; i < releases.length(); i++) {
                    JSONObject rel = releases.optJSONObject(i);
                    String match = matchAssetDownloadUrl(rel, ghAsset);
                    if (match != null) {
                        return match;
                    }
                }
            } catch (Exception ignored) {
                return null;
            }
        }
        return null;
    }

    private HttpResult fetchViaGitHubReleasesApi(GitHubReleaseAsset ghAsset,
                                                 String configuredRegistry,
                                                 String explicitGithubToken) {
        String endpoint = ghAsset.releaseEndpoint();
        JSONObject release = releaseCache.get(endpoint);
        if (release == null) {
            Map<String, String> apiHeaders = buildHeaders(
                    endpoint, "application/vnd.github+json", configuredRegistry, explicitGithubToken);
            if (!apiHeaders.containsKey("Authorization")) {
                String token = resolveToken(
                        ghAsset.webOrigin + "/" + ghAsset.owner + "/" + ghAsset.repo,
                        configuredRegistry, explicitGithubToken);
                if (token != null) {
                    boolean explicitRegToken = lookup(ENV_PACK_REGISTRY_TOKEN) != null;
                    apiHeaders.put("Authorization", formatAuthorizationValue(token, explicitRegToken));
                }
            }
            HttpResult relRes = getFollowingRedirects(endpoint, apiHeaders);
            if (relRes.statusCode != 200) {
                // Local/plain HTTP registries or unserved API endpoints fall back to direct URL GET.
                return null;
            }
            try {
                release = new JSONObject(new String(relRes.body, StandardCharsets.UTF_8));
                releaseCache.put(endpoint, release);
            } catch (Exception e) {
                return null;
            }
        }
        String assetDownloadUrl = matchAssetDownloadUrl(release, ghAsset);
        if (assetDownloadUrl == null) {
            return new HttpResult(404, new byte[0]);
        }
        Map<String, String> dlHeaders = buildHeaders(
                assetDownloadUrl, "application/octet-stream", configuredRegistry, explicitGithubToken);
        if (!dlHeaders.containsKey("Authorization") && sameOriginOrGitHubApi(ghAsset.apiBase, assetDownloadUrl)) {
            String token = resolveToken(
                    ghAsset.webOrigin + "/" + ghAsset.owner + "/" + ghAsset.repo,
                    configuredRegistry, explicitGithubToken);
            if (token != null) {
                boolean explicitRegToken = lookup(ENV_PACK_REGISTRY_TOKEN) != null;
                dlHeaders.put("Authorization", formatAuthorizationValue(token, explicitRegToken));
            }
        }
        return getFollowingRedirects(assetDownloadUrl, dlHeaders);
    }

    private static String matchAssetDownloadUrl(JSONObject release, GitHubReleaseAsset ghAsset) {
        if (release == null) {
            return null;
        }
        JSONArray assets = release.optJSONArray("assets");
        if (assets == null) {
            return null;
        }
        String tag = release.optString("tag_name", "").trim();
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null || !ghAsset.assetName.equals(asset.optString("name", ""))) {
                continue;
            }
            // Prefer the REST API asset `url` (`/repos/<o>/<r>/releases/assets/<id>`):
            // with `Accept: application/octet-stream` it works for BOTH private and public repos.
            String apiAssetUrl = asset.optString("url", "").trim();
            if (!apiAssetUrl.isEmpty()) {
                return apiAssetUrl;
            }
            String browserUrl = asset.optString("browser_download_url", "").trim();
            if (!browserUrl.isEmpty()) {
                return browserUrl;
            }
            if (!tag.isEmpty()) {
                return ghAsset.webOrigin + "/" + ghAsset.owner + "/" + ghAsset.repo
                        + "/releases/download/" + tag + "/" + ghAsset.assetName;
            }
        }
        return null;
    }

    private static boolean sameOriginOrGitHubApi(String apiBase, String targetUrl) {
        return sameOrigin(apiBase, targetUrl) || isGitHubUrl(targetUrl);
    }

    /**
     * Executes a GET request, manually following up to {@link #MAX_REDIRECTS}
     * {@code 301/302/303/307/308} redirects and stripping {@code Authorization}
     * plus all custom headers whenever a redirect crosses origins (scheme/host/port).
     */
    public HttpResult getFollowingRedirects(String initialUrl, Map<String, String> initialHeaders) {
        String currentUrl = initialUrl;
        Map<String, String> currentHeaders = new LinkedHashMap<>(
                initialHeaders != null ? initialHeaders : Collections.emptyMap());
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            Request.Builder reqBuilder = new Request.Builder().url(currentUrl);
            for (Map.Entry<String, String> entry : currentHeaders.entrySet()) {
                reqBuilder.header(entry.getKey(), entry.getValue());
            }
            try (Response response = singleHopClient.newCall(reqBuilder.build()).execute()) {
                int status = response.code();
                String location = response.header("Location");
                if (isRedirectStatus(status) && location != null && !location.isEmpty() && hop < MAX_REDIRECTS) {
                    String nextUrl = resolveRedirectUrl(currentUrl, location);
                    if (!sameOrigin(currentUrl, nextUrl)) {
                        currentHeaders = stripSensitiveHeadersForCrossOrigin(currentHeaders);
                    }
                    currentUrl = nextUrl;
                    continue;
                }
                ResponseBody body = response.body();
                return new HttpResult(status, body != null ? body.bytes() : new byte[0]);
            } catch (IOException e) {
                logger.debug("Pack registry HTTP GET failed for {}: {}", safeUrlForLog(currentUrl), e.getMessage());
                return new HttpResult(0, new byte[0]);
            }
        }
        return new HttpResult(0, new byte[0]);
    }

    private static boolean isRedirectStatus(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static String resolveRedirectUrl(String baseUrl, String location) {
        try {
            return URI.create(baseUrl).resolve(location).toString();
        } catch (IllegalArgumentException e) {
            return location;
        }
    }

    /**
     * Keeps only safe content-negotiation headers (like {@code Accept} when non-API)
     * across cross-origin redirects; strips {@code Authorization}, cookies, tokens,
     * and every user-configured custom header so presigned S3 / GCS / Azure URLs
     * never receive foreign credentials.
     */
    static Map<String, String> stripSensitiveHeadersForCrossOrigin(Map<String, String> headers) {
        Map<String, String> clean = new LinkedHashMap<>();
        String accept = headers.get("Accept");
        if (accept != null && !"application/vnd.github+json".equalsIgnoreCase(accept)) {
            clean.put("Accept", accept);
        }
        return clean;
    }

    public static boolean sameOrigin(String urlA, String urlB) {
        try {
            URI a = URI.create(urlA);
            URI b = URI.create(urlB);
            String schemeA = a.getScheme() == null ? "" : a.getScheme().toLowerCase(Locale.ROOT);
            String schemeB = b.getScheme() == null ? "" : b.getScheme().toLowerCase(Locale.ROOT);
            String hostA = a.getHost() == null ? "" : a.getHost().toLowerCase(Locale.ROOT);
            String hostB = b.getHost() == null ? "" : b.getHost().toLowerCase(Locale.ROOT);
            if (schemeA.isEmpty() || hostA.isEmpty() || !schemeA.equals(schemeB) || !hostA.equals(hostB)) {
                return false;
            }
            return effectivePort(a) == effectivePort(b);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        if ("https".equalsIgnoreCase(uri.getScheme())) {
            return 443;
        }
        if ("http".equalsIgnoreCase(uri.getScheme())) {
            return 80;
        }
        return -1;
    }

    public static String hostOf(String url) {
        try {
            return URI.create(url).getHost();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Strips query parameters and userinfo before logging a URL (protects presigned S3 URLs). */
    public static String safeUrlForLog(String url) {
        if (url == null) {
            return null;
        }
        try {
            URI u = URI.create(url);
            StringBuilder sb = new StringBuilder();
            if (u.getScheme() != null) {
                sb.append(u.getScheme()).append("://");
            }
            if (u.getHost() != null) {
                sb.append(u.getHost());
                if (u.getPort() != -1) {
                    sb.append(':').append(u.getPort());
                }
            }
            if (u.getRawPath() != null) {
                sb.append(u.getRawPath());
            }
            return sb.length() > 0 ? sb.toString() : "<url>";
        } catch (IllegalArgumentException e) {
            int q = url.indexOf('?');
            return q >= 0 ? url.substring(0, q) : url;
        }
    }
}
