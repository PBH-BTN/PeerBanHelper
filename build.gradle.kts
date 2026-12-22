plugins {
    java
    application
    id("com.gorylenko.gradle-git-properties") version "4.0.2"
    id("com.install4j.gradle") version "13.2" apply false
    id("io.spring.dependency-management") version "1.1.7"
    kotlin("jvm")
    kotlin("plugin.lombok") version "2.5.0"
    id("io.freefair.lombok") version "9.8.3"
}

group = "com.ghostchu.peerbanhelper"
version = "9.7.1"

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

repositories {
    maven {
        url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
    }
    maven {
        name = "spring-snapshots"
        url = uri("https://repo.spring.io/snapshot")
        mavenContent {
            snapshotsOnly()
        }
    }
    maven {
        name = "reposilite-repository-releases"
        url = uri("https://maven.sergeybochkov.com/releases")
    }
    maven {
        name = "jitpack"
        url = uri("https://jitpack.io")
    }
    maven {
        name = "reposilite-repository"
        url = uri("https://maven.reposilite.com/snapshots")
    }
    maven {
        name = "maven-snapshots"
        url = uri("https://s01.oss.sonatype.org/content/repositories/snapshots/")
    }
    mavenCentral()
}

val flatlafVersion = "3.8"
val nettyVersion = "4.2.22.Final"
val sqliteVersion = "3.55.0.0"
val springVersion = "7.1.0"
val flywayVersion = "13.14.0"
val oshiVersion = "7.8.2"
// val jettyVersion = "12.1.12"

configurations.all {
    exclude(group = "commons-logging", module = "commons-logging")
}

