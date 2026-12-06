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

repositories {
    mavenCentral()
}

dependencies {
    ksp("io.micronaut:micronaut-http-validation")
    ksp("io.micronaut.openapi:micronaut-openapi")
    ksp("io.micronaut.serde:micronaut-serde-processor")
    ksp("io.micronaut.validation:micronaut-validation-processor")
    implementation("io.micronaut.kotlin:micronaut-kotlin-runtime")
    implementation("io.micronaut.serde:micronaut-serde-jackson")
    implementation("io.micronaut.sql:micronaut-jdbc-hikari")
    implementation("io.micronaut.validation:micronaut-validation")
    implementation("jakarta.validation:jakarta.validation-api")
    implementation("org.jetbrains.kotlin:kotlin-reflect:$kotlinVersion")
    implementation("org.jetbrains.kotlin:kotlin-stdlib:$kotlinVersion")
    compileOnly("io.micronaut.openapi:micronaut-openapi-annotations")
    runtimeOnly("ch.qos.logback:logback-classic")
    runtimeOnly("org.postgresql:postgresql")
    runtimeOnly("tools.jackson.module:jackson-module-kotlin")
    testImplementation("ch.qos.logback:logback-classic")
    testImplementation("io.micronaut:micronaut-http-client")
    testImplementation("org.testcontainers:testcontainers")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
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
    // Spec lands at build/generated/ksp/main/resources/META-INF/swagger/core-api.yml (published by CI).
    arg("micronaut.openapi.filename", "core-api")
    arg("micronaut.openapi.expand.api.version", project.version.toString())
}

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

tasks.named<io.micronaut.gradle.docker.MicronautDockerfile>("dockerfile") {
    baseImage = "eclipse-temurin:25-jre"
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

ktlint {
    filter { exclude { it.file.path.contains("/build/") } }
}
