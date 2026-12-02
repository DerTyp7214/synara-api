import com.sun.management.OperatingSystemMXBean
import java.lang.management.ManagementFactory
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Properties

plugins {
    id("synara.kotlin-jvm")
    alias(libs.plugins.ktor)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlinx.rpc)
    alias(libs.plugins.buildconfig)
    alias(libs.plugins.kover)
    alias(libs.plugins.ksp)
}

application {
    mainClass = "io.ktor.server.netty.EngineMain"
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

tasks.shadowJar {
    isZip64 = true
    mergeServiceFiles {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
}

val byteBuddyAgent = configurations.create("byteBuddyAgent") {
    isCanBeConsumed = false
    isTransitive = false
}

tasks.register<JavaExec>("runSearchBenchmark") {
    group = "verification"
    description = "Runs the search performance benchmark comparing SQLite, PostgreSQL, and Redis."
    mainClass.set("dev.dertyp.benchmarks.SearchBenchmark")
    classpath = sourceSets["test"].runtimeClasspath

    standardInput = System.`in`
    standardOutput = System.out
}

tasks.register<JavaExec>("generateApiConstantsDocs") {
    group = "documentation"
    description =
        "Generates docs/API_CONSTANTS.md from the version, feature and authentication constants in the server sources."
    mainClass.set("dev.dertyp.docs.ApiConstantsDocsKt")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    dependsOn(":common-rpc:kspCommonMainKotlinMetadata")
    args("docs/API_CONSTANTS.md", "docs/MODELS.md", "docs/RPC_SERVICES.md")
}

tasks.register<JavaExec>("generateUiContributionDocs") {
    group = "documentation"
    description =
        "Generates docs/SERVER_UI_CONTRIBUTIONS.md and docs/SERVER_UI_CONTRIBUTIONS.json from the server UI contributions and built-in UI plugins."
    mainClass.set("dev.dertyp.docs.UiContributionDocsKt")
    classpath = sourceSets["test"].runtimeClasspath
    workingDir = rootProject.projectDir
    mustRunAfter(":common-rpc:kspCommonMainKotlinMetadata")
    jvmArgs("--sun-misc-unsafe-memory-access=allow", "-Xshare:off")
    jvmArgumentProviders.add(JavaAgentArgumentProvider(byteBuddyAgent))
    args("docs/SERVER_UI_CONTRIBUTIONS.md", "docs/SERVER_UI_CONTRIBUTIONS.json", "docs/MODELS.md", "docs/RPC_SERVICES.md")
}

tasks.register<JavaExec>("generateMigration") {
    group = "build setup"
    description =
        "Writes the next schema migration as one SQL file per database type from what Exposed still needs. " +
        "Usage: -Pname=AddSomething, optionally -PpostgresUrl, -PpostgresUser and -PpostgresPassword."
    mainClass.set("dev.dertyp.migrations.MigrationGeneratorKt")
    classpath = sourceSets["test"].runtimeClasspath
    workingDir = rootProject.projectDir
    args(
        layout.projectDirectory.dir("src/main/resources/db/migrations").asFile.path,
        providers.gradleProperty("name").getOrElse(""),
    )
    listOf("postgresUrl", "postgresUser", "postgresPassword").forEach { key ->
        providers.gradleProperty(key).orNull?.let { systemProperty(key, it) }
    }
}

val javacppPlatforms: List<String> = providers.gradleProperty("javacppPlatforms")
    .map { value -> value.split(",").map(String::trim).filter(String::isNotEmpty) }
    .orElse(providers.systemProperty("os.name").map { osName ->
        val name = osName.lowercase()
        when {
            name.contains("mac") || name.contains("darwin") -> listOf("macosx-x86_64", "macosx-arm64")
            name.contains("windows") -> listOf("windows-x86_64")
            else -> listOf("linux-x86_64", "linux-arm64")
        }
    })
    .get()

ksp {
    arg("rest.packages", "dev.dertyp,dev.dertyp.services,dev.dertyp.services.import,dev.dertyp.services.metadata")
    arg("rest.package", "dev.dertyp.routing.rest")
    arg("rest.doc.publicServices", "serverStats,auth,handshake")
}

tasks.matching { it.name == "kspKotlin" }.configureEach {
    outputs.file(rootProject.file("docs/REST_API.md"))
}

dependencies {
    add("ksp", project(":common-rpc:doc-compiler"))
    add("ksp", project(":common-rpc:rest-compiler"))

    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.encoding)
    implementation(libs.ktor.server.cors)
    implementation(libs.ktor.server.core)
    implementation(libs.flyway.core)
    implementation(libs.flyway.database.postgresql)
    implementation(libs.hikari)
    implementation(libs.ktor.simple.cache)
    implementation(libs.ktor.simple.memory.cache)
    implementation(libs.ktor.simple.redis.cache)
    implementation(libs.jedis)
    implementation(libs.swagger.models)
    implementation(libs.schema.kenerator)
    implementation(libs.schema.kenerator.swagger)
    implementation(libs.schema.kenerator.reflection)
    implementation(libs.schema.kenerator.serialization)
    implementation(libs.ktor.openapi)
    implementation(libs.ktor.swagger.ui)
    implementation(libs.ktor.server.auth)
    implementation(libs.ktor.server.auth.jwt)
    implementation(libs.ktor.server.sse)
    implementation(libs.ktor.server.host.common)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.webjars)
    implementation(libs.ktor.server.call.logging)
    implementation(libs.khealth)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.gson)
    implementation(libs.ktor.serialization.kotlinx.protobuf)
    implementation(libs.ktor.server.html.builder)
    implementation(libs.kotlinx.html)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.exposed.dao)
    implementation(libs.exposed.core)
    implementation(libs.exposed.jdbc)
    implementation(libs.javacpp)
    implementation(libs.ffmpeg)
    implementation(libs.javacv)
    javacppPlatforms.forEach { platform ->
        runtimeOnly(variantOf(libs.javacpp) { classifier(platform) })
        runtimeOnly(variantOf(libs.ffmpeg) { classifier(platform) })
    }
    implementation(libs.thumbnailator)
    implementation(libs.postgresql)
    implementation(libs.kotlinx.rpc.krpc.serialization.json)
    implementation(libs.kotlinx.rpc.krpc.serialization.cbor)
    implementation(libs.kotlinx.rpc.krpc.ktor.server)
    implementation(libs.kotlinx.rpc.krpc.ktor.client)
    implementation(libs.ktor.server.netty)
    implementation(libs.bcrypt)
    implementation(libs.bcprov)
    implementation(libs.bctls)
    implementation(libs.logback.classic)
    implementation(libs.jul.to.slf4j)
    implementation(libs.ktor.server.config.yaml)
    implementation(libs.jaudiotagger)
    implementation(libs.sqlite.jdbc)
    implementation(libs.ktor.server.compression)
    implementation(libs.ktor.server.auto.head.response)
    implementation(libs.ktor.server.sessions)
    implementation(libs.ktor.server.partial.content)
    implementation(libs.mcp.kotlin.sdk.server)
    implementation(libs.caffeine)
    implementation(libs.jmdns)
    implementation(libs.cron.utils)
    implementation(libs.scrimage.core)
    implementation(libs.scrimage.webp)
    implementation(libs.blurhash)
    implementation(libs.koin.ktor)
    implementation(libs.koin.logger.slf4j)
    implementation(libs.zstd.jni)
    implementation(libs.classgraph)
    implementation(libs.kotlinx.serialization.cbor)
    implementation(libs.xmlutil.serialization)

    implementation(project(":common-rpc"))
    implementation(project(":common-proxy"))
    implementation(project(":common-listen-backup"))
    implementation(project(":common-credentials"))
    implementation(project(":plugin-api"))

    testRuntimeOnly(libs.junit.jupiter.engine)
    testImplementation(libs.junit.jupiter.api)
    testImplementation(libs.junit.jupiter.params)
    testImplementation(libs.koin.test)
    testImplementation(libs.koin.test.junit5)
    testImplementation(libs.mockk)
    testImplementation(libs.byte.buddy)
    testImplementation(libs.byte.buddy.agent)
    byteBuddyAgent(libs.byte.buddy.agent)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.ktor.server.testingHost)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.exposed.migration.core)
    testImplementation(libs.exposed.migration.jdbc)
    testImplementation(project(":common-rpc:rest-client"))
    testImplementation(project(":mock-server"))
    testImplementation(project(":proxy"))
}

