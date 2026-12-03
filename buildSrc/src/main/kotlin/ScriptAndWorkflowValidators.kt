import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.api.lowlevel.Compose
import org.snakeyaml.engine.v2.exceptions.MarkedYamlEngineException
import org.snakeyaml.engine.v2.exceptions.YamlEngineException
import org.snakeyaml.engine.v2.nodes.MappingNode
import org.snakeyaml.engine.v2.nodes.Node
import org.snakeyaml.engine.v2.nodes.ScalarNode
import org.snakeyaml.engine.v2.nodes.SequenceNode
import org.snakeyaml.engine.v2.nodes.Tag
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.util.IdentityHashMap
import java.util.concurrent.TimeUnit

internal object ScriptAndWorkflowValidators {
    enum class ShellDialect(
        val executableName: String,
    ) {
        BASH("bash"),
        POSIX_SH("sh"),
    }

    enum class YamlKind {
        WORKFLOW,
        DEPENDABOT,
        GENERIC_GITHUB,
    }

    private data class CommandResult(
        val exitCode: Int,
        val output: String,
        val timedOut: Boolean,
    )

    private const val NUL_BYTE: Byte = 0
    private const val SUBPROCESS_TIMEOUT_SECONDS: Long = 30L

    private val JOB_OR_STEP_ID_REGEX = Regex("^[A-Za-z_][A-Za-z0-9_-]*$")
    private val DEPENDABOT_TIME_REGEX = Regex("^([01][0-9]|2[0-3]):[0-5][0-9]$")
    private val SHELLCHECK_VERSION_REGEX = Regex("^version:\\s*(\\S+)$", RegexOption.MULTILINE)

    private val VALID_WORKFLOW_TOP_KEYS =
        setOf(
            "name",
            "run-name",
            "on",
            "permissions",
            "env",
            "defaults",
            "concurrency",
            "jobs",
        )

    private val VALID_WORKFLOW_EVENTS =
        setOf(
            "branch_protection_rule",
            "check_run",
            "check_suite",
            "create",
            "delete",
            "deployment",
            "deployment_status",
            "discussion",
            "discussion_comment",
            "fork",
            "gollum",
            "issue_comment",
            "issues",
            "label",
            "merge_group",
            "milestone",
            "page_build",
            "project",
            "project_card",
            "project_column",
            "public",
            "pull_request",
            "pull_request_comment",
            "pull_request_review",
            "pull_request_review_comment",
            "pull_request_target",
            "push",
            "registry_package",
            "release",
            "repository_dispatch",
            "schedule",
            "status",
            "watch",
            "workflow_call",
            "workflow_dispatch",
            "workflow_run",
        )

    private val VALID_PERMISSION_SCOPES =
        setOf(
            "actions",
            "artifact-metadata",
            "attestations",
            "checks",
            "contents",
            "deployments",
            "discussions",
            "id-token",
            "issues",
            "models",
            "packages",
            "pages",
            "pull-requests",
            "repository-projects",
            "security-events",
            "statuses",
        )

    private val VALID_PERMISSION_LEVELS = setOf("read", "write", "none")

    private val VALID_JOB_KEYS =
        setOf(
            "name",
            "permissions",
            "needs",
            "if",
            "runs-on",
            "environment",
            "concurrency",
            "outputs",
            "env",
            "defaults",
            "steps",
            "timeout-minutes",
            "strategy",
            "continue-on-error",
            "container",
            "services",
            "uses",
            "with",
            "secrets",
            "snapshot",
        )

    private val VALID_STEP_KEYS =
        setOf(
            "id",
            "if",
            "name",
            "uses",
            "run",
            "working-directory",
            "shell",
            "with",
            "env",
            "continue-on-error",
            "timeout-minutes",
        )

    private val VALID_PUSH_PR_FILTER_KEYS =
        setOf(
            "types",
            "branches",
            "branches-ignore",
            "tags",
            "tags-ignore",
            "paths",
            "paths-ignore",
        )

    private val VALID_WORKFLOW_DISPATCH_INPUT_KEYS =
        setOf(
            "description",
            "deprecationMessage",
            "required",
            "default",
            "type",
            "options",
        )

    private val VALID_WORKFLOW_DISPATCH_INPUT_TYPES =
        setOf(
            "boolean",
            "choice",
            "environment",
            "number",
            "string",
        )

    private val VALID_WORKFLOW_CALL_INPUT_KEYS =
        setOf(
            "description",
            "deprecationMessage",
            "required",
            "default",
            "type",
        )

    private val VALID_WORKFLOW_CALL_INPUT_TYPES =
        setOf(
            "boolean",
            "number",
            "string",
        )

    private val VALID_DEPENDABOT_TOP_KEYS =
        setOf(
            "version",
            "updates",
            "registries",
            "enable-beta-ecosystems",
            "multi-ecosystem-groups",
        )

    private val VALID_DEPENDABOT_ECOSYSTEMS =
        setOf(
            "bazel",
            "bun",
            "bundler",
            "cargo",
            "composer",
            "conda",
            "devcontainers",
            "docker",
            "docker-compose",
            "dotnet-sdk",
            "elm",
            "github-actions",
            "gitsubmodule",
            "gomod",
            "gradle",
            "helm",
            "julia",
            "maven",
            "mix",
            "npm",
            "nuget",
            "pip",
            "pub",
            "rust-toolchain",
            "swift",
            "terraform",
            "uv",
            "vcpkg",
        )

    private val VALID_DEPENDABOT_SCHEDULE_KEYS =
        setOf(
            "interval",
            "day",
            "time",
            "timezone",
            "cronjob",
        )

    private val VALID_DEPENDABOT_INTERVALS =
        setOf(
            "daily",
            "weekly",
            "monthly",
            "quarterly",
            "semiannually",
            "yearly",
            "cron",
        )

    private val VALID_DEPENDABOT_DAYS =
        setOf(
            "monday",
            "tuesday",
            "wednesday",
            "thursday",
            "friday",
            "saturday",
            "sunday",
        )

    fun resolveShellcheckIdentity(pathEnv: String?): String {
        val executable = findExecutableOnPath("shellcheck", pathEnv) ?: return "absent"
        val result = runCommand(listOf(executable.absolutePath, "--version"), workingDir = null)
        if (!result.timedOut && result.exitCode == 0) {
            val version =
                SHELLCHECK_VERSION_REGEX
                    .find(result.output)
                    ?.groupValues
                    ?.get(1)
            if (!version.isNullOrEmpty()) {
                return "shellcheck:$version"
            }
        }
        return "shellcheck:present"
    }

    fun findExecutableOnPath(
        commandName: String,
        pathEnv: String?,
    ): File? {
        if (pathEnv.isNullOrBlank()) {
            return null
        }
        val candidateNames =
            if (File.separatorChar == '\\') {
                listOf("$commandName.exe", "$commandName.cmd", "$commandName.bat", commandName)
            } else {
                listOf(commandName)
            }
        for (rawEntry in pathEnv.split(File.pathSeparatorChar)) {
            val entry = rawEntry.trim().trim('"')
            if (entry.isEmpty()) {
                continue
            }
            val dir = File(entry)
            for (name in candidateNames) {
                val candidate = dir.resolve(name)
                if (candidate.isFile && candidate.canExecute()) {
                    return candidate
                }
            }
        }
        return null
    }

