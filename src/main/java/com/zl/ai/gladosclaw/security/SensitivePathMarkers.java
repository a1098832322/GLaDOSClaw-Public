package com.zl.ai.gladosclaw.security;

import java.util.List;

/**
 * Single source of truth for sensitive-path markers shared by the approval
 * layer ({@link ApprovalPolicyEngine}), the outbound media boundary and the
 * process-sandbox read masking (§4.5 / E5: macOS and Linux must use the same
 * list, never two copies).
 */
public final class SensitivePathMarkers {

    /**
     * Path fragments whose contents are secrets or host control state.
     *
     * <p>Approval uses these to force a human; the sandbox uses them to mask
     * reads inside the confined process. Because both consumers share this one
     * list, adding a path here protects approval, media egress and sandboxed
     * reads together.</p>
     */
    public static final List<String> MARKERS = List.of(
            "/.ssh", "/.gnupg", "/.aws", "/.kube", "/.docker/config.json",
            "/.glados/config.json", "/.glados/.env", "/.netrc", "/.npmrc", "/.pypirc",
            "/etc/", "/private/etc/", "/var/root", "/library/keychains",
            "/.password-store", "/.config/gcloud", "/.azure", "/id_rsa", "/id_ed25519");

    private SensitivePathMarkers() { }
}