val testForks: Int = (project.findProperty("testForks") as String?)?.toInt() ?: run {
    val memoryGigabytes = (ManagementFactory.getOperatingSystemMXBean() as OperatingSystemMXBean).totalMemorySize shr 30
    val byMemory = (memoryGigabytes - 7) / 3
    val byProcessors = Runtime.getRuntime().availableProcessors() / 4
    minOf(byMemory.toInt(), byProcessors, 4).coerceAtLeast(1)
}

tasks.test {
    useJUnitPlatform {
        if (project.findProperty("equivalence") == "true") includeTags("equivalence") else excludeTags("equivalence")
    }
    jvmArgumentProviders.add(JavaAgentArgumentProvider(byteBuddyAgent))
    systemProperty("net.bytebuddy.experimental", "true")
    systemProperty("updateRestGolden", project.findProperty("updateRestGolden") ?: "false")
    systemProperty("withoutContainers", project.findProperty("withoutContainers") ?: "false")
    addTestOutputListener { _, event ->
        if (event.message.startsWith("TEST CONTAINERS: ")) logger.lifecycle(event.message.trim())
    }
    maxHeapSize = "2g"
    maxParallelForks = testForks
}

val ktorBaseImageTag = "synara-api-base:latest"

ktor {
    docker {
        localImageName.set(ktorBaseImageTag.split(":").first())
        imageTag.set(ktorBaseImageTag.split(":").last())
        jreVersion.set(JavaVersion.VERSION_25)
    }
}

abstract class GenerateBuildInfo : DefaultTask() {
    @get:Input
    abstract val gitHash: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val buildTime = DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault())
            .format(Instant.now())
        outputDirectory.file("build-info.properties").get().asFile.writer().use { writer ->
            Properties().apply {
                setProperty("buildTime", buildTime)
                setProperty("gitHash", gitHash.get())
            }.store(writer, null)
        }
    }
}

val generateBuildInfo = tasks.register<GenerateBuildInfo>("generateBuildInfo") {
    gitHash = providers.exec {
        commandLine("git", "rev-parse", "HEAD")
        isIgnoreExitValue = true
    }.standardOutput.asText.map { it.trim().ifEmpty { "unknown" } }
    outputDirectory = layout.buildDirectory.dir("generated/build-info")
    outputs.upToDateWhen { false }
}

tasks.shadowJar {
    from(generateBuildInfo)
}

buildConfig {
    packageName("dev.dertyp.server")
    buildConfigField("VERSION", project.version.toString())
    buildConfigField("APP_NAME", "Synara API")
}