    fun validateShellScript(
        file: File,
        displayPath: String,
        dialect: ShellDialect,
        pathEnv: String?,
        requireShellcheck: Boolean,
    ): List<String> {
        if (!file.isFile) {
            return listOf("$displayPath:1: shell script file does not exist")
        }
        val bytes = file.readBytes()
        if (bytes.any { it == NUL_BYTE }) {
            return listOf("$displayPath:1: shell script contains NUL byte")
        }

        val violations = mutableListOf<String>()
        val shellExecutable = findExecutableOnPath(dialect.executableName, pathEnv)
        if (shellExecutable == null) {
            violations += "$displayPath:1: required '${dialect.executableName}' executable was not found on PATH"
            return violations
        }

        val syntaxResult =
            runCommand(
                command = listOf(shellExecutable.absolutePath, "-n", file.absolutePath),
                workingDir = file.parentFile,
            )
        if (syntaxResult.timedOut) {
            violations += "$displayPath:1: '${dialect.executableName} -n' timed out after ${SUBPROCESS_TIMEOUT_SECONDS}s"
            return violations
        }
        if (syntaxResult.exitCode != 0) {
            val formatted = normalizeToolOutput(syntaxResult.output, file, displayPath)
            if (formatted.isNotEmpty()) {
                violations.addAll(formatted)
            } else {
                violations += "$displayPath:1: '${dialect.executableName} -n' failed with exit code ${syntaxResult.exitCode}"
            }
            return violations
        }

        val shellcheckExecutable = findExecutableOnPath("shellcheck", pathEnv)
        if (shellcheckExecutable == null) {
            if (requireShellcheck) {
                violations += "$displayPath:1: required 'shellcheck' executable was not found on PATH (-PrequireShellcheck)"
            }
            return violations
        }

        val shellcheckResult =
            runCommand(
                command = listOf(shellcheckExecutable.absolutePath, "--format=gcc", file.absolutePath),
                workingDir = file.parentFile,
            )
        if (shellcheckResult.timedOut) {
            violations += "$displayPath:1: 'shellcheck' timed out after ${SUBPROCESS_TIMEOUT_SECONDS}s"
        } else if (shellcheckResult.exitCode != 0) {
            val formatted = normalizeToolOutput(shellcheckResult.output, file, displayPath)
            if (formatted.isNotEmpty()) {
                violations.addAll(formatted)
            } else {
                violations += "$displayPath:1: 'shellcheck' failed with exit code ${shellcheckResult.exitCode}"
            }
        }
        return violations
    }

    fun validateYamlFile(
        file: File,
        displayPath: String,
        kind: YamlKind,
    ): List<String> {
        if (!file.isFile) {
            return listOf("$displayPath:1: YAML file does not exist")
        }
        val bytes = file.readBytes()
        if (bytes.any { it == NUL_BYTE }) {
            return listOf("$displayPath:1: YAML file contains NUL byte")
        }
        val content =
            try {
                Charsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
            } catch (_: CharacterCodingException) {
                return listOf("$displayPath:1: invalid UTF-8 byte sequence")
            }

        val settings =
            LoadSettings
                .builder()
                .setLabel(displayPath)
                .setAllowDuplicateKeys(false)
                .setAllowRecursiveKeys(false)
                .setAllowNonScalarKeys(false)
                .setUseMarks(true)
                .build()

        val documents =
            try {
                Compose(settings).composeAllFromString(content).toList()
            } catch (ex: MarkedYamlEngineException) {
                val line =
                    ex.problemMark.orElse(null)?.let { it.line + 1 }
                        ?: ex.contextMark.orElse(null)?.let { it.line + 1 }
                        ?: 1
                val detail =
                    listOfNotNull(
                        ex.context?.trim()?.takeIf(String::isNotEmpty),
                        ex.problem?.trim()?.takeIf(String::isNotEmpty),
                    ).joinToString(": ")
                        .ifBlank { ex.message ?: "invalid YAML syntax" }
                return listOf("$displayPath:$line: malformed YAML: $detail")
            } catch (ex: YamlEngineException) {
                return listOf("$displayPath:1: malformed YAML: ${ex.message ?: "invalid YAML syntax"}")
            }

        if (documents.isEmpty()) {
            return listOf("$displayPath:1: YAML document is empty")
        }
        if (documents.size > 1) {
            return listOf(
                "$displayPath:${nodeLine(documents[1])}: expected a single YAML document, found ${documents.size}",
            )
        }

        val root = documents.single()
        val violations = mutableListOf<String>()
        inspectMappingsForDuplicateKeys(root, displayPath, violations, IdentityHashMap())

        when (kind) {
            YamlKind.WORKFLOW -> {
                inspectWorkflowExpressions(root, displayPath, violations, IdentityHashMap())
                if (root !is MappingNode) {
                    violations += "$displayPath:${nodeLine(root)}: workflow root must be a YAML mapping"
                } else {
                    validateWorkflowDocument(root, displayPath, violations)
                }
            }

            YamlKind.DEPENDABOT -> {
                if (root !is MappingNode) {
                    violations += "$displayPath:${nodeLine(root)}: Dependabot configuration root must be a YAML mapping"
                } else {
                    validateDependabotDocument(root, displayPath, violations)
                }
            }

            YamlKind.GENERIC_GITHUB -> {
                if (isNullScalar(root)) {
                    violations += "$displayPath:${nodeLine(root)}: YAML document is empty"
                }
            }
        }
        return violations
    }

    private fun inspectMappingsForDuplicateKeys(
        node: Node,
        displayPath: String,
        violations: MutableList<String>,
        visited: IdentityHashMap<Node, Boolean>,
    ) {
        if (visited.put(node, true) != null) {
            return
        }
        when (node) {
            is MappingNode -> {
                val seenKeys = HashMap<String, Int>()
                for (tuple in node.value) {
                    val keyNode = tuple.keyNode
                    if (keyNode !is ScalarNode || keyNode.tag == Tag.NULL) {
                        violations += "$displayPath:${nodeLine(keyNode)}: YAML mapping key must be a non-null scalar"
                    } else {
                        val firstLine = seenKeys.putIfAbsent(keyNode.value, nodeLine(keyNode))
                        if (firstLine != null) {
                            violations +=
                                "$displayPath:${nodeLine(keyNode)}: duplicate YAML key '${keyNode.value}' " +
                                "(first defined at line $firstLine)"
                        }
                    }
                    inspectMappingsForDuplicateKeys(tuple.valueNode, displayPath, violations, visited)
                }
            }

            is SequenceNode -> {
                for (element in node.value) {
                    inspectMappingsForDuplicateKeys(element, displayPath, violations, visited)
                }
            }
        }
    }

    private fun inspectWorkflowExpressions(
        node: Node,
        displayPath: String,
        violations: MutableList<String>,
        visited: IdentityHashMap<Node, Boolean>,
    ) {
        if (visited.put(node, true) != null) {
            return
        }
        when (node) {
            is ScalarNode -> {
                if (node.tag == Tag.STR) {
                    validateTextExpressions(node.value, nodeLine(node), displayPath, violations)
                }
            }

            is MappingNode -> {
                for (tuple in node.value) {
                    inspectWorkflowExpressions(tuple.keyNode, displayPath, violations, visited)
                    inspectWorkflowExpressions(tuple.valueNode, displayPath, violations, visited)
                }
            }

            is SequenceNode -> {
                for (element in node.value) {
                    inspectWorkflowExpressions(element, displayPath, violations, visited)
                }
            }
        }
    }

    private fun validateTextExpressions(
        text: String,
        baseLine: Int,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        var idx = 0
        while (idx < text.length) {
            val openIdx = text.indexOf("\${{", idx)
            if (openIdx < 0) {
                break
            }
            val exprLine = baseLine + countNewlines(text, 0, openIdx)
            var cursor = openIdx + 3
            var inSingleQuote = false
            var quoteStartLine = exprLine
            var parenDepth = 0
            var bracketDepth = 0
            var negativeDepth = false
            var invalidBraceReported = false
            var doubleQuoteReported = false
            var closed = false

            while (cursor < text.length) {
                val ch = text[cursor]
                if (inSingleQuote) {
                    if (ch == '\'') {
                        if (cursor + 1 < text.length && text[cursor + 1] == '\'') {
                            cursor += 2
                            continue
                        }
                        inSingleQuote = false
                    }
                    cursor++
                    continue
                }

                if (ch == '}' && cursor + 1 < text.length && text[cursor + 1] == '}') {
                    val body = text.substring(openIdx + 3, cursor).trim()
                    if (body.isEmpty()) {
                        violations += "$displayPath:$exprLine: empty '\${{ }}' expression"
                    } else if (negativeDepth || parenDepth != 0 || bracketDepth != 0) {
                        violations += "$displayPath:$exprLine: unbalanced parentheses or brackets in '\${{' expression"
                    }
                    cursor += 2
                    closed = true
                    break
                }

                when (ch) {
                    '\'' -> {
                        inSingleQuote = true
                        quoteStartLine = baseLine + countNewlines(text, 0, cursor)
                    }

                    '"' -> {
                        if (!doubleQuoteReported) {
                            val dqLine = baseLine + countNewlines(text, 0, cursor)
                            violations +=
                                "$displayPath:$dqLine: double-quoted strings are not valid in '\${{' expressions " +
                                "(use single quotes)"
                            doubleQuoteReported = true
                        }
                    }

                    '{' -> {
                        if (!invalidBraceReported) {
                            val braceLine = baseLine + countNewlines(text, 0, cursor)
                            violations += "$displayPath:$braceLine: unclosed or nested '{' inside '\${{' expression"
                            invalidBraceReported = true
                        }
                    }

                    '}' -> {
                        if (!invalidBraceReported) {
                            val braceLine = baseLine + countNewlines(text, 0, cursor)
                            violations += "$displayPath:$braceLine: stray '}' or unclosed '\${{' expression"
                            invalidBraceReported = true
                        }
                    }

                    '(' -> {
                        parenDepth++
                    }

                    ')' -> {
                        parenDepth--
                        if (parenDepth < 0) {
                            negativeDepth = true
                        }
                    }

                    '[' -> {
                        bracketDepth++
                    }

                    ']' -> {
                        bracketDepth--
                        if (bracketDepth < 0) {
                            negativeDepth = true
                        }
                    }
                }
                cursor++
            }

            if (!closed) {
                if (inSingleQuote) {
                    violations += "$displayPath:$quoteStartLine: unclosed single-quoted string in '\${{' expression"
                }
                violations += "$displayPath:$exprLine: unclosed '\${{' expression"
                break
            }
            idx = cursor
        }
    }

