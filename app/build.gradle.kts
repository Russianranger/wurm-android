import java.security.MessageDigest
import java.util.Base64
import java.util.Properties
import java.util.zip.ZipInputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val releaseInfo = Properties().apply { rootProject.file("version.properties").inputStream().use { load(it) } }

// The permanent app ID belongs to the permanent key. The release workflow asks for that ID and
// gets an unsigned APK, which it signs in a separate job without any build code. A local build
// can sign directly with WURM_SIGNING_STORE. Every other build uses the preview ID, so an APK
// signed with a throwaway debug key can never occupy the place of the permanent app.
val permanentSigningStore = providers.environmentVariable("WURM_SIGNING_STORE").orNull
val permanentIdentity = permanentSigningStore != null || providers.environmentVariable("WURM_RELEASE_BUILD").orNull == "true"

// JVM bytecode is a runtime asset, not an Android/D8 dependency. No Wurm JARs
// are needed to build the APK. Update all pins together after rebuilding source.
val pocAssets = layout.buildDirectory.dir("generated/pocAssets")
val packagePoc by tasks.registering {
    val artifact = rootProject.file("poc/artifacts/wurm-arm64-poc.jar.base64")
    val sourcePins = mapOf(
        "poc/src/poc/AndroidServerMain.java" to "1ea22c714666a6bd502e44f8fc8091c33d06c57450da6c5ad3e47b4f675ba44e",
        "poc/src/SteamJni/SteamServerApi.java" to "37b5e6e41ade709e1f22a78818fb2f751d120b8aef6bb4195d3482ac3cd55292"
    )
    inputs.files(artifact, *sourcePins.keys.map { rootProject.file(it) }.toTypedArray())
    outputs.dir(pocAssets)
    doLast {
        fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }
        sourcePins.forEach { (path, expected) ->
            check(sha(rootProject.file(path).readBytes()) == expected) {
                "POC source changed: rebuild the JAR with user-supplied Wurm dependencies and review/update its pins."
            }
        }
        val bytes = Base64.getDecoder().decode(artifact.readText().filterNot { it.isWhitespace() })
        check(sha(bytes) == "82a39c9797a394b036785ad366e5c1a6ed0de935ab1f3b82e1fcc80f5181dfa4")
        val entries = mutableSetOf<String>()
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory) check(entries.add(entry.name))
            }
        }
        check(entries == setOf("META-INF/MANIFEST.MF", "SteamJni/SteamServerApi.class", "poc/AndroidServerMain.class"))
        val output = pocAssets.get().file("wurm-arm64-poc.jar").asFile
        output.parentFile.mkdirs()
        output.writeBytes(bytes)
    }
}

