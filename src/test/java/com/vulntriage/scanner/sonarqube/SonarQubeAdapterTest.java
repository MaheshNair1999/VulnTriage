package com.vulntriage.scanner.sonarqube;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vulntriage.scanner.api.RawFinding;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class SonarQubeAdapterTest {

    @TempDir Path repo;

    @Test
    void issuesSearchUrl_filtersByProjectsParameter() {
        String url = SonarQubeAdapter.issuesSearchUrl("http://localhost:9000", "netbox", 1, 500);
        assertTrue(url.contains("?projects=netbox"), url);
        assertFalse(url.contains("projectKeys"), "SonarQube 26.x ignores projectKeys and returns every project's issues");
    }

    @Test
    void parseIssue_readsSnippetAndStripsProjectKey() throws Exception {
        Path file = repo.resolve("netbox/core/views.py");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "a = 1\nb = 2\nc = 3\nip = '104.192.138.240'\nd = 4\ne = 5\nf = 6\ng = 7\n");

        JsonNode issue = new ObjectMapper().readTree("""
            {"rule":"python:S1313","severity":"MINOR","message":"Make sure using this hardcoded IP address is safe here.",
             "type":"SECURITY_HOTSPOT","component":"netbox:netbox/core/views.py","line":4,
             "textRange":{"startLine":4,"endLine":4}}
            """);
        RawFinding f = SonarQubeAdapter.parseIssue(issue, "netbox", repo.toString());

        assertEquals("netbox/core/views.py", f.getFilePath());
        assertEquals(4, f.getLineNumber());
        assertNotNull(f.getCodeSnippet());
        assertTrue(f.getCodeSnippet().contains(">>> ip = '104.192.138.240'"), f.getCodeSnippet());
        assertTrue(f.getCodeSnippet().contains("    a = 1"));
        assertFalse(f.getCodeSnippet().contains("g = 7"), "only 3 context lines after");
    }

    @Test
    void readSnippet_marksWholeMultiLineRange() throws Exception {
        Path file = repo.resolve("m.py");
        Files.writeString(file, "1\n2\n3\n4\n5\n");
        String s = SonarQubeAdapter.readSnippet(repo.toString(), "m.py", 2, 3);
        assertTrue(s.contains(">>> 2") && s.contains(">>> 3") && s.contains("    4"), s);
    }

    @Test
    void readSnippet_missingFileOrLine_returnsNull() throws Exception {
        Files.writeString(repo.resolve("short.py"), "only\n");
        assertNull(SonarQubeAdapter.readSnippet(repo.toString(), "nope.py", 1, 1));
        assertNull(SonarQubeAdapter.readSnippet(repo.toString(), "short.py", 50, 50));
        assertNull(SonarQubeAdapter.readSnippet(repo.toString(), "short.py", 0, 0), "file-level issue has no line");
    }
}
