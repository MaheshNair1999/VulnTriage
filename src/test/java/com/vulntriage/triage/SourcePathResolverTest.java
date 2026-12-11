package com.vulntriage.triage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class SourcePathResolverTest {

    @TempDir Path tmp;

    private Path makeFile(String rel) throws Exception {
        Path p = tmp.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, "x = 1\n");
        return p;
    }

    @Test
    void windowsAbsolutePath_resolvedUnderReposBase() throws Exception {
        Path file = makeFile("repos/defectdojo/dojo/views.py");
        String stored = "C:\\Users\\me\\OneDrive\\Desktop\\vulntriage\\target\\repos\\defectdojo\\dojo\\views.py";
        assertEquals(file, SourcePathResolver.resolve(tmp.resolve("repos").toString(), stored).orElseThrow());
    }

    @Test
    void windowsAbsolutePath_resolvedUnderRepoFolder() throws Exception {
        Path file = makeFile("defectdojo/dojo/views.py");
        String stored = "C:\\elsewhere\\repos\\defectdojo\\dojo\\views.py";
        assertEquals(file, SourcePathResolver.resolve(tmp.resolve("defectdojo").toString(), stored).orElseThrow());
    }

    @Test
    void existingAbsolutePath_usedDirectly_evenWithBlankBase() throws Exception {
        Path file = makeFile("a/b/c.py");
        assertEquals(file, SourcePathResolver.resolve("", file.toString()).orElseThrow());
    }

    @Test
    void relativePath_resolvedUnderBase() throws Exception {
        Path file = makeFile("proj/app/views.py");
        assertEquals(file, SourcePathResolver.resolve(tmp.resolve("proj").toString(), "app/views.py").orElseThrow());
    }

    @Test
    void longestSuffixWins() throws Exception {
        Path deep    = makeFile("repos/proj/app/views.py");
        makeFile("repos/app/views.py"); // shorter-suffix decoy
        String stored = "/old/machine/repos/proj/app/views.py";
        assertEquals(deep, SourcePathResolver.resolve(tmp.resolve("repos").toString(), stored).orElseThrow());
    }

    @Test
    void missingFile_returnsEmpty() {
        assertTrue(SourcePathResolver.resolve(tmp.toString(), "C:\\x\\nope.py").isEmpty());
        assertTrue(SourcePathResolver.resolve(tmp.toString(), null).isEmpty());
        assertTrue(SourcePathResolver.resolve("", "relative/only.py").isEmpty());
    }
}
