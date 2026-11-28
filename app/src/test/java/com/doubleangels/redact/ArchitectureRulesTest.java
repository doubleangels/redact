package com.doubleangels.redact;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.assignableTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;

import org.junit.BeforeClass;
import org.junit.Test;

/**
 * The privacy rules CLAUDE.md states in prose, checked against the compiled app classes, where a
 * static import or a fully qualified name can't hide a dependency. One rule per test, so a
 * failure names the rule it broke.
 */
public class ArchitectureRulesTest {

    private static final String APP = "com.doubleangels.redact";
    private static final String SENTRY = APP + ".sentry..";

    private static JavaClasses app;

    @BeforeClass
    public static void importAppClasses() {
        // The app's own classes only: the unit tests' classes live in the same packages.
        ImportOption mainOnly = location -> !location.contains("UnitTest") && !location.contains("/test/");
        app = new ClassFileImporter().withImportOption(mainOnly).importPackages(APP);
    }

    /** Everything the app reports goes through SentryManager; only the sentry package starts or calls the SDK. */
    @Test
    public void onlyTheSentryPackage_callsTheSentrySdkDirectly() {
        noClasses().that().resideOutsideOfPackage(SENTRY)
                .should().dependOnClassesThat().haveFullyQualifiedName("io.sentry.Sentry")
                .because("everything the app reports goes through SentryManager")
                .check(app);
    }

    @Test
    public void nothingOutsideTheSentryPackage_usesTheScrubber() {
        noClasses().that().resideOutsideOfPackage(SENTRY)
                .should().dependOnClassesThat().haveFullyQualifiedName(SENTRY.replace("..", "") + ".SentryPrivacyScrubber")
                .because("what the SDK collects is scrubbed in its before* callbacks, not by callers")
                .check(app);
    }

    /** A new network path anywhere else fails here: private data never leaves the phone. */
    @Test
    public void onlyTheUpdateCheck_andSentryManager_touchTheNetworkPackage() {
        noClasses().that().haveNameNotMatching(APP.replace(".", "\\.") + "\\.update\\.UpdateChecker(\\$.*)?")
                .and().haveNameNotMatching(APP.replace(".", "\\.") + "\\.sentry\\.SentryManager(\\$.*)?")
                .should().dependOnClassesThat().resideInAPackage("java.net..")
                .because("the only network requests are the update check and Sentry's own transport")
                .check(app);
    }

    @Test
    public void sentryManager_usesTheNetworkPackageOnlyForItsExceptionTypes() {
        noClasses().that().haveNameMatching(APP.replace(".", "\\.") + "\\.sentry\\.SentryManager(\\$.*)?")
                .should().dependOnClassesThat(resideInAPackage("java.net..").and(not(assignableTo(Exception.class))))
                .because("SentryManager only names network exceptions to classify them")
                .check(app);
    }

    /** The cleaning code stays free of UI, so it can be reasoned about and tested on its own. */
    @Test
    public void theMetadataPackage_dependsOnNoUi() {
        noClasses().that().resideInAPackage(APP + ".metadata..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "android.view..", "android.widget..", "androidx.fragment..", "androidx.appcompat..")
                .orShould().dependOnClassesThat().areAssignableTo("android.app.Activity")
                .check(app);
    }
}
