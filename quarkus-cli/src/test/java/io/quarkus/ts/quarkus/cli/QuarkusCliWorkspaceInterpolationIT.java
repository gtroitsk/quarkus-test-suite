package io.quarkus.ts.quarkus.cli;

import static io.quarkus.test.utils.MavenUtils.BATCH_MODE;
import static io.quarkus.test.utils.MavenUtils.DISPLAY_ERRORS;
import static io.quarkus.test.utils.MavenUtils.DISPLAY_VERSION;
import static io.quarkus.test.utils.MavenUtils.MVN_REPOSITORY_LOCAL;
import static io.quarkus.test.utils.MavenUtils.PACKAGE_GOAL;
import static io.quarkus.test.utils.MavenUtils.SKIP_PROGRESS;
import static io.quarkus.test.utils.MavenUtils.SKIP_TESTS;
import static io.quarkus.test.utils.MavenUtils.withProperty;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.regex.Matcher;

import jakarta.inject.Inject;

import org.apache.maven.model.Model;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.OS;

import io.quarkus.test.bootstrap.QuarkusCliClient;
import io.quarkus.test.bootstrap.QuarkusCliRestService;
import io.quarkus.test.scenarios.QuarkusScenario;
import io.quarkus.test.scenarios.annotations.DisabledOnNative;
import io.quarkus.test.util.QuarkusCLIUtils;
import io.quarkus.test.utils.Command;

@QuarkusScenario
@Tag("quarkus-cli")
@Tag("https://github.com/quarkusio/quarkus/issues/57381")
@DisabledOnNative(reason = "Only for JVM verification")
public class QuarkusCliWorkspaceInterpolationIT {


    private static final String MAVEN_VERSION = "3.10.0";
    private static final String DISTRIBUTION_URL = "https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/"
            + MAVEN_VERSION + "/apache-maven-" + MAVEN_VERSION + "-bin.zip";
    private static final String MAVEN_WRAPPER_PROPERTIES = ".mvn/wrapper/maven-wrapper.properties";
    private static final String DISTRIBUTION_URL_LINE = "(?m)^distributionUrl=.*$";

    private static final String PLATFORM_VERSION_PROPERTY = "quarkus.platform.version";
    private static final String UNINTERPOLATED_PLATFORM_VERSION = "${" + PLATFORM_VERSION_PROPERTY + "}";
    /** Version that is certain not to resolve, so that the build fails if the POM property is used. */
    private static final String UNRESOLVABLE_VERSION = "0.0.0-does-not-exist";

    private static final String WORKSPACE_DISCOVERY = withProperty("quarkus.bootstrap.workspace-discovery", "true");
    private static final String GENERATE_CODE_GOAL = "quarkus:generate-code";
    private static final String REST_EXTENSION = "quarkus-rest";

    @Inject
    static QuarkusCliClient cliClient;

    @Test
    public void platformVersionSuppliedOnlyOnCommandLine() throws Exception {
        QuarkusCliRestService app = createAppBuiltWithRestrictedInterpolationMaven("cli-prop-only");
        String platformVersion = getPlatformVersion(app);

        Model pom = QuarkusCLIUtils.getPom(app);
        pom.getProperties().remove(PLATFORM_VERSION_PROPERTY);
        QuarkusCLIUtils.savePom(app, pom);

        List<String> output = runMaven(app, withProperty(PLATFORM_VERSION_PROPERTY, platformVersion), WORKSPACE_DISCOVERY,
                GENERATE_CODE_GOAL);

        assertTrue(output.stream().noneMatch(line -> line.contains(UNINTERPOLATED_PLATFORM_VERSION)),
                "The platform version passed on the command line was not interpolated in the application POM. Output: "
                        + join(output));
    }