// An additional install-alongside APK keeps the verified import preview intact.
val probeAssets = layout.buildDirectory.dir("generated/probeClassesAsset")
val compileProbe by tasks.registering(JavaCompile::class) {
    source(rootProject.fileTree("runtime-probe/src") { include("**/*.java") })
    classpath = files()
    destinationDirectory.set(layout.buildDirectory.dir("generated/probeClasses"))
    options.release.set(17)
}
val packageProbe by tasks.registering(Jar::class) {
    dependsOn(compileProbe)
    from(compileProbe.flatMap { it.destinationDirectory })
    destinationDirectory.set(probeAssets)
    archiveFileName.set("runtime-probe.jar")
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
val prepareJvmProbe by tasks.registering(Exec::class) {
    inputs.files(rootProject.file("scripts/prepare-jvm-probe.py"), rootProject.fileTree("runtime-probe/native"))
    outputs.dir(layout.buildDirectory.dir("generated/jvmProbe"))
    workingDir(rootProject.projectDir)
    commandLine("python3", rootProject.file("scripts/prepare-jvm-probe.py").absolutePath)
}

// Compile handwritten client adapters against API-only signatures. The signature
// stubs are never packaged; actual console/profile/ticket classes come from user imports.
val clientCompatAssets = layout.buildDirectory.dir("generated/clientCompatAssets")
val compileClientCompat by tasks.registering(JavaCompile::class) {
    source(rootProject.fileTree("client-compat") { include("src/**/*.java", "stubs/**/*.java") })
    classpath = files()
    destinationDirectory.set(layout.buildDirectory.dir("generated/clientCompatClasses"))
    options.release.set(17)
}
val packageClientCompat by tasks.registering(Jar::class) {
    dependsOn(compileClientCompat)
    from(compileClientCompat.flatMap { it.destinationDirectory }) {
        include("SteamJni/Steam_api.class", "com/wurmonline/client/launcherfx/WurmMain*.class",
            "com/wurmonline/client/launcherfx/WurmSettingsFX.class", "com/wurmonline/client/launcherfx/WurmStage.class",
            "com/wurmonline/client/ErrorReporterPanel.class", "wurm/android/compat/*.class")
    }
    destinationDirectory.set(clientCompatAssets)
    archiveFileName.set("client-compat.jar")
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

val prepareManagedRuntime by tasks.registering(Exec::class) {
    inputs.files(rootProject.file("scripts/prepare-managed-runtime.py"), rootProject.file("scripts/prepare-jvm-probe.py"),
        rootProject.file("scripts/check-elf-pages.py"),
        rootProject.file("runtime-build/runtime.json"), rootProject.fileTree("runtime-probe/native"))
    outputs.dir(layout.buildDirectory.dir("generated/managedRuntime"))
    workingDir(rootProject.projectDir)
    commandLine("python3", rootProject.file("scripts/prepare-managed-runtime.py").absolutePath)
}

// Same sources twice: normal libraries for the app, and AddressSanitizer ones for the diagnostics APK.
fun registerGraphics(name: String, folder: String, vararg options: String) = tasks.register<Exec>(name) {
    inputs.files(rootProject.file("scripts/prepare-client-graphics.py"), rootProject.file("scripts/build-lwjgl-api.py"),
        rootProject.file("scripts/build-asan-runtime.py"), rootProject.file("scripts/check-elf-pages.py"),
        rootProject.file("scripts/ExportAuditPlatform.java"), rootProject.file("scripts/build-window-api.py"),
        rootProject.file("scripts/patch-gl4es.py"),
        rootProject.file("runtime-probe/src/client/DesktopInput.java"), rootProject.fileTree("graphics-compat"))
    outputs.dir(layout.buildDirectory.dir("generated/$folder"))
    workingDir(rootProject.projectDir)
    commandLine("python3", rootProject.file("scripts/prepare-client-graphics.py").absolutePath, *options)
}
val prepareClientGraphics = registerGraphics("prepareClientGraphics", "clientGraphics")
val prepareDiagnosticGraphics = registerGraphics("prepareDiagnosticGraphics", "clientGraphicsAsan", "--asan")
// They share one download folder.
prepareDiagnosticGraphics.configure { mustRunAfter(prepareClientGraphics) }

// Pure Java dependency for the optional mod child JVM, not an Android classpath dependency.
val modBytecode by configurations.creating
val modAssets = layout.buildDirectory.dir("generated/modAssets")
val packageModBytecode by tasks.registering(Copy::class) {
    from(modBytecode) { rename { "mod-javassist.jar" } }
    from(rootProject.file("docs/MOD_DEPENDENCY_NOTICES.txt"))
    from(rootProject.file("docs/JAVASSIST_LICENSE.html"))
    into(modAssets)
}

// Exact public artifacts already proven on the Thor. JVM assets only, never D8 dependencies.
val serverSqlite by configurations.creating { isTransitive = false }
val sqliteAssets = layout.buildDirectory.dir("generated/serverSqliteAssets")
val packageServerSqlite by tasks.registering(Copy::class) {
    from(serverSqlite)
    from(rootProject.file("docs/SQLITE_DEPENDENCY_NOTICES.txt"))
    into(sqliteAssets)
    doLast {
        mapOf(
            "sqlite-jdbc-3.53.2.1.jar" to "f55e405ed96d5ffe629e05b7b51b059e1c7d64527c0cc90a972fbac06730ccc1",
            "sqlite-jdbc-3.53.2.1-natives-android.jar" to "011d4edb8d06012ced78d6aa675ffc85bf339d3cd640845684b80873ec5a6e97"
        ).forEach { (name, expected) ->
            val file=sqliteAssets.get().file(name).asFile
            val actual=MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
            check(actual==expected) { "Bundled SQLite checksum failed: $name" }
        }
    }
}

android {
    namespace = "io.github.russianranger.wurmlauncher"
    compileSdk = 34
    buildToolsVersion = "34.0.0"

    defaultConfig {
        applicationId = "io.github.russianranger.wurmlauncher"
        minSdk = 33
        // This first, sideload-only milestone targets the Android 13 POC.
        targetSdk = 33
        versionCode = releaseInfo.getProperty("versionCode").toInt()
        versionName = releaseInfo.getProperty("versionName")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { buildConfig = false }
    // Optional local signing, supplied privately by the release operator.
    // Never generate a new "release" identity implicitly or commit a private key.
    signingConfigs {
        if (permanentSigningStore != null) create("managedRelease") {
            storeFile = file(permanentSigningStore)
            storePassword = requireNotNull(System.getenv("WURM_SIGNING_PASSWORD"))
            keyAlias = requireNotNull(System.getenv("WURM_SIGNING_ALIAS"))
            keyPassword = requireNotNull(System.getenv("WURM_SIGNING_KEY_PASSWORD"))
        }
    }
    sourceSets.getByName("main").assets.srcDir(pocAssets)
    buildTypes {
        create("managedPreview") {
            initWith(getByName("debug"))
            isDebuggable = false
            val permanentId = releaseInfo.getProperty("releaseApplicationId")
            check(permanentId.startsWith(defaultConfig.applicationId + ".")) { "releaseApplicationId must extend the base application ID" }
            applicationIdSuffix = if (permanentIdentity) permanentId.removePrefix(defaultConfig.applicationId!!) else ".preview"
            versionNameSuffix = if (permanentIdentity) null else "-preview"
            signingConfig = when {
                permanentSigningStore != null -> signingConfigs.getByName("managedRelease")
                permanentIdentity -> null // Unsigned: it can't be installed until the release job signs it.
                else -> signingConfigs.getByName("debug")
            }
            matchingFallbacks += listOf("debug")
        }
        // Same app, ID and key, with memory-error detection in the native client libraries. It can be
        // installed over the normal app to investigate a crash, and replaced by the normal app again.
        create("managedDiagnostics") {
            initWith(getByName("managedPreview"))
            isDebuggable = true
            applicationIdSuffix = getByName("managedPreview").applicationIdSuffix
            versionNameSuffix = (getByName("managedPreview").versionNameSuffix ?: "") + "-diagnostics"
            matchingFallbacks += listOf("debug")
        }
        create("jvmProbe") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".jvmprobe"
            versionNameSuffix = "-jvm-probe"
            matchingFallbacks += listOf("debug")
        }
    }
    sourceSets.getByName("jvmProbe") {
        assets.srcDir(probeAssets)
        assets.srcDir(layout.buildDirectory.dir("generated/jvmProbe/assets"))
        jniLibs.srcDir(layout.buildDirectory.dir("generated/jvmProbe/jniLibs"))
    }
    for ((variant, graphics) in listOf("managedPreview" to "clientGraphics", "managedDiagnostics" to "clientGraphicsAsan")) sourceSets.getByName(variant) {
        if (variant != "managedPreview") {
            manifest.srcFile("src/managedPreview/AndroidManifest.xml")
            java.srcDir("src/managedPreview/java")
            res.srcDir("src/managedPreview/res")
            assets.srcDir("src/managedPreview/assets")
        }
        // Reuse the tested installer/environment and diagnostic helpers. The
        // diagnostic Activity is not registered in this variant's manifest.
        java.srcDir("src/jvmProbe/java")
        assets.srcDir(probeAssets)
        assets.srcDir(clientCompatAssets)
        assets.srcDir(modAssets)
        assets.srcDir(sqliteAssets)
        assets.srcDir(layout.buildDirectory.dir("generated/managedRuntime/assets"))
        jniLibs.srcDir(layout.buildDirectory.dir("generated/managedRuntime/jniLibs"))
        assets.srcDir(layout.buildDirectory.dir("generated/$graphics/assets"))
        jniLibs.srcDir(layout.buildDirectory.dir("generated/$graphics/jniLibs"))
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/*.so" // Preserve pinned upstream binary identity.
        }
    }
}

tasks.named("preBuild").configure { dependsOn(packagePoc) }
tasks.matching { it.name == "preJvmProbeBuild" }.configureEach { dependsOn(prepareJvmProbe, packageProbe) }
for ((variant, graphics) in listOf("ManagedPreview" to prepareClientGraphics, "ManagedDiagnostics" to prepareDiagnosticGraphics))
    tasks.matching { it.name == "pre${variant}Build" }.configureEach { dependsOn(prepareManagedRuntime, packageProbe, packageClientCompat, graphics, packageModBytecode, packageServerSqlite) }

dependencies {
    add(modBytecode.name, "org.javassist:javassist:3.30.2-GA")
    add(serverSqlite.name, "org.xerial:sqlite-jdbc:3.53.2.1")
    add(serverSqlite.name, "org.xerial:sqlite-jdbc:3.53.2.1:natives-android")
    testImplementation("junit:junit:4.13.2")
    add("testManagedPreviewImplementation", "org.xerial:sqlite-jdbc:3.53.2.1")
}
