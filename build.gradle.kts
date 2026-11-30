plugins {
    kotlin("jvm") version "2.2.21"
    application
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("in.dragonbra:javasteam:1.8.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.86")
    implementation("com.google.protobuf:protobuf-java:4.36.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}

application {
    mainClass.set("farm.MainKt")
}
