import java.io.File
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.AttributeCompatibilityRule
import org.gradle.api.attributes.AttributeDisambiguationRule
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.CompatibilityCheckDetails
import org.gradle.api.attributes.MultipleCandidatesDetails
import org.gradle.api.attributes.Usage
import org.gradle.api.attributes.java.TargetJvmEnvironment

plugins {
    base
}

repositories {
    google()
    mavenCentral()
}

class AndroidJvmEnvCompat : AttributeCompatibilityRule<TargetJvmEnvironment> {
    override fun execute(details: CompatibilityCheckDetails<TargetJvmEnvironment>) {
        if (details.consumerValue?.name == TargetJvmEnvironment.ANDROID &&
            details.producerValue?.name == TargetJvmEnvironment.STANDARD_JVM
        ) {
            details.compatible()
        }
    }
}

class AndroidJvmEnvDisambig : AttributeDisambiguationRule<TargetJvmEnvironment> {
    override fun execute(details: MultipleCandidatesDetails<TargetJvmEnvironment>) {
        details.candidateValues.firstOrNull { it.name == TargetJvmEnvironment.ANDROID }?.let {
            details.closestMatch(it)
        }
    }
}

class AndroidKotlinPlatformCompat : AttributeCompatibilityRule<String> {
    override fun execute(details: CompatibilityCheckDetails<String>) {
        if (details.consumerValue == "androidJvm" && details.producerValue == "jvm") {
            details.compatible()
        }
    }
}

class AndroidKotlinPlatformDisambig : AttributeDisambiguationRule<String> {
    override fun execute(details: MultipleCandidatesDetails<String>) {
        details.candidateValues.firstOrNull { it == "androidJvm" }?.let {
            details.closestMatch(it)
        }
    }
}

val kotlinPlatformType = Attribute.of("org.jetbrains.kotlin.platform.type", String::class.java)

dependencies {
    attributesSchema {
        attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE) {
            compatibilityRules.add(AndroidJvmEnvCompat::class.java)
            disambiguationRules.add(AndroidJvmEnvDisambig::class.java)
        }
        attribute(kotlinPlatformType) {
            compatibilityRules.add(AndroidKotlinPlatformCompat::class.java)
            disambiguationRules.add(AndroidKotlinPlatformDisambig::class.java)
        }
    }
}

val xrRuntimeJar by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.ANDROID))
        attribute(kotlinPlatformType, "androidJvm")
        attribute(Attribute.of("com.android.build.api.attributes.BuildTypeAttr", String::class.java), "release")
    }
}

val xrCompileOnly by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}

