package org.graylog.plugins.jira.client;

import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.databind.JsonNode;
import com.floreysoft.jmte.Engine;
import com.google.common.base.Splitter;
import com.google.common.base.Strings;

import org.graylog.events.notifications.EventNotificationModelData;
import org.graylog.plugins.jira.event.notifications.JiraEventNotificationConfig;
import org.graylog.plugins.jira.util.JsonUtil;
import org.graylog2.jackson.TypeReferences;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import okhttp3.ConnectionPool;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

@Singleton
public class JiraClient {

    private static final Logger LOG = LoggerFactory.getLogger(JiraClient.class);
    private static final String HEADER_AUTH = "Authorization";
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    private static final HexFormat HEX_UPPER = HexFormat.of().withUpperCase();
    private static final Pattern NEW_LINES = Pattern.compile("\\r\\n|\\n|\\r");

    // Jira field limits - longer values are rejected by Jira (HTTP 400) and the issue would not be created at all
    static final int MAX_SUMMARY_LENGTH = 255;
    static final int MAX_TEXT_LENGTH = 32_767;
    private static final String TRUNCATED_SUFFIX = "\n... [truncated]";

    // Protection of Graylog worker threads against catastrophic backtracking of user-defined hash regex
    private static final long REGEX_TIMEOUT_MS = 2_000;
    private static final int MAX_CACHED_ENTRIES = 64;
    // Max. size of Jira error response body included in exception message
    private static final long MAX_ERROR_BODY_BYTES = 4_096;

    private final Engine templateEngine;

    /*
     * Notifications run on Graylog job scheduler worker threads (a limited pool). The overall call timeout makes sure
     * a slow or hanging Jira can never block a worker for long. Idle connections are kept low - notifications are rare.
     */
    private final OkHttpClient baseClient = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .connectionPool(new ConnectionPool(2, 1, TimeUnit.MINUTES))
            .build();
    // Derived clients share connection pool and dispatcher with the base client
    private final ConcurrentMap<String, OkHttpClient> proxyClients = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Pattern> regexCache = new ConcurrentHashMap<>();

    @Inject
    public JiraClient(final Engine engine) {
        this.templateEngine = engine;
    }

    public void createIssue(final JiraEventNotificationConfig config, final EventNotificationModelData model) {
        final OkHttpClient client = httpClient(config.proxyURL());

        final Map<String, Object> templateData = JsonUtil.convertValue(model, TypeReferences.MAP_STRING_OBJECT);
        templateData.put("graylog_url", config.graylogURL());
        final JiraIssue jiraIssue = createIssueCreationRequest(config, model, templateData);

        // Duplicate search is enabled by the Jira hash field (the Graylog hash field and regex are only optional
        // sources for the hash value - see createMessageHash)
        if (!Strings.isNullOrEmpty(config.searchGraylogHashJiraField()) && jiraIssue.getMessageHash() != null) {
            final String duplicateIssueId = searchForDuplicateIssue(client, config, jiraIssue);
            if (duplicateIssueId != null) {
                LOG.debug("Duplicate JIRA issue detected with {} - issue will not be created", duplicateIssueId);
                if (!Strings.isNullOrEmpty(config.duplicateIssueComment())) {
                    addIssueComment(client, config, duplicateIssueId, templateData);
                }
                return;
            }
        }

        // Create issue
        final HttpUrl url = constructURL(config.jiraURL(), "rest/api/2/issue");
        final RequestBody reqBody = RequestBody.create(jiraIssue.toJsonString(), JSON);
        final Request req = new Request.Builder()
                .url(url)
                .addHeader(HEADER_AUTH, basicAuthHeaderValue(config))
                .post(reqBody)
                .build();
        if (LOG.isDebugEnabled()) {
            LOG.debug("Request: {}", req);
        }

        // Response
        try (final Response res = client.newCall(req).execute()) {
            if (res.body() == null) {
                throw new JiraClientException("Jira (issue create) returned null body");
            }
            if (!res.isSuccessful()) {
                if (LOG.isDebugEnabled()) {
                    LOG.debug(res.toString());
                }
                throw new JiraClientException("Jira (issue create) returned client error. HTTP Status=" + res.code()
                        + ", response=" + errorBody(res));
            }
        } catch (final IOException ex) {
            throw new JiraClientException("Failed to send POST request to Jira (issue create).", ex);
        }
    }

