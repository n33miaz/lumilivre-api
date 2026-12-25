package br.com.lumilivre.api.architecture;

import java.net.http.HttpClient;
import java.time.Clock;

import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestTemplate;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.AccessTarget.CodeUnitAccessTarget;
import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

@AnalyzeClasses(packages = "br.com.lumilivre.api", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureRulesTest {

    @ArchTest
    static final ArchRule domainPoliciesAreFrameworkFree = noClasses()
            .that().resideInAPackage("..domain.policy..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "org.springframework..",
                    "jakarta.persistence..",
                    "org.hibernate..");

    @ArchTest
    static final ArchRule controllersDoNotUseRepositoriesDirectly = noClasses()
            .that().resideInAPackage("..controller..")
            .should().dependOnClassesThat().resideInAPackage("..repository..");

    @ArchTest
    static final ArchRule dtosDoNotDependOnJpaEntities = noClasses()
            .that().resideInAPackage("..dto..")
            .should().dependOnClassesThat().resideInAPackage("..model..");

    @ArchTest
    static final ArchRule httpClientsStayInInfraOrConfig = noClasses()
            .that().resideOutsideOfPackages("..service.infra..", "..config..")
            .should().dependOnClassesThat().belongToAnyOf(
                    RestTemplate.class,
                    RestClient.class,
                    HttpClient.class);

    /** Quem recebe um relogio le a hora so dele; outra leitura escapa do teste e pode cair em outro dia. */
    @ArchTest
    static final ArchRule classesWithAClockReadTheTimeOnlyFromIt = noClasses()
            .that(DescribedPredicate.describe("have a Clock field", ArchitectureRulesTest::hasClock))
            .should().accessTargetWhere(
                    DescribedPredicate.describe("now() is called without the clock", ArchitectureRulesTest::isNowWithoutClock));

    private static boolean hasClock(JavaClass type) {
        return type.getAllFields().stream().anyMatch(field -> field.getRawType().isAssignableTo(Clock.class));
    }

    private static boolean isNowWithoutClock(JavaAccess<?> access) {
        return access.getTargetOwner().getPackageName().equals("java.time")
                && access.getTarget() instanceof CodeUnitAccessTarget target
                && target.getName().equals("now")
                && target.getRawParameterTypes().stream().noneMatch(type -> type.isEquivalentTo(Clock.class));
    }
}
