val ktorVersion = "3.5.1"
val kotlinVersion = "2.4.10"
val logbackVersion = "1.5.18"
val prometeusVersion = "1.15.7"
val kotlinxHtmlVersion = "0.11.0"
val sqldelightVersion = "2.4.1"
val angusMailVersion = "2.0.5"
val okhttpVersion = "5.5.1"
val kotlinxSerializationVersion = "1.13.0"
val nimbusOidcVersion = "11.39.1"

plugins {
  application
  kotlin("jvm") version "2.4.10"
  id("app.cash.sqldelight") version "2.4.1"
}

group = "com.plantplate"
version = "0.0.1"
application {
  mainClass.set("com.plantplate.ApplicationKt")

  val isDevelopment: Boolean = project.ext.has("development")
  // Headless AWT for the menu photo re-encode (no display in the container); half the container RAM as
  // heap leaves the other half for native memory (libjpeg keeps a progressive JPEG's coefficients natively).
  applicationDefaultJvmArgs = listOf("-Dio.ktor.development=$isDevelopment", "-Djava.awt.headless=true", "-XX:MaxRAMPercentage=50")
}

kotlin {
  jvmToolchain(25)
}

sqldelight {
  databases {
    create("PlantPlateDb") {
      packageName.set("com.plantplate.db")
      dialect("app.cash.sqldelight:sqlite-3-38-dialect:$sqldelightVersion")
    }
  }
}

repositories {
  mavenCentral()
}

dependencies {
  implementation("io.ktor:ktor-server-core-jvm:$ktorVersion")
  implementation("io.ktor:ktor-server-host-common-jvm:$ktorVersion")
  implementation("io.ktor:ktor-server-metrics-micrometer-jvm:$ktorVersion")
  implementation("io.micrometer:micrometer-registry-prometheus:$prometeusVersion")
  implementation("org.jetbrains.kotlinx:kotlinx-html-jvm:$kotlinxHtmlVersion")
  implementation("io.ktor:ktor-server-html-builder:$ktorVersion")
  implementation("io.ktor:ktor-server-netty-jvm:$ktorVersion")
  implementation("io.ktor:ktor-server-rate-limit-jvm:$ktorVersion")
  implementation("io.ktor:ktor-server-forwarded-header-jvm:$ktorVersion")
  implementation("io.ktor:ktor-server-status-pages-jvm:$ktorVersion")
  implementation("io.ktor:ktor-server-sessions-jvm:$ktorVersion")
  implementation("app.cash.sqldelight:sqlite-driver:$sqldelightVersion")
  implementation("org.eclipse.angus:angus-mail:$angusMailVersion")
  implementation("ch.qos.logback:logback-classic:$logbackVersion")
  implementation("com.squareup.okhttp3:okhttp:$okhttpVersion")
  implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$kotlinxSerializationVersion")
  implementation("com.nimbusds:oauth2-oidc-sdk:$nimbusOidcVersion")
  testImplementation("io.ktor:ktor-server-test-host-jvm:$ktorVersion")
  testImplementation("org.jetbrains.kotlin:kotlin-test-junit:$kotlinVersion")
  testImplementation("com.squareup.okhttp3:mockwebserver3:$okhttpVersion")
}

tasks.test {
  systemProperty("java.awt.headless", "true")
}

tasks.register<JavaExec>("inspectDb") {
  group = "application"
  description = "Prints id, kind, recipient domain (restaurant mails only), status, failure_kind and attempts of every outbox row (--args=<dbPath>)"
  classpath = sourceSets["main"].runtimeClasspath
  mainClass.set("com.plantplate.tools.InspectDbKt")
}

tasks.register<JavaExec>("replayResolution") {
  group = "application"
  description = "Contacts the websites of a sample of osm_listing rows and prints aggregate counts of the old vs the new address choice (--args=\"<dbPath> [--sample N] [--seed S]\")"
  classpath = sourceSets["main"].runtimeClasspath
  mainClass.set("com.plantplate.tools.ReplayResolutionKt")
}

tasks.register<JavaExec>("placesGeoJson") {
  group = "application"
  description = "Reads osmium geojsonseq features on stdin, writes the allowlisted point features of the map's places layer on stdout"
  classpath = sourceSets["main"].runtimeClasspath
  mainClass.set("com.plantplate.tools.PlacesGeoJsonKt")
  standardInput = System.`in`
}
