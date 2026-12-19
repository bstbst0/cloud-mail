import org.jetbrains.compose.desktop.application.dsl.TargetFormat
plugins {
    alias(libs.plugins.kotlin)
    alias(libs.plugins.serialization)
    alias(libs.plugins.compose)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.android)
    alias(libs.plugins.sqldelight)
}
val configuredServerUrl = providers.gradleProperty("cloudMailServerUrl").orElse("")
val allowLocalHttp = providers.gradleProperty("cloudMailAllowLocalHttp").map { it == "true" }.orElse(false)
val testFramework = androidComponents.sdkComponents.sdkDirectory.map {
    it.file("platforms/android-35/optional/android.test.base.jar")
}
fun Map<*, *>.getConfigString(key: String): String = requireNotNull(this[key] as? String) { "Missing Firebase config field: $key" }
fun quotedBuildString(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\""

// Simulator entitlements belong in Mach-O sections, not the host macOS signature.
// https://youtrack.jetbrains.com/issue/KT-61470
val simulatorTestEntitlements = layout.projectDirectory.file("src/iosTest/keychain-test.entitlements")
val simulatorTestDer = layout.buildDirectory.file("ios-test-identity/keychain-test.der")
val encodeSimulatorTestEntitlements = tasks.register<Exec>("encodeSimulatorTestEntitlements") {
    inputs.file(simulatorTestEntitlements)
    outputs.file(simulatorTestDer)
    doFirst { simulatorTestDer.get().asFile.parentFile.mkdirs() }
    commandLine("python3", rootProject.file("scripts/run-with-timeout.py").absolutePath, "60",
        "/usr/bin/derq", "query", "-f", "xml", "-i", simulatorTestEntitlements.asFile.absolutePath,
        "-o", simulatorTestDer.get().asFile.absolutePath, "--raw")
}

kotlin {
    androidTarget { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
    jvm("desktop") { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
    iosArm64 { binaries.framework { baseName = "CloudMail"; isStatic = true } }
    listOf(
        iosX64 { binaries.framework { baseName = "CloudMail"; isStatic = true } },
        iosSimulatorArm64 { binaries.framework { baseName = "CloudMail"; isStatic = true } }
    ).forEach { simulator ->
        simulator.testRuns.configureEach {
            executionSource.binary.linkerOpts(
                "-sectcreate", "__TEXT", "__entitlements", simulatorTestEntitlements.asFile.absolutePath,
                "-sectcreate", "__TEXT", "__ents_der", simulatorTestDer.get().asFile.absolutePath
            )
            executionSource.binary.linkTaskProvider.configure {
                dependsOn(encodeSimulatorTestEntitlements)
                inputs.file(simulatorTestEntitlements)
                inputs.file(simulatorTestDer)
            }
        }
    }
    sourceSets {
        commonMain.dependencies {
            implementation(compose.runtime); implementation(compose.foundation)
            implementation(compose.material3); implementation(compose.materialIconsExtended)
            implementation(compose.ui); implementation(libs.lifecycle)
            implementation(libs.ktor.core); implementation(libs.serialization); implementation(libs.coroutines)
        }
        commonTest.dependencies { implementation(kotlin("test")); implementation(libs.coroutines.test); implementation(libs.ktor.mock) }
        androidMain.dependencies { implementation(libs.androidx.core); implementation(libs.ktor.okhttp); implementation(libs.sqlite.android); implementation(libs.androidx.activity); implementation(libs.androidx.work); implementation(libs.firebase.messaging); implementation(libs.androidx.fragment) }
        val androidInstrumentedTest by getting {
            dependencies { compileOnly(files(testFramework)) }
        }
        iosMain.dependencies { implementation(libs.ktor.darwin); implementation(libs.sqlite.native) }
        val desktopTest by getting { dependencies { implementation(compose.desktop.uiTestJUnit4); implementation(compose.desktop.currentOs); implementation(libs.sqlite.desktop) } }
        val desktopMain by getting { dependencies { implementation(compose.desktop.currentOs); implementation(libs.ktor.cio); implementation(libs.sqlite.desktop); implementation(libs.jna.platform); implementation(libs.coroutines.swing) } }
    }
}
android {
    namespace = "com.cloudmail.app"
    buildFeatures { buildConfig = true }
    defaultConfig {
        // Only a build explicitly configured with -PcloudMailFirebaseConfig initializes FCM.
        val firebaseConfigPath = providers.gradleProperty("cloudMailFirebaseConfig").orNull
        if (!firebaseConfigPath.isNullOrBlank()) {
            val config = groovy.json.JsonSlurper().parse(file(firebaseConfigPath)) as Map<*, *>
            val info = config["project_info"] as Map<*, *>
            val client = (config["client"] as List<*>).single() as Map<*, *>
            val app = client["client_info"] as Map<*, *>
            val androidInfo = app["android_client_info"] as Map<*, *>
            require(androidInfo["package_name"] == "com.cloudmail.app") {
                "Firebase config package_name must be com.cloudmail.app"
            }
            val apiKey = (client["api_key"] as List<*>).first() as Map<*, *>
            resValue("string", "google_app_id", app.getConfigString("mobilesdk_app_id"))
            resValue("string", "google_api_key", apiKey.getConfigString("current_key"))
            resValue("string", "gcm_defaultSenderId", info.getConfigString("project_number"))
            resValue("string", "project_id", info.getConfigString("project_id"))
            buildConfigField("boolean", "FCM_ENABLED", "true")
        } else {
            buildConfigField("boolean", "FCM_ENABLED", "false")
        }
        buildConfigField("String", "DEFAULT_SERVER_URL", quotedBuildString(configuredServerUrl.get()))
        buildConfigField("boolean", "ALLOW_LOCAL_HTTP", "false")
        manifestPlaceholders["cloudMailLocalCleartext"] = "false"
    }
    buildTypes {
        getByName("debug") {
            buildConfigField("boolean", "ALLOW_LOCAL_HTTP", allowLocalHttp.get().toString())
            manifestPlaceholders["cloudMailLocalCleartext"] = allowLocalHttp.get().toString()
        }
    }
    compileSdk = 35
    defaultConfig { applicationId = "com.cloudmail.app"; minSdk = 26; targetSdk = 35; versionCode = 1; versionName = "1.0.0" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
sqldelight { databases { create("MailDatabase") { packageName.set("com.cloudmail.db") } } }
compose.desktop {
    application {
        mainClass = "com.cloudmail.app.MainKt"
        jvmArgs += "-Dcloudmail.defaultServerUrl=${configuredServerUrl.get()}"
        nativeDistributions {
            modules("java.sql", "java.naming", "jdk.unsupported", "jdk.crypto.ec")
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "Cloud Mail"
            packageVersion = "1.0.0"
            linux { iconFile.set(project.file("src/desktopMain/resources/cloud-mail.png")) }
            macOS { iconFile.set(project.file("../branding/cloud-mail.icns")) }
            windows {
                iconFile.set(project.file("../branding/cloud-mail.ico"))
                menu = true
                shortcut = true
                menuGroup = "Cloud Mail"
                perUserInstall = true
                upgradeUuid = "7f2ca8b2-f986-4962-a9ca-dd3ca51b7580"
            }
        }
    }
}

// HTTP fixtures are mutable external state; never reuse a previous test result.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    val httpFixture = providers.environmentVariable("CLOUD_MAIL_E2E_URL").isPresent ||
        providers.environmentVariable("CLOUD_MAIL_STAGING_CONFIG").isPresent
    if (httpFixture) {
        outputs.upToDateWhen { false }
        outputs.doNotCacheIf("HTTP integration requires a live fixture") { true }
    }
}

// Development HTTP is opt-in for Gradle launches; installers never inherit this bypass.
tasks.withType<JavaExec>().configureEach {
    if (name == "run" && allowLocalHttp.get()) {
        jvmArgs("-Dcloudmail.development=true", "-Dcloudmail.allowLocalHttp=true")
    }
}

// Keychain integration needs the booted simulator's security service. The
// Kotlin/Native standalone process mode has no usable Keychain bootstrap.
tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeSimulatorTest>().configureEach {
    standalone.set(false)
    testLogging { events("started", "passed", "failed", "skipped") }
    providers.environmentVariable("CLOUD_MAIL_IOS_SIMULATOR").orNull?.let { device.set(it) }
}
