import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy
import java.security.MessageDigest

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  alias(libs.plugins.google.services)
}

android {
  namespace = "com.example"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.aistudio.callrelay.vkmxqt"
    minSdk = 22
    targetSdk = 34
    versionCode = 1
    versionName = "1.0"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  // Do not remove or modify these signingConfigs. They are necessary for building, installing,
  // and updating Android apps in AI Studio.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  testOptions { unitTests { isIncludeAndroidResources = true } }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
  androidResources {
    // Keep Vosk model assets uncompressed so StorageService can unpack efficiently on 1GB RAM devices
    noCompress += listOf("mdl", "fst", "conf", "dubm", "ie", "mat", "stats", "txt", "int")
  }
}

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// to match the convention used in Web projects.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
  ignoreList.add("FIREBASE_APPCHECK_DEBUG_TOKEN")
}

googleServices { missingGoogleServicesStrategy = MissingGoogleServicesStrategy.WARN }

/**
 * Verifies the offline Vosk model placed under app/src/main/assets/vosk-model/
 * and generates the `uuid` integrity marker required by org.vosk.android.StorageService.unpack().
 *
 * Pass `-PrequireVoskModel=true` on release/CI builds to fail hard if the model has not been downloaded yet.
 */
val verifyVoskModel by tasks.registering {
  group = "verification"
  description = "Verifies offline Vosk model integrity in assets/vosk-model and updates its uuid checksum."

  val primaryModelDir = layout.projectDirectory.dir("src/main/assets/vosk-model-small-hi-0.22").asFile
  val fallbackModelDir = layout.projectDirectory.dir("src/main/assets/vosk-model").asFile
  val modelDir = if (primaryModelDir.exists()) primaryModelDir else fallbackModelDir
  val requireStrict = providers.gradleProperty("requireVoskModel").map { it.toBoolean() }.getOrElse(false)

  doLast {
    val requiredFiles = listOf(
      "am/final.mdl",
      "conf/mfcc.conf",
    )
    val graphCandidates = listOf(
      "graph/Gr.fst",
      "graph/HCLr.fst",
      "graph/HCLG.fst",
    )

    val modelFilesPresent = requiredFiles.any { File(modelDir, it).exists() }
    if (!modelDir.exists() || !modelFilesPresent) {
      val msg = "Vosk offline model not yet placed in ${primaryModelDir.path}. " +
        "Download vosk-model-small-hi-0.22 (~42 MB) and extract it into app/src/main/assets/vosk-model-small-hi-0.22/."
      if (requireStrict) {
        throw GradleException(msg)
      } else {
        logger.warn("WARNING: $msg")
        return@doLast
      }
    }

    val missing = requiredFiles.filterNot { File(modelDir, it).let { f -> f.isFile && f.length() > 0L } }
    if (missing.isNotEmpty()) {
      throw GradleException("Vosk model integrity check failed. Missing or empty files: ${missing.joinToString()}")
    }

    val hasGraphFst = graphCandidates.any { File(modelDir, it).let { f -> f.isFile && f.length() > 0L } }
    if (!hasGraphFst) {
      throw GradleException(
        "Vosk model integrity check failed. Expected at least one graph FST (${graphCandidates.joinToString()}) in ${modelDir.path}."
      )
    }

    // Compute deterministic SHA-256 fingerprint across all model files and write uuid marker for StorageService
    val digest = MessageDigest.getInstance("SHA-256")
    val trackedFiles = modelDir.walkTopDown()
      .filter { it.isFile && it.name != "uuid" && it.name != "README.txt" }
      .sortedBy { it.relativeTo(modelDir).invariantSeparatorsPath }
      .toList()

    if (trackedFiles.isEmpty()) {
      throw GradleException("Vosk model directory contains no model files: ${modelDir.path}")
    }

    trackedFiles.forEach { file ->
      digest.update(file.relativeTo(modelDir).invariantSeparatorsPath.toByteArray())
      file.inputStream().use { input ->
        val buffer = ByteArray(8192)
        while (true) {
          val read = input.read(buffer)
          if (read <= 0) break
          digest.update(buffer, 0, read)
        }
      }
    }

    val checksum = digest.digest().joinToString("") { "%02x".format(it) }.take(32)
    val uuidFile = File(modelDir, "uuid")
    if (!uuidFile.exists() || uuidFile.readText().trim() != checksum) {
      uuidFile.writeText(checksum)
    }
    logger.lifecycle("Vosk model verified (${trackedFiles.size} files, checksum=$checksum).")
  }
}

tasks.named("preBuild") {
  dependsOn(verifyVoskModel)
}

// Unused template dependencies remain commented out to keep the APK minimal and fast on legacy 1GB RAM devices.
dependencies {
  implementation(platform(libs.androidx.compose.bom))
  // implementation(platform(libs.firebase.bom))
  // implementation(libs.accompanist.permissions)
  implementation(libs.androidx.activity.compose)
  // implementation(libs.androidx.camera.camera2)
  // implementation(libs.androidx.camera.core)
  // implementation(libs.androidx.camera.lifecycle)
  // implementation(libs.androidx.camera.view)
  implementation(libs.androidx.compose.material.icons.core)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  // implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  // implementation(libs.androidx.navigation.compose)
  // implementation(libs.androidx.room.ktx)
  // implementation(libs.androidx.room.runtime)
  // implementation(libs.coil.compose)
  // implementation(libs.converter.moshi)
  // implementation(libs.firebase.ai)
  // implementation(libs.firebase.firestore)
  // implementation(libs.firebase.auth)
  // implementation(libs.androidx.credentials)
  // implementation(libs.androidx.credentials.play.services)
  // implementation(libs.googleid)
  // implementation(libs.firebase.appcheck.recaptcha)
  // implementation(libs.firebase.appcheck.debug)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  // implementation(libs.logging.interceptor)
  // implementation(libs.moshi.kotlin)
  // implementation(libs.okhttp)
  // implementation(libs.play.services.location)
  // implementation(libs.retrofit)

  // Offline speech recognition (Vosk Android SDK + JNA Android AAR)
  implementation("net.java.dev.jna:jna:5.18.1@aar")
  implementation("com.alphacephei:vosk-android:0.3.75@aar")

  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  debugImplementation(libs.androidx.compose.ui.tooling)
  // "ksp"(libs.androidx.room.compiler)
  // "ksp"(libs.moshi.kotlin.codegen)
}
