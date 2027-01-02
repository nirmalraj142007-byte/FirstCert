import net.ltgt.gradle.errorprone.CheckSeverity
import net.ltgt.gradle.errorprone.errorprone

plugins {
    alias(libs.plugins.spotless) apply false
    alias(libs.plugins.errorprone) apply false
    alias(libs.plugins.jmh) apply false
}

subprojects {
    apply(plugin = "java")
    apply(plugin = "com.diffplug.spotless")
    apply(plugin = "net.ltgt.errorprone")

    group = "firstcert"
    version = "0.1.0"

    repositories { mavenCentral() }

    extensions.configure<JavaPluginExtension> {
        toolchain { languageVersion = JavaLanguageVersion.of(25) }
    }

    val libs = rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs")

    dependencies {
        add("compileOnly", libs.findLibrary("jspecify").get())
        add("errorprone", libs.findLibrary("errorprone-core").get())
        add("errorprone", libs.findLibrary("nullaway").get())
        add("testCompileOnly", libs.findLibrary("jspecify").get())
        add("testImplementation", platform(libs.findLibrary("junit-bom").get()))
        add("testImplementation", libs.findLibrary("junit-jupiter").get())
        add("testImplementation", libs.findLibrary("jqwik").get())
        add("testRuntimeOnly", libs.findLibrary("junit-platform-launcher").get())
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
        options.errorprone {
            check("NullAway", CheckSeverity.ERROR)
            option("NullAway:AnnotatedPackages", "firstcert")
        }
    }

    extensions.configure<com.diffplug.gradle.spotless.SpotlessExtension> {
        java {
            target("src/**/*.java")
            googleJavaFormat(libs.findVersion("google-java-format").get().requiredVersion)
        }
    }

    val jqwikTries = (findProperty("jqwikTries") ?: "1000").toString()

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        systemProperty("jqwik.tries.default", jqwikTries)
        testLogging { events("failed") }
    }

    tasks.named<Test>("test") {
        useJUnitPlatform { excludeTags("stress", "fuzz") }
    }

    val sourceSets = extensions.getByType<SourceSetContainer>()
    val stressTest =
        tasks.register<Test>("stressTest") {
            group = "verification"
            description = "Runs tests tagged 'stress'."
            testClassesDirs = sourceSets["test"].output.classesDirs
            classpath = sourceSets["test"].runtimeClasspath
            useJUnitPlatform { includeTags("stress") }
            shouldRunAfter(tasks.named("test"))
        }
    val fuzzTest =
        tasks.register<Test>("fuzzTest") {
            group = "verification"
            description = "Runs tests tagged 'fuzz'."
            testClassesDirs = sourceSets["test"].output.classesDirs
            classpath = sourceSets["test"].runtimeClasspath
            useJUnitPlatform { includeTags("fuzz") }
            shouldRunAfter(stressTest)
        }
    tasks.named("check") { dependsOn(stressTest, fuzzTest) }
}

configure(listOf(project(":core"), project(":ct"))) { apply(plugin = "java-library") }

project(":ct") {
    val libs = rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs")
    dependencies {
        add("api", project(":core"))
        add("implementation", libs.findLibrary("jackson-databind").get())
        add("implementation", libs.findLibrary("bcprov").get())
        add("implementation", libs.findLibrary("slf4j-api").get())
    }
}