    private fun validateBareConditionSyntax(
        condition: String,
        line: Int,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        var cursor = 0
        var inSingleQuote = false
        var parenDepth = 0
        var bracketDepth = 0
        var negativeDepth = false
        var doubleQuoteReported = false
        while (cursor < condition.length) {
            val ch = condition[cursor]
            if (inSingleQuote) {
                if (ch == '\'') {
                    if (cursor + 1 < condition.length && condition[cursor + 1] == '\'') {
                        cursor += 2
                        continue
                    }
                    inSingleQuote = false
                }
                cursor++
                continue
            }
            when (ch) {
                '\'' -> {
                    inSingleQuote = true
                }

                '"' -> {
                    if (!doubleQuoteReported) {
                        violations += "$displayPath:$line: $context cannot use double-quoted strings (use single quotes)"
                        doubleQuoteReported = true
                    }
                }

                '(' -> {
                    parenDepth++
                }

                ')' -> {
                    parenDepth--
                    if (parenDepth < 0) negativeDepth = true
                }

                '[' -> {
                    bracketDepth++
                }

                ']' -> {
                    bracketDepth--
                    if (bracketDepth < 0) negativeDepth = true
                }
            }
            cursor++
        }
        if (inSingleQuote) {
            violations += "$displayPath:$line: $context has an unclosed single-quoted string"
        } else if (negativeDepth || parenDepth != 0 || bracketDepth != 0) {
            violations += "$displayPath:$line: $context has unbalanced parentheses or brackets"
        }
    }

    private fun validateWorkflowDocument(
        root: MappingNode,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        val entries = mappingEntries(root)
        checkAllowedKeys(entries, VALID_WORKFLOW_TOP_KEYS, "workflow", displayPath, violations)

        entries["name"]?.let { (_, node) ->
            if (!isStringScalar(node)) {
                violations += "$displayPath:${nodeLine(node)}: workflow 'name' must be a string"
            }
        }
        entries["run-name"]?.let { (_, node) ->
            if (!isNonBlankStringScalar(node)) {
                violations += "$displayPath:${nodeLine(node)}: workflow 'run-name' must be a non-blank string"
            }
        }

        val onEntry = entries["on"]
        if (onEntry == null) {
            violations += "$displayPath:${nodeLine(root)}: workflow is missing required top-level 'on' trigger"
        } else {
            validateWorkflowOn(onEntry.second, displayPath, violations)
        }

        entries["permissions"]?.let { (_, node) ->
            validatePermissions(node, "permissions", displayPath, violations)
        }
        entries["env"]?.let { (_, node) ->
            validateEnvMapping(node, "env", displayPath, violations)
        }
        entries["defaults"]?.let { (_, node) ->
            validateDefaults(node, "defaults", displayPath, violations)
        }
        entries["concurrency"]?.let { (_, node) ->
            validateConcurrency(node, "concurrency", displayPath, violations)
        }

        val jobsEntry = entries["jobs"]
        if (jobsEntry == null) {
            violations += "$displayPath:${nodeLine(root)}: workflow is missing required top-level 'jobs' mapping"
        } else {
            validateWorkflowJobs(jobsEntry.second, displayPath, violations)
        }
    }

    private fun validateWorkflowOn(
        onNode: Node,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        when (onNode) {
            is ScalarNode -> {
                if (onNode.tag != Tag.STR || onNode.value !in VALID_WORKFLOW_EVENTS) {
                    violations +=
                        "$displayPath:${nodeLine(onNode)}: invalid workflow trigger event '${onNode.value}'"
                }
            }

            is SequenceNode -> {
                if (onNode.value.isEmpty()) {
                    violations += "$displayPath:${nodeLine(onNode)}: workflow 'on' sequence must not be empty"
                }
                for (item in onNode.value) {
                    if (item !is ScalarNode || item.tag != Tag.STR || item.value !in VALID_WORKFLOW_EVENTS) {
                        violations +=
                            "$displayPath:${nodeLine(item)}: invalid workflow trigger event '${scalarDisplay(item)}'"
                    }
                }
            }

            is MappingNode -> {
                if (onNode.value.isEmpty()) {
                    violations += "$displayPath:${nodeLine(onNode)}: workflow 'on' mapping must not be empty"
                    return
                }
                for (tuple in onNode.value) {
                    val keyNode = tuple.keyNode as? ScalarNode ?: continue
                    val eventName = keyNode.value
                    val valNode = tuple.valueNode
                    if (eventName !in VALID_WORKFLOW_EVENTS) {
                        violations += "$displayPath:${nodeLine(keyNode)}: unknown workflow trigger event '$eventName'"
                        continue
                    }
                    validateWorkflowEventConfig(eventName, valNode, keyNode, displayPath, violations)
                }
            }

            else -> {
                violations += "$displayPath:${nodeLine(onNode)}: workflow 'on' must be an event name, list, or mapping"
            }
        }
    }

