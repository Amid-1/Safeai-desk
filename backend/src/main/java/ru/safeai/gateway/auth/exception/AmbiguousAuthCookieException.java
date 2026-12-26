package ru.safeai.gateway.auth.exception;

import org.springframework.security.authentication.BadCredentialsException;

/** Multiple cookie occurrences are ambiguous even when values are identical or empty. */
public final class AmbiguousAuthCookieException extends BadCredentialsException {
    @java.io.Serial
    private static final long serialVersionUID = 1L;

    public AmbiguousAuthCookieException() {
        super("Ambiguous authentication credentials");
    }
}
