package com.ahmetkeles.jobscheduler;

import com.ahmetkeles.jobscheduler.worker.handler.SleepJobHandler;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.library.freeze.FreezingArchRule;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.Architectures.layeredArchitecture;
import static com.tngtech.archunit.library.GeneralCodingRules.NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS;
import static com.tngtech.archunit.library.GeneralCodingRules.NO_CLASSES_SHOULD_USE_FIELD_INJECTION;

/** Rules that fail the build, so nobody has to repeat them in review. */
class GuardrailTest {

    private static final JavaClasses CLASSES = new ClassFileImporter()
            .withImportOption(new ImportOption.DoNotIncludeTests())
            .importPackages("com.ahmetkeles.jobscheduler");

    /** Today's uses are listed in src/test/archunit-frozen; the list may only shrink. */
    @Test
    void newCodeDoesNotReadTheServerClock() {
        FreezingArchRule.freeze(noClasses()
                .should().callMethod(Instant.class, "now")
                .because("each server's clock can differ, which breaks leases. "
                        + "Use database time for leases, or inject java.time.Clock"))
                .check(CLASSES);
    }

    @Test
    void codeDoesNotSleep() {
        noClasses()
                .that().doNotHaveFullyQualifiedName(SleepJobHandler.class.getName())
                .should().callMethod(Thread.class, "sleep", long.class)
                .because("a sleeping thread blocks other jobs. "
                        + "Schedule the work for later instead")
                .check(CLASSES);
    }

    @Test
    void codeUsesTheLoggerNotSystemOut() {
        NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS.check(CLASSES);
    }

    @Test
    void dependenciesArriveThroughTheConstructor() {
        NO_CLASSES_SHOULD_USE_FIELD_INJECTION.check(CLASSES);
    }

    @Test
    void layersOnlyDependDownwards() {
        layeredArchitecture().consideringOnlyDependenciesInLayers()
                .layer("config").definedBy("..jobscheduler.config..")
                .layer("api").definedBy("..jobscheduler.api..")
                .layer("worker").definedBy("..jobscheduler.worker..")
                .layer("service").definedBy("..jobscheduler.service..")
                .layer("repository").definedBy("..jobscheduler.repository..")
                .layer("domain").definedBy("..jobscheduler.domain..")
                .whereLayer("config").mayNotBeAccessedByAnyLayer()
                .whereLayer("worker").mayNotBeAccessedByAnyLayer()
                .whereLayer("api").mayOnlyBeAccessedByLayers("config")
                .whereLayer("service").mayOnlyBeAccessedByLayers("api", "worker")
                .whereLayer("repository").mayOnlyBeAccessedByLayers("service", "worker")
                .because("the API must go through a service, and the domain "
                        + "must not know about the database or the web")
                .check(CLASSES);
    }
}