    private fun validateWorkflowEventConfig(
        eventName: String,
        valNode: Node,
        keyNode: Node,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        when (eventName) {
            "schedule" -> {
                if (valNode !is SequenceNode || valNode.value.isEmpty()) {
                    violations +=
                        "$displayPath:${nodeLine(keyNode)}: 'on.schedule' must be a non-empty sequence of cron mappings"
                    return
                }
                for (item in valNode.value) {
                    if (item !is MappingNode) {
                        violations += "$displayPath:${nodeLine(item)}: 'on.schedule' entry must be a mapping with 'cron'"
                        continue
                    }
                    val itemEntries = mappingEntries(item)
                    checkAllowedKeys(itemEntries, setOf("cron"), "on.schedule", displayPath, violations)
                    val cronNode = itemEntries["cron"]?.second
                    if (cronNode == null || !isValidFiveFieldCron(cronNode)) {
                        violations +=
                            "$displayPath:${nodeLine(cronNode ?: item)}: 'on.schedule.cron' must be a 5-field POSIX cron string"
                    }
                }
            }

            "push", "pull_request", "pull_request_target" -> {
                if (isNullScalar(valNode)) {
                    return
                }
                if (valNode !is MappingNode) {
                    violations += "$displayPath:${nodeLine(valNode)}: 'on.$eventName' must be null or a mapping"
                    return
                }
                val filterEntries = mappingEntries(valNode)
                checkAllowedKeys(filterEntries, VALID_PUSH_PR_FILTER_KEYS, "on.$eventName", displayPath, violations)
                checkMutuallyExclusive(filterEntries, "branches", "branches-ignore", "on.$eventName", displayPath, violations)
                checkMutuallyExclusive(filterEntries, "tags", "tags-ignore", "on.$eventName", displayPath, violations)
                checkMutuallyExclusive(filterEntries, "paths", "paths-ignore", "on.$eventName", displayPath, violations)
                filterEntries["types"]?.let { (_, typesNode) ->
                    validateStringOrStringSequence(typesNode, "on.$eventName.types", displayPath, violations)
                }
                for (listKey in listOf("branches", "branches-ignore", "tags", "tags-ignore", "paths", "paths-ignore")) {
                    filterEntries[listKey]?.let { (_, listNode) ->
                        validateNonEmptyStringSequence(listNode, "on.$eventName.$listKey", displayPath, violations)
                    }
                }
            }

            "workflow_run" -> {
                if (valNode !is MappingNode) {
                    violations += "$displayPath:${nodeLine(valNode)}: 'on.workflow_run' must be a mapping"
                    return
                }
                val runEntries = mappingEntries(valNode)
                checkAllowedKeys(
                    runEntries,
                    setOf("workflows", "types", "branches", "branches-ignore"),
                    "on.workflow_run",
                    displayPath,
                    violations,
                )
                checkMutuallyExclusive(runEntries, "branches", "branches-ignore", "on.workflow_run", displayPath, violations)
                val workflowsNode = runEntries["workflows"]?.second
                if (workflowsNode == null) {
                    violations += "$displayPath:${nodeLine(valNode)}: 'on.workflow_run' requires 'workflows'"
                } else {
                    validateNonEmptyStringSequence(workflowsNode, "on.workflow_run.workflows", displayPath, violations)
                }
                runEntries["types"]?.let { (_, typesNode) ->
                    validateStringOrStringSequence(typesNode, "on.workflow_run.types", displayPath, violations)
                }
                for (listKey in listOf("branches", "branches-ignore")) {
                    runEntries[listKey]?.let { (_, listNode) ->
                        validateNonEmptyStringSequence(listNode, "on.workflow_run.$listKey", displayPath, violations)
                    }
                }
            }

            "workflow_dispatch" -> {
                if (isNullScalar(valNode)) {
                    return
                }
                if (valNode !is MappingNode) {
                    violations += "$displayPath:${nodeLine(valNode)}: 'on.workflow_dispatch' must be null or a mapping"
                    return
                }
                val dispatchEntries = mappingEntries(valNode)
                checkAllowedKeys(dispatchEntries, setOf("inputs"), "on.workflow_dispatch", displayPath, violations)
                dispatchEntries["inputs"]?.let { (_, inputsNode) ->
                    validateWorkflowInputs(
                        inputsNode = inputsNode,
                        context = "on.workflow_dispatch.inputs",
                        allowedInputKeys = VALID_WORKFLOW_DISPATCH_INPUT_KEYS,
                        allowedInputTypes = VALID_WORKFLOW_DISPATCH_INPUT_TYPES,
                        displayPath = displayPath,
                        violations = violations,
                    )
                }
            }

            "workflow_call" -> {
                if (isNullScalar(valNode)) {
                    return
                }
                if (valNode !is MappingNode) {
                    violations += "$displayPath:${nodeLine(valNode)}: 'on.workflow_call' must be null or a mapping"
                    return
                }
                val callEntries = mappingEntries(valNode)
                checkAllowedKeys(callEntries, setOf("inputs", "outputs", "secrets"), "on.workflow_call", displayPath, violations)
                callEntries["inputs"]?.let { (_, inputsNode) ->
                    validateWorkflowInputs(
                        inputsNode = inputsNode,
                        context = "on.workflow_call.inputs",
                        allowedInputKeys = VALID_WORKFLOW_CALL_INPUT_KEYS,
                        allowedInputTypes = VALID_WORKFLOW_CALL_INPUT_TYPES,
                        displayPath = displayPath,
                        violations = violations,
                    )
                }
            }

            else -> {
                if (!isNullScalar(valNode) && valNode !is MappingNode) {
                    violations += "$displayPath:${nodeLine(valNode)}: 'on.$eventName' must be null or a mapping"
                }
            }
        }
    }

    private fun validateWorkflowInputs(
        inputsNode: Node,
        context: String,
        allowedInputKeys: Set<String>,
        allowedInputTypes: Set<String>,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        if (inputsNode !is MappingNode) {
            violations += "$displayPath:${nodeLine(inputsNode)}: '$context' must be a mapping"
            return
        }
        for (tuple in inputsNode.value) {
            val keyNode = tuple.keyNode as? ScalarNode ?: continue
            val inputName = keyNode.value
            if (!JOB_OR_STEP_ID_REGEX.matches(inputName)) {
                violations += "$displayPath:${nodeLine(keyNode)}: invalid input identifier '$inputName' in '$context'"
            }
            val specNode = tuple.valueNode
            if (specNode !is MappingNode) {
                violations += "$displayPath:${nodeLine(specNode)}: '$context.$inputName' must be a mapping"
                continue
            }
            val specEntries = mappingEntries(specNode)
            checkAllowedKeys(specEntries, allowedInputKeys, "$context.$inputName", displayPath, violations)
            specEntries["required"]?.let { (_, reqNode) ->
                if (!isBoolScalar(reqNode)) {
                    violations += "$displayPath:${nodeLine(reqNode)}: '$context.$inputName.required' must be a boolean"
                }
            }
            val typeNode = specEntries["type"]?.second
            if (typeNode != null) {
                if (typeNode !is ScalarNode || typeNode.tag != Tag.STR || typeNode.value !in allowedInputTypes) {
                    violations +=
                        "$displayPath:${nodeLine(typeNode)}: '$context.$inputName.type' must be one of " +
                        allowedInputTypes.joinToString(", ")
                } else if (typeNode.value == "choice") {
                    val optionsNode = specEntries["options"]?.second
                    if (optionsNode !is SequenceNode || optionsNode.value.isEmpty()) {
                        violations +=
                            "$displayPath:${nodeLine(optionsNode ?: specNode)}: " +
                            "'$context.$inputName' with type 'choice' requires a non-empty 'options' list"
                    }
                }
            }
        }
    }

    private fun validateWorkflowJobs(
        jobsNode: Node,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        if (jobsNode !is MappingNode || jobsNode.value.isEmpty()) {
            violations += "$displayPath:${nodeLine(jobsNode)}: workflow 'jobs' must be a non-empty mapping"
            return
        }
        val jobEntries = mappingEntries(jobsNode)
        val allJobIds = jobEntries.keys
        val needsGraph = LinkedHashMap<String, List<Pair<String, Int>>>()

        for ((jobId, pair) in jobEntries) {
            val (jobKeyNode, jobNode) = pair
            if (!JOB_OR_STEP_ID_REGEX.matches(jobId)) {
                violations += "$displayPath:${nodeLine(jobKeyNode)}: invalid job id '$jobId'"
            }
            if (jobNode !is MappingNode) {
                violations += "$displayPath:${nodeLine(jobNode)}: 'jobs.$jobId' must be a mapping"
                continue
            }
            val fields = mappingEntries(jobNode)
            checkAllowedKeys(fields, VALID_JOB_KEYS, "jobs.$jobId", displayPath, violations)

            fields["name"]?.let { (_, node) ->
                if (!isStringScalar(node)) {
                    violations += "$displayPath:${nodeLine(node)}: 'jobs.$jobId.name' must be a string"
                }
            }
            fields["permissions"]?.let { (_, node) ->
                validatePermissions(node, "jobs.$jobId.permissions", displayPath, violations)
            }
            fields["env"]?.let { (_, node) ->
                validateEnvMapping(node, "jobs.$jobId.env", displayPath, violations)
            }
            fields["defaults"]?.let { (_, node) ->
                validateDefaults(node, "jobs.$jobId.defaults", displayPath, violations)
            }
            fields["concurrency"]?.let { (_, node) ->
                validateConcurrency(node, "jobs.$jobId.concurrency", displayPath, violations)
            }
            fields["if"]?.let { (_, node) ->
                validateIfCondition(node, "jobs.$jobId.if", displayPath, violations)
            }
            fields["timeout-minutes"]?.let { (_, node) ->
                validateTimeoutMinutes(node, "jobs.$jobId.timeout-minutes", displayPath, violations)
            }
            fields["continue-on-error"]?.let { (_, node) ->
                validateBoolOrExpression(node, "jobs.$jobId.continue-on-error", displayPath, violations)
            }
            fields["environment"]?.let { (_, node) ->
                validateEnvironment(node, "jobs.$jobId.environment", displayPath, violations)
            }
            fields["strategy"]?.let { (_, node) ->
                validateStrategy(node, "jobs.$jobId.strategy", displayPath, violations)
            }
            fields["outputs"]?.let { (_, node) ->
                validateOutputsMapping(node, "jobs.$jobId.outputs", displayPath, violations)
            }
            fields["needs"]?.let { (_, node) ->
                needsGraph[jobId] = parseNeeds(node, "jobs.$jobId.needs", displayPath, violations)
            }

            val usesEntry = fields["uses"]
            if (usesEntry != null) {
                validateJobUses(usesEntry.second, "jobs.$jobId.uses", displayPath, violations)
                if ("steps" in fields) {
                    violations +=
                        "$displayPath:${nodeLine(fields.getValue("steps").first)}: " +
                        "'jobs.$jobId' cannot define both 'uses' and 'steps'"
                }
                if ("runs-on" in fields) {
                    violations +=
                        "$displayPath:${nodeLine(fields.getValue("runs-on").first)}: " +
                        "'jobs.$jobId' cannot define both 'uses' and 'runs-on'"
                }
            } else {
                val runsOnNode = fields["runs-on"]?.second
                if (runsOnNode == null) {
                    violations += "$displayPath:${nodeLine(jobKeyNode)}: 'jobs.$jobId' is missing required 'runs-on'"
                } else {
                    validateRunsOn(runsOnNode, "jobs.$jobId.runs-on", displayPath, violations)
                }

                val stepsNode = fields["steps"]?.second
                if (stepsNode == null) {
                    violations += "$displayPath:${nodeLine(jobKeyNode)}: 'jobs.$jobId' is missing required 'steps'"
                } else {
                    validateJobSteps(stepsNode, "jobs.$jobId.steps", displayPath, violations)
                }
            }
        }

        validateNeedsIntegrityAndCycles(allJobIds, needsGraph, displayPath, violations)
    }

