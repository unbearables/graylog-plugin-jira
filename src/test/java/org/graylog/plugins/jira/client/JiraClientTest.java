package org.graylog.plugins.jira.client;

import com.floreysoft.jmte.Engine;
import com.google.common.collect.ImmutableList;

import org.graylog.events.notifications.EventNotificationModelData;
import org.graylog.plugins.jira.event.notifications.JiraEventNotificationConfig;
import org.graylog2.plugin.MessageSummary;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class JiraClientTest {

    JiraClient jiraClient = new JiraClient(new Engine());

    @Test
    void createMessageHash_field_success() {
        final String graylogHashField = "msg_hash";
        final String expectedHash = "hash-abc";

        final JiraEventNotificationConfig config = mock();
        when(config.searchGraylogHashJiraField()).thenReturn("field_id=Field name");
        when(config.searchGraylogHashField()).thenReturn(graylogHashField);
        final EventNotificationModelData model = mock();
        final MessageSummary messageSummary = mock();
        when(messageSummary.getField(graylogHashField)).thenReturn(expectedHash);
        when(model.backlog()).thenReturn(ImmutableList.of(messageSummary));

        final String generatedMessageHash = jiraClient.createMessageHash(config, model, "desc");
        assertNotNull(generatedMessageHash);
        assertEquals(expectedHash, generatedMessageHash);
    }

    @Test
    void createMessageHash_field_fail() {
        final String graylogHashField = "msg_hash";

        final JiraEventNotificationConfig config = mock();
        when(config.searchGraylogHashJiraField()).thenReturn("field_id=Field name");
        when(config.searchGraylogHashField()).thenReturn(graylogHashField);
        final EventNotificationModelData model = mock();
        final MessageSummary messageSummary = mock();
        when(messageSummary.getField(graylogHashField)).thenReturn(null);
        when(model.backlog()).thenReturn(ImmutableList.of(messageSummary));

        final String issueDesc = "desc";

        final String generatedMessageHash = jiraClient.createMessageHash(config, model, issueDesc);
        assertNotNull(generatedMessageHash);
        assertEquals(JiraClient.calculateHash(issueDesc), generatedMessageHash);
    }

    @Test
    void createMessageHash_regex_success() {
        final JiraEventNotificationConfig config = mock();
        when(config.searchGraylogHashJiraField()).thenReturn("field_id=Field name");
        when(config.searchGraylogHashField()).thenReturn(null);
        when(config.searchGraylogHashRegex()).thenReturn("(?<=msg=)[\\S\\s]*?(?=,\\w*=)");
        final EventNotificationModelData model = mock();

        final String issueDesc = "msg=abc,field1=def";

        final String generatedMessageHash = jiraClient.createMessageHash(config, model, issueDesc);
        assertNotNull(generatedMessageHash);
        assertEquals(JiraClient.calculateHash("abc"), generatedMessageHash);
    }

    @Test
    void createMessageHash_regex_fail() {
        final JiraEventNotificationConfig config = mock();
        when(config.searchGraylogHashJiraField()).thenReturn("field_id=Field name");
        when(config.searchGraylogHashField()).thenReturn(null);
        when(config.searchGraylogHashRegex()).thenReturn("(?<=msg=)[\\S\\s]*?(?=,\\w*=)");
        final EventNotificationModelData model = mock();

        final String issueDesc = "field1=def,field2=ghi";

        final String generatedMessageHash = jiraClient.createMessageHash(config, model, issueDesc);
        assertNotNull(generatedMessageHash);
        assertEquals(JiraClient.calculateHash(issueDesc), generatedMessageHash);
    }

    @Test
    void calculateHash_isUppercaseHexMd5() {
        // must stay stable - hashes are stored in already created Jira issues
        assertEquals("900150983CD24FB0D6963F7D28E17F72", JiraClient.calculateHash("abc"));
        assertEquals("D41D8CD98F00B204E9800998ECF8427E", JiraClient.calculateHash(""));
    }

    @Test
    void escapeJqlString_escapesQuotesAndBackslashes() {
        assertEquals("ABC123", JiraClient.escapeJqlString("ABC123"));
        assertEquals("a\\\"b\\\\c", JiraClient.escapeJqlString("a\"b\\c"));
    }

    @Test
    void defaultIssueDescription_rendersWithoutLeftovers() {
        final Map<String, Object> model = Map.of(
                "event_definition_title", "My definition",
                "event", Map.of("message", "Something happened", "fields", Map.of("f1", "v1")),
                "backlog", List.of(Map.of("index", "graylog_0", "id", "msg1")),
                "graylog_url", "https://graylog.example.com");
        final String rendered = new Engine().transform(JiraEventNotificationConfig.DEFAULT_ISSUE_DESCRIPTION, model);

        assertTrue(rendered.contains("*Title:* My definition"));
        assertTrue(rendered.contains("*Message:* Something happened"));
        assertTrue(rendered.contains("f1: v1"));
        assertTrue(rendered.contains("Graylog link: https://graylog.example.com/messages/graylog_0/msg1"));
        assertFalse(rendered.contains("${"));
        assertFalse(rendered.endsWith("\""));
    }

    @Test
    void truncate_keepsShortTextAndLimitsLongText() {
        assertEquals("short", JiraClient.truncate("short", 10));
        assertNull(JiraClient.truncate(null, 10));

        final String longText = "x".repeat(JiraClient.MAX_TEXT_LENGTH + 100);
        final String truncated = JiraClient.truncate(longText, JiraClient.MAX_TEXT_LENGTH);
        assertEquals(JiraClient.MAX_TEXT_LENGTH, truncated.length());
        assertTrue(truncated.endsWith("[truncated]"));
    }

    @Test
    void truncate_doesNotSplitSurrogatePair() {
        final String suffix = "\n... [truncated]";
        final int max = 20;
        final int cut = max - suffix.length();
        // emoji (surrogate pair) exactly on the cut position
        final String text = "a".repeat(cut - 1) + "\uD83D\uDE00" + "b".repeat(30);
        final String truncated = JiraClient.truncate(text, max);
        assertFalse(Character.isHighSurrogate(truncated.charAt(truncated.length() - suffix.length() - 1)));
    }

    @Test
    void extractValueForHash_catastrophicRegexTimesOut() {
        // classic catastrophic backtracking pattern - without the guard this would run for ages
        final String input = "a".repeat(50) + "!";
        final long start = System.nanoTime();
        assertNull(jiraClient.extractValueForHash("^(a+)+$", input));
        final long tookMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(tookMs < 10_000, "regex evaluation should be aborted, took " + tookMs + " ms");
    }

    @Test
    void extractValueForHash_invalidRegexFallsBack() {
        assertNull(jiraClient.extractValueForHash("([unclosed", "desc"));
    }

    @Test
    void customFieldsValidation() {
        final JiraEventNotificationConfig.Builder builder = JiraEventNotificationConfig.builder()
                .jiraURL("https://jira.example.com").credUsername("u").credPassword("p")
                .projectKey("ABC").issueType("Bug");

        assertFalse(builder.issueCustomFields("custom1=dog, custom2=bear,").build().validate().failed());
        assertTrue(builder.issueCustomFields("custom1=dog,custom2").build().validate().failed());
    }
}
