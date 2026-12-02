package com.greatliontech.pb.core

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.io.path.readText

data class NormalizedTestCase(
    val suiteFile: String,
    val caseName: String,
    val passed: Boolean,
    val failures: List<String>,
)

data class NormalizedTestResult(
    val passed: Int,
    val failed: Int,
    val cases: List<NormalizedTestCase>,
)

object PbCore {
    private val WINDOWS_ABS_RE = Regex("^[A-Za-z]:[/\\\\].*")
    private val CACHED_MOD_RE = Regex("/@v/[^/]+\\.dir(?:/|$)")
    private val CACHED_WKT_RE = Regex("/wkt/[0-9a-f]{24}(?:/|$)")
    private val TOP_KEY_RE = Regex("^(?:\"([^\"]+)\"|'([^']+)'|([A-Za-z_][A-Za-z0-9_-]*))\\s*:(.*)$")
    private val FLOW_USE_RE = Regex("(?:^|[\\{,]\\s*)(?:use|\"use\"|'use')\\s*:\\s*\\[(.*)$")
    private val LIST_ITEM_RE = Regex("^(\\s*)-(?:\\s+(.*))?$")

    private fun baseFileName(nameOrPath: String): String {
        return nameOrPath.substringAfterLast('/').substringAfterLast('\\')
    }

    private fun hasNonEmptyStem(base: String, suffix: String): Boolean {
        return base.length > suffix.length && base.endsWith(suffix)
    }

    fun isSupportedFileName(fileName: String): Boolean {
        val base = baseFileName(fileName)
        return hasNonEmptyStem(base, ".proto") ||
            base == "pb.yaml" ||
            base == "pb.work" ||
            base == "pb.lock" ||
            hasNonEmptyStem(base, ".rules.yaml") ||
            hasNonEmptyStem(base, ".test.yaml")
    }

    /**
     * Reports whether [fileName] is canonically formatted by `pb lsp` (`pb fmt`: `.proto`,
     * `pb.yaml`, `pb.work`, `*.rules.yaml`, and `*.test.yaml`, excluding `pb.lock`).
     */
    fun isFormattableFileName(fileName: String): Boolean {
        val base = baseFileName(fileName)
        return hasNonEmptyStem(base, ".proto") ||
            base == "pb.yaml" ||
            base == "pb.work" ||
            hasNonEmptyStem(base, ".rules.yaml") ||
            hasNonEmptyStem(base, ".test.yaml")
    }

    fun isRuleSuiteFileName(fileName: String): Boolean {
        val base = baseFileName(fileName)
        return hasNonEmptyStem(base, ".rules.yaml") ||
            hasNonEmptyStem(base, "_test.proto") ||
            hasNonEmptyStem(base, ".test.yaml")
    }

    fun isCachedReadOnlyPath(rawPath: String): Boolean {
        val slash = rawPath.replace('\\', '/')
        return CACHED_MOD_RE.containsMatchIn(slash) || CACHED_WKT_RE.containsMatchIn(slash)
    }

    /**
     * Resolves symlinks on the deepest existing ancestor of [raw], preserving normalized
     * non-existent trailing segments (`EvalExistingPath` parity with `pb`).
     */
    fun evalExistingPath(raw: Path): Path {
        val abs = raw.toAbsolutePath().normalize()
        val trailing = mutableListOf<Path>()
        var cur: Path? = abs
        while (cur != null) {
            if (Files.exists(cur)) {
                return try {
                    var resolved = cur.toRealPath()
                    for (i in trailing.indices.reversed()) {
                        resolved = resolved.resolve(trailing[i])
                    }
                    resolved.normalize()
                } catch (_: Exception) {
                    abs
                }
            }
            val fileName = cur.fileName
            if (fileName != null) {
                trailing.add(fileName)
            }
            cur = cur.parent
        }
        return abs
    }