dependencyManagement {
    imports {
        mavenBom("com.baomidou:mybatis-plus-bom:3.5.19")
    }
}
dependencies {
    // Spring Framework
    implementation("org.springframework:spring-context:${springVersion}"){
        exclude(group="commons-logging", module="commons-logging")
    }
    // Database
    implementation("com.github.chris2018998:beecp:5.2.3")
    implementation("org.springframework:spring-tx:${springVersion}")
    implementation("org.springframework:spring-jdbc:${springVersion}")
    implementation("org.xerial:sqlite-jdbc:${sqliteVersion}:without-natives")
    runtimeOnly("org.xerial:sqlite-jdbc:${sqliteVersion}:natives-windows")
    runtimeOnly("org.xerial:sqlite-jdbc:${sqliteVersion}:natives-mac")
    runtimeOnly("org.xerial:sqlite-jdbc:${sqliteVersion}:natives-linux")
    runtimeOnly("org.xerial:sqlite-jdbc:${sqliteVersion}:natives-freebsd")
    runtimeOnly("org.xerial:sqlite-jdbc:${sqliteVersion}:natives-android")
    implementation("com.h2database:h2:2.3.232")
    implementation("org.postgresql:postgresql:42.7.15")
    implementation("com.mysql:mysql-connector-j:26.10.0") {
        exclude(group = "com.google.protobuf", module = "protobuf-java")
    }

    // MyBatis-Plus Stuff
    implementation("com.baomidou:mybatis-plus-jsqlparser")
    implementation("com.baomidou:mybatis-plus-annotation")
    implementation("com.baomidou:mybatis-plus-core")
    implementation("com.baomidou:mybatis-plus-extension")
    implementation("com.baomidou:mybatis-plus-spring")

    implementation("org.mybatis:mybatis-spring:4.1.0")

    // Annotations
    implementation("org.flywaydb:flyway-core:${flywayVersion}")
    implementation("org.flywaydb:flyway-mysql:${flywayVersion}")
    implementation("org.flywaydb:flyway-database-postgresql:${flywayVersion}")
    compileOnly("org.jetbrains:annotations:26.1.0")

    // Core dependencies
    implementation("com.vdurmont:semver4j:3.1.0")
    // Javalin
    implementation("io.javalin:javalin:7.3.0") {
        exclude(group = "org.eclipse.jetty.ee10.websocket", module = "jetty-ee10-websocket-jetty-server")
    }
    runtimeOnly("org.webjars:swagger-ui:5.36.0")
    // jetty
    // implementation("org.eclipse.jetty:jetty-server:${jettyVersion}")
    // implementation("org.eclipse.jetty.ee10:jetty-ee10-servlet:${jettyVersion}")
    // GeoIP
    implementation("com.maxmind.geoip2:geoip2:5.3.0")
    // Expression engine
    implementation("com.googlecode.aviator:aviator:5.4.4")

    // Email
    implementation("org.eclipse.angus:angus-mail:2.0.5")
    // Operating System and Hardware Information
    implementation("com.github.oshi:oshi-common:${oshiVersion}")
    runtimeOnly("com.github.oshi:oshi-core-ffm:${oshiVersion}")
    // Markdown
    implementation("org.commonmark:commonmark:0.33.0")
    // Compression
    implementation("org.tukaani:xz:1.13")
    // DNS
    implementation("dnsjava:dnsjava:3.7.1")
    // UI - FlatLaf
    implementation("com.formdev:flatlaf-extras:${flatlafVersion}")
    implementation("com.formdev:flatlaf:${flatlafVersion}")
    // Reload library
    implementation("com.ghostchu:simplereloadlib:1.1.2")
    // Utilities
    implementation("com.google.code.gson:gson:2.15.0")
    implementation("com.google.guava:guava:33.7.2-jre")
    implementation("com.github.seancfoley:ipaddress:5.6.2")
    implementation("org.bspfsystems:yamlconfiguration:3.0.4")
    implementation("org.apache.commons:commons-collections4:4.6.0")
    // CSV
    implementation("de.siegmar:fastcsv:4.4.1")
    // Jackson
    implementation(platform("com.fasterxml.jackson:jackson-bom:2.23.1"))
    implementation("com.fasterxml.jackson.core:jackson-databind")
    implementation("com.fasterxml.jackson.core:jackson-core")
    implementation("com.fasterxml.jackson.core:jackson-annotations")
    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310")

    // Plugin framework
    implementation("org.pf4j:pf4j:3.16.1")
    implementation("org.pf4j:pf4j-spring:0.10.0") {
        exclude(group = "log4j", module = "log4j")
        exclude(group = "org.apache.logging.log4j", module = "log4j-api")
        exclude(group = "org.apache.logging.log4j", module = "log4j-to-slf4j")
        exclude(group = "ch.qos.reload4j", module = "reload4j")
        exclude(group = "org.slf4j", module = "slf4j-reload4j")
        exclude(group = "commons-lang", module = "commons-lang")
    }

    // Logging
    implementation("ch.qos.logback:logback-classic:1.6.8")
    implementation("org.slf4j:jcl-over-slf4j:2.0.20")

    // Async utilities
    implementation("com.spotify:completable-futures:0.3.6")

    // HTTP client
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("com.squareup.okhttp3:logging-interceptor:5.5.1")

    // Netty
    implementation("io.netty:netty-transport:${nettyVersion}")
    compileOnly("io.netty:netty-transport-native-epoll:${nettyVersion}")
    runtimeOnly("io.netty:netty-transport-native-epoll:${nettyVersion}:linux-x86_64")
    runtimeOnly("io.netty:netty-transport-native-epoll:${nettyVersion}:linux-aarch_64")
    //runtimeOnly("io.netty:netty-transport-native-epoll:${nettyVersion}:linux-riscv64")
    compileOnly("io.netty:netty-transport-native-io_uring:${nettyVersion}")
    runtimeOnly("io.netty:netty-transport-native-io_uring:${nettyVersion}:linux-x86_64")
    runtimeOnly("io.netty:netty-transport-native-io_uring:${nettyVersion}:linux-aarch_64")
    //runtimeOnly("io.netty:netty-transport-native-io_uring:${nettyVersion}:linux-riscv64")
    compileOnly("io.netty:netty-transport-native-kqueue:${nettyVersion}")
    runtimeOnly("io.netty:netty-transport-native-kqueue:${nettyVersion}:osx-x86_64")
    runtimeOnly("io.netty:netty-transport-native-kqueue:${nettyVersion}:osx-aarch_64")

    // SWT (provided scope - for compilation only)

    // install4j stuff
    compileOnly("com.install4j:install4j-runtime:13.2")

    // sentry
    implementation(platform("io.sentry:sentry-bom:8.68.0")) //import bom
    implementation("io.sentry:sentry")
    implementation("io.sentry:sentry-logback")
    implementation("io.sentry:sentry-jdbc")

    implementation(kotlin("stdlib-jdk8"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("p6spy:p6spy:3.9.1")
    // Test dependencies
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("org.mockito:mockito-core:5.25.0")
    testImplementation("org.mockito.kotlin:mockito-kotlin:6.4.0")

}

val demoPluginJar = configurations.create("demoPluginJar") {
    isCanBeConsumed = false
    isTransitive = false
}
dependencies {
    add(demoPluginJar.name, project(path = ":rule-plugin-demo", configuration = "runtimeElements"))
}

tasks.test {
    useJUnitPlatform()
    systemProperty("pbh.test.hostVersion", project.version.toString())
    inputs.files(demoPluginJar)
    doFirst {
        systemProperty("pbh.test.demoJar", demoPluginJar.singleFile.absolutePath)
    }
}

val webViewOpenPackages = listOf(
    "java.desktop/java.awt", "java.desktop/sun.awt.windows", "java.desktop/sun.awt.X11",
    "java.desktop/sun.lwawt", "java.desktop/sun.lwawt.macosx"
)

application {
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED") +
            webViewOpenPackages.map { "--add-opens=$it=ALL-UNNAMED" }
    applicationDistribution.from("platform-natives/windows-x86_64/libraries") { into("libraries") }
    applicationDistribution.from("platform-natives/windows-aarch64/libraries/webview2/arm64") { into("libraries/webview2/arm64") }
    mainClass.set("com.ghostchu.peerbanhelper.MainJumpLoader")
}

// Launch through the JAR's manifest class path to keep Windows start scripts below cmd.exe's line limit.
tasks.startScripts {
    classpath = files(tasks.jar)
    doLast {
        unixScript.writeText(unixScript.readText().replace("/lib/PeerBanHelper.jar", "/PeerBanHelper.jar"))
        windowsScript.writeText(windowsScript.readText().replace("\\lib\\PeerBanHelper.jar", "\\PeerBanHelper.jar"))
    }
}

distributions.main {
    contents.eachFile {
        val parent = relativePath.parent
        if (parent?.lastName == "lib" && name.endsWith(".jar")) {
            val root = parent.parent!!
            relativePath = if (name == "PeerBanHelper.jar") root.append(true, name)
                else root.append(true, "libraries", name)
        }
    }
}

// Gradle checks for bin/ and lib/ before it will update an existing installation.
tasks.installDist {
    doLast { destinationDir.resolve("lib").mkdirs() }
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
    options.release.set(25)
}

tasks.processResources {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE

    // Use inputs.properties to make expand work with configuration cache
    val expandProps = mapOf(
        "version" to project.version.toString(),
        "group" to project.group.toString(),
        "name" to project.name
    )
    inputs.properties(expandProps)

    val sentryDsn = System.getenv("JAVA_SENTRY_DSN") ?: ""
    filesMatching("sentry.properties") {
        expand(mapOf("JAVA_SENTRY_DSN" to sentryDsn))
    }

    from("src/main/resources") {
        exclude("assets/", "static/", "native/", "lang/")
    }

    from("src/main/resources/static") {
        exclude(".git/")
        into("static")
    }

    from("src/main/resources/assets") {
        exclude(".git/")
        into("assets")
    }

    from("src/main/resources/native") {
        into("native")
    }

    from("src/main/resources/lang") {
        exclude(".git/")
        into("lang")
    }

    from("src/main/resources/mapper") {
        into("mapper")
    }
}

tasks.jar {
    archiveBaseName.set("PeerBanHelper")
    archiveVersion.set("")

    manifest {
        attributes(
            "Main-Class" to "com.ghostchu.peerbanhelper.MainJumpLoader",
            "Class-Path" to configurations.runtimeClasspath.get().files.joinToString(" ") { "libraries/${it.name}" },
            "Add-Opens" to webViewOpenPackages.joinToString(" "),
            "Enable-Native-Access" to "ALL-UNNAMED"
        )
    }
}

// Task to copy dependencies (equivalent to maven-dependency-plugin)
tasks.register<Copy>("copyDependencies") {
    from(configurations.runtimeClasspath)
    into(layout.buildDirectory.dir("libraries"))
}

// Make jar depend on copyDependencies
tasks.jar {
    dependsOn("copyDependencies")
}

tasks.compileJava {
    options.compilerArgs.addAll(
        listOf(
            "-parameters"
        )
    )
}

// Git properties configuration - disabled temporarily
gitProperties {
    dotGitDirectory.set(file("${project.rootDir}/.git"))
}

// Install4j configuration
// To build installers with install4j:
// - For CI: ./gradlew compileInstall4jCI -Pinstall4j.home=/path/to/install4j
// - For Dev: ./gradlew compileInstall4jDev -Pinstall4j.home=/path/to/install4j

val prepareInstall4jLibraries by tasks.registering {
    dependsOn("copyDependencies")
    val sourceDir = layout.buildDirectory.dir("libraries")
    val outputRoot = layout.buildDirectory.dir("install4j")
    inputs.dir(sourceDir)
    outputs.dir(outputRoot)
    doLast {
        val outDir = outputRoot.get().asFile
        outDir.deleteRecursively()
        val commonDir = outDir.resolve("libraries").apply { mkdirs() }
        val platformDirs = mapOf(
            "windows" to outDir.resolve("sqlite-natives/windows").apply { mkdirs() },
            "mac" to outDir.resolve("sqlite-natives/mac").apply { mkdirs() },
            "linux" to outDir.resolve("sqlite-natives/linux").apply { mkdirs() }
        )
        val nativePattern = Regex("^sqlite-jdbc-.*-natives-(windows|mac|linux|freebsd|android)\\.jar$")
        sourceDir.get().asFile.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val match = nativePattern.matchEntire(file.name)
            if (match != null) {
                platformDirs[match.groupValues[1]]?.let { target ->
                    file.copyTo(target.resolve(file.name), overwrite = true)
                }
            } else {
                file.copyTo(commonDir.resolve(file.name), overwrite = true)
            }
        }
    }
}

// Install4j CI task (equivalent to install4j-ci profile)
tasks.register<Exec>("compileInstall4jCI") {
    group = "build"
    description = "Compile install4j installers for CI"
    dependsOn("jar", prepareInstall4jLibraries)

    val install4jHome = project.findProperty("install4j.home") as String?
        ?: System.getenv("INSTALL4J_HOME")
        ?: "/opt/install4j"

    commandLine(
        "${install4jHome}/bin/install4jc",
        "--release=${project.version}",
        "-g",
        "-d", layout.buildDirectory.dir("media").get().asFile.absolutePath,
        "--var-file=${project.projectDir}/install4j/project.install4j.vmoptions",
        "-D", "librariesPath=${layout.buildDirectory.dir("install4j/libraries").get().asFile.absolutePath}",
        "-D", "sqliteNativesPath=${layout.buildDirectory.dir("install4j/sqlite-natives").get().asFile.absolutePath}",
        "-D", "jarPath=${layout.buildDirectory.file("libs/PeerBanHelper.jar").get().asFile.absolutePath}",
        "install4j/project.install4j"
    )

    isIgnoreExitValue = true

    doFirst {
        if (!file(install4jHome).exists()) {
            throw GradleException("Install4j not found at: ${install4jHome}. Please set install4j.home property or INSTALL4J_HOME environment variable.")
        }
    }
}

// Install4j Dev task (equivalent to install4j-dev profile)
tasks.register<Exec>("compileInstall4jDev") {
    group = "build"
    description = "Compile install4j installers for development"
    dependsOn("jar", prepareInstall4jLibraries)

    val install4jHome = project.findProperty("install4j.home") as String?
        ?: System.getenv("INSTALL4J_HOME")
        ?: "/opt/install4j"

    commandLine(
        "${install4jHome}/bin/install4jc",
        "--release=${project.version}",
        "-g",
        "-d", layout.buildDirectory.dir("media").get().asFile.absolutePath,
        "-D", "librariesPath=${layout.buildDirectory.dir("install4j/libraries").get().asFile.absolutePath}",
        "-D", "sqliteNativesPath=${layout.buildDirectory.dir("install4j/sqlite-natives").get().asFile.absolutePath}",
        "-D", "jarPath=${layout.buildDirectory.file("libs/PeerBanHelper.jar").get().asFile.absolutePath}",
        "install4j/project.install4j"
    )

    environment("INSTALL4J_JVM_ARGS", "-Xmx5G")
    isIgnoreExitValue = true

    doFirst {
        if (!file(install4jHome).exists()) {
            throw GradleException("Install4j not found at: ${install4jHome}. Please set install4j.home property or INSTALL4J_HOME environment variable.")
        }
    }
}
kotlin {
    jvmToolchain(25)
}