    private fun validateRunsOn(
        runsOnNode: Node,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        when (runsOnNode) {
            is ScalarNode -> {
                if (!isNonBlankStringScalar(runsOnNode)) {
                    violations += "$displayPath:${nodeLine(runsOnNode)}: '$context' must be a non-blank runner label"
                }
            }

            is SequenceNode -> {
                validateNonEmptyStringSequence(runsOnNode, context, displayPath, violations)
            }

            is MappingNode -> {
                val entries = mappingEntries(runsOnNode)
                checkAllowedKeys(entries, setOf("group", "labels"), context, displayPath, violations)
                if (entries.isEmpty()) {
                    violations += "$displayPath:${nodeLine(runsOnNode)}: '$context' mapping must define 'group' or 'labels'"
                }
                entries["group"]?.let { (_, groupNode) ->
                    if (!isNonBlankStringScalar(groupNode)) {
                        violations += "$displayPath:${nodeLine(groupNode)}: '$context.group' must be a non-blank string"
                    }
                }
                entries["labels"]?.let { (_, labelsNode) ->
                    validateStringOrStringSequence(labelsNode, "$context.labels", displayPath, violations)
                }
            }

            else -> {
                violations += "$displayPath:${nodeLine(runsOnNode)}: '$context' must be a string, list, or mapping"
            }
        }
    }

    private fun validateJobSteps(
        stepsNode: Node,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        if (stepsNode !is SequenceNode || stepsNode.value.isEmpty()) {
            violations += "$displayPath:${nodeLine(stepsNode)}: '$context' must be a non-empty sequence of steps"
            return
        }
        val seenStepIds = HashMap<String, Int>()
        for ((index, stepNode) in stepsNode.value.withIndex()) {
            val stepContext = "$context[$index]"
            if (stepNode !is MappingNode) {
                violations += "$displayPath:${nodeLine(stepNode)}: '$stepContext' must be a mapping"
                continue
            }
            val fields = mappingEntries(stepNode)
            checkAllowedKeys(fields, VALID_STEP_KEYS, stepContext, displayPath, violations)

            fields["id"]?.let { (_, idNode) ->
                if (!isNonBlankStringScalar(idNode) || !JOB_OR_STEP_ID_REGEX.matches((idNode as ScalarNode).value)) {
                    violations += "$displayPath:${nodeLine(idNode)}: '$stepContext.id' must be a valid step identifier"
                } else {
                    val prevLine = seenStepIds.putIfAbsent(idNode.value, nodeLine(idNode))
                    if (prevLine != null) {
                        violations +=
                            "$displayPath:${nodeLine(idNode)}: duplicate step id '${idNode.value}' in '$context' " +
                            "(first defined at line $prevLine)"
                    }
                }
            }
            fields["name"]?.let { (_, nameNode) ->
                if (!isStringScalar(nameNode)) {
                    violations += "$displayPath:${nodeLine(nameNode)}: '$stepContext.name' must be a string"
                }
            }
            fields["if"]?.let { (_, ifNode) ->
                validateIfCondition(ifNode, "$stepContext.if", displayPath, violations)
            }
            fields["timeout-minutes"]?.let { (_, timeoutNode) ->
                validateTimeoutMinutes(timeoutNode, "$stepContext.timeout-minutes", displayPath, violations)
            }
            fields["continue-on-error"]?.let { (_, coeNode) ->
                validateBoolOrExpression(coeNode, "$stepContext.continue-on-error", displayPath, violations)
            }
            fields["env"]?.let { (_, envNode) ->
                validateEnvMapping(envNode, "$stepContext.env", displayPath, violations)
            }
            fields["with"]?.let { (_, withNode) ->
                validateScalarMapping(withNode, "$stepContext.with", displayPath, violations)
            }
            fields["shell"]?.let { (_, shellNode) ->
                if (!isNonBlankStringScalar(shellNode)) {
                    violations += "$displayPath:${nodeLine(shellNode)}: '$stepContext.shell' must be a non-blank string"
                }
            }
            fields["working-directory"]?.let { (_, wdNode) ->
                if (!isNonBlankStringScalar(wdNode)) {
                    violations +=
                        "$displayPath:${nodeLine(wdNode)}: '$stepContext.working-directory' must be a non-blank string"
                }
            }

            val hasUses = "uses" in fields
            val hasRun = "run" in fields
            if (!hasUses && !hasRun) {
                violations += "$displayPath:${nodeLine(stepNode)}: '$stepContext' must define either 'uses' or 'run'"
            } else if (hasUses && hasRun) {
                violations +=
                    "$displayPath:${nodeLine(fields.getValue("run").first)}: '$stepContext' cannot define both 'uses' and 'run'"
            } else if (hasUses) {
                validateStepUses(fields.getValue("uses").second, "$stepContext.uses", displayPath, violations)
                if ("shell" in fields) {
                    violations +=
                        "$displayPath:${nodeLine(fields.getValue("shell").first)}: " +
                        "'$stepContext' cannot combine 'uses' with 'shell'"
                }
                if ("working-directory" in fields) {
                    violations +=
                        "$displayPath:${nodeLine(fields.getValue("working-directory").first)}: " +
                        "'$stepContext' cannot combine 'uses' with 'working-directory'"
                }
            } else {
                val runNode = fields.getValue("run").second
                if (!isNonBlankStringScalar(runNode)) {
                    violations += "$displayPath:${nodeLine(runNode)}: '$stepContext.run' must be a non-blank command string"
                }
                if ("with" in fields) {
                    violations +=
                        "$displayPath:${nodeLine(fields.getValue("with").first)}: " +
                        "'$stepContext' cannot combine 'run' with 'with'"
                }
            }
        }
    }

    private fun validateStepUses(
        usesNode: Node,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        if (!isNonBlankStringScalar(usesNode)) {
            violations += "$displayPath:${nodeLine(usesNode)}: '$context' must be a non-blank action reference"
            return
        }
        val ref = (usesNode as ScalarNode).value.trim()
        if (ref.startsWith("./") || ref.startsWith("docker://")) {
            return
        }
        val atIdx = ref.indexOf('@')
        if (atIdx <= 0 || atIdx == ref.lastIndex || '/' !in ref.substring(0, atIdx)) {
            violations +=
                "$displayPath:${nodeLine(usesNode)}: '$context' must reference 'owner/repo@ref', './path', or 'docker://image'"
        }
    }

    private fun validateJobUses(
        usesNode: Node,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        if (!isNonBlankStringScalar(usesNode)) {
            violations += "$displayPath:${nodeLine(usesNode)}: '$context' must be a non-blank reusable workflow path"
            return
        }
        val ref = (usesNode as ScalarNode).value.trim()
        if (ref.startsWith("./")) {
            return
        }
        val atIdx = ref.indexOf('@')
        if (atIdx <= 0 || atIdx == ref.lastIndex || '/' !in ref.substring(0, atIdx)) {
            violations +=
                "$displayPath:${nodeLine(usesNode)}: '$context' must reference './.github/workflows/...' or 'owner/repo/...@ref'"
        }
    }