    @Test
    public void commandLinePropertyOverridesPomProperty() throws Exception {
        QuarkusCliRestService app = createAppBuiltWithRestrictedInterpolationMaven("cli-prop-override");
        String platformVersion = getPlatformVersion(app);

        Properties pinnedVersion = new Properties();
        pinnedVersion.setProperty(PLATFORM_VERSION_PROPERTY, UNRESOLVABLE_VERSION);
        QuarkusCLIUtils.changePropertiesInPom(app, pinnedVersion);

        List<String> output = runMaven(app, withProperty(PLATFORM_VERSION_PROPERTY, platformVersion), WORKSPACE_DISCOVERY,
                SKIP_TESTS, PACKAGE_GOAL);

        assertTrue(output.stream().noneMatch(line -> line.contains(UNRESOLVABLE_VERSION)),
                "The platform version pinned in the application POM was used instead of the one passed on the command "
                        + "line. Output: " + join(output));
    }

    private QuarkusCliRestService createAppBuiltWithRestrictedInterpolationMaven(String name) throws Exception {
        QuarkusCliRestService app = cliClient.createApplication(name,
                QuarkusCliClient.CreateApplicationRequest.defaults().withExtensions(REST_EXTENSION));
        pinMavenWrapperDistribution(app);
        return app;
    }

    private static void pinMavenWrapperDistribution(QuarkusCliRestService app) throws Exception {
        Path wrapperProperties = app.getServiceFolder().resolve(MAVEN_WRAPPER_PROPERTIES);
        assertTrue(Files.exists(wrapperProperties),
                "The generated application has no Maven Wrapper, so the Maven version it builds with cannot be "
                        + "controlled. Expected " + wrapperProperties);

        String original = Files.readString(wrapperProperties);
        String pinned = original.replaceAll(DISTRIBUTION_URL_LINE,
                Matcher.quoteReplacement("distributionUrl=" + DISTRIBUTION_URL));
        assertNotEquals(original, pinned,
                "No 'distributionUrl' entry found in " + wrapperProperties + ", content: " + original);

        Files.writeString(wrapperProperties, pinned);
    }

    private static String getPlatformVersion(QuarkusCliRestService app) throws Exception {
        String platformVersion = QuarkusCLIUtils.getPom(app).getProperties().getProperty(PLATFORM_VERSION_PROPERTY);
        assertTrue(platformVersion != null && !platformVersion.isBlank(),
                "The generated application POM does not define the '" + PLATFORM_VERSION_PROPERTY + "' property");
        return platformVersion;
    }

    /**
     * Runs the application's Maven Wrapper and fails the test with the complete build output when the build
     * does not succeed.
     */
    private static List<String> runMaven(QuarkusCliRestService app, String... args) {
        List<String> command = new ArrayList<>();
        command.add(mavenWrapperOf(app));
        // '-V' makes Maven print its version, which is asserted on below
        command.addAll(List.of(BATCH_MODE, DISPLAY_ERRORS, DISPLAY_VERSION, SKIP_PROGRESS));
        // the test suite may be run against a prepared Maven repository, the build under test needs it too
        String localRepository = System.getProperty(MVN_REPOSITORY_LOCAL);
        if (localRepository != null && !localRepository.isBlank()) {
            command.add(withProperty(MVN_REPOSITORY_LOCAL, localRepository));
        }
        command.addAll(List.of(args));

        List<String> output = new ArrayList<>();
        try {
            new Command(command).outputToLines(output).onDirectory(app.getServiceFolder()).runAndWait();
        } catch (Exception e) {
            fail("Maven build failed: " + e.getMessage() + System.lineSeparator() + join(output));
        }

        // guards against the wrapper being ignored, which would silently make these tests pass on a Maven
        // version that does not restrict interpolation in the first place
        String expectedBanner = "Apache Maven " + MAVEN_VERSION;
        assertTrue(output.stream().anyMatch(line -> line.contains(expectedBanner)),
                "The build did not run with " + expectedBanner + ". Output: " + join(output));

        return output;
    }

    private static String mavenWrapperOf(QuarkusCliRestService app) {
        String wrapper = OS.WINDOWS.isCurrentOs() ? "mvnw.cmd" : "mvnw";
        File executable = app.getServiceFolder().resolve(wrapper).toAbsolutePath().toFile();
        assertTrue(executable.isFile(), "The generated application has no " + wrapper + ", expected " + executable);
        return executable.toString();
    }

    private static String join(List<String> output) {
        return String.join(System.lineSeparator(), output);
    }
}
