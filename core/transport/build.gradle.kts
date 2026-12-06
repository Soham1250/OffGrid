plugins {
    kotlin("jvm")
    `java-test-fixtures`
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    val coroutines = "org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1"
    testFixturesImplementation(coroutines)
    testImplementation(coroutines)
    testImplementation("junit:junit:4.13.2")
}
