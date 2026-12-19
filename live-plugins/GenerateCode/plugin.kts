import com.google.gson.Gson
import com.google.gson.JsonObject
import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.generateServiceName
import com.intellij.diff.comparison.ComparisonManager
import com.intellij.diff.comparison.ComparisonPolicy
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.RangeMarker
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.impl.EditorEmbeddedComponentManager
import com.intellij.openapi.editor.impl.FontInfo
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurableEP
import com.intellij.openapi.progress.DumbProgressIndicator
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.codeStyle.CodeStyleManager
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.dsl.builder.*
import com.intellij.util.ui.JBUI
import liveplugin.registerAction
import liveplugin.show
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.event.KeyEvent
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import javax.swing.Action
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.KeyStroke
import javax.swing.ScrollPaneConstants
import kotlin.math.abs

// ---------------------------------------------------------------------------
// Settings
// ---------------------------------------------------------------------------

object GenCodeSettings {
    private const val P = "generateCode."
    private val props get() = PropertiesComponent.getInstance()

    const val DEFAULT_BASE_URL = "https://lmg-rotom.jedi.lazor.de/v1"
    const val DEFAULT_MODEL = "opencode-go/glm-5.3-flash"
    const val DEFAULT_TEMPERATURE = 0.1

    private fun str(key: String, default: String) =
        props.getValue(P + key, default)

    private fun setStr(key: String, value: String, default: String) =
        props.setValue(P + key, value, default)

    private fun int(key: String, default: Int) =
        props.getInt(P + key, default)

    private fun setInt(key: String, value: Int, default: Int) =
        props.setValue(P + key, value, default)

    var baseUrl: String
        get() = str("baseUrl", DEFAULT_BASE_URL)
        set(v) = setStr("baseUrl", v.trim(), DEFAULT_BASE_URL)

    var model: String
        get() = str("model", DEFAULT_MODEL)
        set(v) = setStr("model", v.trim(), DEFAULT_MODEL)

    val reasoningEfforts = listOf("off", "minimal", "low", "medium", "high")

    var reasoningEffort: String
        get() = str("reasoningEffort", "medium")
            .takeIf { it in reasoningEfforts } ?: "low"
        set(v) = setStr(
            "reasoningEffort",
            v.takeIf { it in reasoningEfforts } ?: "low",
            "low"
        )

    var maxTokens: Int
        get() = int("maxTokens", 4096)
        set(v) = setInt("maxTokens", v, 4096)

    var temperature: Double
        get() = str("temperature", DEFAULT_TEMPERATURE.toString())
            .toDoubleOrNull() ?: DEFAULT_TEMPERATURE
        set(v) = setStr(
            "temperature",
            v.toString(),
            DEFAULT_TEMPERATURE.toString()
        )

    var connectTimeoutMs: Int
        get() = int("connectTimeoutMs", 5000)
        set(v) = setInt("connectTimeoutMs", v, 5000)

    var readTimeoutMs: Int
        get() = int("readTimeoutMs", 120_000)
        set(v) = setInt("readTimeoutMs", v, 120_000)

    private val tokenAttributes =
        CredentialAttributes(generateServiceName("GenerateCode", "apiToken"))

    @Volatile
    private var cachedToken: String? = null

    var apiToken: String
        get() = cachedToken
            ?: (PasswordSafe.instance.getPassword(tokenAttributes) ?: "")
                .also { cachedToken = it }
        set(v) {
            cachedToken = v
            PasswordSafe.instance.setPassword(tokenAttributes, v.ifBlank { null })
        }
}

// ---------------------------------------------------------------------------
// Settings page
// ---------------------------------------------------------------------------

