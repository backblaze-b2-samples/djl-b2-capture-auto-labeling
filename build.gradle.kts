plugins {
    java
    application
}

repositories { mavenCentral() }

java { toolchain { languageVersion.set(JavaLanguageVersion.of(21)) } }

dependencies {
    implementation("com.backblaze.b2:b2-sdk-core:6.5.0")
    implementation("com.backblaze.b2:b2-sdk-httpclient:6.5.0")
    implementation("ai.djl:api:0.40.0")
    implementation("ai.djl.onnxruntime:onnxruntime-engine:0.40.0")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("org.slf4j:slf4j-simple:2.0.17")
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application { mainClass.set(providers.gradleProperty("mainClass").orElse("com.backblaze.labs.capture.Cli")) }

tasks.test {
    useJUnitPlatform()
    testLogging { events("passed", "failed", "skipped"); showStandardStreams = true }
}
