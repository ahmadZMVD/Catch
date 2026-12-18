import java.security.MessageDigest
import groovy.json.JsonSlurper

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
}

// Production signing. The isolated F-Droid checkout patches this block only.
val productionKey = System.getenv("KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
  ?.let { rootProject.file(it) } ?: rootProject.file("my-upload-key.jks")
val signingReady = productionKey.isFile &&
  listOf("STORE_PASSWORD", "KEY_ALIAS", "KEY_PASSWORD").all { !System.getenv(it).isNullOrBlank() }
val verifyReleaseSigningSecrets = tasks.register("verifyReleaseSigningSecrets") {
  val ready = signingReady
  doLast {
    if (!ready) throw GradleException(
      "Production release signing requires KEYSTORE_PATH/my-upload-key.jks, STORE_PASSWORD, KEY_ALIAS, and KEY_PASSWORD. Debug keystore fallback is forbidden."
    )
  }
}
tasks.configureEach {
  if (name.contains("Release") && name != "verifyReleaseSigningSecrets" &&
    listOf("preReleaseBuild", "package", "sign", "validateSigning", "bundle", "assemble", "collect").any { name.startsWith(it) }
  ) dependsOn(verifyReleaseSigningSecrets)
}

android {
  namespace = "io.github.ahmadzmvd.catchapp"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "io.github.ahmadzmvd.catchapp"
    minSdk = 28
    targetSdk = 36
    versionCode = 200
    versionName = "2.0.0"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  splits {
    abi {
      isEnable = true
      reset()
      include("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
      isUniversalApk = true
    }
  }

  packaging {
    jniLibs {
      useLegacyPackaging = true
    }
    resources {
      excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
  }

  signingConfigs {
    create("release") {
      enableV1Signing = false
      enableV2Signing = true
      enableV3Signing = true
      storeFile = productionKey
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = System.getenv("KEY_ALIAS")
      keyPassword = System.getenv("KEY_PASSWORD")
    }
  }

  buildTypes {
    release {
      isCrunchPngs = true
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      signingConfig = signingConfigs.getByName("release")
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

  testOptions {
    unitTests {
      isIncludeAndroidResources = true
      isReturnDefaultValues = true
      all {
        it.maxHeapSize = "1536m"
        it.maxParallelForks = 1
      }
    }
  }

  dependenciesInfo {
    includeInApk = false
    includeInBundle = false
  }
}

dependencies {
  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.compose.material.icons.core)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.androidx.room.ktx)
  implementation(libs.androidx.room.runtime)
  implementation(libs.androidx.work.runtime.ktx)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.okhttp)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.androidx.work.testing)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.okhttp.mockwebserver)
  testImplementation(libs.robolectric)
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  debugImplementation(libs.androidx.compose.ui.tooling)

  ksp(libs.androidx.room.compiler)
}

ksp {
  arg("room.schemaLocation", "$projectDir/schemas")
}

tasks.register("collectReleaseApks") {
  dependsOn("assembleRelease")
  val output = layout.buildDirectory.dir("outputs/apk/release")
  val distDir = rootProject.file("dist")
  val versionTag = "v${android.defaultConfig.versionName}"
  doLast {
    val releaseDir = output.get().asFile
    distDir.mkdirs()
    val abis = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86", "universal")
    val checksumLines = mutableListOf<String>()

    val metadata = JsonSlurper().parse(releaseDir.resolve("output-metadata.json")) as Map<*, *>
    val entries = metadata["elements"] as List<*>
    val files = entries.associate { item ->
      val entry = item as Map<*, *>
      val filters = entry["filters"] as List<*>
      val abi = if (filters.isEmpty()) "universal" else {
        val filter = filters.single() as Map<*, *>
        check(filter["filterType"] == "ABI")
        filter["value"] as String
      }
      abi to releaseDir.resolve(entry["outputFile"] as String).canonicalFile
    }
    check(entries.size == abis.size && files.keys == abis.toSet() &&
      files.values.toSet().size == abis.size && files.values.all {
        it.parentFile == releaseDir.canonicalFile && it.extension == "apk" && it.isFile
      }) { "Expected five distinct ABI outputs" }

    for (abi in abis) {
      val srcApk = files.getValue(abi)
      val targetName = "Catch-${versionTag}-${abi}.apk"
      val targetFile = File(distDir, targetName)
      srcApk.copyTo(targetFile, overwrite = true)

      val digest = MessageDigest.getInstance("SHA-256")
      val hashBytes = digest.digest(targetFile.readBytes())
      val hexHash = hashBytes.joinToString("") { "%02x".format(it) }
      checksumLines.add("$hexHash  $targetName")
    }

    File(distDir, "SHA256SUMS.txt").writeText(checksumLines.joinToString("\n") + "\n")
  }
}