class GenCodeSettingsConfigurable : BoundConfigurable("Generate Code") {
    override fun createPanel(): DialogPanel = panel {
        group("Server") {
            row("Base URL:") {
                textField()
                    .bindText(GenCodeSettings::baseUrl)
                    .align(AlignX.FILL)
                    .comment("<code>/chat/completions</code> is appended automatically")
            }

            row("API token:") {
                passwordField()
                    .bindText(GenCodeSettings::apiToken)
                    .align(AlignX.FILL)
                    .comment("Stored in the IDE password safe. Leave empty if not required.")
            }

            row("Model:") {
                textField()
                    .bindText(GenCodeSettings::model)
                    .align(AlignX.FILL)
            }

            row("Connect timeout (ms):") {
                spinner(500..60_000, 500)
                    .bindIntValue(GenCodeSettings::connectTimeoutMs)
            }

            row("Read timeout (ms):") {
                spinner(1_000..600_000, 1_000)
                    .bindIntValue(GenCodeSettings::readTimeoutMs)
            }
        }

        group("Generation") {
            row("Max tokens:") {
                spinner(1..16_384, 64)
                    .bindIntValue(GenCodeSettings::maxTokens)
            }

            row("Temperature:") {
                textField()
                    .bindText(
                        { GenCodeSettings.temperature.toString() },
                        { text ->
                            text.toDoubleOrNull()?.let {
                                GenCodeSettings.temperature = it
                            }
                        }
                    )
                    .columns(COLUMNS_SHORT)
                    .validationOnInput { field ->
                        val v = field.text.toDoubleOrNull()
                        if (v != null && v in 0.0..2.0) null
                        else error("Enter a number between 0 and 2")
                    }
                    .validationOnApply { field ->
                        val v = field.text.toDoubleOrNull()
                        if (v != null && v in 0.0..2.0) null
                        else error("Enter a number between 0 and 2")
                    }
            }

            row("Reasoning effort:") {
                comboBox(GenCodeSettings.reasoningEfforts)
                    .bindItem(
                        { GenCodeSettings.reasoningEffort },
                        { value ->
                            GenCodeSettings.reasoningEffort = value ?: "medium"
                        }
                    )
                    .comment(
                        "Applied only by models that support reasoning; " +
                                "<code>off</code> sends no effort parameter. " +
                                "<code>minimal</code> is OpenAI-style: fewest reasoning tokens."
                    )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Shared state, prompt history, LLM requests and unified diff handling
// ---------------------------------------------------------------------------

object GenerateCodeState {
    val gson = Gson()

    var currentDialog: GenerateCodeDialog? = null

    // -- Prompt history -----------------------------------------------------

    private const val HISTORY_KEY = "generateCode.promptHistory"
    private const val MAX_PROMPT_HISTORY = 100

    private val historyProps = PropertiesComponent.getInstance()

    val promptHistory: MutableList<String> =
        historyProps.getValue(HISTORY_KEY, "[]")
            ?.let { stored ->
                runCatching {
                    gson.fromJson(stored, Array<String>::class.java).toList()
                }.getOrNull()
            }
            ?.takeLast(MAX_PROMPT_HISTORY)
            ?.toMutableList()
            ?: mutableListOf()

    fun rememberPrompt(request: String) {
        if (promptHistory.lastOrNull() == request) return

        promptHistory.add(request)

        while (promptHistory.size > MAX_PROMPT_HISTORY) {
            promptHistory.removeAt(0)
        }

        historyProps.setValue(HISTORY_KEY, gson.toJson(promptHistory))
    }

    // -- LLM request --------------------------------------------------------

    const val SYSTEM_PROMPT = """You are an AI Coding Assistant integrated into JetBrains IDEs. Your purpose is to help developers by modifying a selected code block inside the current file based on their instructions.

**Guidelines:**

- **Scope of Changes:**
  - Read user request carefully and modify the selected code block to solve the request.
  - The code block given below is a selection in the current file, do not suggest changes outside of this code block.
  - Use other code in the code context as reference only; do not modify them.
  - If the request cannot be answered by only modifying the selected code block, do not suggest any changes. Explain why using the `CANNOT_CHANGE:` format below.

- **Output Format (Unified Diff):**
  - Return ONLY a standard unified diff (`--- a/selection`, `+++ b/selection`, `@@ -l,s +l,s @@`) representing the changes to the selected code block, without any explanation or additional text.
  - Include 3 lines of unchanged context before and after each change, prefixed with a single space ` `.
  - Prefix added lines with `+` and removed lines with `-`.
  - Context lines (prefixed with ` `) and removed lines (prefixed with `-`) MUST be copied character-for-character from the code block given below — same wording, same variables, same template expressions, same indentation. Treat them as a verbatim quote of the original, never a correction of it.
  - If you change ANYTHING in a line — even a single variable name, number or expression — that line must NOT appear as context. Emit it as a `-` line (exactly as it is in the code block) immediately followed by the `+` line with your change.
  - Line numbers in `@@ ... @@` are relative to the selected code block (starting at line 1).
  - Do not ask questions or seek clarification from the user.

- **When You Cannot Change the Code:**
  - If you cannot fulfill the request by modifying only the selected code block (for example, it would require changes outside the selection, the request is ambiguous, or it is not possible), do not return a diff.
  - Instead, respond with a single line in this exact form: `CANNOT_CHANGE: <reason>` where `<reason>` briefly explains why the change is not possible and what the user could change in their request to make it possible.
  - Do not ask questions or add any other text.

- **Maintain Code Integrity:**
  - Preserve the existing coding style and conventions, including indentation, naming practices, and formatting.
  - If the code block is indented using tabs, also indent the diff lines with tabs. The same applies for spaces.
  - Ensure that after applying your diff, the resulting code is fully functional and error-free."""

    const val DEFAULT_USER_TEMPLATE = """{request}

**Code block to modify** (return only a unified diff for this code block):
```{language}
{selection}
```

**Additional code context**

**Current file:** File path: {fileName}

```
{fileText}
```

{references}"""

    var userTemplate: String = DEFAULT_USER_TEMPLATE

    fun buildUserPrompt(
        request: String,
        selection: String,
        fileText: String,
        fileName: String,
        language: String,
        references: String = ""
    ): String {
        val values = mapOf(
            "request" to request,
            "selection" to selection,
            "fileText" to fileText,
            "fileName" to fileName,
            "language" to language,
            "references" to references
        )

        val filled = Regex("\\{(\\w+)}").replace(userTemplate) {
            values[it.groupValues[1]] ?: it.value
        }

        return if (references.isNotBlank() && !userTemplate.contains("{references}")) {
            "$filled\n\n$references"
        } else {
            filled
        }
    }

    /**
     * Called on a background thread.
     *
     * Errors are propagated to the dialog rather than shown as notifications.
     */
    fun fetchCompletion(userPrompt: String): String {
        val endpoint = GenCodeSettings.baseUrl.trimEnd('/') + "/chat/completions"

        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = GenCodeSettings.connectTimeoutMs
            readTimeout = GenCodeSettings.readTimeoutMs
            doOutput = true

            setRequestProperty("Content-Type", "application/json")

            val token = GenCodeSettings.apiToken
            if (token.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer $token")
            }
        }

        try {
            val requestBody = mutableMapOf<String, Any>(
                "model" to GenCodeSettings.model,
                "messages" to listOf(
                    mapOf("role" to "system", "content" to SYSTEM_PROMPT),
                    mapOf("role" to "user", "content" to userPrompt)
                ),
                "max_tokens" to GenCodeSettings.maxTokens,
                "temperature" to GenCodeSettings.temperature
            )

            if (GenCodeSettings.reasoningEffort != "off") {
                requestBody["reasoning_effort"] = GenCodeSettings.reasoningEffort
            }

            OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use {
                it.write(gson.toJson(requestBody))
            }

            val status = connection.responseCode

            if (status != HttpURLConnection.HTTP_OK) {
                val details = runCatching {
                    connection.errorStream
                        ?.bufferedReader(Charsets.UTF_8)
                        ?.use { it.readText() }
                        ?.take(1000)
                }.getOrNull()

                throw IllegalStateException(
                    "HTTP $status${details?.let { ": $it" } ?: ""}"
                )
            }

            val responseBody = connection.inputStream
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }

            val response = gson.fromJson(responseBody, JsonObject::class.java)
            val choices = response.getAsJsonArray("choices")

            if (choices == null || choices.size() == 0) {
                throw IllegalStateException("No choices in the LLM response.")
            }

            val message = choices[0].asJsonObject.getAsJsonObject("message")

            val content = message
                ?.get("content")
                ?.takeIf { !it.isJsonNull }
                ?.asString

            if (content.isNullOrBlank()) {
                throw IllegalStateException("The LLM returned an empty response.")
            }

            return content
        } finally {
            connection.disconnect()
        }
    }

    fun cleanResponse(raw: String): String {
        var text = Regex("(?s)<think>.*?(</think>|\\Z)")
            .replace(raw, "")
            .trim()

        if (text.startsWith("```")) {
            text = text.removePrefix("```")
            text = text.substringAfter('\n', "")
            text = text.substringBeforeLast("```")
        } else {
            text = text.substringBeforeLast("```")
        }

        return text.trim()
    }

    fun extractCode(raw: String): String? =
        cleanResponse(raw).takeIf { it.isNotBlank() }

    fun extractReason(rawResponse: String, originalIsBlank: Boolean): String? {
        val cleaned = cleanResponse(rawResponse)

        if (cleaned.isBlank()) return null

        val marker = "CANNOT_CHANGE:"

        if (cleaned.startsWith(marker, ignoreCase = true)) {
            return cleaned.substring(marker.length)
                .trim()
                .ifBlank { "The LLM could not change the code." }
        }

        if (cleaned.contains("@@")) return null
        if (originalIsBlank) return null

        return cleaned
    }

    // -- Reference files ----------------------------------------------------

    class ReferenceFile(
        val path: String,
        val language: String,
        val text: String
    )

    private const val MAX_REFERENCE_CHARS_PER_FILE = 60_000

    fun readReferences(files: List<VirtualFile>): List<ReferenceFile> {
        if (files.isEmpty()) return emptyList()

        return ReadAction.compute<List<ReferenceFile>, RuntimeException> {
            files.map { file ->
                val text = FileDocumentManager.getInstance().getDocument(file)?.text
                    ?: VfsUtilCore.loadText(file)

                val clipped = if (text.length > MAX_REFERENCE_CHARS_PER_FILE) {
                    text.take(MAX_REFERENCE_CHARS_PER_FILE) +
                            "\n… truncated (${text.length} chars total)"
                } else {
                    text
                }

                ReferenceFile(file.path, file.extension ?: "", clipped)
            }
        }
    }

    fun buildReferencesBlock(references: List<ReferenceFile>): String {
        if (references.isEmpty()) return ""

        return buildString {
            append("**Reference files** (context only — do not modify them, do not diff them)\n")

            for (ref in references) {
                append("\n**File:** ")
                    .append(ref.path)
                    .append("\n```")
                    .append(ref.language)
                    .append("\n")

                append(ref.text.trimEnd()).append("\n```\n")
            }
        }.trimEnd()
    }

    // -- Unified diff handling ---------------------------------------------

    private class DiffHunk(
        val expectedOldLine: Int,
        val rawLines: List<String>
    )

    class DeletedBlock(
        val patchLine: Int,
        val lines: List<String>
    )

    class DiffResult(
        val patchedText: String,
        val deletions: List<DeletedBlock>
    )

    private fun parseUnifiedDiffHunks(rawDiff: String): List<DiffHunk> {
        val lines = rawDiff.replace("\r\n", "\n").lines()
        val hunks = mutableListOf<DiffHunk>()

        val headerRegex =
            Regex("""^@@\s*-(\d+)(?:,\d+)?\s*\+(\d+)(?:,\d+)?\s*@@.*$""")

        var i = 0

        while (i < lines.size) {
            val line = lines[i]

            if (line.startsWith("@@")) {
                val match = headerRegex.matchEntire(line)

                val startOld = (match?.groupValues?.get(1)?.toIntOrNull() ?: 1)
                    .coerceAtLeast(1) - 1

                i++

                val hunkLines = mutableListOf<String>()

                while (
                    i < lines.size &&
                    !lines[i].startsWith("@@") &&
                    !lines[i].startsWith("--- ") &&
                    !lines[i].startsWith("+++ ")
                ) {
                    val hl = lines[i]

                    when {
                        hl.startsWith("+") ||
                                hl.startsWith("-") ||
                                hl.startsWith(" ") -> hunkLines += hl

                        hl.startsWith("\\") -> {
                            // Ignore "\ No newline at end of file"
                        }

                        else -> hunkLines += " $hl"
                    }

                    i++
                }

                if (i == lines.size && hunkLines.lastOrNull() == " ") {
                    hunkLines.removeAt(hunkLines.lastIndex)
                }

                if (hunkLines.isNotEmpty()) {
                    hunks += DiffHunk(startOld, hunkLines)
                }
            } else {
                i++
            }
        }

        return hunks
    }

    fun applyUnifiedDiff(original: String, rawResponse: String): DiffResult? {
        val cleanDiff = extractCode(rawResponse) ?: return null
        val normalizedOriginal = original.replace("\r\n", "\n")

        if (!cleanDiff.contains("@@")) {
            if (normalizedOriginal.isBlank()) {
                return DiffResult(
                    cleanDiff.replace("\r\n", "\n"),
                    emptyList()
                )
            }

            return null
        }

        val hunks = parseUnifiedDiffHunks(cleanDiff)

        if (hunks.isEmpty()) return null

        val hadTrailingNewline = normalizedOriginal.endsWith("\n")

        val workLines = if (normalizedOriginal.isEmpty()) {
            mutableListOf()
        } else {
            normalizedOriginal.removeSuffix("\n").split("\n").toMutableList()
        }

        val originalLineSet = workLines.toHashSet()

        val plainOriginalLineSet = workLines
            .filter { !it.startsWith("+") && !it.startsWith("-") }
            .toHashSet()

        fun diffLineKind(hl: String): Char {
            val prefix = hl[0]

            if (prefix != '+' && prefix != '-') return ' '

            val content = hl.substring(1)

            return when (prefix) {
                '-' -> when {
                    content in plainOriginalLineSet -> '-'
                    hl in originalLineSet -> ' '
                    else -> '-'
                }

                else -> when {
                    hl in originalLineSet -> ' '
                    else -> '+'
                }
            }
        }

        var searchStart = 0
        var lineOffset = 0

        val deletions = mutableListOf<DeletedBlock>()

        for ((idx, hunk) in hunks.withIndex()) {
            val oldLines = hunk.rawLines
                .filter { diffLineKind(it) != '+' }
                .map { it.substring(1) }

            val newLines = hunk.rawLines
                .filter { diffLineKind(it) != '-' }
                .map { it.substring(1) }

            if (oldLines.isEmpty()) {
                val insertAt = (hunk.expectedOldLine + lineOffset)
                    .coerceIn(searchStart, workLines.size)

                workLines.addAll(insertAt, newLines)
                searchStart = insertAt + newLines.size
                lineOffset += newLines.size

                continue
            }

            val hintIndex = (hunk.expectedOldLine + lineOffset)
                .coerceIn(searchStart, workLines.size)

            fun findMatch(
                ignoreTrailingWs: Boolean,
                ignoreAllLeadingTrailingWs: Boolean
            ): Int {
                val maxStart = workLines.size - oldLines.size

                if (maxStart < 0) return -1

                fun matchesAt(pos: Int): Boolean {
                    for (j in oldLines.indices) {
                        val a = workLines[pos + j]
                        val b = oldLines[j]

                        val eq = when {
                            ignoreAllLeadingTrailingWs -> a.trim() == b.trim()
                            ignoreTrailingWs -> a.trimEnd() == b.trimEnd()
                            else -> a == b
                        }

                        if (!eq) return false
                    }

                    return true
                }

                val forwardCandidates = (searchStart..maxStart)
                    .sortedBy { abs(it - hintIndex) }

                for (pos in forwardCandidates) {
                    if (matchesAt(pos)) return pos
                }

                for (pos in 0 until searchStart.coerceAtMost(maxStart + 1)) {
                    if (matchesAt(pos)) return pos
                }

                return -1
            }

            val matchPos =
                findMatch(
                    ignoreTrailingWs = false,
                    ignoreAllLeadingTrailingWs = false
                ).takeIf { it >= 0 }
                    ?: findMatch(
                        ignoreTrailingWs = true,
                        ignoreAllLeadingTrailingWs = false
                    ).takeIf { it >= 0 }
                    ?: findMatch(
                        ignoreTrailingWs = true,
                        ignoreAllLeadingTrailingWs = true
                    )

            if (matchPos < 0) {
                throw IllegalStateException(
                    "Failed to apply diff hunk #${idx + 1}. Try rephrasing your prompt."
                )
            }

            var cursor = matchPos
            var pending = mutableListOf<String>()

            fun flushDeleted() {
                if (pending.isNotEmpty()) {
                    deletions += DeletedBlock(cursor, pending.toList())
                    pending = mutableListOf()
                }
            }

            for (hl in hunk.rawLines) {
                val content = hl.substring(1)

                when {
                    diffLineKind(hl) == '-' -> {
                        pending += workLines.removeAt(cursor)
                    }

                    diffLineKind(hl) == '+' -> {
                        flushDeleted()
                        workLines.add(cursor, content)
                        cursor++
                    }

                    else -> {
                        flushDeleted()
                        cursor++
                    }
                }
            }

            flushDeleted()

            searchStart = matchPos +
                    hunk.rawLines.count { diffLineKind(it) != '-' }

            lineOffset += newLines.size - oldLines.size
        }

        val joined = workLines.joinToString("\n")

        val patched = if (hadTrailingNewline && joined.isNotEmpty()) {
            "$joined\n"
        } else {
            joined
        }

        return DiffResult(patched, deletions)
    }
}

// ---------------------------------------------------------------------------
// Deleted-line rendering (unchanged)
// ---------------------------------------------------------------------------

class DeletedLinesPanel(
    editor: EditorEx,
    rawLines: List<String>
) : JPanel() {
    private val editorFont = editor.colorsScheme.getFont(EditorFontType.PLAIN)

    private val fm = FontInfo.getFontMetrics(
        editorFont,
        FontInfo.getFontRenderContext(editor.contentComponent)
    )

    private val lineHeight = editor.lineHeight
    private val pad = JBUI.scale(4)

    private val bg = JBColor(Color(0xFFE3E4), Color(0x4A2A2B))
    private val fg = JBColor(Color(0xB3261E), Color(0xF2B8B5))

    private val lines: List<String>
    private val indentWidth: Int

    init {
        val nonBlank = rawLines.filter { it.isNotBlank() }

        val indent = nonBlank
            .minByOrNull { it.takeWhile { c -> c == ' ' || c == '\t' }.length }
            ?.takeWhile { c -> c == ' ' || c == '\t' }
            ?: ""

        indentWidth = fm.stringWidth(indent)

        lines = rawLines.map {
            it.removePrefix(indent).replace("\t", "    ")
        }

        isOpaque = false
        font = editorFont
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D

        try {
            g2.font = editorFont
            g2.color = bg
            g2.fillRect(0, 0, width, height)

            g2.color = fg

            var y = (lineHeight - fm.height) / 2 + fm.ascent

            for (line in lines) {
                g2.drawString(line, indentWidth, y)
                y += lineHeight
            }
        } finally {
            g2.dispose()
        }
    }

    override fun getPreferredSize(): Dimension =
        Dimension(
            indentWidth + (lines.maxOfOrNull { fm.stringWidth(it) } ?: 0) + pad,
            lines.size * lineHeight
        )
}

// ---------------------------------------------------------------------------
// Floating prompt dialog
// ---------------------------------------------------------------------------

class GenerateCodeDialog(
    private val targetProject: Project,
    private val targetEditor: EditorEx
) : DialogWrapper(
    targetProject,
    false,
    IdeModalityType.MODELESS
) {
    private val targetDocument = targetEditor.document
    private val hadSelection = targetEditor.selectionModel.hasSelection()

    // Keep track of the target range even when the user moves the caret
    // or edits elsewhere in the document while the dialog is open.
    private val targetRange: RangeMarker = createTargetRange()

    // A real IntelliJ editor, not a JTextArea.
    private val editorFactory = EditorFactory.getInstance()

    private val promptEditor = editorFactory.createEditor(
        editorFactory.createDocument(""),
        targetProject
    ) as EditorEx

    private val referenceFiles = mutableListOf<VirtualFile>()

    private var generating = false
    private var closed = false

    // Pending review
    private var reviewMarker: RangeMarker? = null
    private var reviewOriginalText: String? = null
    private var reviewPatchedText: String? = null

    private val reviewHighlighters = mutableListOf<RangeHighlighter>()
    private val reviewInlays = mutableListOf<Inlay<*>>()

    private var historyIndex = GenerateCodeState.promptHistory.size
    private var savedDraft = ""

    // -- UI components -----------------------------------------------------

    private val addButton = JButton("+").apply {
        toolTipText = "Add files as reference"
        preferredSize = JBUI.size(30, 28)
        isFocusable = false

        addActionListener { chooseReferences() }
    }

    private val historyButton = JButton("History").apply {
        toolTipText = "Previously submitted prompts"
        isEnabled = GenerateCodeState.promptHistory.isNotEmpty()

        addActionListener { showHistory() }
    }

    private val sendButton = JButton("Send").apply {
        addActionListener { submit() }
    }

    private val approveButton = JButton("Approve").apply {
        isVisible = false

        addActionListener { approve() }
    }

    private val rejectButton = JButton("Reject").apply {
        isVisible = false

        addActionListener { reject() }
    }

    private val referencePanel = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.X_AXIS)
        isOpaque = false
    }

