package com.zl.ai.gladosclaw.capability.marketplace;

import com.zl.ai.gladosclaw.capability.PackValidator;

import java.io.IOException;
import java.util.List;

/** A capability-pack archive failed structural, safety, or content validation. */
public class PackValidationException extends IOException {
    private final List<String> errors;
    private final PackValidator.Report report;

    public PackValidationException(List<String> errors) {
        this(errors, null);
    }

    public PackValidationException(List<String> errors, PackValidator.Report report) {
        super(String.join("; ", errors == null ? List.of("能力包校验失败") : errors));
        this.errors = errors == null || errors.isEmpty()
                ? List.of("能力包校验失败") : List.copyOf(errors);
        this.report = report;
    }

    public List<String> errors() {
        return errors;
    }

    /** Null when archive structure failed before a validator report could be produced. */
    public PackValidator.Report report() {
        return report;
    }
}
