import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

/** Salida de un comando de git; vacío si no hay git o no es un repo. */
fun git(vararg args: String): String = runCatching {
    providers.exec {
        commandLine("git", *args)
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim()
}.getOrDefault("")

/**
 * Qué build es: commit (con * si tenía cambios sin commitear). Todas las instalaciones de prueba se
 * llaman "1.0.0-debug": esto es lo que dice cuál tiene cada celular. Sin fecha, así el mismo commit da
 * el mismo APK (B-4).
 */
val buildId: String = run {
    val commit = git("rev-parse", "--short", "HEAD").ifEmpty { "sin git" }
    val dirty = if (git("status", "--porcelain").isNotEmpty()) "*" else ""
    "$commit$dirty"
}

/**
 * Firma del release, nunca versionada: las variables de entorno CASTLY_STORE_FILE,
 * CASTLY_STORE_PASSWORD, CASTLY_KEY_ALIAS y CASTLY_KEY_PASSWORD (así firma la CI) o
 * keystore.properties en la raíz (storeFile, storePassword, keyAlias, keyPassword). Si falta
 * cualquiera de los cuatro datos, el release sale sin firmar.
 */
val signingProps: Properties? = run {
    val file = rootProject.file("keystore.properties")
    val local = Properties().apply { if (file.exists()) file.inputStream().use { load(it) } }
    val merged = Properties()
    listOf(
        "storeFile" to "CASTLY_STORE_FILE",
        "storePassword" to "CASTLY_STORE_PASSWORD",
        "keyAlias" to "CASTLY_KEY_ALIAS",
        "keyPassword" to "CASTLY_KEY_PASSWORD"
    ).forEach { (key, env) ->
        (System.getenv(env)?.takeIf { it.isNotBlank() } ?: local.getProperty(key))
            ?.let { merged.setProperty(key, it) }
    }
    merged.takeIf { it.size == 4 }
}
if (signingProps == null) {
    logger.lifecycle("Castly: sin datos de firma, el APK release sale SIN FIRMAR (no se puede instalar).")
}

/**
 * Clave de la API de OpenSubtitles.com para esta aplicación: CASTLY_OPENSUBTITLES_KEY o
 * opensubtitles.key en local.properties. Si falta, la app compila igual y no ofrece el buscador.
 */
val openSubtitlesKey: String = System.getenv("CASTLY_OPENSUBTITLES_KEY")?.takeIf { it.isNotBlank() }
    ?: rootProject.file("local.properties").takeIf { it.exists() }
        ?.let { f -> Properties().apply { f.inputStream().use { load(it) } }.getProperty("opensubtitles.key") }.orEmpty()

/** LICENSE, NOTICE y licenses/ de la raíz viajan dentro del APK (assets/licencias/) sin copias en el repo. */
abstract class CopyLicensesTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val sources: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val out = outputDir.get().asFile.resolve("licencias")
        out.deleteRecursively()
        out.mkdirs()
        sources.files.forEach { file ->
            val name = if (file.extension == "txt") file.name else "${file.name}.txt"
            file.copyTo(out.resolve(name), overwrite = true)
        }
    }
}

androidComponents {
    onVariants { variant ->
        val task = tasks.register<CopyLicensesTask>(
            "copyLicenses${variant.name.replaceFirstChar { it.uppercase() }}"
        ) {
            sources.from(rootProject.file("LICENSE"), rootProject.file("NOTICE"), rootProject.fileTree("licenses"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(task, CopyLicensesTask::outputDir)
    }
}

android {
    namespace = "com.personal.castly"
    compileSdk = 36

    defaultConfig {
        // Mismo id que tenía la edición pública: se instala al lado de cualquier otra versión de Castly
        applicationId = "com.personal.castly.publica"
        minSdk = 26
        targetSdk = 36
        // Única fuente de la versión: la app, el informe, el empaquetado y el workflow leen de acá
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "BUILD_ID", "\"$buildId\"")
        buildConfigField("String", "OPENSUBTITLES_KEY", "\"$openSubtitlesKey\"")

        // Necesario para Room con KSP
        ksp {
            arg("room.schemaLocation", "$projectDir/schemas")
            arg("room.incremental", "true")
        }
    }

    signingConfigs {
        if (signingProps != null) {
            create("release") {
                storeFile = rootProject.file(signingProps.getProperty("storeFile"))
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            if (signingProps != null) signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    // La TV falsa la usan las pruebas de la PC y las del aparato
    sourceSets {
        getByName("test").java.srcDir("src/sharedTest/java")
        getByName("androidTest").java.srcDir("src/sharedTest/java")
    }

    testOptions {
        // android.util.Log y similares devuelven valores por defecto en vez de tirar excepción
        unitTests.isReturnDefaultValues = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

// -Dcastly.gtv llega a Gradle, no a la JVM de las pruebas: sin esto el laboratorio se saltea en verde
tasks.withType<Test>().configureEach {
    System.getProperty("castly.gtv")?.let { systemProperty("castly.gtv", it) }
}

dependencies {
    // Core
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.coroutines.android)

    // Compose BOM (controla versiones automáticamente)
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons)
    debugImplementation(libs.androidx.compose.ui.tooling)

    // Navigation
    implementation(libs.androidx.navigation.compose)

    // Lifecycle / ViewModel
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)

    // WebKit
    implementation(libs.androidx.webkit)

    // Room
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // OkHttp: pedidos al CDN (stream) y blocklists.
    // El casteo DLNA y el servidor del stream son propios (cast/, core/stream/).
    implementation(libs.okhttp)

    // Preview inline de videos detectados (VideoUrl: HLS, DASH, MP4)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.exoplayer.dash)
    implementation(libs.androidx.media3.datasource.okhttp)
    implementation(libs.androidx.media3.ui)

    // Códigos QR para vincular el receptor web local
    implementation(libs.zxing.core)

    // Tests
    testImplementation(libs.junit)
    testImplementation(libs.json)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.okhttp.tls)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
