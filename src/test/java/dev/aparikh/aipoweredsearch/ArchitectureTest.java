package dev.aparikh.aipoweredsearch;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.enofex.taikai.Taikai;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;

/**
 * Executable architecture and convention rules. AGENTS.md explains the rules; this test is what
 * enforces them, for people and coding agents alike.
 *
 * <p>If a rule fails, fix the code. Do not delete, disable or loosen a rule to get a green build; a
 * change to a rule is a change to the quality policy and needs its own explanation and review.
 *
 * <p>Ordered first (see {@code junit-platform.properties}) so a structural mistake is reported
 * before the container-backed suite runs. Pure bytecode analysis (ArchUnit): no Spring context and
 * no containers start.
 */
@Order(1)
class ArchitectureTest {

  private static final String BASE_PACKAGE = "dev.aparikh.aipoweredsearch";

  /** Each direct sub-package is a module: no cycles, no use of another module's internals. */
  @Test
  void modulesHaveNoCyclesAndKeepTheirInternals() {
    ApplicationModules.of(AiPoweredSearchApplication.class).verify();
  }

  @Test
  void codeFollowsJavaSpringAndTestConventions() {
    Taikai.builder()
        .namespace(BASE_PACKAGE)
        .java(
            java ->
                java.noUsageOfSystemOutOrErr()
                    .methodsShouldNotDeclareGenericExceptions()
                    .utilityClassesShouldBeFinalAndHavePrivateConstructor()
                    .imports(imports -> imports.shouldHaveNoCycles())
                    .naming(
                        naming ->
                            naming
                                .classesShouldNotMatch(".*Impl")
                                .interfacesShouldNotHavePrefixI()))
        .spring(
            spring ->
                spring
                    .noAutowiredFields()
                    .noInjectionIntoStaticFields()
                    .boot(boot -> boot.applicationClassShouldResideInPackage(BASE_PACKAGE))
                    .configurations(configurations -> configurations.namesShouldMatch(".+Config"))
                    .controllers(
                        controllers ->
                            controllers
                                .shouldBeAnnotatedWithRestController()
                                .namesShouldEndWithController()
                                .shouldNotDependOnOtherControllers()
                                .shouldNotDependOnRepositories()
                                .shouldBePackagePrivate()))
        // A disabled test is a gate that has been switched off; see AGENTS.md.
        .test(
            test ->
                test.junit(
                    junit ->
                        junit
                            .classesShouldNotBeAnnotatedWithDisabled()
                            .methodsShouldNotBeAnnotatedWithDisabled()))
        .build()
        .checkAll();
  }

  /** Search and indexing are separate features; what they share lives in solr and embedding. */
  @Test
  void searchAndIndexingDoNotDependOnEachOther() {
    noClasses()
        .that()
        .resideInAPackage(BASE_PACKAGE + ".search..")
        .should()
        .dependOnClassesThat()
        .resideInAPackage(BASE_PACKAGE + ".indexing..")
        .check(productionClasses());
    noClasses()
        .that()
        .resideInAPackage(BASE_PACKAGE + ".indexing..")
        .should()
        .dependOnClassesThat()
        .resideInAPackage(BASE_PACKAGE + ".search..")
        .check(productionClasses());
  }

  /** The Solr and embedding building blocks must stay usable without the features built on them. */
  @Test
  void buildingBlocksDoNotDependOnFeatures() {
    noClasses()
        .that()
        .resideInAnyPackage(BASE_PACKAGE + ".solr..", BASE_PACKAGE + ".embedding..")
        .should()
        .dependOnClassesThat()
        .resideInAnyPackage(BASE_PACKAGE + ".search..", BASE_PACKAGE + ".indexing..")
        .check(productionClasses());
  }

  /** Controllers are transport only: Solr is reached through a service, never from a controller. */
  @Test
  void controllersDoNotTalkToSolrDirectly() {
    noClasses()
        .that()
        .haveSimpleNameEndingWith("Controller")
        .should()
        .dependOnClassesThat()
        .resideInAPackage("org.apache.solr.client..")
        .check(productionClasses());
  }

  private static JavaClasses productionClasses() {
    return new ClassFileImporter()
        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
        .importPackages(BASE_PACKAGE);
  }
}