    private HttpUrl constructURL(final String jiraURL, final String apiPart) {
        String baseUrl = jiraURL;
        if (!jiraURL.endsWith("/")) {
            baseUrl += "/";
        }
        final HttpUrl url = HttpUrl.parse(baseUrl + apiPart);
        if (url == null) {
            throw new JiraClientException("Jira URL is in invalid format. URL=" + jiraURL);
        }
        return url;
    }

    /**
     * @return ID of first duplicate issue
     */
    private String searchForDuplicateIssue(final OkHttpClient client, final JiraEventNotificationConfig config,
                                           final JiraIssue jiraIssue) {
        final String jql = "project = " + config.projectKey()
                           + (Strings.isNullOrEmpty(config.searchFilterJQL()) ? " " : " " + config.searchFilterJQL() + " ")
                           + "AND \"" + parseJiraField(config.searchGraylogHashJiraField())[1]
                           + "\" ~ \"" + escapeJqlString(jiraIssue.getMessageHash()) + "\"";

        final HttpUrl url = constructURL(config.jiraURL(), "rest/api/2/search").newBuilder()
                .addQueryParameter("jql", jql)
                .addQueryParameter("startAt", "0")
                .addQueryParameter("maxResults", "1")
                .addQueryParameter("fields", "id,key")
                .build();
        final Request req = new Request.Builder()
                .url(url)
                .addHeader(HEADER_AUTH, basicAuthHeaderValue(config))
                .get()
                .build();
        if (LOG.isDebugEnabled()) {
            LOG.debug("Request: {}", req);
        }

        try (final Response res = client.newCall(req).execute()) {
            if (res.body() == null) {
                throw new JiraClientException("Jira (issue search) returned null body");
            }
            if (!res.isSuccessful()) {
                if (LOG.isDebugEnabled()) {
                    LOG.debug(res.toString());
                }
                throw new JiraClientException("Jira (issue search) returned client error. HTTP Status=" + res.code()
                        + ", response=" + errorBody(res));
            }
            final String jsonData = res.body().string();
            final JsonNode issues = JsonUtil.readValue(jsonData, JsonNode.class).path("issues");
            if (issues.isArray() && !issues.isEmpty()) {
                return issues.get(0).path("id").asText(null);
            }
            return null; // no duplicates found
        } catch (final JacksonException ex) {
            throw new IllegalStateException("Failed to read JIRA (issue search) response body.", ex);
        } catch (final IOException ex) {
            throw new JiraClientException("Failed to send GET request to JIRA (issue search).", ex);
        }
    }

    private void addIssueComment(final OkHttpClient client, final JiraEventNotificationConfig config,
            final String issueId, final Map<String, Object> model) {
        final HttpUrl url = constructURL(config.jiraURL(), "rest/api/2/issue/" + issueId + "/comment").newBuilder()
                .build();

        final String commentJson;
        try {
            commentJson = JsonUtil.writeValueAsString(
                    Map.of("body", truncate(buildMessage(config.duplicateIssueComment(), model), MAX_TEXT_LENGTH)));
        } catch (final JacksonException ex) {
            throw new IllegalStateException("Failed to build Jira comment payload as JSON format.", ex);
        }
        final RequestBody reqBody = RequestBody.create(commentJson, JSON);
        final Request req = new Request.Builder()
                .url(url)
                .addHeader(HEADER_AUTH, basicAuthHeaderValue(config))
                .post(reqBody)
                .build();
        if (LOG.isDebugEnabled()) {
            LOG.debug("Request: {}", req);
        }

        try (final Response res = client.newCall(req).execute()) {
            if (res.body() == null) {
                throw new JiraClientException("Jira (issue comment) returned null body");
            }
            if (!res.isSuccessful()) {
                if (LOG.isDebugEnabled()) {
                    LOG.debug(res.toString());
                }
                throw new JiraClientException("Jira (issue comment) returned client error. HTTP Status=" + res.code()
                        + ", response=" + errorBody(res));
            }
        } catch (final IOException ex) {
            throw new JiraClientException("Failed to send POST request to JIRA (issue comment).", ex);
        }
    }

