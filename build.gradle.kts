plugins {
    id("org.jetbrains.kotlin.jvm") version "2.3.21"
    id("org.jetbrains.kotlin.plugin.allopen") version "2.3.21"
    id("com.google.devtools.ksp") version "2.3.7"
    id("io.micronaut.application") version "5.0.2"
    id("org.jlleitschuh.gradle.ktlint") version "14.2.0"
}

version = "0.1.0"
group = "com.clientintake"

val kotlinVersion: String by project
val micronautVersion = project.property("micronautVersion") as String

// Build-time jOOQ code generation (see generateJooq below). Kept out of the app's classpath.
val jooqCodegen = sourceSets.create("jooqCodegen")

repositories {
    mavenCentral()
}

dependencies {
    ksp("io.micronaut:micronaut-http-validation")
    ksp("io.micronaut.openapi:micronaut-openapi")
    ksp("io.micronaut.serde:micronaut-serde-processor")
    ksp("io.micronaut.validation:micronaut-validation-processor")
    implementation("io.micronaut.kotlin:micronaut-kotlin-runtime")
    implementation("io.micronaut:micronaut-http-client")
    implementation("io.micronaut.reactor:micronaut-reactor")
    implementation("io.micronaut.security:micronaut-security")
    implementation("io.micronaut.serde:micronaut-serde-jackson")
    implementation("io.micronaut.sql:micronaut-jdbc-hikari")
    implementation("io.micronaut.sql:micronaut-jooq")
    implementation("org.jooq:jooq")
    implementation("com.google.firebase:firebase-admin:9.9.0")
    implementation("com.networknt:json-schema-validator")
    implementation("org.apache.poi:poi-ooxml:5.5.1")
    // Conflict list import (PRI-24): .csv files.
    implementation("org.apache.commons:commons-csv:1.14.1")
    implementation("org.liquibase:liquibase-core")
    // Attachments (PRI-23): S3-compatible object storage. One HTTP client (URL connection), not Apache or Netty.
    implementation("software.amazon.awssdk:s3") {
        exclude(group = "software.amazon.awssdk", module = "apache-client")
        exclude(group = "software.amazon.awssdk", module = "netty-nio-client")
    }
    implementation("software.amazon.awssdk:url-connection-client")
    // Per-IP rate limits on /public/** (PRI-22): token buckets, kept in a bounded, expiring cache.
    implementation("com.bucket4j:bucket4j_jdk17-core:8.23.0")
    implementation("com.github.ben-manes.caffeine:caffeine")
    implementation("io.micronaut.validation:micronaut-validation")
    implementation("jakarta.validation:jakarta.validation-api")
    implementation("org.jetbrains.kotlin:kotlin-reflect:$kotlinVersion")
    implementation("org.jetbrains.kotlin:kotlin-stdlib:$kotlinVersion")
    ksp("io.micronaut.security:micronaut-security-annotations")
    compileOnly("io.micronaut.openapi:micronaut-openapi-annotations")
    runtimeOnly("ch.qos.logback:logback-classic")
    runtimeOnly("org.apache.logging.log4j:log4j-to-slf4j") // POI logs through log4j-api: send it to logback
    runtimeOnly("org.postgresql:postgresql")
    runtimeOnly("tools.jackson.module:jackson-module-kotlin")
    testImplementation("ch.qos.logback:logback-classic")
    testImplementation("io.micronaut.openapi:micronaut-openapi-annotations")
    testImplementation("org.junit.jupiter:junit-jupiter-params")
    testImplementation("org.yaml:snakeyaml")
    testImplementation("org.testcontainers:testcontainers")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-minio")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    "jooqCodegenImplementation"(platform("io.micronaut.platform:micronaut-platform:$micronautVersion"))
    "jooqCodegenImplementation"("org.jooq:jooq-codegen")
    "jooqCodegenImplementation"("org.liquibase:liquibase-core")
    "jooqCodegenImplementation"("org.testcontainers:testcontainers-postgresql")
    "jooqCodegenRuntimeOnly"("ch.qos.logback:logback-classic")
    "jooqCodegenRuntimeOnly"("org.postgresql:postgresql")
}

application {
    mainClass = "com.clientintake.coreapi.ApplicationKt"
}

java {
    sourceCompatibility = JavaVersion.toVersion("25")
}

micronaut {
    runtime("netty")
    testRuntime("junit5")
    processing {
        incremental(true)
        annotations("com.clientintake.coreapi.*")
    }
}

ksp {
    // Spec lands at build/generated/ksp/main/resources/META-INF/swagger/core-api.yml; a copy is committed (below).
    arg("micronaut.openapi.filename", "core-api")
    arg("micronaut.openapi.expand.api.version", project.version.toString())
}

