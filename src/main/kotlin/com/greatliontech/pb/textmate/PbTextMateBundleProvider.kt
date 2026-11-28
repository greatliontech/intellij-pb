package com.greatliontech.pb.textmate

import com.intellij.openapi.application.PathManager
import org.jetbrains.plugins.textmate.api.TextMateBundleProvider
import org.jetbrains.plugins.textmate.api.TextMateBundleProvider.PluginBundle
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

class PbTextMateBundleProvider : TextMateBundleProvider {
    override fun getBundles(): List<PluginBundle> {
        val baseRoot = Path.of(PathManager.getSystemPath(), "pb-textmate")
        val targetDir = ensureExtractedBundle(baseRoot) ?: return emptyList()
        return listOf(PluginBundle("pb", targetDir))
    }

    companion object {
        val BUNDLE_FILES = listOf(
            "package.json",
            "language-configuration.json",
            "yaml-language-configuration.json",
            "syntaxes/proto.tmLanguage.json",
            "syntaxes/pb-yaml.tmLanguage.json",
            "syntaxes/pb-rules-yaml.tmLanguage.json",
        )

        private val loadedResources: Map<String, ByteArray>? by lazy {
            val loader = PbTextMateBundleProvider::class.java.classLoader
            val out = LinkedHashMap<String, ByteArray>(BUNDLE_FILES.size)
            for (rel in BUNDLE_FILES) {
                val bytes = loader.getResourceAsStream("textmate/pb-bundle/$rel")?.use { it.readAllBytes() }
                    ?: return@lazy null
                out[rel] = bytes
            }
            out
        }

        val bundleContentDigest: String by lazy {
            val res = loadedResources ?: return@lazy "missing"
            val md = MessageDigest.getInstance("SHA-256")
            for ((rel, bytes) in res) {
                md.update(rel.toByteArray(StandardCharsets.UTF_8))
                md.update(0.toByte())
                md.update(bytes)
                md.update(0.toByte())
            }
            md.digest().take(12).joinToString("") { "%02x".format(it) }
        }

        private fun isIntactBundleDir(dir: Path, expected: Map<String, ByteArray>): Boolean {
            if (!Files.isDirectory(dir)) {
                return false
            }
            for ((rel, wantBytes) in expected) {
                val p = dir.resolve(rel)
                if (!Files.isRegularFile(p)) {
                    return false
                }
                val got = try {
                    Files.readAllBytes(p)
                } catch (_: Exception) {
                    return false
                }
                if (!got.contentEquals(wantBytes)) {
                    return false
                }
            }
            return true
        }

        /**
         * Ensures an immutable, content-addressed bundle directory exists under [parentDir] without
         * overwriting files already open in another thread or IDE process.
         */
        @Synchronized
        fun ensureExtractedBundle(parentDir: Path): Path? {
            val resources = loadedResources ?: return null
            val targetDir = parentDir.resolve(bundleContentDigest)
            if (isIntactBundleDir(targetDir, resources)) {
                return targetDir
            }
            return try {
                Files.createDirectories(parentDir)
                val staging = Files.createTempDirectory(parentDir, ".pb-bundle-tmp-")
                try {
                    for ((rel, bytes) in resources) {
                        val dest = staging.resolve(rel)
                        Files.createDirectories(dest.parent)
                        Files.write(dest, bytes)
                    }
                    try {
                        Files.move(staging, targetDir, StandardCopyOption.ATOMIC_MOVE)
                    } catch (_: Exception) {
                        if (!isIntactBundleDir(targetDir, resources)) {
                            extractBundleTo(targetDir)
                        }
                    }
                    if (isIntactBundleDir(targetDir, resources)) targetDir else null
                } finally {
                    if (Files.exists(staging)) {
                        staging.toFile().deleteRecursively()
                    }
                }
            } catch (_: Exception) {
                if (isIntactBundleDir(targetDir, resources)) targetDir else null
            }
        }

        fun extractBundleTo(targetDir: Path): Boolean {
            val resources = loadedResources ?: return false
            return try {
                for ((rel, bytes) in resources) {
                    val dest = targetDir.resolve(rel)
                    Files.createDirectories(dest.parent)
                    Files.write(dest, bytes)
                }
                true
            } catch (_: Exception) {
                false
            }
        }
    }
}