dependencies {
    xrRuntimeJar("androidx.xr.runtime:runtime:1.0.0")
    xrRuntimeJar("androidx.xr.scenecore:scenecore:1.0.0")
    xrRuntimeJar("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    xrRuntimeJar("androidx.lifecycle:lifecycle-runtime:2.8.7")

    xrCompileOnly("com.android.extensions.xr:extensions-xr:1.5.0")
}

tasks.register("extractXrDeps") {
    doLast {
        val outDir = file(project.findProperty("outDir") ?: "/opt/xr-deps")
        outDir.deleteRecursively()
        val compileDir = File(outDir, "compile").apply { mkdirs() }
        val runtimeDir = File(outDir, "runtime").apply { mkdirs() }
        val jniDir = File(outDir, "jni/arm64-v8a").apply { mkdirs() }
        val assetsDir = File(outDir, "assets").apply { mkdirs() }
        val servicesDir = File(outDir, "services/META-INF/services").apply { mkdirs() }
        val aarsDir = File(outDir, "aars").apply { mkdirs() }

        val serviceEntries = linkedMapOf<String, LinkedHashSet<String>>()
        val seenJars = mutableSetOf<String>()

        fun scanServices(jarFile: File) {
            ZipFile(jarFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (!entry.isDirectory && entry.name.startsWith("META-INF/services/")) {
                        val svcName = entry.name.removePrefix("META-INF/services/")
                        if (svcName.isNotEmpty() && !svcName.contains("/")) {
                            val lines = zip.getInputStream(entry).bufferedReader().readLines()
                                .map { it.trim() }
                                .filter { it.isNotEmpty() && !it.startsWith("#") }
                            serviceEntries.getOrPut(svcName) { linkedSetOf() }.addAll(lines)
                        }
                    }
                }
            }
        }

        fun extractManifestPackage(xmlBytes: ByteArray): String? {
            return runCatching {
                val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                    .parse(xmlBytes.inputStream())
                doc.documentElement.getAttribute("package").takeIf { it.isNotBlank() }
            }.getOrNull()
        }

        var idx = 0
        for (artifact in xrRuntimeJar.resolvedConfiguration.resolvedArtifacts) {
            val file = artifact.file
            val id = "${artifact.moduleVersion.id.group}_${artifact.moduleVersion.id.name}_${artifact.moduleVersion.id.version}"
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
            if (file.extension.equals("jar", ignoreCase = true)) {
                val targetName = "${idx++}_$id.jar"
                if (seenJars.add(file.absolutePath)) {
                    file.copyTo(File(runtimeDir, targetName), overwrite = true)
                    file.copyTo(File(compileDir, targetName), overwrite = true)
                    scanServices(file)
                }
            } else if (file.extension.equals("aar", ignoreCase = true)) {
                ZipFile(file).use { zip ->
                    var pkgName: String? = null
                    zip.getEntry("AndroidManifest.xml")?.let { manifestEntry ->
                        pkgName = extractManifestPackage(zip.getInputStream(manifestEntry).readBytes())
                    }
                    var hasRes = false
                    val aarResDir = File(aarsDir, "$id/res")

                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (entry.isDirectory) continue
                        when {
                            entry.name == "classes.jar" || (entry.name.startsWith("libs/") && entry.name.endsWith(".jar")) -> {
                                val sub = entry.name.replace("/", "_")
                                val outJar = File(runtimeDir, "${idx++}_${id}_$sub")
                                zip.getInputStream(entry).use { input ->
                                    outJar.outputStream().use { input.copyTo(it) }
                                }
                                outJar.copyTo(File(compileDir, outJar.name), overwrite = true)
                                scanServices(outJar)
                            }
                            entry.name.startsWith("jni/arm64-v8a/") && entry.name.endsWith(".so") -> {
                                val soName = entry.name.substringAfterLast("/")
                                val outSo = File(jniDir, soName)
                                zip.getInputStream(entry).use { input ->
                                    outSo.outputStream().use { input.copyTo(it) }
                                }
                            }
                            entry.name.startsWith("assets/") -> {
                                val rel = entry.name.removePrefix("assets/")
                                val outAsset = File(assetsDir, rel)
                                outAsset.parentFile.mkdirs()
                                zip.getInputStream(entry).use { input ->
                                    outAsset.outputStream().use { input.copyTo(it) }
                                }
                            }
                            entry.name.startsWith("res/") -> {
                                val rel = entry.name.removePrefix("res/")
                                val outRes = File(aarResDir, rel)
                                outRes.parentFile.mkdirs()
                                zip.getInputStream(entry).use { input ->
                                    outRes.outputStream().use { input.copyTo(it) }
                                }
                                hasRes = true
                            }
                        }
                    }
                    if (hasRes && pkgName != null) {
                        File(aarsDir, "$id/package.txt").writeText(pkgName!!)
                    }
                }
            }
        }

        for (artifact in xrCompileOnly.resolvedConfiguration.resolvedArtifacts) {
            val file = artifact.file
            val id = "${artifact.moduleVersion.id.group}_${artifact.moduleVersion.id.name}_${artifact.moduleVersion.id.version}"
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
            if (file.extension.equals("jar", ignoreCase = true)) {
                file.copyTo(File(compileDir, "compileOnly_$id.jar"), overwrite = true)
            }
        }

        for ((svcName, providers) in serviceEntries) {
            File(servicesDir, svcName).writeText(providers.joinToString("\n") + "\n")
        }

        println("Extracted XR deps to ${outDir.absolutePath}:")
        println("  compile jars: ${compileDir.listFiles()?.size ?: 0}")
        println("  runtime jars: ${runtimeDir.listFiles()?.size ?: 0}")
        println("  arm64 .so:    ${jniDir.listFiles()?.map { it.name }}")
        println("  services:     ${serviceEntries.keys}")
    }
}
