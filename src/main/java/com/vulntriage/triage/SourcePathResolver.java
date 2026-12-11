package com.vulntriage.triage;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Locates the source file of a finding on this machine.
 *
 * <p>Findings store the path the scanner reported, which is often absolute and from
 * another OS — e.g. {@code C:\Users\me\...\repos\defectdojo\dojo\views.py} in a database
 * scanned on Windows and opened on Linux. Joining such a path onto a base folder never
 * exists, and the prompt silently got "(source context not available)".
 *
 * <p>Resolution order:
 * <ol>
 *   <li>The stored path itself, if it is absolute and exists here.</li>
 *   <li>Successively shorter suffixes of the stored path under {@code baseDir}
 *       (longest first), so {@code .../repos/defectdojo/dojo/views.py} matches
 *       {@code <base>/defectdojo/dojo/views.py} or {@code <base>/dojo/views.py}.</li>
 * </ol>
 */
public final class SourcePathResolver {

    private SourcePathResolver() {}

    /**
     * @param baseDir    folder to search under (repos root or the repository's own folder); may be blank
     * @param storedPath the finding's file path as stored in the database
     * @return the existing file, or empty if none matches
     */
    public static Optional<Path> resolve(String baseDir, String storedPath) {
        if (storedPath == null || storedPath.isBlank()) return Optional.empty();

        // 1. Stored path as-is (absolute path from this machine)
        try {
            Path direct = Paths.get(storedPath);
            if (direct.isAbsolute() && Files.isRegularFile(direct)) return Optional.of(direct);
        } catch (InvalidPathException ignored) {
            // e.g. a Windows path on Linux, or vice versa — fall through to suffix matching
        }

        if (baseDir == null || baseDir.isBlank()) return Optional.empty();

        // 2. Normalise separators, drop a Windows drive letter, split into segments
        String normalised = storedPath.replace('\\', '/').replaceFirst("^[A-Za-z]:", "");
        List<String> segments = new ArrayList<>();
        for (String s : normalised.split("/")) {
            if (!s.isEmpty() && !s.equals(".")) segments.add(s);
        }

        Path base;
        try {
            base = Paths.get(baseDir);
        } catch (InvalidPathException e) {
            return Optional.empty();
        }

        for (int i = 0; i < segments.size(); i++) {
            try {
                Path candidate = base.resolve(String.join("/", segments.subList(i, segments.size())));
                if (Files.isRegularFile(candidate)) return Optional.of(candidate);
            } catch (InvalidPathException ignored) {
                // segment not valid on this OS — try a shorter suffix
            }
        }
        return Optional.empty();
    }
}