// The spec is the contract with core-web-app (PRI-57): committed at openapi/core-api.yml, so every API change shows
// in the PR diff and core-web-app's CI can compare against main.
val generatedOpenApi = layout.buildDirectory.file("generated/ksp/main/resources/META-INF/swagger/core-api.yml")
val committedOpenApi: File = file("openapi/core-api.yml")

tasks.register<Copy>("updateOpenApi") {
    group = "documentation"
    description = "Copies the generated OpenAPI spec to openapi/core-api.yml."
    dependsOn("kspKotlin")
    from(generatedOpenApi)
    into(committedOpenApi.parentFile)
}

val checkOpenApi by tasks.registering {
    group = "verification"
    description = "Fails when openapi/core-api.yml differs from the generated OpenAPI spec."
    dependsOn("kspKotlin")
    doLast {
        val generated = generatedOpenApi.get().asFile.readText()
        if (!committedOpenApi.exists() || committedOpenApi.readText() != generated) {
            throw GradleException("openapi/core-api.yml is out of date: run ./gradlew updateOpenApi and commit it.")
        }
    }
}

tasks.check { dependsOn(checkOpenApi) }

// The service version reported by GET /health.
tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("build-info.properties") { expand("version" to project.version) }
}

// Same image as the API; the worker is a second main class (PRI-14 adds the job queue).
tasks.register<JavaExec>("runWorker") {
    group = "application"
    description = "Runs the background worker."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "com.clientintake.coreapi.worker.WorkerKt"
}

// Database commands. Both read DATABASE_URL, DATABASE_USER, DATABASE_PASSWORD from the environment.
tasks.register<JavaExec>("migrate") {
    group = "database"
    description = "Applies pending Liquibase changesets."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "com.clientintake.coreapi.db.MigrateCommandKt"
    outputs.upToDateWhen { false } // Acts on the database, not on files: always run.
}
tasks.register<JavaExec>("seed") {
    group = "database"
    description = "Creates the single P0 firm if missing. Usage: ./gradlew seed --args=\"<firm name>\""
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "com.clientintake.coreapi.db.SeedCommandKt"
    outputs.upToDateWhen { false } // Acts on the database, not on files: always run.
}

tasks.register<JavaExec>("provisionUser") {
    group = "application"
    description = "Creates or disables a firm user (Firebase + app_user). Run with no args for usage."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "com.clientintake.coreapi.auth.provisioning.ProvisionUserCommandKt"
    outputs.upToDateWhen { false }
}

// jOOQ classes are generated from a Testcontainers Postgres migrated by Liquibase (needs Docker).
// Re-runs only when the changelog or the generator changes.
val generateJooq =
    tasks.register<JavaExec>("generateJooq") {
        group = "database"
        description = "Generates jOOQ classes from the Liquibase-migrated schema."
        val resourcesDir = layout.projectDirectory.dir("src/main/resources")
        val outputDir = layout.buildDirectory.dir("generated-src/jooq")
        inputs.dir(resourcesDir.dir("db/changelog")).withPathSensitivity(PathSensitivity.RELATIVE)
        outputs.dir(outputDir)
        classpath = jooqCodegen.runtimeClasspath
        mainClass = "com.clientintake.coreapi.codegen.JooqCodegenKt"
        args(resourcesDir.asFile.absolutePath, outputDir.get().asFile.absolutePath)
    }
kotlin.sourceSets.main {
    kotlin.srcDir(generateJooq)
}

tasks.named<io.micronaut.gradle.docker.MicronautDockerfile>("dockerfile") {
    baseImage = "eclipse-temurin:25-jre"
}

// Test classes run in parallel JVMs (half the CPUs). Each JVM starts one Postgres, and MinIO if a class needs it, and
// gives every class a database and bucket of its own (support/TestDatabase.kt, TestStorage.kt): classes share no rows.
tasks.withType<Test>().configureEach {
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1)
}

// `test` runs everything. These run one kind only: unit tests need no Docker, integration tests use Testcontainers.
tasks.register<Test>("unitTest") {
    group = "verification"
    testClassesDirs =
        sourceSets.test
            .get()
            .output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { excludeTags("integration") }
}
tasks.register<Test>("integrationTest") {
    group = "verification"
    testClassesDirs =
        sourceSets.test
            .get()
            .output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("integration") }
}

// The drafting eval suite (PRI-15): calls real models through OpenRouter, so it never runs in `build` or per PR.
// It lives in the test source set so its checkers are unit-tested by `test`. See evals/README.md.
tasks.register<JavaExec>("runEvals") {
    group = "verification"
    description = "Runs the drafting evals against OpenRouter models and writes the comparison report."
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "com.clientintake.coreapi.evals.EvalMainKt"
    workingDir = projectDir
    outputs.upToDateWhen { false }
}

ktlint {
    filter { exclude { it.file.path.contains("/build/") } }
}
