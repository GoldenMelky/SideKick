import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy
import java.util.Properties

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  alias(libs.plugins.google.services)
}

// --- Rust / UniFFI integration (M1+) -----------------------------------------
//
// `buildRust` compiles the Rust core for arm64-v8a with cargo-ndk and drops
// libsidekick_core.so into app/src/main/jniLibs/arm64-v8a; `generateUniffiBindings`
// regenerates the Kotlin bindings from the UDL via the vendored sidekick-bindgen
// tool. Both run before preBuild, so a plain `./gradlew assembleDebug` is enough.

/** Cargo home binary resolution (Gradle daemons may have a minimal PATH). */
fun cargoTool(name: String): String {
  val f = File(System.getProperty("user.home"), ".cargo/bin/$name")
  return if (f.canExecute()) f.absolutePath else name
}

/** Resolves ANDROID_NDK_HOME from local.properties (sdk.dir/ndk/<highest version>). */
fun resolveNdkHome(): String? {
  val props = Properties()
  val lp = rootProject.file("local.properties")
  if (lp.exists()) lp.inputStream().use { stream -> props.load(stream) }
  val sdkDir =
    props.getProperty("sdk.dir")
      ?: System.getenv("ANDROID_HOME")
      ?: System.getenv("ANDROID_SDK_ROOT")
      ?: return null
  return File(sdkDir, "ndk")
    .listFiles()
    ?.filter { it.isDirectory }
    ?.maxByOrNull { it.name.substringBefore('.').toIntOrNull() ?: 0 }
    ?.absolutePath
}

/** Exec task with a declared output directory, so the variant API can wire it. */
abstract class GenerateUniFFIBindings : Exec() {
  @get:OutputDirectory
  abstract val outDir: DirectoryProperty
}

val useFakeCore = (providers.gradleProperty("useFake").orNull ?: "false").toBoolean()

val rustDir = rootProject.file("rust")
val udlFile = rustDir.resolve("sidekick-core/src/sidekick.udl")
val uniffiToml = rustDir.resolve("sidekick-core/uniffi.toml")
val uniffiBindingsOutDir = layout.buildDirectory.dir("generated/uniffi/kotlin")
val jniLibsDir = file("src/main/jniLibs")
val rustSoOutput = jniLibsDir.resolve("arm64-v8a/libsidekick_core.so")

val generateUniffiBindings =
  tasks.register<GenerateUniFFIBindings>("generateUniffiBindings") {
    group = "sidekick"
    description = "Genera i binding Kotlin UniFFI da sidekick.udl (tool vendored sidekick-bindgen)"
    workingDir = rustDir
    outDir.set(uniffiBindingsOutDir)
    inputs.files(udlFile, uniffiToml)
    inputs.dir(rustDir.resolve("sidekick-bindgen/src"))
    commandLine(
      cargoTool("cargo"), "run", "-q", "-p", "sidekick-bindgen", "--",
      "--udl", udlFile.absolutePath,
      "--out-dir", uniffiBindingsOutDir.get().asFile.absolutePath,
    )
  }

val buildRust =
  tasks.register<Exec>("buildRust") {
    group = "sidekick"
    description = "Compila il core Rust (sidekick-core) per arm64-v8a con cargo-ndk"
    workingDir = rustDir
    inputs.files(fileTree(rustDir) { exclude("target/**") })
    outputs.file(rustSoOutput)
    resolveNdkHome()?.let { environment("ANDROID_NDK_HOME", it) }
    commandLine(
      cargoTool("cargo"), "ndk", "-t", "arm64-v8a", "-P", "24",
      "-o", jniLibsDir.absolutePath,
      "build", "--release", "-p", "sidekick-core",
    )
  }

tasks.named("preBuild") { dependsOn(generateUniffiBindings, buildRust) }

androidComponents.onVariants { variant ->
  variant.sources.kotlin
    ?.addGeneratedSourceDirectory(generateUniffiBindings, GenerateUniFFIBindings::outDir)
}
// -----------------------------------------------------------------------------

android {
  namespace = "com.example"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.aistudio.sidekick.kmpqzx"
    minSdk = 24
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

    // Selects the core implementation: false = RealSideloadCore (Rust), true = FakeSideloadCore.
    // Override from the command line with -PuseFake=true.
    buildConfigField("Boolean", "USE_FAKE_CORE", useFakeCore.toString())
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
}

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// to match the convention used in Web projects.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
  ignoreList.add("FIREBASE_APPCHECK_DEBUG_TOKEN")
}

googleServices { missingGoogleServicesStrategy = MissingGoogleServicesStrategy.WARN }

// Some unused dependencies are commented out below instead of being removed.
// This makes it easy to add them back in the future if needed.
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
  implementation(libs.androidx.navigation.compose)
  implementation(libs.androidx.work.runtime.ktx)
  // implementation(libs.androidx.room.ktx)
  // implementation(libs.androidx.room.runtime)
  implementation(libs.coil.compose)
  // implementation(libs.converter.moshi)
  // implementation(libs.firebase.ai)
  // Uncomment to use Firestore:
  // implementation(libs.firebase.firestore)

  // Uncomment ALL FOUR of the following dependencies together to use Firebase Auth and Google
  // Sign-In via Credential Manager:
  // implementation(libs.firebase.auth)
  // implementation(libs.androidx.credentials)
  // implementation(libs.androidx.credentials.play.services)
  // implementation(libs.googleid)
  // implementation(libs.firebase.appcheck.recaptcha)
  // implementation(libs.firebase.appcheck.debug)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  // JNA: runtime for the UniFFI-generated Kotlin bindings (>= 5.12.0 required).
  implementation("net.java.dev.jna:jna:5.19.1@aar")
  // implementation(libs.logging.interceptor)
  // implementation(libs.moshi.kotlin)
  // implementation(libs.okhttp)
  // implementation(libs.play.services.location)
  // implementation(libs.retrofit)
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
