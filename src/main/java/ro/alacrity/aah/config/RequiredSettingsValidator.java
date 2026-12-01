package ro.alacrity.aah.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.Ordered;
import org.springframework.core.PriorityOrdered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertySource;
import org.springframework.stereotype.Component;

/**
 * Refuses to start the application while a setting is missing or still has its example value.
 *
 * <p>Why this exists: Spring's configuration binder leaves an unresolved placeholder such as
 * {@code ${OIDC_CLIENT_SECRET}} in place as a literal string instead of failing. Without this check
 * the app would start with secrets whose "value" is public in this repository (the placeholder text,
 * or {@code change-me} copied from {@code .env.example}).
 *
 * <p>It runs as a {@link BeanFactoryPostProcessor}, which happens after the environment (including
 * test properties) is complete but before any bean is created, so nothing, such as the OIDC discovery
 * call, runs with a bad value.
 *
 * <p>Only setting names and the environment variables they come from are reported, never values.
 */
@Component
public class RequiredSettingsValidator implements BeanFactoryPostProcessor, EnvironmentAware, PriorityOrdered {

    /** Settings under these prefixes are checked. */
    static final List<String> CHECKED_PREFIXES = List.of(
            "app.",
            "spring.security.oauth2.client.",
            "spring.datasource.");

    static final String EXAMPLE_VALUE = "change-me";

    /** A {@code ${VARIABLE}} without a default; {@code ${VARIABLE:default}} never causes a problem. */
    private static final Pattern PLACEHOLDER_VARIABLE = Pattern.compile("\\$\\{([^}:]+)}");

    private ConfigurableEnvironment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = (ConfigurableEnvironment) environment;
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
        validate(environment);
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    /** Throws {@link InvalidSettingsException} if any checked setting is missing or still {@code change-me}. */
    static void validate(ConfigurableEnvironment environment) {
        List<String> problems = new ArrayList<>();
        for (String name : checkedPropertyNames(environment)) {
            String source = describeSource(environment, name);
            String value;
            try {
                value = environment.getProperty(name);
            } catch (IllegalArgumentException unresolvable) {
                // Thrown by the environment when a ${VARIABLE} has no value and no default.
                problems.add(name + " is missing" + source);
                continue;
            }
            if (value != null && value.contains("${")) {
                problems.add(name + " is missing" + source);
            } else if (value != null && value.isBlank() && !source.isEmpty()) {
                // A required ${VARIABLE} (no default) that is set but empty, e.g. passed through by
                // Docker Compose from an .env file that lacks it. Optional ${VARIABLE:} may be empty.
                problems.add(name + " is empty" + source);
            } else if (value != null && value.strip().equalsIgnoreCase(EXAMPLE_VALUE)) {
                problems.add(name + " is still '" + EXAMPLE_VALUE + "'" + source);
            }
        }
        if (!problems.isEmpty()) {
            throw new InvalidSettingsException(problems);
        }
    }

    /** Names of all settings under the checked prefixes, from every property source. */
    private static Set<String> checkedPropertyNames(ConfigurableEnvironment environment) {
        Set<String> names = new TreeSet<>();
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (source instanceof EnumerablePropertySource<?> enumerable) {
                for (String name : enumerable.getPropertyNames()) {
                    if (CHECKED_PREFIXES.stream().anyMatch(name::startsWith)) {
                        names.add(name);
                    }
                }
            }
        }
        return names;
    }

    /**
     * " (environment variable OIDC_CLIENT_ID)" when the raw value of the setting is a placeholder,
     * so the message tells the operator which variable to fix. Empty otherwise.
     */
    private static String describeSource(ConfigurableEnvironment environment, String name) {
        for (PropertySource<?> source : environment.getPropertySources()) {
            Object raw = source.getProperty(name);
            if (raw != null) {
                Matcher matcher = PLACEHOLDER_VARIABLE.matcher(raw.toString());
                List<String> variables = new ArrayList<>();
                while (matcher.find()) {
                    variables.add(matcher.group(1));
                }
                return variables.isEmpty() ? "" : " (environment variable " + String.join(", ", variables) + ")";
            }
        }
        return "";
    }

    /** The settings that prevented startup. */
    public static class InvalidSettingsException extends IllegalStateException {

        private final List<String> problems;

        InvalidSettingsException(List<String> problems) {
            super("Invalid configuration:\n  - " + String.join("\n  - ", problems));
            this.problems = List.copyOf(problems);
        }

        public List<String> problems() {
            return problems;
        }
    }
}