    private String basicAuthHeaderValue(final JiraEventNotificationConfig config) {
        final String auth = config.credUsername() + ":" + config.credPassword();
        return "Basic " + Base64.getEncoder().encodeToString(auth.getBytes(StandardCharsets.UTF_8));
    }

    private JiraIssue createIssueCreationRequest(final JiraEventNotificationConfig config,
                                                 final EventNotificationModelData model,
                                                 final Map<String, Object> templateData) {
        final String issueDesc = buildMessage(config.issueDescription(), templateData);

        String messageHash = createMessageHash(config, model, issueDesc);

        // hash is calculated from full description (above), truncation only protects the Jira request
        return new JiraIssue(
            config.projectKey(),
            truncate(buildMessage(config.issueSummary(), templateData).strip(), MAX_SUMMARY_LENGTH),
            truncate(issueDesc, MAX_TEXT_LENGTH),
            config.issueType(),
            config.issueAssigneeName(),
            config.issuePriority(),
            parseDelimitedValues(config.issueLabels()),
            parseDelimitedValues(config.issueComponents()),
            config.issueEnvironment(),
            parseJiraField(config.searchGraylogHashJiraField())[0],
            messageHash,
            parseMapValues(config.issueCustomFields())
        );
    }

    public String createMessageHash(JiraEventNotificationConfig config, EventNotificationModelData model, String issueDesc) {
        if (Strings.isNullOrEmpty(config.searchGraylogHashJiraField())) {
            return null;
        }
        if (config.searchGraylogHashField() != null) {
            final String msgHash = model.backlog().stream()
                .findFirst()
                .map(ms -> ms.getField(config.searchGraylogHashField()))
                .map(Object::toString)
                .orElse(null);
            if (!Strings.isNullOrEmpty(msgHash)) {
                return msgHash;
            }
        }
        String valueForHash = null;
        if (config.searchGraylogHashRegex() != null) {
            valueForHash = extractValueForHash(config.searchGraylogHashRegex(), issueDesc);
        }

        if (Strings.isNullOrEmpty(valueForHash)) {
            valueForHash = issueDesc; // use whole description since hash is required
        }
        if (valueForHash.isBlank()) {
            return null;
        }

        return calculateHash(valueForHash);
    }

    public String extractValueForHash(String graylogHashRegex, String description) {
        final Pattern pattern;
        try {
            pattern = cached(regexCache, graylogHashRegex, Pattern::compile);
        } catch (final PatternSyntaxException e) {
            LOG.warn("Invalid duplicate search regex <{}> - whole description is used for hash", graylogHashRegex);
            return null;
        }
        final Matcher matcher = pattern.matcher(new TimeLimitedCharSequence(description, REGEX_TIMEOUT_MS));

        final StringBuilder sb = new StringBuilder();
        try {
            if (matcher.find()) {
                int i = 0;
                do {
                    sb.append(matcher.group(i++));
                } while (i < matcher.groupCount());
            }
        } catch (final TimeLimitedCharSequence.TimeoutException e) {
            LOG.warn("Duplicate search regex <{}> evaluation exceeded {} ms - whole description is used for hash",
                    graylogHashRegex, REGEX_TIMEOUT_MS);
            return null;
        }
        return !sb.isEmpty() ? sb.toString() : null;
    }

    public static String calculateHash(String text) {
        try {
            final MessageDigest md = MessageDigest.getInstance("MD5");
            md.update(text.getBytes(StandardCharsets.UTF_8));
            return HEX_UPPER.formatHex(md.digest());
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("Failed to create message hash", e);
        }
    }