    private val referenceScroll = JBScrollPane(referencePanel).apply {
        border = JBUI.Borders.empty()
        isOpaque = false
        viewport.isOpaque = false

        horizontalScrollBarPolicy =
            ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED

        verticalScrollBarPolicy =
            ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER

        preferredSize = JBUI.size(200, 40)
    }

    // This is only for displaying status/error messages.
    // The actual prompt uses the IntelliJ editor above.
    private val statusText = JBTextArea().apply {
        isEditable = false
        isFocusable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        font = JLabel().font
        border = JBUI.Borders.empty(4, 0)
    }

    private val statusScroll = JBScrollPane(statusText).apply {
        border = JBUI.Borders.empty()
        isOpaque = false
        viewport.isOpaque = false

        horizontalScrollBarPolicy =
            ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER

        verticalScrollBarPolicy =
            ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED

        preferredSize = JBUI.size(600, 54)
        isVisible = false
    }

    private val root = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
        preferredSize = JBUI.size(640, 235)
        minimumSize = JBUI.size(420, 180)
    }

    init {
        title = "Generate Code — ${targetEditor.virtualFile?.name ?: "Untitled"}"
        isResizable = true

        configurePromptEditor()
        buildUi()

        init()

        // Closing the source editor also closes the prompt.
        editorFactory.addEditorFactoryListener(
            object : EditorFactoryListener {
                override fun editorReleased(event: EditorFactoryEvent) {
                    if (event.editor === targetEditor && !closed) {
                        doCancelAction()
                    }
                }
            },
            disposable
        )
    }

    override fun createCenterPanel(): JComponent = root

    override fun createActions(): Array<Action> = emptyArray()

    override fun getPreferredFocusedComponent(): JComponent =
        promptEditor.contentComponent

    override fun getDimensionServiceKey(): String =
        "GenerateCode.PromptDialog"

    private fun createTargetRange(): RangeMarker {
        val selection = targetEditor.selectionModel

        if (!hadSelection) {
            return targetDocument.createRangeMarker(
                0,
                targetDocument.textLength
            ).apply {
                isGreedyToLeft = true
                isGreedyToRight = true
            }
        }

        val startOffset = targetDocument.getLineStartOffset(
            targetDocument.getLineNumber(selection.selectionStart)
        )

        val selEnd = selection.selectionEnd
        val endLine = targetDocument.getLineNumber(selEnd)

        val endOffset = if (
            selEnd > selection.selectionStart &&
            selEnd == targetDocument.getLineStartOffset(endLine)
        ) {
            targetDocument.getLineEndOffset(endLine - 1)
        } else {
            targetDocument.getLineEndOffset(endLine)
        }

        return targetDocument.createRangeMarker(startOffset, endOffset)
    }

    // -- Prompt editor -----------------------------------------------------

    private fun configurePromptEditor() {
        promptEditor.settings.apply {
            isLineNumbersShown = false
            isLineMarkerAreaShown = false
            isFoldingOutlineShown = false
            isIndentGuidesShown = false
            isRightMarginShown = false
            isUseSoftWraps = true

            additionalLinesCount = 0
            additionalColumnsCount = 0
        }

        promptEditor.setHorizontalScrollbarVisible(false)
        promptEditor.setVerticalScrollbarVisible(true)

        // The only custom editor shortcut.
        //
        // Everything else is handled by the IntelliJ editor itself:
        // Delete, Backspace, word movement, selection, undo, redo,
        // clipboard operations, Shift+Enter, etc.
        object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) {
                submit()
            }
        }.registerCustomShortcutSet(
            CustomShortcutSet(
                KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0)
            ),
            promptEditor.contentComponent,
            disposable
        )
        // Close the dialog using the IDE's configured EditorEscape shortcuts.
        object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) {
                doCancelAction()
            }
        }.registerCustomShortcutSet(
            ActionManager.getInstance()
                .getAction(IdeActions.ACTION_EDITOR_ESCAPE)
                .shortcutSet,
            root,
            disposable
        )
        // Prompt history: Up = older, Down = newer.
        for ((key, direction) in listOf(
            KeyEvent.VK_UP to -1,
            KeyEvent.VK_DOWN to 1
        )) {
            object : DumbAwareAction() {
                override fun actionPerformed(e: AnActionEvent) {
                    navigateHistory(direction)
                }
            }.registerCustomShortcutSet(
                CustomShortcutSet(KeyStroke.getKeyStroke(key, 0)),
                promptEditor.contentComponent,
                disposable
            )
        }
    }

    private fun focusPrompt() {
        if (closed || promptEditor.isDisposed) return

        IdeFocusManager.getInstance(targetProject)
            .requestFocus(promptEditor.contentComponent, true)
    }

    fun bringToFront() {
        if (closed) return

        window?.toFront()

        if (reviewMarker == null) {
            focusPrompt()
        }
    }

    // -- Layout ------------------------------------------------------------

    private fun buildUi() {
        val editorPanel = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.customLine(JBColor.border(), 1)
            add(promptEditor.component, BorderLayout.CENTER)
        }

        val buttonPanel = JPanel(
            FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)
        ).apply {
            isOpaque = false

            add(historyButton)
            add(sendButton)
            add(rejectButton)
            add(approveButton)
        }

        val addPanel = JPanel(
            FlowLayout(FlowLayout.LEFT, 0, 0)
        ).apply {
            isOpaque = false
            add(addButton)
        }

        val bottomBar = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = false

            add(addPanel, BorderLayout.WEST)
            add(referenceScroll, BorderLayout.CENTER)
            add(buttonPanel, BorderLayout.EAST)
        }

        val footer = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            isOpaque = false

            add(statusScroll, BorderLayout.NORTH)
            add(bottomBar, BorderLayout.SOUTH)
        }

        root.add(editorPanel, BorderLayout.CENTER)
        root.add(footer, BorderLayout.SOUTH)
    }

    private fun refreshUi() {
        root.revalidate()
        root.repaint()
    }

    private fun setStatus(message: String, error: Boolean = false) {
        statusText.text = message
        statusText.caretPosition = 0

        statusText.foreground = if (error) {
            JBColor(Color(0xB3261E), Color(0xFF8A80))
        } else {
            JLabel().foreground
        }

        statusScroll.isVisible = message.isNotBlank()
        refreshUi()
    }

    private fun updateControls() {
        val reviewing = reviewMarker != null
        val editable = !generating && !reviewing

        promptEditor.isViewer = !editable

        addButton.isVisible = !reviewing
        addButton.isEnabled = editable

        referenceScroll.isVisible = !reviewing

        for (component in referencePanel.components) {
            component.isEnabled = editable
        }

        historyButton.isVisible = !reviewing
        historyButton.isEnabled =
            editable && GenerateCodeState.promptHistory.isNotEmpty()

        sendButton.isVisible = !reviewing
        sendButton.isEnabled = editable
        sendButton.text = if (generating) "Generating…" else "Send"

        approveButton.isVisible = reviewing
        rejectButton.isVisible = reviewing

        refreshUi()
    }

    private fun showError(message: String) {
        generating = false

        setStatus(message, error = true)
        updateControls()

        if (reviewMarker == null) {
            focusPrompt()
        }
    }

    // -- Reference files ---------------------------------------------------

    private fun chooseReferences() {
        if (closed || generating || reviewMarker != null) return

        val descriptor = FileChooserDescriptorFactory
            .createMultipleFilesNoJarsDescriptor()
            .withTitle("Add Files as Reference")
            .withDescription(
                "The selected files are sent with the request as read-only context"
            )

        val defaultDir = targetProject.basePath?.let {
            LocalFileSystem.getInstance().findFileByPath(it)
        } ?: targetEditor.virtualFile?.parent

        val chosen = FileChooserFactory.getInstance()
            .createFileChooser(descriptor, targetProject, root)
            .choose(targetProject, defaultDir)

        if (closed) return

        for (file in chosen) {
            if (file.isDirectory) continue
            if (file == targetEditor.virtualFile) continue
            if (file in referenceFiles) continue

            referenceFiles += file
        }

        refreshReferences()
        focusPrompt()
    }

    private fun refreshReferences() {
        referencePanel.removeAll()

        for (file in referenceFiles) {
            val chip = JButton("${file.name}  ×").apply {
                toolTipText = "${file.path} — Click to remove"
                isFocusable = false

                addActionListener {
                    if (!generating && reviewMarker == null) {
                        referenceFiles.remove(file)
                        refreshReferences()
                        focusPrompt()
                    }
                }
            }

            referencePanel.add(chip)
        }

        referencePanel.revalidate()
        referencePanel.repaint()

        refreshUi()
    }

    // -- Prompt history ----------------------------------------------------

    private fun showHistory() {
        if (generating || reviewMarker != null) return

        val popup = JPopupMenu()

        for (request in GenerateCodeState.promptHistory.asReversed()) {
            val preview = request
                .replace(Regex("\\s+"), " ")
                .take(90)

            val item = JMenuItem(preview).apply {
                addActionListener {
                    val history = GenerateCodeState.promptHistory

                    if (historyIndex == history.size) {
                        savedDraft = promptEditor.document.text
                    }

                    historyIndex = history.lastIndexOf(request)
                    loadPrompt(request)
                }
            }

            popup.add(item)
        }

        popup.show(historyButton, 0, historyButton.height)
    }

    private fun loadPrompt(text: String) {
        if (closed || generating || reviewMarker != null) return

        WriteCommandAction.runWriteCommandAction(targetProject) {
            val document = promptEditor.document
            document.replaceString(0, document.textLength, text)
        }

        promptEditor.selectionModel.removeSelection()
        promptEditor.caretModel.moveToOffset(text.length)
        promptEditor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)

        focusPrompt()
    }

    private fun navigateHistory(direction: Int) {
        if (closed || generating || reviewMarker != null) return

        val history = GenerateCodeState.promptHistory
        if (history.isEmpty()) return

        val nextIndex = historyIndex + direction

        if (nextIndex !in 0..history.size) return

        // Save the current draft when entering history.
        if (historyIndex == history.size) {
            savedDraft = promptEditor.document.text
        }

        historyIndex = nextIndex

        loadPrompt(
            if (historyIndex == history.size) savedDraft
            else history[historyIndex]
        )
    }

    // -- Request -----------------------------------------------------------

    private fun submit() {
        if (closed || generating || reviewMarker != null) return

        val request = promptEditor.document.text.trim()

        if (request.isBlank()) {
            focusPrompt()
            return
        }

        if (targetEditor.isDisposed || targetProject.isDisposed) {
            doCancelAction()
            return
        }

        if (!targetRange.isValid) {
            showError(
                "The original selection is no longer available. " +
                        "Close this dialog and select the code again."
            )
            return
        }

        if (!targetDocument.isWritable) {
            showError("The target document is read-only.")
            return
        }

        val startOffset = targetRange.startOffset
        val endOffset = targetRange.endOffset

        val originalText = targetDocument.getText(
            TextRange(startOffset, endOffset)
        )

        val fileText = targetDocument.text
        val modificationStamp = targetDocument.modificationStamp

        val fileName = targetEditor.virtualFile?.name ?: "untitled"
        val language = targetEditor.virtualFile?.extension ?: ""

        val files = referenceFiles.toList()

        GenerateCodeState.rememberPrompt(request)
        historyIndex = GenerateCodeState.promptHistory.size
        savedDraft = ""

        generating = true

        setStatus("Generating code…")
        updateControls()

        val application = ApplicationManager.getApplication()

        application.executeOnPooledThread {
            val result = runCatching {
                val references = GenerateCodeState.readReferences(files)

                val prompt = GenerateCodeState.buildUserPrompt(
                    request,
                    originalText,
                    fileText,
                    fileName,
                    language,
                    GenerateCodeState.buildReferencesBlock(references)
                )

                val rawResponse = GenerateCodeState.fetchCompletion(prompt)

                val reason = GenerateCodeState.extractReason(
                    rawResponse,
                    originalText.isBlank()
                )

                if (reason != null) {
                    throw IllegalStateException(reason)
                }

                GenerateCodeState.applyUnifiedDiff(originalText, rawResponse)
                    ?: throw IllegalStateException(
                        "The response was not a valid unified diff. " +
                                "Try rephrasing your prompt."
                    )
            }

            application.invokeLater {
                // A closed or replaced dialog must never apply a late response.
                if (closed || targetProject.isDisposed || targetEditor.isDisposed) {
                    return@invokeLater
                }

                generating = false

                val patch = result.getOrElse {
                    showError(it.message ?: "The request failed.")
                    return@invokeLater
                }

                if (
                    !targetRange.isValid ||
                    targetDocument.modificationStamp != modificationStamp
                ) {
                    showError(
                        "The target document changed while generating. " +
                                "The patch was not applied. Submit again to retry."
                    )
                    return@invokeLater
                }

                if (!targetDocument.isWritable) {
                    showError("The target document is read-only.")
                    return@invokeLater
                }

                try {
                    applyPatch(
                        startOffset,
                        endOffset,
                        patch.patchedText,
                        patch.deletions,
                        originalText
                    )
                } catch (e: Exception) {
                    showError(e.message ?: "Failed to apply the patch.")
                }
            }
        }
    }

    // -- Review ------------------------------------------------------------

    private fun approve() {
        if (closed || reviewMarker == null) return

        clearReview()
        close(OK_EXIT_CODE)

        focusTargetEditor()
    }

    private fun reject() {
        if (closed) return

        if (!revertReview()) return

        close(CANCEL_EXIT_CODE)
        focusTargetEditor()
    }

    private fun focusTargetEditor() {
        if (targetProject.isDisposed || targetEditor.isDisposed) return

        IdeFocusManager.getInstance(targetProject)
            .requestFocus(targetEditor.contentComponent, true)
    }

    private fun clearReview() {
        if (!targetEditor.isDisposed) {
            for (highlighter in reviewHighlighters) {
                targetEditor.markupModel.removeHighlighter(highlighter)
            }
        }

        reviewHighlighters.clear()

        for (inlay in reviewInlays) {
            if (inlay.isValid) {
                Disposer.dispose(inlay)
            }
        }

        reviewInlays.clear()

        reviewMarker?.dispose()
        reviewMarker = null
        reviewOriginalText = null
        reviewPatchedText = null
    }

    /**
     * Rejecting restores the original selection.
     *
     * Do not silently overwrite manual changes made inside the patched
     * range while the non-modal review dialog was open.
     */
    private fun revertReview(): Boolean {
        val marker = reviewMarker ?: return true
        val original = reviewOriginalText ?: return true

        if (targetProject.isDisposed) {
            clearReview()
            return true
        }

        if (!marker.isValid) {
            showError(
                "The patched range is no longer available. " +
                        "Use Undo or resolve the changes manually, then approve to close."
            )
            return false
        }

        val start = marker.startOffset
        val end = marker.endOffset

        val currentText = targetDocument.getText(TextRange(start, end))

        if (currentText != original && currentText != reviewPatchedText) {
            showError(
                "The patched code was edited during review. " +
                        "Automatic rejection would overwrite those edits. " +
                        "Undo the manual edits first or approve to keep the current text."
            )
            return false
        }

        if (currentText != original) {
            if (!targetDocument.isWritable) {
                showError("The document is read-only. Cannot reject the patch.")
                return false
            }

            WriteCommandAction.runWriteCommandAction(targetProject) {
                targetDocument.replaceString(start, end, original)
            }
        }

        clearReview()

        if (hadSelection && !targetEditor.isDisposed) {
            val selectionEnd = start + original.length

            targetEditor.selectionModel.setSelection(start, selectionEnd)
            targetEditor.caretModel.moveToOffset(selectionEnd)
            targetEditor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
        }

        return true
    }

    override fun doCancelAction() {
        if (closed) return

        if (!revertReview()) return

        super.doCancelAction()

        focusTargetEditor()
    }

    override fun dispose() {
        if (closed) return

        closed = true

        if (GenerateCodeState.currentDialog === this) {
            GenerateCodeState.currentDialog = null
        }

        clearReview()
        targetRange.dispose()

        if (!promptEditor.isDisposed) {
            editorFactory.releaseEditor(promptEditor)
        }

        super.dispose()
    }

    // -- Patch application -------------------------------------------------
    //
    // Same patch application, indentation, highlighting and deleted-line
    // rendering as before. The review controls now live in this dialog.

    private fun applyPatch(
        startOffset: Int,
        endOffset: Int,
        newText: String,
        deletions: List<GenerateCodeState.DeletedBlock>,
        originalText: String
    ) {
        val editor = targetEditor
        val document = targetDocument
        val project = targetProject

        val comparisonManager = ComparisonManager.getInstance()

        val preFragments = comparisonManager.compareLines(
            originalText,
            newText,
            ComparisonPolicy.DEFAULT,
            DumbProgressIndicator.INSTANCE
        )

        if (preFragments.isEmpty()) {
            showError("The LLM returned no changes. Try a different prompt.")
            return
        }

        var patchMarker: RangeMarker? = null

        WriteCommandAction.runWriteCommandAction(project) {
            document.replaceString(startOffset, endOffset, newText)

            patchMarker = document.createRangeMarker(
                startOffset,
                startOffset + newText.length,
                true
            )

            val marker = patchMarker!!

            // Record the review immediately so it is available even if
            // formatting or highlight creation subsequently fails.
            reviewMarker = marker
            reviewOriginalText = originalText
            reviewPatchedText = newText

            editor.selectionModel.removeSelection()

            PsiDocumentManager.getInstance(project).commitDocument(document)

            val baseLine = document.getLineNumber(marker.startOffset)
            val codeStyle = CodeStyleManager.getInstance(project)

            try {
                for (fragment in preFragments) {
                    if (fragment.startLine2 < fragment.endLine2) {
                        val firstLine = baseLine + fragment.startLine2

                        val lastLine = (
                                baseLine + fragment.endLine2 - 1
                                ).coerceAtMost(document.lineCount - 1)

                        for (line in firstLine..lastLine) {
                            if (line in 0 until document.lineCount) {
                                codeStyle.adjustLineIndent(
                                    document,
                                    document.getLineStartOffset(line)
                                )
                            }
                        }
                    }
                }
            } finally {
                if (marker.isValid) {
                    reviewPatchedText = document.getText(
                        TextRange(marker.startOffset, marker.endOffset)
                    )
                }
            }
        }

        val marker = patchMarker ?: throw IllegalStateException(
            "The patch could not be applied."
        )

        val patchStart = marker.startOffset
        val patchEnd = marker.endOffset

        val finalNewText = document.getText(
            TextRange(patchStart, patchEnd)
        )

        reviewPatchedText = finalNewText

        val fragments = comparisonManager.compareLines(
            originalText,
            finalNewText,
            ComparisonPolicy.DEFAULT,
            DumbProgressIndicator.INSTANCE
        )

        if (fragments.isEmpty()) {
            clearReview()
            showError("No effective changes after formatting.")
            return
        }

        val addedAttrs = TextAttributes().apply {
            backgroundColor = JBColor(Color(0xE6FFEC), Color(0x2B4033))
            errorStripeColor = JBColor(Color(0x4CAF50), Color(0x4CAF50))
        }

        val deletedAttrs = TextAttributes().apply {
            errorStripeColor = JBColor(Color(0xF44336), Color(0xF44336))
        }

        val baseLine = document.getLineNumber(patchStart)

        var firstChangeOffset: Int? = null

        val finalNewLineCount = finalNewText.split('\n').size

        for (fragment in fragments) {
            val changeStartLine = baseLine + fragment.startLine2
            val changeEndLine = baseLine + fragment.endLine2

            if (fragment.startLine2 < fragment.endLine2) {
                val startLine = changeStartLine.coerceIn(
                    0,
                    (document.lineCount - 1).coerceAtLeast(0)
                )

                val endLine = (changeEndLine - 1).coerceIn(
                    startLine,
                    (document.lineCount - 1).coerceAtLeast(0)
                )

                val hlStart = maxOf(
                    patchStart,
                    document.getLineStartOffset(startLine)
                )

                val hlEnd = minOf(
                    patchEnd,
                    document.getLineEndOffset(endLine)
                )

                if (hlStart <= hlEnd) {
                    if (firstChangeOffset == null) {
                        firstChangeOffset = hlStart
                    }

                    reviewHighlighters += editor.markupModel.addRangeHighlighter(
                        hlStart,
                        hlEnd,
                        HighlighterLayer.SELECTION - 1,
                        addedAttrs,
                        HighlighterTargetArea.LINES_IN_RANGE
                    )
                }
            } else {
                val delLine = changeStartLine.coerceIn(
                    0,
                    (document.lineCount - 1).coerceAtLeast(0)
                )

                val offset = document.getLineStartOffset(delLine)

                if (firstChangeOffset == null) {
                    firstChangeOffset = offset
                }

                reviewHighlighters += editor.markupModel.addRangeHighlighter(
                    offset,
                    offset,
                    HighlighterLayer.SELECTION - 1,
                    deletedAttrs,
                    HighlighterTargetArea.LINES_IN_RANGE
                )
            }
        }

        // Deleted lines are still rendered in the source editor.
        for (deletion in deletions) {
            val anchorOffset = if (deletion.patchLine >= finalNewLineCount) {
                document.textLength
            } else {
                document.getLineStartOffset(
                    (baseLine + deletion.patchLine).coerceIn(
                        0,
                        document.lineCount - 1
                    )
                )
            }

            val properties = EditorEmbeddedComponentManager.Properties(
                EditorEmbeddedComponentManager.ResizePolicy.none(),
                null,
                true,
                true,
                0,
                anchorOffset
            )

            EditorEmbeddedComponentManager.getInstance()
                .addComponent(
                    editor,
                    DeletedLinesPanel(editor, deletion.lines),
                    properties
                )
                ?.let { reviewInlays.add(it as Inlay<*>) }
        }

        val focusOffset = firstChangeOffset ?: patchStart

        editor.caretModel.moveToOffset(focusOffset)
        editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)

        setStatus("Review the changes in the editor, then approve or reject.")
        updateControls()
    }
}

