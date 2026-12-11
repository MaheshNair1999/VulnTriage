package com.vulntriage.ensemble;

import java.util.Comparator;
import java.util.Objects;
import java.util.OptionalDouble;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One ensemble member: a model used with one prompt version. The same model with two prompt
 * versions counts as two voters, because the prompt changes its verdicts.
 */
public record Voter(String model, String promptVersion) implements Comparable<Voter> {

    private static final Pattern SIZE = Pattern.compile("(\\d+(?:\\.\\d+)?)b(?![a-z])", Pattern.CASE_INSENSITIVE);
    private static final Comparator<Voter> ORDER =
        Comparator.comparing(Voter::model).thenComparing(Voter::promptVersion);

    public Voter {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(promptVersion, "promptVersion");
    }

    /** Display id, e.g. {@code qwen3:8b @ v1.0}. */
    public String id() {
        return model + " @ " + promptVersion;
    }

    /** Parses {@code model@prompt} (the last '@' separates the two). */
    public static Voter parse(String text) {
        int at = text.lastIndexOf('@');
        if (at <= 0 || at == text.length() - 1) {
            throw new IllegalArgumentException("Expected model@promptVersion, got: " + text);
        }
        return new Voter(text.substring(0, at).trim(), text.substring(at + 1).trim());
    }

    /**
     * Parameter count in billions from an Ollama tag such as {@code qwen3:14b} or
     * {@code llama3.1:8b-instruct}; empty when the tag has no size (e.g. cloud models).
     */
    public OptionalDouble sizeBillions() {
        int colon = model.lastIndexOf(':');
        if (colon < 0) return OptionalDouble.empty();
        Matcher m = SIZE.matcher(model.substring(colon + 1));
        return m.find() ? OptionalDouble.of(Double.parseDouble(m.group(1))) : OptionalDouble.empty();
    }

    @Override
    public int compareTo(Voter other) {
        return ORDER.compare(this, other);
    }
}