    fun normalizeFsPathKey(rawPath: String): String {
        val isWinHost = System.getProperty("os.name", "").lowercase().contains("win")
        if (!isWinHost && WINDOWS_ABS_RE.matches(rawPath)) {
            return normalizeWinPathString(rawPath).trimEnd('/').lowercase()
        }
        val resolved = evalExistingPath(Path.of(rawPath)).toString()
        return if (isWinHost) resolved.replace('\\', '/').trimEnd('/').lowercase() else resolved
    }

    private fun normalizeWinPathString(rawPath: String): String {
        val slash = rawPath.replace('\\', '/')
        val drive = slash.substring(0, 2)
        val rest = slash.substring(2)
        val parts = mutableListOf<String>()
        for (seg in rest.split('/')) {
            when (seg) {
                "", "." -> {}
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts.add(seg)
            }
        }
        return if (parts.isEmpty()) "$drive/" else "$drive/${parts.joinToString("/")}"
    }

    /**
     * Expands `${workspaceFolder}` tokens without rewriting non-path arguments (such as Git refs,
     * `pinned`, `<module>@<version>`, or `.git#<ref>` targets passed to `pb breaking --against`).
     */
    fun expandWorkspaceVar(raw: String, workspaceRoot: String?): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || workspaceRoot.isNullOrBlank()) {
            return trimmed
        }
        return trimmed.replace("\${workspaceFolder}", workspaceRoot.trim())
    }

    /**
     * Expands `${workspaceFolder}` and anchors relative filesystem setting paths (`-I`, `--config`)
     * against [workspaceRoot] when non-blank so CLI invocations from nested modules and `pb lsp` agree.
     */
    fun resolveSettingPath(raw: String, workspaceRoot: String?): String {
        val expanded = expandWorkspaceVar(raw, workspaceRoot)
        if (expanded.isEmpty() || workspaceRoot.isNullOrBlank()) {
            return expanded
        }
        val wsTrimmed = workspaceRoot.trim()
        if (WINDOWS_ABS_RE.matches(expanded)) {
            return expanded
        }
        if (WINDOWS_ABS_RE.matches(wsTrimmed)) {
            return if (expanded.startsWith('/')) expanded else normalizeWinPathString("$wsTrimmed/$expanded")
        }
        return try {
            val p = Path.of(expanded)
            if (p.isAbsolute) {
                p.normalize().toString()
            } else {
                Path.of(wsTrimmed).toAbsolutePath().normalize().resolve(p).normalize().toString()
            }
        } catch (_: Exception) {
            expanded
        }
    }

    fun buildLspArgs(
        includePaths: List<String>,
        configPath: String,
        workspaceRoot: String?,
    ): List<String> {
        val args = mutableListOf("lsp")
        appendCliContextArgs(args, includePaths, configPath, workspaceRoot)
        return args
    }

    fun appendCliContextArgs(
        args: MutableList<String>,
        includePaths: List<String>,
        configPath: String,
        workspaceRoot: String?,
    ) {
        for (inc in includePaths) {
            val resolved = resolveSettingPath(inc, workspaceRoot)
            if (resolved.isNotEmpty()) {
                args.add("-I")
                args.add(resolved)
            }
        }
        val resolvedCfg = resolveSettingPath(configPath, workspaceRoot)
        if (resolvedCfg.isNotEmpty()) {
            args.add("--config")
            args.add(resolvedCfg)
        }
    }

    fun stripUnquotedYamlComment(line: String): String {
        var inSingle = false
        var inDouble = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            if (inSingle) {
                if (ch == '\'' && i + 1 < line.length && line[i + 1] == '\'') {
                    i += 2
                    continue
                }
                if (ch == '\'') {
                    inSingle = false
                }
                i++
                continue
            }
            if (inDouble) {
                if (ch == '\\') {
                    i += 2
                    continue
                }
                if (ch == '"') {
                    inDouble = false
                }
                i++
                continue
            }
            when {
                ch == '\'' -> inSingle = true
                ch == '"' -> inDouble = true
                ch == '#' && (i == 0 || line[i - 1].isWhitespace()) -> {
                    return line.substring(0, i).trimEnd()
                }
            }
            i++
        }
        return line.trimEnd()
    }

    private fun unquoteYamlScalar(raw: String): String {
        val t = raw.trim()
        if (t.length >= 2 && t.startsWith('\'') && t.endsWith('\'')) {
            return t.substring(1, t.length - 1).replace("''", "'")
        }
        if (t.length >= 2 && t.startsWith('"') && t.endsWith('"')) {
            val inner = t.substring(1, t.length - 1)
            val sb = StringBuilder(inner.length)
            var i = 0
            while (i < inner.length) {
                val ch = inner[i]
                if (ch == '\\' && i + 1 < inner.length) {
                    when (val next = inner[i + 1]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        else -> sb.append(next)
                    }
                    i += 2
                } else {
                    sb.append(ch)
                    i++
                }
            }
            return sb.toString()
        }
        return t
    }

    private fun findUnquotedChar(text: String, target: Char): Int {
        var inSingle = false
        var inDouble = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (inSingle) {
                if (ch == '\'' && i + 1 < text.length && text[i + 1] == '\'') {
                    i += 2
                    continue
                }
                if (ch == '\'') {
                    inSingle = false
                }
                i++
                continue
            }
            if (inDouble) {
                if (ch == '\\') {
                    i += 2
                    continue
                }
                if (ch == '"') {
                    inDouble = false
                }
                i++
                continue
            }
            when (ch) {
                '\'' -> inSingle = true
                '"' -> inDouble = true
                target -> return i
            }
            i++
        }
        return -1
    }

    private fun splitFlowYamlList(inner: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var inSingle = false
        var inDouble = false
        var i = 0
        while (i < inner.length) {
            val ch = inner[i]
            if (inSingle) {
                cur.append(ch)
                if (ch == '\'' && i + 1 < inner.length && inner[i + 1] == '\'') {
                    cur.append('\'')
                    i++
                } else if (ch == '\'') {
                    inSingle = false
                }
                i++
                continue
            }
            if (inDouble) {
                cur.append(ch)
                if (ch == '\\' && i + 1 < inner.length) {
                    cur.append(inner[i + 1])
                    i++
                } else if (ch == '"') {
                    inDouble = false
                }
                i++
                continue
            }
            when (ch) {
                '\'' -> {
                    inSingle = true
                    cur.append(ch)
                }
                '"' -> {
                    inDouble = true
                    cur.append(ch)
                }
                ',' -> {
                    val v = unquoteYamlScalar(cur.toString())
                    if (v.isNotEmpty()) {
                        out.add(v)
                    }
                    cur.setLength(0)
                }
                else -> cur.append(ch)
            }
            i++
        }
        val tail = unquoteYamlScalar(cur.toString())
        if (tail.isNotEmpty()) {
            out.add(tail)
        }
        return out
    }

    fun parseWorkUseDirs(workText: String): List<String> {
        val dirs = mutableListOf<String>()
        var inUse = false
        var inFlow = false
        var seqDashIndent: Int? = null
        val flowBuf = StringBuilder()

        for (rawLine in workText.lineSequence()) {
            val clean = stripUnquotedYamlComment(rawLine)
            if (clean.isBlank()) {
                continue
            }
            if (inFlow) {
                val closeIdx = findUnquotedChar(clean, ']')
                if (closeIdx >= 0) {
                    flowBuf.append(' ').append(clean.substring(0, closeIdx))
                    dirs.addAll(splitFlowYamlList(flowBuf.toString()))
                    flowBuf.setLength(0)
                    inFlow = false
                    inUse = false
                } else {
                    flowBuf.append(' ').append(clean)
                }
                continue
            }

            val trimmedClean = clean.trimStart()
            if (trimmedClean.startsWith('{')) {
                val flowMatch = FLOW_USE_RE.find(trimmedClean)
                if (flowMatch != null) {
                    val innerRhs = flowMatch.groupValues[1]
                    val closeIdx = findUnquotedChar(innerRhs, ']')
                    if (closeIdx >= 0) {
                        dirs.addAll(splitFlowYamlList(innerRhs.substring(0, closeIdx)))
                    } else {
                        inFlow = true
                        flowBuf.setLength(0)
                        flowBuf.append(innerRhs)
                    }
                }
                continue
            }

            val topMatch = TOP_KEY_RE.matchEntire(clean)
            if (topMatch != null) {
                val keyName = topMatch.groupValues[1].ifEmpty {
                    topMatch.groupValues[2].ifEmpty { topMatch.groupValues[3] }
                }
                inUse = keyName == "use"
                seqDashIndent = null
                val rhs = topMatch.groupValues[4].trim()
                if (inUse && rhs.startsWith('[')) {
                    val innerRhs = rhs.substring(1)
                    val closeIdx = findUnquotedChar(innerRhs, ']')
                    if (closeIdx >= 0) {
                        dirs.addAll(splitFlowYamlList(innerRhs.substring(0, closeIdx)))
                        inUse = false
                    } else {
                        inFlow = true
                        flowBuf.setLength(0)
                        flowBuf.append(innerRhs)
                    }
                }
                continue
            }
            if (!inUse) {
                continue
            }
            if (seqDashIndent == null && trimmedClean.startsWith('[')) {
                val innerRhs = trimmedClean.substring(1)
                val closeIdx = findUnquotedChar(innerRhs, ']')
                if (closeIdx >= 0) {
                    dirs.addAll(splitFlowYamlList(innerRhs.substring(0, closeIdx)))
                    inUse = false
                } else {
                    inFlow = true
                    flowBuf.setLength(0)
                    flowBuf.append(innerRhs)
                }
                continue
            }
            val itemMatch = LIST_ITEM_RE.matchEntire(clean)
            if (itemMatch != null) {
                val indent = itemMatch.groupValues[1].length
                if (seqDashIndent == null) {
                    seqDashIndent = indent
                }
                if (indent == seqDashIndent) {
                    val v = unquoteYamlScalar(itemMatch.groupValues[2])
                    if (v.isNotEmpty()) {
                        dirs.add(v)
                    }
                }
            }
        }
        return dirs
    }

    /**
     * Walks upward from [startPath] enforcing `REQ-cfg-discovery` (`pb.work` `use` membership,
     * nested unlisted `pb.yaml` exclusion, symlinked manifest rejection, and `pb.work` + `pb.yaml`
     * `.` coexistence).
     */
    fun discoverProjectRoot(startPath: Path): Path? {
        val evalStart = evalExistingPath(startPath)
        val startDir = if (Files.isDirectory(evalStart)) evalStart else (evalStart.parent ?: evalStart)

        val manifestDirs = mutableListOf<Path>()
        var workDir: Path? = null
        var cur: Path? = startDir
        while (cur != null) {
            val workCandidate = cur.resolve("pb.work")
            if (Files.exists(workCandidate, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(workCandidate)) {
                    return null
                }
                if (Files.isRegularFile(workCandidate, LinkOption.NOFOLLOW_LINKS)) {
                    workDir = cur
                    break
                }
            }
            if (manifestDirs.isEmpty()) {
                val yamlCandidate = cur.resolve("pb.yaml")
                if (Files.exists(yamlCandidate, LinkOption.NOFOLLOW_LINKS)) {
                    if (Files.isSymbolicLink(yamlCandidate)) {
                        return null
                    }
                    if (Files.isRegularFile(yamlCandidate, LinkOption.NOFOLLOW_LINKS)) {
                        manifestDirs.add(cur)
                    }
                }
            }
            cur = cur.parent
        }

        if (workDir == null) {
            return manifestDirs.firstOrNull()
        }

        val useDirs = try {
            parseWorkUseDirs(workDir.resolve("pb.work").readText())
        } catch (_: Exception) {
            return null
        }
        if (useDirs.isEmpty()) {
            return null
        }

        val rootYaml = workDir.resolve("pb.yaml")
        if (Files.exists(rootYaml, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(rootYaml)) {
            return null
        }
        val members = useDirs.map { evalExistingPath(workDir.resolve(it)) }
        val dotInUse = members.any { it == workDir }
        if (Files.isRegularFile(rootYaml, LinkOption.NOFOLLOW_LINKS) && !dotInUse) {
            return null
        }
        if (startDir == workDir) {
            return workDir
        }

        val deepestMember = members
            .filter { startDir.startsWith(it) }
            .maxByOrNull { it.nameCount }
            ?: return null

        val nearestManifest = manifestDirs.firstOrNull()
        if (nearestManifest != null && nearestManifest.startsWith(deepestMember) && nearestManifest != deepestMember) {
            return null
        }

        return workDir
    }

    /**
     * Locates an enclosing non-symlink `pb.work` directory above [startPath] so standalone rule
     * suites located outside `use` members (e.g. `<ws>/shared_rules/style.test.yaml`) run with
     * `workDir = <ws>` without triggering `ErrDiscovery`.
     */
    fun discoverEnclosingWorkRoot(startPath: Path): Path? {
        val evalStart = evalExistingPath(startPath)
        var cur: Path? = if (Files.isDirectory(evalStart)) evalStart else (evalStart.parent ?: evalStart)
        while (cur != null) {
            val workCandidate = cur.resolve("pb.work")
            if (Files.exists(workCandidate, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(workCandidate)) {
                    return null
                }
                if (Files.isRegularFile(workCandidate, LinkOption.NOFOLLOW_LINKS)) {
                    return cur
                }
            }
            cur = cur.parent
        }
        return null
    }

    fun collectGovernedManifestPaths(
        targetRoot: Path,
        explicitConfigPath: String? = null,
        extraWorkTexts: Iterable<String> = emptyList(),
    ): List<Path> {
        val root = evalExistingPath(targetRoot)
        val out = linkedSetOf<Path>(
            root.resolve("pb.work"),
            root.resolve("pb.yaml"),
        )
        val workPath = root.resolve("pb.work")
        if (Files.isRegularFile(workPath, LinkOption.NOFOLLOW_LINKS)) {
            try {
                for (u in parseWorkUseDirs(workPath.readText())) {
                    out.add(evalExistingPath(root.resolve(u).resolve("pb.yaml")))
                }
            } catch (_: Exception) {
                // Ignore unreadable pb.work while collecting candidate paths.
            }
        }
        for (workText in extraWorkTexts) {
            for (u in parseWorkUseDirs(workText)) {
                out.add(evalExistingPath(root.resolve(u).resolve("pb.yaml")))
            }
        }
        if (!explicitConfigPath.isNullOrBlank()) {
            runCatching {
                val p = Path.of(explicitConfigPath.trim())
                val resolved = if (p.isAbsolute) p.normalize() else root.resolve(p).normalize()
                out.add(evalExistingPath(resolved))
            }
        }
        return out.toList()
    }

    fun findDirtyLockConflict(targetRootRaw: String, dirtyPaths: Iterable<String>): String? {
        val isWinHost = System.getProperty("os.name", "").lowercase().contains("win")
        val lockCand = if (!isWinHost && WINDOWS_ABS_RE.matches(targetRootRaw)) {
            targetRootRaw.trimEnd('/', '\\') + "\\pb.lock"
        } else {
            evalExistingPath(Path.of(targetRootRaw)).resolve("pb.lock").toString()
        }
        val wantKey = normalizeFsPathKey(lockCand)
        return dirtyPaths.firstOrNull { normalizeFsPathKey(it) == wantKey }
    }

    /**
     * Extracts a string command argument from an LSP4J `Command.arguments` entry without
     * corrupting escaped backslashes or quotes in Gson `JsonPrimitive` instances.
     */
    fun extractCommandStringArg(arg: Any?): String? {
        return when (arg) {
            null -> null
            is String -> arg
            is JsonPrimitive -> if (arg.isString) arg.asString else arg.toString()
            is JsonElement -> if (arg.isJsonNull) null else arg.toString()
            else -> arg.toString()
        }?.takeIf { it.isNotBlank() }
    }

    /**
     * Normalizes the response payload returned by `pb lsp` for `workspace/executeCommand`
     * (`pb.test` and `pb.test.rule`), handling both Gson `JsonObject` and `Map` representations.
     */
    fun normalizeTestCommandResult(raw: Any?): NormalizedTestResult {
        when (raw) {
            is JsonObject -> {
                val passed = raw.intField("passed", "Passed")
                val failed = raw.intField("failed", "Failed")
                val arr = raw.getAsJsonArray("cases") ?: raw.getAsJsonArray("Cases")
                val cases = mutableListOf<NormalizedTestCase>()
                if (arr != null) {
                    for (el in arr) {
                        if (!el.isJsonObject) continue
                        val obj = el.asJsonObject
                        val suite = obj.strField("SuiteFile", "suiteFile")
                        val name = obj.strField("CaseName", "caseName")
                        val ok = obj.boolField("Passed", "passed")
                        val failArr = obj.getAsJsonArray("Failures") ?: obj.getAsJsonArray("failures")
                        val failures = failArr?.mapNotNull {
                            if (it.isJsonPrimitive) it.asString else it.toString()
                        } ?: emptyList()
                        cases.add(NormalizedTestCase(suite, name, ok, failures))
                    }
                }
                return NormalizedTestResult(passed, failed, cases)
            }
            is Map<*, *> -> {
                val passed = (raw["passed"] as? Number ?: raw["Passed"] as? Number)?.toInt() ?: 0
                val failed = (raw["failed"] as? Number ?: raw["Failed"] as? Number)?.toInt() ?: 0
                val rawCases = (raw["cases"] as? Iterable<*>) ?: (raw["Cases"] as? Iterable<*>) ?: emptyList<Any?>()
                val cases = mutableListOf<NormalizedTestCase>()
                for (entry in rawCases) {
                    val m = entry as? Map<*, *> ?: continue
                    val suite = (m["SuiteFile"] ?: m["suiteFile"])?.toString().orEmpty()
                    val name = (m["CaseName"] ?: m["caseName"])?.toString().orEmpty()
                    val ok = (m["Passed"] as? Boolean) ?: (m["passed"] as? Boolean) ?: false
                    val rawFails = (m["Failures"] as? Iterable<*>) ?: (m["failures"] as? Iterable<*>) ?: emptyList<Any?>()
                    cases.add(
                        NormalizedTestCase(
                            suiteFile = suite,
                            caseName = name,
                            passed = ok,
                            failures = rawFails.mapNotNull { it?.toString() },
                        ),
                    )
                }
                return NormalizedTestResult(passed, failed, cases)
            }
            else -> return NormalizedTestResult(0, 0, emptyList())
        }
    }

    fun formatTestResultNotification(label: String, result: NormalizedTestResult): Pair<Boolean, String> {
        if (result.failed == 0) {
            return true to "$label: ${result.passed} passed, 0 failed."
        }
        val details = result.cases
            .filter { !it.passed }
            .joinToString("\n") { c ->
                val detail = if (c.failures.isEmpty()) "failed" else c.failures.joinToString("; ")
                "${c.caseName}: $detail"
            }
        val msg = if (details.isEmpty()) {
            "$label: ${result.passed} passed, ${result.failed} failed."
        } else {
            "$label: ${result.passed} passed, ${result.failed} failed:\n$details"
        }
        return false to msg
    }

    private fun JsonObject.intField(vararg keys: String): Int {
        for (k in keys) {
            val el = get(k) ?: continue
            if (el.isJsonPrimitive && el.asJsonPrimitive.isNumber) {
                return el.asInt
            }
        }
        return 0
    }

    private fun JsonObject.strField(vararg keys: String): String {
        for (k in keys) {
            val el = get(k) ?: continue
            if (el.isJsonPrimitive) {
                return el.asString
            }
        }
        return ""
    }

    private fun JsonObject.boolField(vararg keys: String): Boolean {
        for (k in keys) {
            val el = get(k) ?: continue
            if (el.isJsonPrimitive && el.asJsonPrimitive.isBoolean) {
                return el.asBoolean
            }
        }
        return false
    }
}