    private OkHttpClient httpClient(final String proxyURL) {
        if (Strings.isNullOrEmpty(proxyURL) || proxyURL.isBlank()) {
            return baseClient;
        }
        return cached(proxyClients, proxyURL.trim(),
                url -> baseClient.newBuilder().proxy(buildProxy(url)).build());
    }

    /**
     * Small bounded cache - values depend only on notification configuration, so the number of entries is low.
     */
    private static <V> V cached(final ConcurrentMap<String, V> cache, final String key,
                                final java.util.function.Function<String, V> loader) {
        final V value = cache.get(key);
        if (value != null) {
            return value;
        }
        if (cache.size() >= MAX_CACHED_ENTRIES) {
            cache.clear();
        }
        return cache.computeIfAbsent(key, loader);
    }

    private static String errorBody(final Response res) {
        try {
            return res.peekBody(MAX_ERROR_BODY_BYTES).string();
        } catch (final IOException e) {
            return "<unable to read response body: " + e.getMessage() + ">";
        }
    }

    static String truncate(final String text, final int maxLength) {
        if (text == null || text.length() <= maxLength) {
            return text;
        }
        int end = maxLength - TRUNCATED_SUFFIX.length();
        if (Character.isHighSurrogate(text.charAt(end - 1))) {
            end--; // do not split surrogate pair
        }
        return text.substring(0, end) + TRUNCATED_SUFFIX;
    }

    private Proxy buildProxy(final String proxyURL) {
        final URI uri;
        try {
            uri = new URI(proxyURL.trim());
        } catch (final URISyntaxException e) {
            throw new JiraClientException("Proxy URL is in invalid format. Proxy URL=" + proxyURL, e);
        }
        if (uri.getHost() == null) {
            throw new JiraClientException("Proxy URL is in invalid format, expected http(s)://HOST:PORT. Proxy URL=" + proxyURL);
        }
        int port = uri.getPort();
        if (port == -1) {
            port = "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
        }
        return new Proxy(Proxy.Type.HTTP, new InetSocketAddress(uri.getHost(), port));
    }

    /**
     * Escapes value to be safely used inside double-quoted JQL string.
     */
    static String escapeJqlString(final String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private String buildMessage(final String msgTemplate, final Map<String, Object> model) {
        final String template;
        if (Strings.isNullOrEmpty(msgTemplate)) {
            template = JiraEventNotificationConfig.DEFAULT_ISSUE_DESCRIPTION;
        } else {
            template = msgTemplate;
        }
        return NEW_LINES.matcher(templateEngine.transform(template, model)).replaceAll("\n");
    }

    private Set<String> parseDelimitedValues(final String delimitedString) {
        if (Strings.isNullOrEmpty(delimitedString)) {
            return new HashSet<>();
        }
        // Jira rejects empty values (and labels with spaces) - "a; b;" must not fail issue creation
        return Arrays.stream(delimitedString.split(";"))
                .map(String::trim)
                .filter(v -> !v.isEmpty())
                .collect(Collectors.toCollection(java.util.LinkedHashSet::new));
    }

    /**
     * @return array of custom field id and it's name
     */
    private String[] parseJiraField(final String jiraField) {
        if (Strings.isNullOrEmpty(jiraField)) {
            return new String[] {"", ""};
        }
        if (!jiraField.contains("=")) {
            throw new JiraClientException("Jira field is incorrectly formed. Expected '{id}={name}', but got: '" + jiraField + "'");
        }
        return jiraField.split("=", 2);
    }

    private Map<String, String> parseMapValues(final String mapString) {
        if (Strings.isNullOrEmpty(mapString)) {
            return new HashMap<>();
        }
        try {
            return Splitter.on(',').trimResults().omitEmptyStrings()
                    .withKeyValueSeparator(Splitter.on('=').limit(2).trimResults())
                    .split(mapString);
        } catch (final IllegalArgumentException e) {
            throw new JiraClientException("Issue custom fields are incorrectly formed. Expected 'key1=value1,key2=value2', but got: '"
                    + mapString + "'", e);
        }
    }
}
