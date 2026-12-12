plugins {
    id("gg.ginco.hygradle")
    kotlin("jvm") version "2.3.21"
}

version = "1.0.2"

hytale {
    group = "dev.rm20"
    name = "Hytale x Tiltify"
    description = "A hytale plugin to intergrate tiltify's API"
    mainClass = "dev.rm20.tiltify.Tiltify"
    author("Hytale Thankmas Team")

    bundleDependencies = true
    includesAssetPack = true
    // serverVersion inherited from hytaleWorkspace

    depends("Melodic:ThankmasNet", "*")
}

tasks.named<Jar>("jar") {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

repositories {
    mavenCentral()
    maven { url = uri("https://jitpack.io") }
    maven { url = uri("https://gitlab.melodicalbuild.com/api/v4/projects/72/packages/maven") }
}

dependencies {
    implementation("org.json:json:20240303")
    implementation("com.github.rm20killer:CodecAnnotation:1.0.0")
    compileOnly("com.melodic:ThankmasNet:1.1.0")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testImplementation("com.melodic:ThankmasNet:1.1.0")
    testImplementation("com.google.code.gson:gson:2.11.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}
