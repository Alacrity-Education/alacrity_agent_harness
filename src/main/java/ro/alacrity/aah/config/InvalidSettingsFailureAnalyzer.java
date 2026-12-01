package ro.alacrity.aah.config;

import org.springframework.boot.diagnostics.AbstractFailureAnalyzer;
import org.springframework.boot.diagnostics.FailureAnalysis;

import ro.alacrity.aah.config.RequiredSettingsValidator.InvalidSettingsException;

/** Turns a failed settings check into a short startup message instead of a long stack trace. */
class InvalidSettingsFailureAnalyzer extends AbstractFailureAnalyzer<InvalidSettingsException> {

    @Override
    protected FailureAnalysis analyze(Throwable rootFailure, InvalidSettingsException cause) {
        return new FailureAnalysis(
                "AAH refuses to start because these settings are missing or still have their example value:\n  - "
                        + String.join("\n  - ", cause.problems()),
                "Set the listed environment variables (see .env.example) to real values and start again.",
                cause);
    }
}
