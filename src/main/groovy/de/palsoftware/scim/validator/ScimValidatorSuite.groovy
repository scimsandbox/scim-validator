package de.palsoftware.scim.validator

import org.junit.platform.suite.api.IncludeClassNamePatterns
import org.junit.platform.suite.api.SelectPackages
import org.junit.platform.suite.api.Suite

/**
 * Selects the requirement specs ({@code Rfc<NNNN><Area>Spec}, {@code Rfc<NNNN><Area>ImplicitSpec},
 * and {@code ScimImplicit<Area>Spec}) in the specs package.
 */
@Suite
@SelectPackages("de.palsoftware.scim.validator.specs")
@IncludeClassNamePatterns(".*(Rfc\\d+\\w*|ScimImplicit\\w*)Spec")
class ScimValidatorSuite {
}
