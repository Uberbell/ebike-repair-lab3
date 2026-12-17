plugins {
    application
}

group = "ru.ebike"
version = "1.0.0"

repositories { mavenCentral() }

dependencies {
    implementation("com.fasterxml.jackson.core:jackson-databind:2.23.0")
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java { toolchain { languageVersion.set(JavaLanguageVersion.of(25)) } }
sourceSets.main { java.setSrcDirs(listOf("services/java", "mocks/java")) }
application { mainClass.set("ru.ebike.lab4.MicroserviceRuntime") }

tasks.withType<JavaCompile>().configureEach { options.encoding = "UTF-8" }
tasks.test { useJUnitPlatform() }
