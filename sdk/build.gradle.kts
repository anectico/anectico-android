plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("org.jlleitschuh.gradle.ktlint")
    id("io.gitlab.arturbosch.detekt")
    id("maven-publish")
    id("signing")
    id("org.jetbrains.kotlinx.binary-compatibility-validator")
}

val sdkVersion =
    requireNotNull(
        Regex("ANECTICO_SDK_VERSION = \"([^\"]+)\"").find(
            file("src/main/kotlin/com/anectico/sdk/Version.kt").readText(),
        ),
    ) { "Version.kt must declare ANECTICO_SDK_VERSION" }.groupValues[1]

group = "com.anectico"
version = sdkVersion

android {
    namespace = "com.anectico.sdk"
    compileSdk = 36

    defaultConfig {
        minSdk = 24
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
        allWarningsAsErrors = true
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = false
            isIncludeAndroidResources = true
        }
    }

    buildFeatures {
        buildConfig = false
    }

    sourceSets.getByName("androidTest").assets.srcDir("../../testdata/native-replay")

    publishing {
        singleVariant("release") {
            withSourcesJar()
            withJavadocJar()
        }
    }
}

kotlin {
    explicitApi()
}

apiValidation {
    nonPublicMarkers.add("com.anectico.sdk.ExperimentalReplayApi")
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    if (name.contains("UnitTest") || name.contains("AndroidTest")) {
        compilerOptions.optIn.add("com.anectico.sdk.ExperimentalReplayApi")
    }
}

dependencies {
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    compileOnly("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    testImplementation("org.robolectric:robolectric:4.15.1")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}

ktlint {
    version.set("1.3.1")
    android.set(true)
    ignoreFailures.set(false)
    reporters {
        reporter(org.jlleitschuh.gradle.ktlint.reporter.ReporterType.PLAIN)
    }
}

detekt {
    buildUponDefaultConfig = true
    allRules = false
    config.setFrom(files("$rootDir/detekt.yml"))
    basePath = rootDir.absolutePath
}

tasks.withType<io.gitlab.arturbosch.detekt.Detekt>().configureEach {
    jvmTarget = "17"
}

if (file("testing.gradle.kts").exists()) {
    apply(from = "testing.gradle.kts")
}

publishing {
    repositories {
        maven {
            name = "staging"
            url = uri(layout.buildDirectory.dir("staging-repo"))
        }
    }
    publications {
        register<MavenPublication>("release") {
            artifactId = "anectico-android"
            afterEvaluate {
                from(components["release"])
            }
            pom {
                name.set("Anectico Android SDK")
                description.set("Person-centric observability for Android")
                url.set("https://anectico.com/docs/instrument/android")
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/licenses/MIT")
                        distribution.set("repo")
                    }
                }
                developers {
                    developer {
                        id.set("anectico")
                        name.set("Anectico")
                        email.set("sdk@anectico.com")
                    }
                }
                scm {
                    connection.set("scm:git:https://github.com/anectico/anectico-android.git")
                    developerConnection.set("scm:git:ssh://git@github.com/anectico/anectico-android.git")
                    url.set("https://github.com/anectico/anectico-android")
                }
                issueManagement {
                    system.set("GitHub")
                    url.set("https://github.com/anectico/anectico-android/issues")
                }
            }
        }
    }
}

signing {
    val key = providers.environmentVariable("ANECTICO_ANDROID_SIGNING_KEY").orNull
    if (key != null) {
        useInMemoryPgpKeys(key, providers.environmentVariable("ANECTICO_ANDROID_SIGNING_PASSWORD").orNull)
        sign(publishing.publications["release"])
    }
}
