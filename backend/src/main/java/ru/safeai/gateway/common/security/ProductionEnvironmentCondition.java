
package ru.safeai.gateway.common.security;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Enables production-only security invariants without depending on
 * exactly one Spring profile spelling.
 *
 * <p>The preferred signal is {@code safeai.environment=production}.
 * For rolling/backward compatibility, canonical and qualified
 * production profiles such as {@code prod}, {@code production},
 * {@code prod-k8s} and {@code production-eu} are also recognized.</p>
 */
public final class ProductionEnvironmentCondition implements Condition {

    private static final String ENVIRONMENT_PROPERTY =
            "safeai.environment";

    private static final Pattern PRODUCTION_NAME = Pattern.compile(
            "^(?:prod|production)(?:[-_.].+)?$",
            Pattern.CASE_INSENSITIVE
    );

    private static final Set<String> NON_PRODUCTION = Set.of(
            "local", "local-nginx", "dev", "development", "test", "auth-postgres-it");

    @Override
    public boolean matches(
            ConditionContext context,
            AnnotatedTypeMetadata metadata
    ) {
        Objects.requireNonNull(
                context,
                "context не должен быть null"
        );

        Environment environment = Objects.requireNonNull(
                context.getEnvironment(),
                "context.environment не должен быть null"
        );

        return isProduction(environment);
    }

    /**
     * Shared production detection for Spring conditions and validators.
     *
     * <p>An explicit production marker or any recognized active
     * production profile enables production invariants. Unknown or absent signals
     * also enable them; only explicitly recognized dev/test modes relax security.</p>
     *
     * @param environment Spring environment
     * @return true if production security invariants must be enabled
     */
    public static boolean isProduction(Environment environment) {
        Objects.requireNonNull(
                environment,
                "environment не должен быть null"
        );

        String explicitEnvironment =
                environment.getProperty(ENVIRONMENT_PROPERTY);

        if (explicitEnvironment != null
                && isProductionName(explicitEnvironment)) {
            return true;
        }

        String[] activeProfiles = Objects.requireNonNull(
                environment.getActiveProfiles(),
                "environment.activeProfiles не должен быть null"
        );

        // Every active profile must be known development/test to relax security.
        if (Arrays.stream(activeProfiles).anyMatch(profile -> !isNonProductionName(profile))) {
            return true;
        }
        if (explicitEnvironment != null && !explicitEnvironment.isBlank()) {
            return !isNonProductionName(explicitEnvironment);
        }
        // No deployment signal must not silently activate dev-only components.
        return activeProfiles.length == 0;
    }

    private static boolean isNonProductionName(String value) {
        return NON_PRODUCTION.contains(value.trim().toLowerCase(Locale.ROOT));
    }

    static boolean isProductionName(String value) {
        return PRODUCTION_NAME.matcher(value.trim()).matches();
    }
}
