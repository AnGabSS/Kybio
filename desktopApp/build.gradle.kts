import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    kotlin("jvm")
    alias(libs.plugins.kotlin.compose.compiler)
    alias(libs.plugins.jetbrains.compose)
    alias(mihonx.plugins.spotless)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        optIn.add("kotlinx.serialization.ExperimentalSerializationApi")
    }
}

compose.desktop {
    application {
        mainClass = "mihon.desktop.MainKt"
        providers.environmentVariable("KYBIO_JPACKAGE_JAVA_HOME").orNull
            ?.takeIf { it.isNotBlank() }
            ?.let { javaHome = it }
        // dex2jar-translated Android DEX bytecode omits Java 7+ StackMapTable frames
        // (and R8-obfuscated DEX classes cannot resolve common superclasses during ASM frame computation).
        jvmArgs("-Xverify:none")

        nativeDistributions {
            targetFormats(TargetFormat.Msi, TargetFormat.Dmg, TargetFormat.Deb)
            modules(
                "java.instrument",
                "java.net.http",
                "jdk.httpserver",
                "jdk.unsupported",
                "jdk.xml.dom",
            )
            packageName = "Kybio"
            packageVersion = "1.0.2"
            description = "Manga reader"
            vendor = "Kybio"
            licenseFile.set(rootProject.file("LICENSE"))
            windows {
                // Fixed so new installers upgrade existing installs instead of adding a second copy.
                upgradeUuid = "9498725e-e643-45a2-bd7b-6bdc26cc75d7"
                menuGroup = "Kybio"
                iconFile.set(project.file("packaging/kybio.ico"))
            }
            macOS {
                iconFile.set(project.file("packaging/kybio.icns"))
            }
            linux {
                iconFile.set(project.file("packaging/kybio.png"))
            }
        }
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
}

val generatedSyncOAuthDir = layout.buildDirectory.dir("generated/resources/syncOAuth")
val localPropertiesFile = layout.settingsDirectory.file("local.properties")
val envGoogleClientId = providers.environmentVariable("KYBIO_GOOGLE_DESKTOP_CLIENT_ID")
val envGoogleClientSecret = providers.environmentVariable("KYBIO_GOOGLE_DESKTOP_CLIENT_SECRET")

val generateSyncOAuthConfig = tasks.register("generateSyncOAuthConfig") {
    inputs.file(localPropertiesFile).optional().withPathSensitivity(PathSensitivity.NONE)
    inputs.property("envGoogleClientId", envGoogleClientId.orElse(""))
    inputs.property("envGoogleClientSecret", envGoogleClientSecret.orElse(""))
    outputs.dir(generatedSyncOAuthDir)

    doLast {
        val localProps = Properties()
        val propsFile = localPropertiesFile.asFile
        if (propsFile.exists()) {
            propsFile.inputStream().use { localProps.load(it) }
        }
        val clientId = envGoogleClientId.orNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: localProps.getProperty("KYBIO_GOOGLE_DESKTOP_CLIENT_ID")?.trim()?.takeIf { it.isNotEmpty() }
            ?: ""
        val clientSecret = envGoogleClientSecret.orNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: localProps.getProperty("KYBIO_GOOGLE_DESKTOP_CLIENT_SECRET")?.trim()?.takeIf { it.isNotEmpty() }
            ?: ""

        val outputDir = generatedSyncOAuthDir.get().asFile
        outputDir.mkdirs()
        val generatedProps = Properties().apply {
            if (clientId.isNotEmpty()) {
                setProperty("KYBIO_GOOGLE_DESKTOP_CLIENT_ID", clientId)
            }
            if (clientSecret.isNotEmpty()) {
                setProperty("KYBIO_GOOGLE_DESKTOP_CLIENT_SECRET", clientSecret)
            }
        }
        File(outputDir, "kybio-sync-oauth.properties").outputStream().use { stream ->
            generatedProps.store(stream, "Generated Kybio Desktop Google OAuth configuration")
        }
    }
}

sourceSets {
    main {
        resources.srcDir(generateSyncOAuthConfig)
    }
}

dependencies {
    implementation(projects.core.common)
    implementation(projects.core.metro)
    implementation(projects.core.archive)
    implementation(projects.core.backup)
    implementation(projects.core.sync)
    implementation(projects.coreMetadata)
    implementation(projects.domain)
    implementation(projects.data)
    implementation(projects.sourceApi)
    implementation(projects.sourceLocal)
    implementation(projects.extensionCompatJvm)
    implementation(projects.i18n)

    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)

    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.serialization.protobuf)
    implementation(libs.xmlutil.serialization)
    implementation(libs.okio)
    implementation(libs.bundles.okhttp)

    testImplementation(libs.bundles.test)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.junit.platform.launcher)
}
