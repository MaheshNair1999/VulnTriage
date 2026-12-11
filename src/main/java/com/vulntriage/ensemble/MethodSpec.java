package com.vulntriage.ensemble;

import java.util.function.Supplier;

/** A named method plus a factory that creates a fresh, untrained instance per fold. */
public record MethodSpec(String name, Kind kind, String description, Supplier<EnsembleMethod> factory) {

    public enum Kind { BASELINE, SINGLE, ENSEMBLE }
}
