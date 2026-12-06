plugins {
    java
}

version = "1.0.0"

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(25))
}

val distribution = providers.gradleProperty("pbhHome").orNull?.let { file(it) }

val hostClasspath = objects.fileCollection()
val hostLibraries = objects.fileCollection()
if (project != rootProject && distribution == null) {
    val host = rootProject.extensions.getByType<SourceSetContainer>().named("main").get()
    hostClasspath.from(host.output)
    hostLibraries.from(host.compileClasspath)
} else {
    val directory = requireNotNull(distribution) {
        "Set -PpbhHome to a PeerBanHelper distribution containing PeerBanHelper.jar and libraries/."
    }
    val hostJar = directory.resolve("PeerBanHelper.jar")
    val libraries = directory.resolve("libraries")
    require(hostJar.isFile && libraries.isDirectory) {
        "Expected ${hostJar.absolutePath} and ${libraries.absolutePath} in the target distribution"
    }
    hostClasspath.from(hostJar)
    hostLibraries.from(fileTree(libraries) { include("*.jar") })
}

dependencies {
    compileOnly(hostClasspath)
    compileOnly(hostLibraries)
    annotationProcessor(hostLibraries.filter { it.name.matches(Regex("pf4j-[0-9].*\\.jar")) })
}

tasks.compileJava {
    options.encoding = "UTF-8"
    options.release.set(25)
}