    private fun validatePermissions(
        node: Node,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        when (node) {
            is ScalarNode -> {
                if (node.tag != Tag.STR || (node.value != "read-all" && node.value != "write-all")) {
                    violations +=
                        "$displayPath:${nodeLine(node)}: '$context' must be 'read-all', 'write-all', or a scope mapping"
                }
            }

            is MappingNode -> {
                for (tuple in node.value) {
                    val keyNode = tuple.keyNode as? ScalarNode ?: continue
                    val scope = keyNode.value
                    val levelNode = tuple.valueNode
                    if (scope !in VALID_PERMISSION_SCOPES) {
                        violations += "$displayPath:${nodeLine(keyNode)}: unknown permission scope '$scope' in '$context'"
                    }
                    if (levelNode !is ScalarNode || levelNode.tag != Tag.STR || levelNode.value !in VALID_PERMISSION_LEVELS) {
                        violations +=
                            "$displayPath:${nodeLine(levelNode)}: '$context.$scope' must be 'read', 'write', or 'none'"
                    }
                }
            }

            else -> {
                violations += "$displayPath:${nodeLine(node)}: '$context' must be 'read-all', 'write-all', or a mapping"
            }
        }
    }

    private fun validateEnvMapping(
        node: Node,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        if (node is ScalarNode && node.tag == Tag.STR && isSingleFullExpression(node.value)) {
            return
        }
        validateScalarMapping(node, context, displayPath, violations)
    }

    private fun validateScalarMapping(
        node: Node,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        if (node !is MappingNode) {
            violations += "$displayPath:${nodeLine(node)}: '$context' must be a mapping"
            return
        }
        for (tuple in node.value) {
            val keyNode = tuple.keyNode as? ScalarNode ?: continue
            if (keyNode.value.isBlank()) {
                violations += "$displayPath:${nodeLine(keyNode)}: '$context' key must not be blank"
            }
            val valNode = tuple.valueNode
            if (!isNonNullScalar(valNode)) {
                violations +=
                    "$displayPath:${nodeLine(valNode)}: '$context.${keyNode.value}' must be a string, number, or boolean"
            }
        }
    }

    private fun validateDefaults(
        node: Node,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        if (node !is MappingNode) {
            violations += "$displayPath:${nodeLine(node)}: '$context' must be a mapping"
            return
        }
        val entries = mappingEntries(node)
        checkAllowedKeys(entries, setOf("run"), context, displayPath, violations)
        entries["run"]?.let { (_, runNode) ->
            if (runNode !is MappingNode) {
                violations += "$displayPath:${nodeLine(runNode)}: '$context.run' must be a mapping"
                return
            }
            val runEntries = mappingEntries(runNode)
            checkAllowedKeys(runEntries, setOf("shell", "working-directory"), "$context.run", displayPath, violations)
            runEntries["shell"]?.let { (_, shellNode) ->
                if (!isNonBlankStringScalar(shellNode)) {
                    violations += "$displayPath:${nodeLine(shellNode)}: '$context.run.shell' must be a non-blank string"
                }
            }
            runEntries["working-directory"]?.let { (_, wdNode) ->
                if (!isNonBlankStringScalar(wdNode)) {
                    violations +=
                        "$displayPath:${nodeLine(wdNode)}: '$context.run.working-directory' must be a non-blank string"
                }
            }
        }
    }

    private fun validateConcurrency(
        node: Node,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        when (node) {
            is ScalarNode -> {
                if (!isNonBlankStringScalar(node)) {
                    violations += "$displayPath:${nodeLine(node)}: '$context' must be a non-blank group string or mapping"
                }
            }

            is MappingNode -> {
                val entries = mappingEntries(node)
                checkAllowedKeys(entries, setOf("group", "cancel-in-progress"), context, displayPath, violations)
                val groupNode = entries["group"]?.second
                if (groupNode == null || !isNonBlankStringScalar(groupNode)) {
                    violations += "$displayPath:${nodeLine(groupNode ?: node)}: '$context.group' must be a non-blank string"
                }
                entries["cancel-in-progress"]?.let { (_, cipNode) ->
                    validateBoolOrExpression(cipNode, "$context.cancel-in-progress", displayPath, violations)
                }
            }

            else -> {
                violations += "$displayPath:${nodeLine(node)}: '$context' must be a non-blank string or mapping"
            }
        }
    }

    private fun validateEnvironment(
        node: Node,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        when (node) {
            is ScalarNode -> {
                if (!isNonBlankStringScalar(node)) {
                    violations += "$displayPath:${nodeLine(node)}: '$context' must be a non-blank environment name or mapping"
                }
            }

            is MappingNode -> {
                val entries = mappingEntries(node)
                checkAllowedKeys(entries, setOf("name", "url"), context, displayPath, violations)
                val nameNode = entries["name"]?.second
                if (nameNode == null || !isNonBlankStringScalar(nameNode)) {
                    violations += "$displayPath:${nodeLine(nameNode ?: node)}: '$context.name' must be a non-blank string"
                }
                entries["url"]?.let { (_, urlNode) ->
                    if (!isNonBlankStringScalar(urlNode)) {
                        violations += "$displayPath:${nodeLine(urlNode)}: '$context.url' must be a non-blank string"
                    }
                }
            }

            else -> {
                violations += "$displayPath:${nodeLine(node)}: '$context' must be a string or mapping"
            }
        }
    }

    private fun validateStrategy(
        node: Node,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        if (node !is MappingNode) {
            violations += "$displayPath:${nodeLine(node)}: '$context' must be a mapping"
            return
        }
        val entries = mappingEntries(node)
        checkAllowedKeys(entries, setOf("matrix", "fail-fast", "max-parallel"), context, displayPath, violations)
        entries["matrix"]?.let { (_, matrixNode) ->
            val validExpression = matrixNode is ScalarNode && matrixNode.tag == Tag.STR && isSingleFullExpression(matrixNode.value)
            val validMap = matrixNode is MappingNode && matrixNode.value.isNotEmpty()
            if (!validExpression && !validMap) {
                violations +=
                    "$displayPath:${nodeLine(matrixNode)}: '$context.matrix' must be a non-empty mapping or '\${{ ... }}' expression"
            }
        }
        entries["fail-fast"]?.let { (_, ffNode) ->
            validateBoolOrExpression(ffNode, "$context.fail-fast", displayPath, violations)
        }
        entries["max-parallel"]?.let { (_, mpNode) ->
            validatePositiveIntOrExpression(mpNode, "$context.max-parallel", displayPath, violations)
        }
    }

    private fun validateOutputsMapping(
        node: Node,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        if (node !is MappingNode) {
            violations += "$displayPath:${nodeLine(node)}: '$context' must be a mapping"
            return
        }
        for (tuple in node.value) {
            val keyNode = tuple.keyNode as? ScalarNode ?: continue
            if (!JOB_OR_STEP_ID_REGEX.matches(keyNode.value)) {
                violations += "$displayPath:${nodeLine(keyNode)}: invalid output identifier '${keyNode.value}' in '$context'"
            }
            if (!isStringScalar(tuple.valueNode)) {
                violations += "$displayPath:${nodeLine(tuple.valueNode)}: '$context.${keyNode.value}' must be a string"
            }
        }
    }

    private fun validateTimeoutMinutes(
        node: Node,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        validatePositiveIntOrExpression(node, context, displayPath, violations)
    }

    private fun validatePositiveIntOrExpression(
        node: Node,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        if (node is ScalarNode) {
            if (node.tag == Tag.INT) {
                val parsed = node.value.toLongOrNull()
                if (parsed != null && parsed >= 1L) {
                    return
                }
            } else if (node.tag == Tag.STR && isSingleFullExpression(node.value)) {
                return
            }
        }
        violations +=
            "$displayPath:${nodeLine(node)}: '$context' must be a positive integer (>= 1) or '\${{ ... }}' expression"
    }

    private fun validateBoolOrExpression(
        node: Node,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        if (node is ScalarNode) {
            if (node.tag == Tag.BOOL) {
                return
            }
            if (node.tag == Tag.STR && isSingleFullExpression(node.value)) {
                return
            }
        }
        violations += "$displayPath:${nodeLine(node)}: '$context' must be a boolean or '\${{ ... }}' expression"
    }

