plugins {
    id("gg.ginco.hygradle")
    kotlin("jvm") version "2.3.21"
}

version = "1.0.0"

hytale {
    group = "dev.rm20"
    name = "Hytale x Tiltify"
    description = "A hytale plugin to intergrate tiltify's API"
    mainClass = "dev.rm20.tiltify.Tiltify"
    author("Hytale Thankmas Team")

    bundleDependencies = true
    // serverVersion inherited from hytaleWorkspace
}

tasks.named<Jar>("jar") {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

repositories {
    mavenCentral()
    maven { url = uri("https://jitpack.io") }
}

dependencies {
    implementation("org.json:json:20240303")
    implementation(platform("org.jetbrains.exposed:exposed-bom:1.4.0"))
    implementation("org.jetbrains.exposed:exposed-core")
    implementation("org.jetbrains.exposed:exposed-jdbc")
    implementation("org.jetbrains.exposed:exposed-dao")
    implementation("org.jetbrains.exposed:exposed-java-time")

    implementation("org.xerial:sqlite-jdbc:3.45.1.0")
    implementation("org.slf4j:slf4j-simple:2.0.12")
    implementation("com.github.rm20killer:CodecAnnotation:1.0.0")
}