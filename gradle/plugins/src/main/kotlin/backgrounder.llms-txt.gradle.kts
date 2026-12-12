/*
 * Convention plugin: bundle Dokka-generated llms.txt + llms-full.txt into every
 * published jar and AAR under META-INF/<groupId>/<artifactId>/.
 *
 * Generated only on builds whose requested tasks include a publish task
 * (`publishToMavenLocal`, `publishToMavenCentral`, `publishAndReleaseToMavenCentral`,
 * or `generateLlmsTxt` directly), so check/test runs never pay for Dokka.
 */

import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.tasks.bundling.Zip
import org.jetbrains.dokka.gradle.tasks.DokkaGenerateTask

val moduleArtifactId = project.name
val moduleGroupId = "com.happycodelucky.backgrounder"
val repositoryUrl = "https://github.com/happycodelucky/backgrounder-kmp"

apply<DokkaMarkdownPlugin>()

val publications = the<PublishingExtension>().publications

val generateLlmsTxt = tasks.register<GenerateLlmsTxt>("generateLlmsTxt") {
    group = "documentation"
    description = "Writes llms.txt + llms-full.txt (this module's public API as Markdown) for its artifacts."
    apiMarkdown.set(
        tasks.named<DokkaGenerateTask>("dokkaGeneratePublicationMarkdown")
            .flatMap { it.outputDirectory },
    )
    val pom = provider {
        (publications.findByName("kotlinMultiplatform") as? MavenPublication
            ?: publications.findByName("pluginMaven") as? MavenPublication
            ?: publications.withType<MavenPublication>().first()).pom
    }
    title.set(pom.flatMap { it.name })
    summary.set(pom.flatMap { it.description })
    coordinates.set("$moduleGroupId:$moduleArtifactId:${project.version}")
    siteUrl.set("https://happycodelucky.github.io/backgrounder-kmp/")
    repoUrl.set(repositoryUrl)
    outputDirectory.set(layout.buildDirectory.dir("llms"))
}

val publishes = gradle.startParameter.taskNames.any { "publish" in it.lowercase() }
tasks.withType<Zip>().configureEach {
    val ships = name == "jar" ||
        name == "jvmJar" ||
        name == "allMetadataJar" ||
        name.endsWith("MetadataElements") ||
        name == "sourcesJar" ||
        name.endsWith("SourcesJar") ||
        name.endsWith("JavadocJar", ignoreCase = true) ||
        (name.startsWith("bundle") && name.endsWith("Aar"))
    if (publishes && ships) {
        from(generateLlmsTxt) { into("META-INF/$moduleGroupId/$moduleArtifactId") }
    }
}