project(":app") {
    apply(plugin = "application")
    dependencies {
        add("implementation", project(":core"))
        add("implementation", project(":ct"))
        // GPL-3.0-only, so the application and its image are as a whole (docs/licences.md).
        add("implementation", project(":phishing-catcher"))
        add("implementation", rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs").findLibrary("slf4j-api").get())
        add("runtimeOnly", rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs").findLibrary("logback-classic").get())
        add("runtimeOnly", rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs").findLibrary("logstash-encoder").get())
        add("implementation", rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs").findLibrary("jackson-databind").get())
        add("implementation", rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs").findLibrary("hikaricp").get())
        add("implementation", rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs").findLibrary("micrometer-core").get())
        // SipHash for the null baseline.
        add("implementation", rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs").findLibrary("guava").get())
        add("implementation", rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs").findLibrary("flyway-core").get())
        add("runtimeOnly", rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs").findLibrary("flyway-postgresql").get())
        add("runtimeOnly", rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs").findLibrary("postgresql").get())
        add("testImplementation", rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs").findLibrary("testcontainers-postgresql").get())
        // @GuardedBy, which Error Prone checks.
        add("compileOnly", rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs").findLibrary("errorprone-annotations").get())
        add("testCompileOnly", rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs").findLibrary("errorprone-annotations").get())
    }
    // StructuredTaskScope is a preview API in Java 25. Only app uses it, so only app is compiled
    // and started with the flag: here, in the tests, and through the start script everywhere else.
    tasks.withType<JavaCompile>().configureEach {
        options.compilerArgs.addAll(listOf("--enable-preview", "-Xlint:-preview"))
    }
    tasks.withType<Test>().configureEach {
        jvmArgs("--enable-preview")
        // Otherwise Gradle would take the results of one implementation for the other.
        inputs.property("FC_SCOPE", providers.environmentVariable("FC_SCOPE").orElse(""))
        // -PtestForks=3 runs the test classes in several JVMs, each with a PostgreSQL of its own.
        maxParallelForks = providers.gradleProperty("testForks").map { it.toInt() }.getOrElse(1)
    }
    // CLI paths (data/, results/) are relative to the repository root.
    tasks.named<JavaExec>("run") { workingDir = rootProject.projectDir }
    extensions.configure<JavaApplication> {
        applicationName = "firstcert"
        mainClass = "firstcert.app.cli.Main"
        applicationDefaultJvmArgs = listOf("--enable-preview")
    }
    tasks.named<Jar>("jar") {
        manifest { attributes("Implementation-Version" to project.version) }
    }
}

project(":core") {
    dependencies {
        val libs = rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs")
        add("implementation", libs.findLibrary("guava").get())
        add("implementation", libs.findLibrary("icu4j").get())
        add("implementation", libs.findLibrary("jackson-databind").get())
        // Only the baseline AhoCorasickMatcher uses it.
        add("implementation", libs.findLibrary("aho-corasick").get())
        // Tests only: NormalizerProperties reads names out of the ct fixture tiles.
        add("testImplementation", project(":ct"))
    }
}

project(":ct") {
    dependencies {
        add("testImplementation", rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs").findLibrary("jazzer-junit").get())
    }
}

// GPL-3.0-only (docs/licences.md). It uses none of the other modules.
project(":phishing-catcher") {
    // app uses it; scripts/compare_detectors.py runs it as a program of its own.
    apply(plugin = "application")
    extensions.configure<JavaApplication> {
        applicationName = "phishing-catcher"
        mainClass = "firstcert.phishingcatcher.Main"
    }
    dependencies {
        add("implementation", rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs").findLibrary("jackson-databind").get())
    }
    tasks.named<ProcessResources>("processResources") {
        from(projectDir) {
            include("rules.json", "suffixes.dat")
            into("firstcert/phishingcatcher")
        }
        from(projectDir) {
            include("LICENSE")
            into("META-INF")
        }
    }
}

project(":bench") {
    apply(plugin = "me.champeau.jmh")
    val libs = rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs")
    dependencies {
        add("jmhImplementation", project(":core"))
        // Decodes the fixture tiles that the benchmark's names come from.
        add("jmhImplementation", project(":ct"))
        add("jmhImplementation", libs.findLibrary("jol-core").get())
        add("jmhCompileOnly", libs.findLibrary("jspecify").get())
    }
    extensions.configure<me.champeau.jmh.JmhParameters> {
        jmhVersion = libs.findVersion("jmh").get().requiredVersion
    }
    // JMH's generated code is not ours to check.
    tasks.named<JavaCompile>("jmhCompileGeneratedClasses") {
        options.errorprone.enabled = false
        options.compilerArgs.removeAll(listOf("-Xlint:all", "-Werror"))
    }
    tasks.named("check") { dependsOn("jmhClasses") }
}