    private fun validateIfCondition(
        node: Node,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        if (node is ScalarNode) {
            if (node.tag == Tag.BOOL) {
                return
            }
            if (node.tag == Tag.STR && node.value.isNotBlank()) {
                if (!node.value.contains("\${{")) {
                    validateBareConditionSyntax(node.value, nodeLine(node), "'$context'", displayPath, violations)
                }
                return
            }
        }
        violations += "$displayPath:${nodeLine(node)}: '$context' must be a non-blank condition string or boolean"
    }

    private fun parseNeeds(
        node: Node,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ): List<Pair<String, Int>> {
        return when (node) {
            is ScalarNode -> {
                if (!isNonBlankStringScalar(node)) {
                    violations += "$displayPath:${nodeLine(node)}: '$context' must be a job id or non-empty list of job ids"
                    emptyList()
                } else {
                    listOf(node.value to nodeLine(node))
                }
            }

            is SequenceNode -> {
                if (node.value.isEmpty()) {
                    violations += "$displayPath:${nodeLine(node)}: '$context' list must not be empty"
                    emptyList()
                } else {
                    val result = ArrayList<Pair<String, Int>>(node.value.size)
                    for (item in node.value) {
                        if (!isNonBlankStringScalar(item)) {
                            violations += "$displayPath:${nodeLine(item)}: '$context' entry must be a non-blank job id"
                        } else {
                            result += (item as ScalarNode).value to nodeLine(item)
                        }
                    }
                    result
                }
            }

            else -> {
                violations += "$displayPath:${nodeLine(node)}: '$context' must be a job id or list of job ids"
                emptyList()
            }
        }
    }

    private fun validateNeedsIntegrityAndCycles(
        allJobIds: Set<String>,
        needsGraph: Map<String, List<Pair<String, Int>>>,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        for ((jobId, deps) in needsGraph) {
            for ((targetJob, line) in deps) {
                if (targetJob == jobId) {
                    violations += "$displayPath:$line: 'jobs.$jobId.needs' cannot reference itself"
                } else if (targetJob !in allJobIds) {
                    violations += "$displayPath:$line: 'jobs.$jobId.needs' references unknown job '$targetJob'"
                }
            }
        }

        val state = HashMap<String, Int>() // 1 = visiting, 2 = visited

        fun dfs(jobId: String): Boolean {
            state[jobId] = 1
            for ((dep, line) in needsGraph[jobId].orEmpty()) {
                if (dep !in allJobIds || dep == jobId) continue
                when (state[dep]) {
                    1 -> {
                        violations += "$displayPath:$line: circular 'needs' dependency detected involving '$jobId' -> '$dep'"
                        return true
                    }

                    null -> {
                        if (dfs(dep)) return true
                    }
                }
            }
            state[jobId] = 2
            return false
        }

        for (jobId in needsGraph.keys) {
            if (state[jobId] == null) {
                dfs(jobId)
            }
        }
    }

    private fun validateDependabotDocument(
        root: MappingNode,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        val entries = mappingEntries(root)
        checkAllowedKeys(entries, VALID_DEPENDABOT_TOP_KEYS, "Dependabot config", displayPath, violations)

        val versionNode = entries["version"]?.second
        if (versionNode == null) {
            violations += "$displayPath:${nodeLine(root)}: Dependabot config is missing required 'version: 2'"
        } else if (versionNode !is ScalarNode || versionNode.tag != Tag.INT || versionNode.value != "2") {
            violations += "$displayPath:${nodeLine(versionNode)}: Dependabot 'version' must be integer 2"
        }

        entries["enable-beta-ecosystems"]?.let { (_, betaNode) ->
            if (!isBoolScalar(betaNode)) {
                violations += "$displayPath:${nodeLine(betaNode)}: Dependabot 'enable-beta-ecosystems' must be a boolean"
            }
        }

        val updatesNode = entries["updates"]?.second
        if (updatesNode == null) {
            violations += "$displayPath:${nodeLine(root)}: Dependabot config is missing required 'updates' list"
            return
        }
        if (updatesNode !is SequenceNode || updatesNode.value.isEmpty()) {
            violations += "$displayPath:${nodeLine(updatesNode)}: Dependabot 'updates' must be a non-empty list"
            return
        }

        for ((index, entryNode) in updatesNode.value.withIndex()) {
            val entryContext = "updates[$index]"
            if (entryNode !is MappingNode) {
                violations += "$displayPath:${nodeLine(entryNode)}: '$entryContext' must be a mapping"
                continue
            }
            val fields = mappingEntries(entryNode)

            val ecoNode = fields["package-ecosystem"]?.second
            if (ecoNode == null) {
                violations += "$displayPath:${nodeLine(entryNode)}: '$entryContext' is missing required 'package-ecosystem'"
            } else if (ecoNode !is ScalarNode || ecoNode.tag != Tag.STR || ecoNode.value !in VALID_DEPENDABOT_ECOSYSTEMS) {
                violations +=
                    "$displayPath:${nodeLine(ecoNode)}: invalid '$entryContext.package-ecosystem' '${scalarDisplay(ecoNode)}'"
            }

            val dirNode = fields["directory"]?.second
            val dirsNode = fields["directories"]?.second
            if (dirNode == null && dirsNode == null) {
                violations +=
                    "$displayPath:${nodeLine(entryNode)}: '$entryContext' must define 'directory' or 'directories'"
            } else if (dirNode != null && dirsNode != null) {
                violations +=
                    "$displayPath:${nodeLine(dirsNode)}: '$entryContext' cannot define both 'directory' and 'directories'"
            } else if (dirNode != null) {
                validateDependabotDirectoryScalar(dirNode, "$entryContext.directory", displayPath, violations)
            } else if (dirsNode != null) {
                if (dirsNode !is SequenceNode || dirsNode.value.isEmpty()) {
                    violations +=
                        "$displayPath:${nodeLine(dirsNode)}: '$entryContext.directories' must be a non-empty list"
                } else {
                    for ((dirIdx, item) in dirsNode.value.withIndex()) {
                        validateDependabotDirectoryScalar(
                            item,
                            "$entryContext.directories[$dirIdx]",
                            displayPath,
                            violations,
                        )
                    }
                }
            }

            val hasMultiEcosystemGroup =
                fields["multi-ecosystem-group"]?.second?.let(::isNonBlankStringScalar) == true
            val scheduleNode = fields["schedule"]?.second
            if (scheduleNode == null) {
                if (!hasMultiEcosystemGroup) {
                    violations += "$displayPath:${nodeLine(entryNode)}: '$entryContext' is missing required 'schedule'"
                }
            } else {
                validateDependabotSchedule(scheduleNode, "$entryContext.schedule", displayPath, violations)
            }

            fields["open-pull-requests-limit"]?.let { (_, limitNode) ->
                val limit = (limitNode as? ScalarNode)?.takeIf { it.tag == Tag.INT }?.value?.toLongOrNull()
                if (limit == null || limit < 0L) {
                    violations +=
                        "$displayPath:${nodeLine(limitNode)}: '$entryContext.open-pull-requests-limit' must be an integer >= 0"
                }
            }
        }
    }

    private fun validateDependabotDirectoryScalar(
        node: Node,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        if (node !is ScalarNode || node.tag != Tag.STR || node.value.isBlank() || !node.value.startsWith("/")) {
            violations +=
                "$displayPath:${nodeLine(node)}: '$context' must be a non-blank path starting with '/' (got '${scalarDisplay(node)}')"
        }
    }