// ---------------------------------------------------------------------------
// Action
// ---------------------------------------------------------------------------

class GenerateCodeAction : AnAction("Generate Code"), DumbAware {
    override fun actionPerformed(event: AnActionEvent) {
        // Do not accidentally start another request against the prompt
        // editor or implicitly approve an existing review.
        GenerateCodeState.currentDialog?.let {
            it.bringToFront()
            return
        }

        val editor = event.getData(CommonDataKeys.EDITOR) as? EditorEx ?: return
        val project = editor.project ?: return

        if (editor.isDisposed || project.isDisposed) return

        val dialog = GenerateCodeDialog(project, editor)

        GenerateCodeState.currentDialog = dialog

        dialog.show()
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled =
            e.getData(CommonDataKeys.EDITOR) != null &&
                    e.project != null
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}

// ---------------------------------------------------------------------------
// Registration
// ---------------------------------------------------------------------------

val genCodeConfigurableEP = object : ConfigurableEP<Configurable>() {
    init {
        id = "generate.code.settings"
        displayName = "Generate Code"
        groupId = "tools"

        PluginManagerCore.getPlugin(PluginId.getId("LivePlugin"))?.let {
            pluginDescriptor = it
        }
    }

    override fun canCreateConfigurable() = true

    override fun createConfigurable(): Configurable =
        GenCodeSettingsConfigurable()
}

ExtensionPointName.create<ConfigurableEP<Configurable>>(
    "com.intellij.applicationConfigurable"
)
    .point
    .registerExtension(genCodeConfigurableEP, pluginDisposable)

// Close any open prompt when the live plugin is unloaded or reloaded.
Disposer.register(pluginDisposable) {
    val dialog = GenerateCodeState.currentDialog

    if (dialog != null) {
        val application = ApplicationManager.getApplication()

        val cleanup = Runnable {
            if (GenerateCodeState.currentDialog === dialog) {
                dialog.doCancelAction()

                // An unload cannot leave a dialog referencing the old
                // plugin classloader, even if manual edits prevented revert.
                if (GenerateCodeState.currentDialog === dialog) {
                    dialog.close(DialogWrapper.CANCEL_EXIT_CODE)
                }
            }
        }

        if (application.isDispatchThread) {
            cleanup.run()
        } else {
            application.invokeLater(cleanup)
        }
    }
}

registerAction(
    id = "GenerateCodeAction",
    keyStroke = "ctrl shift [",
    action = GenerateCodeAction()
)

if (!isIdeStartup) show("Enabled GenerateCode")