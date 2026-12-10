package ru.safeai.gateway.common.security;

import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Shared strict identity and lifetime checks for access tokens. */
public final class AccessJwtPolicy {
    private AccessJwtPolicy() { }

    public static UUID requireNonNil(UUID value, String field) {
        Objects.requireNonNull(value, field + " не должен быть null");
        if (value.getMostSignificantBits() == 0 && value.getLeastSignificantBits() == 0) {
            throw new IllegalArgumentException(field + " must not be a nil UUID");
        }
        return value;
    }

    public static UUID parseCanonicalUuid(String value) {
        UUID id = UUID.fromString(value);
        if (!id.toString().equals(value)) {
            throw new IllegalArgumentException("Noncanonical UUID");
        }
        return requireNonNil(id, "UUID");
    }

    /** Missing iat/exp are rejected; nbf is optional. */
    public static boolean validLifetime(
            @Nullable Instant issuedAt,
            @Nullable Instant expiresAt,
            @Nullable Instant notBefore,
            Instant now,
            Duration maxLifetime,
            Duration skew
    ) {
        return issuedAt != null && expiresAt != null
                && expiresAt.isAfter(issuedAt)
                && Duration.between(issuedAt, expiresAt).compareTo(maxLifetime) <= 0
                && Duration.between(now, issuedAt).compareTo(skew) <= 0
                && (notBefore == null || (!notBefore.isBefore(issuedAt) && notBefore.isBefore(expiresAt)));
    }
}