    private fun validateDependabotSchedule(
        scheduleNode: Node,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        if (scheduleNode !is MappingNode) {
            violations += "$displayPath:${nodeLine(scheduleNode)}: '$context' must be a mapping"
            return
        }
        val entries = mappingEntries(scheduleNode)
        checkAllowedKeys(entries, VALID_DEPENDABOT_SCHEDULE_KEYS, context, displayPath, violations)

        val intervalNode = entries["interval"]?.second
        if (intervalNode == null) {
            violations += "$displayPath:${nodeLine(scheduleNode)}: '$context' is missing required 'interval'"
        } else if (intervalNode !is ScalarNode || intervalNode.tag != Tag.STR || intervalNode.value !in VALID_DEPENDABOT_INTERVALS) {
            violations +=
                "$displayPath:${nodeLine(intervalNode)}: invalid '$context.interval' '${scalarDisplay(intervalNode)}' " +
                "(expected one of: ${VALID_DEPENDABOT_INTERVALS.joinToString(", ")})"
        } else if (intervalNode.value == "cron") {
            val cronjobNode = entries["cronjob"]?.second
            if (cronjobNode == null || !isValidFiveFieldCron(cronjobNode)) {
                violations +=
                    "$displayPath:${nodeLine(cronjobNode ?: scheduleNode)}: " +
                    "'$context.cronjob' must be a 5-field cron expression when interval is 'cron'"
            }
        } else if ("cronjob" in entries) {
            violations +=
                "$displayPath:${nodeLine(entries.getValue("cronjob").first)}: " +
                "'$context.cronjob' is only valid when '$context.interval' is 'cron'"
        }

        entries["day"]?.let { (_, dayNode) ->
            if (dayNode !is ScalarNode || dayNode.tag != Tag.STR || dayNode.value !in VALID_DEPENDABOT_DAYS) {
                violations +=
                    "$displayPath:${nodeLine(dayNode)}: '$context.day' must be one of ${VALID_DEPENDABOT_DAYS.joinToString(", ")}"
            }
        }
        entries["time"]?.let { (_, timeNode) ->
            if (timeNode !is ScalarNode || timeNode.tag != Tag.STR || !DEPENDABOT_TIME_REGEX.matches(timeNode.value)) {
                violations += "$displayPath:${nodeLine(timeNode)}: '$context.time' must match HH:MM (24-hour format)"
            }
        }
        entries["timezone"]?.let { (_, tzNode) ->
            if (!isNonBlankStringScalar(tzNode)) {
                violations += "$displayPath:${nodeLine(tzNode)}: '$context.timezone' must be a non-blank IANA timezone"
            }
        }
    }

    private fun mappingEntries(mapping: MappingNode): Map<String, Pair<ScalarNode, Node>> {
        val result = LinkedHashMap<String, Pair<ScalarNode, Node>>(mapping.value.size)
        for (tuple in mapping.value) {
            val keyNode = tuple.keyNode as? ScalarNode ?: continue
            if (keyNode.tag == Tag.NULL) continue
            result.putIfAbsent(keyNode.value, keyNode to tuple.valueNode)
        }
        return result
    }

    private fun checkAllowedKeys(
        entries: Map<String, Pair<ScalarNode, Node>>,
        allowedKeys: Set<String>,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        for ((key, pair) in entries) {
            if (key !in allowedKeys) {
                violations += "$displayPath:${nodeLine(pair.first)}: unknown key '$key' in $context"
            }
        }
    }

    private fun checkMutuallyExclusive(
        entries: Map<String, Pair<ScalarNode, Node>>,
        firstKey: String,
        secondKey: String,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        if (firstKey in entries && secondKey in entries) {
            val secondNode = entries.getValue(secondKey).first
            violations +=
                "$displayPath:${nodeLine(secondNode)}: '$context' cannot specify both '$firstKey' and '$secondKey'"
        }
    }

    private fun validateStringOrStringSequence(
        node: Node,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        if (isNonBlankStringScalar(node)) {
            return
        }
        if (node is SequenceNode) {
            validateNonEmptyStringSequence(node, context, displayPath, violations)
            return
        }
        violations += "$displayPath:${nodeLine(node)}: '$context' must be a non-blank string or non-empty list of strings"
    }

    private fun validateNonEmptyStringSequence(
        node: Node,
        context: String,
        displayPath: String,
        violations: MutableList<String>,
    ) {
        if (node !is SequenceNode || node.value.isEmpty()) {
            violations += "$displayPath:${nodeLine(node)}: '$context' must be a non-empty list of strings"
            return
        }
        for (item in node.value) {
            if (!isNonBlankStringScalar(item)) {
                violations += "$displayPath:${nodeLine(item)}: '$context' entries must be non-blank strings"
            }
        }
    }

    private fun isValidFiveFieldCron(node: Node): Boolean {
        if (node !is ScalarNode || node.tag != Tag.STR) {
            return false
        }
        val fields = node.value.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
        return fields.size == 5
    }

    private fun isSingleFullExpression(raw: String): Boolean {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("\${{") || !trimmed.endsWith("}}") || trimmed.length < 5) {
            return false
        }
        var cursor = 3
        val endLimit = trimmed.length - 2
        var inSingleQuote = false
        while (cursor < endLimit) {
            val ch = trimmed[cursor]
            if (inSingleQuote) {
                if (ch == '\'') {
                    if (cursor + 1 < endLimit && trimmed[cursor + 1] == '\'') {
                        cursor += 2
                        continue
                    }
                    inSingleQuote = false
                }
                cursor++
                continue
            }
            if (ch == '\'') {
                inSingleQuote = true
            } else if (ch == '}' && cursor + 1 < trimmed.length && trimmed[cursor + 1] == '}') {
                return false
            }
            cursor++
        }
        return !inSingleQuote && trimmed.substring(3, endLimit).isNotBlank()
    }

    private fun isNullScalar(node: Node): Boolean = node is ScalarNode && node.tag == Tag.NULL

    private fun isBoolScalar(node: Node): Boolean = node is ScalarNode && node.tag == Tag.BOOL

    private fun isStringScalar(node: Node): Boolean = node is ScalarNode && node.tag == Tag.STR

    private fun isNonBlankStringScalar(node: Node): Boolean =
        node is ScalarNode && node.tag == Tag.STR && node.value.isNotBlank()

    private fun isNonNullScalar(node: Node): Boolean =
        node is ScalarNode &&
            (node.tag == Tag.STR || node.tag == Tag.INT || node.tag == Tag.FLOAT || node.tag == Tag.BOOL)

    private fun scalarDisplay(node: Node): String =
        when (node) {
            is ScalarNode -> node.value
            is SequenceNode -> "<sequence>"
            is MappingNode -> "<mapping>"
            else -> "<node>"
        }

    private fun nodeLine(node: Node): Int =
        node.startMark
            .orElse(null)
            ?.let { it.line + 1 }
            ?: 1

    private fun countNewlines(
        text: String,
        startExclusive: Int,
        endExclusive: Int,
    ): Int {
        var lines = 0
        for (i in startExclusive until endExclusive) {
            if (text[i] == '\n') {
                lines++
            }
        }
        return lines
    }

    private fun normalizeToolOutput(
        rawOutput: String,
        file: File,
        displayPath: String,
    ): List<String> {
        val absolutePath = file.absolutePath
        val canonicalPath =
            try {
                file.canonicalPath
            } catch (_: IOException) {
                absolutePath
            }
        return rawOutput
            .lineSequence()
            .map { line ->
                line
                    .trimEnd('\r')
                    .replace(absolutePath, displayPath)
                    .replace(canonicalPath, displayPath)
                    .trim()
            }.filter(String::isNotEmpty)
            .toList()
    }

    private fun runCommand(
        command: List<String>,
        workingDir: File?,
    ): CommandResult {
        val outputFile = Files.createTempFile("kotlinx-cbor-validator-", ".log")
        return try {
            val processBuilder =
                ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.to(outputFile.toFile()))
            if (workingDir != null && workingDir.isDirectory) {
                processBuilder.directory(workingDir)
            }
            val process = processBuilder.start()
            process.outputStream.close()
            val finished = process.waitFor(SUBPROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                process.descendants().forEach { handle -> handle.destroyForcibly() }
                process.destroyForcibly()
                process.waitFor(5, TimeUnit.SECONDS)
                val partialOutput = Files.readString(outputFile, Charsets.UTF_8)
                CommandResult(exitCode = -1, output = partialOutput, timedOut = true)
            } else {
                val output = Files.readString(outputFile, Charsets.UTF_8)
                CommandResult(exitCode = process.exitValue(), output = output, timedOut = false)
            }
        } catch (ex: IOException) {
            CommandResult(exitCode = 127, output = ex.message ?: "I/O error executing ${command.firstOrNull()}", timedOut = false)
        } catch (ex: InterruptedException) {
            Thread.currentThread().interrupt()
            CommandResult(exitCode = 130, output = ex.message ?: "Interrupted executing ${command.firstOrNull()}", timedOut = false)
        } finally {
            try {
                Files.deleteIfExists(outputFile)
            } catch (_: IOException) {
                // Ignore temp cleanup failures.
            }
        }
    }
}
