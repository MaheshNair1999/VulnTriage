package com.vulntriage.ensemble;

import java.util.function.Supplier;

/**
 * A named method plus a factory that creates a fresh, untrained instance per fold.
 * {@code needsProbabilities} marks methods that read the models' token probabilities, so they can
 * only be applied to findings that have them.
 */
public record MethodSpec(String name, Kind kind, String description, Supplier<EnsembleMethod> factory,
                         boolean needsProbabilities) {

    public enum Kind { BASELINE, SINGLE, ENSEMBLE }

    public MethodSpec(String name, Kind kind, String description, Supplier<EnsembleMethod> factory) {
        this(name, kind, description, factory, false);
    }
}
