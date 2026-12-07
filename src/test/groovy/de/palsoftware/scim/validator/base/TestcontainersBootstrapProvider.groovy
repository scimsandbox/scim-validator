package de.palsoftware.scim.validator.base

/**
 * {@link ScimBootstrapProvider} implementation that starts a disposable
 * PostgreSQL database and SCIM API container via Testcontainers.
 *
 * Discovered automatically through the standard Java ServiceLoader mechanism
 * when this module's test classes are on the classpath (e.g., when running the
 * validator suite within this repository). Downstream consumers should provide
 * their own {@link ScimBootstrapProvider} on the classpath or configure
 * {@code SCIM_BASE_URL} / {@code SCIM_API_URL} explicitly.
 */
class TestcontainersBootstrapProvider implements ScimBootstrapProvider {

    @Override
    ScimRuntimeConfiguration bootstrap() {
        return ScimValidatorEnvironment.ensureStarted()
    }
}
