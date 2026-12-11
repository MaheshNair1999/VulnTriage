package com.vulntriage.ensemble;

import java.util.List;

/**
 * A way of turning the voters' verdicts for one finding into a single verdict.
 * A fresh instance is created per cross-validation fold; {@link #fit} sees only that
 * fold's training findings.
 */
public interface EnsembleMethod {

    /** Learn any parameters from labelled training findings (no-op for fixed rules). */
    void fit(List<EnsembleSample> train);

    Prediction predict(EnsembleSample sample);
}
